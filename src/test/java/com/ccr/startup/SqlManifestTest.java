package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 部署清单完整性守护：{@code deploy/sql} 下的每份脚本都必须被明确登记。
 *
 * <p><b>【为什么需要这条测试】</b>
 * 真实踩到的缺陷：019_etl_watermark.sql 已经写好、也能被 DbInit 执行，
 * 但<b>没有加进 install.sh 的 SQL_FILES</b>。后果是：
 * <ul>
 *   <li>{@code install.sh} 部署路径下<b>不建这张表</b>，而 STG 增量抽取每次启动都要读写它；</li>
 *   <li>{@code pack.js} 合成的 {@code install-all.sql} 却包含它（那里是读目录全量拼接）。
 *       两条部署路径装出来的库<b>不一样</b>，属于最难查的现场问题。</li>
 * </ul>
 * 而当时的信号只有一行 {@code warn}，很容易被淹没在安装日志里。
 *
 * <p>三份清单各自硬编码是刻意的（服务于不同校验目的），但代价是新增脚本要同步四处：
 * {@code install.sh} 的 SQL_FILES / OPTIONAL_SQL_FILES / KEY_TABLES，
 * 以及 {@code tools/pack.js} 的 expected / optional。
 * 这条测试把「忘了同步」从"上线才发现"降到"提交前就红"。
 */
class SqlManifestTest {

    private static final Path INSTALL_SH = Path.of("deploy/install.sh");
    private static final Path PACK_JS = Path.of("tools/pack.js");

    /** 装出来的库必然存在的脚本：跳过建库就等于库不完整 */
    private static final Set<String> MUST_AUTO_RUN = new LinkedHashSet<>(Set.of(
            "001_schemas.sql", "002_p1_identity.sql", "003_etl_queue.sql",
            "004_p1_dims.sql", "005_p2_facts.sql", "006_p3_derived.sql",
            "007_stg_events.sql", "008_stg_pipeline_lab.sql",
            "009_stg_advice_tube_patient.sql", "010_stg_score.sql",
            "011_etl_checkpoint.sql", "012_table_stat.sql", "013_sys_user.sql",
            "014_fact_revision.sql", "015_research_project.sql",
            "016_research_export.sql", "019_etl_watermark.sql",
            // 029 是课题五步的证据表。缺表不会让页面报错——ProjectService 会降级
            // 返回 degraded，工作台照常显示，只是「定变量/出表/出包」三步静默退回
            // 浏览器本地存储。那种缺失最难发现：功能看起来在，跨设备一用就没了。
            "029_project_step.sql",
            // 040 是文献库。缺表时页面走「库中暂无文献」空态（不 500），
            // 但管理员一上传就报 SQL 错误 —— 而这条路径要等到有人真去导入
            // 才会被触发，验收时很可能没人试。纯建表、无 DML，自动执行零风险。
            "040_literature.sql"));

    /**
     * 刻意不自动执行的脚本，以及各自的原因。
     * <p>加进来的每一份都要能说清「为什么不能自动跑」，否则就是在纵容漏登记。
     */
    private static final Set<String> MUST_NOT_AUTO_RUN = new LinkedHashSet<>(Set.of(
            "017_perf_index.sql",           // 大表建索引，按需 opt-in
            "018_factor_batch_dedup.sql",   // 含真实 DELETE，一次性数据修复
            "020_fact_pk_drop_batch.sql",   // 存量库升级，要重建整表 + 停 ETL
            // 041 是文献种子数据。不是「危险」，而是「该由管理员决定导不导」：
            // 自动灌进去，页面第一次打开就是 722 条通用文献，而管理员会以为
            // 那是本院数据。数据的内容决策不该发生在装机器的时候。
            "041_literature_seed.sql",
            // 051 是方向 C 配套的 STG 批号索引。与 017 同类（大表建索引），
            // 但原因更强：不跑它功能仍正确，只是每次装载要做 3 次全表扫，
            // 观测表 1,753 万行上会顶穿 socketTimeout=15000，
            // 现场表现为「通道装不进数据」而不是「慢」。所以它必须随包、
            // 必须由运维在低峰期显式执行并对比装载吞吐。
            "051_etl_batch_index.sql"));

    /** 从 shell 的 {@code NAME=( "a" "b" )} 块里取出带引号的 .sql 文件名 */
    private static Set<String> shArray(String script, String varName) {
        int start = script.indexOf(varName + "=(");
        assertTrue(start >= 0, "install.sh 里找不到数组 " + varName);
        int end = script.indexOf("\n)", start);
        assertTrue(end > start, "数组 " + varName + " 没有正常闭合");
        Set<String> out = new TreeSet<>();
        Matcher m = Pattern.compile("\"([^\"]+\\.sql)\"")
                .matcher(script.substring(start, end));
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /** 从 pack.js 的 {@code const NAME = [ 'a.sql', ... ]} 里取出文件名 */
    private static Set<String> jsArray(String js, String varName) {
        int start = js.indexOf("const " + varName + " = [");
        assertTrue(start >= 0, "pack.js 里找不到 " + varName);
        int end = js.indexOf("];", start);
        assertTrue(end > start, varName + " 没有正常闭合");
        Set<String> out = new TreeSet<>();
        Matcher m = Pattern.compile("'([^']+\\.sql)'")
                .matcher(js.substring(start, end));
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    @Test
    @DisplayName("必须自动执行的脚本都在 install.sh 的 SQL_FILES 里")
    void requiredScriptsAreAutoRun() throws IOException {
        Set<String> auto = shArray(
                Files.readString(INSTALL_SH, StandardCharsets.UTF_8), "SQL_FILES");
        for (String s : MUST_AUTO_RUN) {
            assertTrue(auto.contains(s),
                    s + " 没有登记进 install.sh 的 SQL_FILES —— 部署时不会执行，"
                            + "装出来的库会静默少表/少列。"
                            + "（019 漏登记曾导致水位线表在 install.sh 路径下根本不建）");
        }
    }

    @Test
    @DisplayName("危险脚本绝不能进 SQL_FILES，必须登记为可选")
    void dangerousScriptsAreNotAutoRun() throws IOException {
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);
        Set<String> auto = shArray(sh, "SQL_FILES");
        Set<String> optional = shArray(sh, "OPTIONAL_SQL_FILES");

        for (String s : MUST_NOT_AUTO_RUN) {
            assertFalse(auto.contains(s),
                    s + " 被加进了 SQL_FILES —— 部署时会自动执行，"
                            + "而它需要维护窗口/人工判断，见文件头说明");
            assertTrue(optional.contains(s),
                    s + " 应登记在 OPTIONAL_SQL_FILES 里，否则运维不知道它存在");
        }
    }

    @Test
    @DisplayName("目录下的每份 SQL 都必须被登记，不能有孤儿脚本")
    void noOrphanScripts() throws IOException {
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);
        Set<String> declared = new TreeSet<>(shArray(sh, "SQL_FILES"));
        declared.addAll(shArray(sh, "OPTIONAL_SQL_FILES"));

        for (String dialect : new String[]{"mysql", "dm"}) {
            Path dir = Path.of("deploy/sql", dialect);
            try (var stream = Files.list(dir)) {
                for (Path p : stream.filter(x -> x.toString().endsWith(".sql")).toList()) {
                    String name = p.getFileName().toString();
                    if (name.equals("install-all.sql")) {
                        continue;  // 打包时合成的产物，不是独立脚本
                    }
                    assertTrue(declared.contains(name),
                            "deploy/sql/" + dialect + "/" + name + " 既不在 SQL_FILES "
                                    + "也不在 OPTIONAL_SQL_FILES —— 它会随包交付但永远不会被执行");
                }
            }
        }
    }

    @Test
    @DisplayName("pack.js 的 expected/optional 与 install.sh 两侧对齐")
    void packManifestsMatchInstallSh() throws IOException {
        String js = Files.readString(PACK_JS, StandardCharsets.UTF_8);
        Set<String> expected = jsArray(js, "expected");
        Set<String> optional = jsArray(js, "optional");

        for (String s : MUST_AUTO_RUN) {
            assertTrue(expected.contains(s),
                    "pack.js 的 expected 缺 " + s + "，打包校验不会发现它缺失");
        }
        for (String s : MUST_NOT_AUTO_RUN) {
            assertTrue(optional.contains(s),
                    "pack.js 的 optional 缺 " + s);
        }
    }

    @Test
    @DisplayName("install-all.sql 必须排除含 DELETE 与需维护窗口的脚本")
    void bundleExcludesDangerousScripts() throws IOException {
        String js = Files.readString(PACK_JS, StandardCharsets.UTF_8);
        Set<String> excluded = jsArray(js, "BUNDLE_EXCLUDED");

        // 018 内含真实 DELETE：拼进「初始化脚本」后，DBA 在存量库上重跑就会删数据
        assertTrue(excluded.contains("018_factor_batch_dedup.sql"),
                "018 含真实 DELETE 语句，绝不能拼进 install-all.sql");
        assertTrue(excluded.contains("017_perf_index.sql"),
                "017 会在大表建索引，必须按需执行");
        assertTrue(excluded.contains("020_fact_pk_drop_batch.sql"),
                "020 要重建整表，全新库执行纯属浪费");
    }

    @Test
    @DisplayName("KEY_TABLES 数量与声明必须一致")
    void keyTablesCountMatches() throws IOException {
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);
        Matcher keyTables = Pattern.compile("KEY_TABLES=\"([^\"]+)\"").matcher(sh);
        assertTrue(keyTables.find(), "install.sh 里找不到 KEY_TABLES");
        int actual = keyTables.group(1).split(",").length;

        Matcher total = Pattern.compile("KEY_TOTAL=(\\d+)").matcher(sh);
        assertTrue(total.find(), "install.sh 里找不到 KEY_TOTAL");
        int declared = Integer.parseInt(total.group(1));

        // 两者不一致会让「建表后复核」永远报错或少查表
        assertTrue(actual == declared,
                "KEY_TABLES 实际 " + actual + " 项，但 KEY_TOTAL 写成 " + declared);
    }

    @Test
    @DisplayName("pack.js 的 expected 与 install.sh 的 SQL_FILES 必须逐项相同（双向）")
    void packExpectedEqualsInstallSqlFiles() throws IOException {
        // 现有的 packManifestsMatchInstallSh 只做单向检查（MUST_AUTO_RUN ⊂ 两侧）。
        // 那检查对「加进 install.sh 但忘了加进 pack.js」不敏感 —— 而它的后果是
        // 「install.sh 路径装出 19 张表、pack.js 的 install-all.sql 只有 18 份」：
        // 两条部署路径装出来的库不一样，是现场最难查的一类问题（正是 019 那次）。
        //
        // 这里改成双向全等，并且顺手守住「份数不许写死在注释里」：
        // tools/pack.js 的注释曾在 021/022 各加一份之后仍写着「两套方言都必须 13 份」，
        // 因为那个数字不参与任何判定，所以从来没红过 —— 人工维护的数字必须被断言。
        String js = Files.readString(PACK_JS, StandardCharsets.UTF_8);
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);

        Set<String> expected = jsArray(js, "expected");
        Set<String> install = shArray(sh, "SQL_FILES");

        assertTrue(expected.equals(install),
                "两条部署路径的必装清单必须逐项相同。"
                        + "只在 install.sh 里: " + diff(install, expected)
                        + "；只在 pack.js 里: " + diff(expected, install));
    }

    @Test
    @DisplayName("注释里不得再出现写死的建表脚本份数（除 install.sh 那一处被断言过的）")
    void noStaleScriptCountInComments() throws IOException {
        // install.sh 的「# N 份建表脚本」有 commentScriptCountMatchesArray 守着，允许存在。
        // 其它地方（tools/pack.js 等）再写一份数字，就是第二份没人守的真相来源 ——
        // pack.js 曾写着「两套方言都必须 13 份」，而实际早已 19 份，从未红过。
        int stale = 0;
        Matcher m = Pattern.compile("(?m)(\\d+)\\s*份.*(建表|SQL).*脚本|(必须|都)\\s*(\\d+)\\s*份")
                .matcher(Files.readString(PACK_JS, StandardCharsets.UTF_8));
        StringBuilder where = new StringBuilder();
        while (m.find()) {
            stale++;
            where.append(m.group()).append(" / ");
        }
        assertTrue(stale == 0,
                "tools/pack.js 里出现了写死的份数（无断言守卫，必然漂）：" + where);
    }

    @Test
    @DisplayName("install.sh 数组元素必须能被 bash 解析成干净的 .sql 名（不许带逗号）")
    void arrayElementsMustBeBareSqlNames() throws IOException {
        // 【为什么需要这条】2026-11-20 B 院现场装机失败：
        //   install.sh 的 SQL_FILES 里写了 "037_pack_extra_figures.sql",（行尾多一个逗号）。
        //   bash 的数组元素之间用空白分隔，**引号内的逗号是元素内容的一部分，不是分隔符**，
        //   于是真实元素是 `037_pack_extra_figures.sql,`，check_sql_manifest 判它「不存在」，
        //   部署在第 3 步硬失败 —— 而 SQL 文件明明就在包里。
        //
        //   这套测试 10 条断言全绿也没拦住，根因是上面的 shArray():
        //   它用正则 "([^"]+\.sql)" 从脚本源码里抠文件名，**逗号在引号外、被正则丢掉了**，
        //   于是测试看到的是干净名、断言 declared.contains(干净名) 为真。
        //   「用比被测代码更宽松的方式解析」是这个盲区的本质：
        //   测试必须按**与 bash 相同的语义**校验，否则它守不住任何格式错误。
        //
        //   这里直接对源码做「元素形态」检查：数组块内每个引号字符串都必须严格等于 *.sql，
        //   一旦引号内还有逗号/空格/分号，立刻红。
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);
        for (String var : new String[]{"SQL_FILES", "OPTIONAL_SQL_FILES"}) {
            int start = sh.indexOf(var + "=(");
            assertTrue(start >= 0, "install.sh 里找不到数组 " + var);
            int end = sh.indexOf("\n)", start);
            assertTrue(end > start, "数组 " + var + " 没有正常闭合");

            // 必须先剔掉注释行：脚本里大量注释用「」或反引号举反例，
            // 其中可能含成对引号 —— 不剔注释就会把注释里的示例当成数组元素误报，
            // 那种假红比不测更糟（会逼人去改正确的注释）。
            // ⚠️ 起点从「= (」之后算起：把 `SQL_FILES=(` 这个头部排除掉，
            //    否则分词会把 `SQL_FILES=(` 当成一个元素。
            int bodyStart = start + (var + "=(").length();
            StringBuilder code = new StringBuilder();
            for (String line : sh.substring(bodyStart, end).split("\n")) {
                if (line.trim().startsWith("#")) continue;
                code.append(line).append('\n');
            }

            // ⚠️ 这里**不能用正则「从源码里抠文件名」**——那正是原测试漏掉本 bug 的原因：
            //    Pattern.compile("\"([^\"]+\\.sql)\"") 只取引号内内容，`"a.sql",` 的逗号
            //    在引号外、被正则丢掉，于是测试看到的是干净名，contains() 为真，一片绿。
            //    凡是「测试的解析比被测代码更宽松」，就必然漏掉格式错误。
            //
            //    因此这里改成**按 bash 的语义真分词**：引号内是字面量、引号外的空白
            //    才是分隔符，逗号分号在引号外一律属于元素内容（不是分隔符）。
            //    这样测试与 bash 的解析严格同构，不可能再出现「测试看着对、bash 判不对」。
            //
            //    顺带解决了两个旧写法的盲区：
            //      ① 无引号元素 `037_x.sql,` 旧正则完全匹配不到（要求双引号）→ 静默放过；
            //      ② 元素被引号或反斜杠续行拆到多行时，旧写法按行处理会误判。
            List<String> bad = new ArrayList<>();
            for (String elem : bashArrayElements(code.toString())) {
                if (!elem.matches("[A-Za-z0-9_\\-]+\\.sql")) {
                    bad.add("[" + elem + "]");
                }
            }
            assertTrue(bad.isEmpty(),
                    var + " 里有元素形态不对（按 bash 真实分词得到）：" + bad
                            + "——bash 数组用空白分隔，引号后的逗号和引号内的逗号都会被当成"
                            + "元素内容的一部分，真实元素变成「a.sql,」，于是 check_sql_manifest"
                            + " 判它不存在，部署在第 3 步硬失败。B 院现场就是这一条。");
        }
    }

    /**
     * 按 bash 的数组分词语义，把 {@code NAME=( ... )} 的正文切成元素列表。
     *
     * <p><b>为什么要自己写分词而不是用正则：</b>本测试的全部价值就在于「与 bash 同构」。
     * 用正则抠文件名等于换了一套更宽松的解析，被测代码认为是缺陷的写法它看不出来——
     * 2026-11-20 B 院装机第 3 步硬失败就是这么漏过去的（{@code "a.sql",} 的逗号在引号外）。
     *
     * <p><b>实现的语义范围</b>（足够覆盖本项目的数组写法，且严格于任何宽松解析）：
     * <ul>
     *   <li>单引号内为字面量，不转义；</li>
     *   <li>双引号内允许 {@code \"} 转义，其余字符字面量；</li>
     *   <li>反斜杠在引号外转义下一个字符；</li>
     *   <li>引号外的空白（空格 / 制表 / 换行）是元素分隔符；</li>
     *   <li>引号外的逗号、分号**不是分隔符**，会并入当前元素——这正是缺陷的成因。</li>
     * </ul>
     *
     * @param body 数组正文（已剔除整行注释）
     * @return 按 bash 语义切出的元素；引号未闭合时把剩余内容作为一个元素返回
     */
    private static List<String> bashArrayElements(String body) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean has = false;          // 当前元素是否已开始（用于区分「空元素」与「未开始」）
        char quote = 0;               // 0 = 不在引号内
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote == '\'') {
                if (c == '\'') {
                    quote = 0;
                } else {
                    cur.append(c);
                }
                continue;
            }
            if (quote == '"') {
                if (c == '\\' && i + 1 < body.length()) {
                    cur.append(body.charAt(++i));
                } else if (c == '"') {
                    quote = 0;
                } else {
                    cur.append(c);
                }
                continue;
            }
            // 引号外
            if (c == '\\' && i + 1 < body.length()) {
                cur.append(body.charAt(++i));
                has = true;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                has = true;           // "" 也算一个（空）元素，与 bash 一致
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                if (has) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    has = false;
                }
                continue;
            }
            // 其余（含逗号、分号）一律并入当前元素 —— 与 bash 一致
            cur.append(c);
            has = true;
        }
        if (has) {
            out.add(cur.toString());
        }
        return out;
    }

    /** 差集：a 有而 b 没有的项 */
    private static String diff(Set<String> a, Set<String> b) {
        Set<String> out = new TreeSet<>(a);
        out.removeAll(b);
        return out.isEmpty() ? "（无）" : out.toString();
    }

    @Test
    @DisplayName("注释里的建表脚本份数必须与 SQL_FILES 实际长度一致")
    void commentScriptCountMatchesArray() throws IOException {
        String sh = Files.readString(INSTALL_SH, StandardCharsets.UTF_8);
        int len = shArray(sh, "SQL_FILES").size();

        // 只认 SQL_FILES=( 之前那行「# N 份建表脚本」，避免匹配正文里别的「N 份」
        Matcher m = Pattern.compile("(?m)^#\\s*(\\d+)\\s*份建表脚本").matcher(sh);
        assertTrue(m.find(), "install.sh 里找不到「# N 份建表脚本」这行注释");

        int declared = Integer.parseInt(m.group(1));
        assertTrue(declared == len,
                "注释写「" + declared + " 份建表脚本」，但 SQL_FILES 实际有 " + len + " 个。"
                        + "这个数字是现场断电中断后与日志「已跑 N 份」对账的唯一依据："
                        + "少了会让人以为没跑完，多了会让人以为跑完了");
    }
}

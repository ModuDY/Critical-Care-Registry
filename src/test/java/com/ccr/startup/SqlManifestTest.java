package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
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
            "016_research_export.sql", "019_etl_watermark.sql"));

    /**
     * 刻意不自动执行的脚本，以及各自的原因。
     * <p>加进来的每一份都要能说清「为什么不能自动跑」，否则就是在纵容漏登记。
     */
    private static final Set<String> MUST_NOT_AUTO_RUN = new LinkedHashSet<>(Set.of(
            "017_perf_index.sql",           // 大表建索引，按需 opt-in
            "018_factor_batch_dedup.sql",   // 含真实 DELETE，一次性数据修复
            "020_fact_pk_drop_batch.sql")); // 存量库升级，要重建整表 + 停 ETL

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

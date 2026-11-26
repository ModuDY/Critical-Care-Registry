package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 交付脚本的静态守护（{@code deploy/sql/**}）。
 * <p>
 * 这些脚本不会在 CI 里被真正执行——它们要 DBA 在院内实例上跑一次。
 * 正因为跑不到，缺陷只能在上线当天暴露，所以在这里做静态校验：
 * 占位符是否残留、四个 schema 是否齐备、两侧方言是否对称。
 * <p>
 * 一条真实教训：{@code dm/001_schemas.sql} 曾把 {@code <RESEARCH_RW_USER>}
 * 散落成 5 处，DBA 漏改任一处的后果是脚本直接语法报错中止——
 * 而它排在交付步骤的第一位，卡住后面全部建表。
 */
class DeployScriptTest {

    private static final Path DM_DIR = Path.of("deploy/sql/dm");
    private static final Path MYSQL_DIR = Path.of("deploy/sql/mysql");

    /**
     * 目标库名，全小写（方案 §11 方言铁律⑤）。
     * <p>
     * 不能写大写：A 院 MariaDB 在 {@code lower_case_table_names=0} 下
     * 对对象名大小写敏感，配置写 {@code zing_ccr_db_prod} 而库对象叫
     * {@code ZING_CCR_DB_PROD} 时查询报 1146。这里是「配置、建库脚本、DDL」
     * 三者必须同名的锚点。
     * <p>
     * <b>单库方案</b>：四层共用一个库，靠表名前缀区分
     * （{@code stg_ / map_ / dim_ / fact_ / derived_ / research_ / job_}）。
     */
    private static final String TARGET = "zing_ccr_db_prod";

    private static String read(Path p) throws IOException {
        assertTrue(Files.exists(p), "交付脚本不存在: " + p);
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    /**
     * 去掉注释，只留可执行语句——避免把注释里的示例当成真实 DDL。
     * <p>
     * 必须用 {@code --[^\n]*} 而不是 {@code --.*$}：后者在非 MULTILINE 模式下
     * {@code $} 只在输入末尾匹配，等于<b>只剥掉最后一行注释</b>。
     * 这里踩过一次：注释里写着 {@code GRANT ... CREATE DATABASE} 的示例，
     * 未被剥离就被当成真实语句，导致"应创建四个 database，实际 7 个"的假失败。
     */
    private static String executable(String sql) {
        return sql.replaceAll("--[^\\n]*", "");
    }

    @Test
    @DisplayName("两侧 001 建库脚本必须建出目标库")
    void bothDialectsCreateTargetSchema() throws IOException {
        List<Path> files = List.of(DM_DIR.resolve("001_schemas.sql"), MYSQL_DIR.resolve("001_schemas.sql"));

        for (Path p : files) {
            String sql = executable(read(p));
            // 引号设为可选，是为了让本断言在两种写法下都能匹配到名字本身；
            // 「是否允许加引号」由 identifierStyleIsConsistentAcrossScripts 单独把关。
            // 注：曾在此注释里写「DM 侧强制小写必须加引号」，该说法已被实测推翻——
            // DM 8.1.4.80 + CASE_SENSITIVE=0 上裸写小写即保持小写（见 001 脚本顶部实测记录）。
            assertTrue(Pattern.compile("CREATE\\s+(SCHEMA|DATABASE)(\\s+IF\\s+NOT\\s+EXISTS)?\\s+\"?\\s*"
                            + Pattern.quote(TARGET) + "\"?", Pattern.CASE_INSENSITIVE).matcher(sql).find(),
                    p + " 未创建 " + TARGET);
        }
    }

    @Test
    @DisplayName("DM 脚本只允许一种占位符名，且每条 CREATE SCHEMA 都要带 AUTHORIZATION")
    void dmPlaceholdersAreUniform() throws IOException {
        String sql = executable(read(DM_DIR.resolve("001_schemas.sql")));

        List<String> names = new ArrayList<>();
        Matcher m = Pattern.compile("<[A-Z_]+>").matcher(sql);
        while (m.find()) {
            names.add(m.group());
        }

        assertFalse(names.isEmpty(), "DM 建库脚本必须保留待填账号占位符："
                + "schema 的 AUTHORIZATION 指向应用账号，否则应用无权在库内建表");

        // 真正的风险不是"出现几次"，而是"出现几种不同的名字"：
        // DBA 惯用查找全部替换，只要名字统一就不会漏；一旦混入第二种名字
        // （如 <USER> / <RW_USER>），替换只会命中一种，剩下的在语法上直接报错。
        assertEquals(1, names.stream().distinct().count(),
                "占位符出现了多种名字 " + names.stream().distinct().toList()
                        + "，DBA 一次全量替换无法覆盖全部，脚本将以语法错误中止");
        assertEquals("<RESEARCH_RW_USER>", names.get(0),
                "占位符名须与 application.yml 的 datasources.research.username 呼应，"
                        + "否则 DBA 不知道填哪个账号。实际: " + names.get(0));

        // 四条 CREATE SCHEMA 必须各带一处：只有第一条带、其余漏写，
        // 后三个 schema 会归执行者所有，应用账号仍无权建表
        long schemaCount = Pattern.compile("CREATE\\s+SCHEMA", Pattern.CASE_INSENSITIVE)
                .matcher(sql).results().count();
        long authCount = Pattern.compile("AUTHORIZATION\\s+<RESEARCH_RW_USER>", Pattern.CASE_INSENSITIVE)
                .matcher(sql).results().count();
        assertEquals(schemaCount, authCount,
                "CREATE SCHEMA 共 " + schemaCount + " 条，但只有 " + authCount
                        + " 条带 AUTHORIZATION。漏写的 schema 会归执行者所有，应用账号无权建表。");
    }

    @Test
    @DisplayName("DM 的 AUTHORIZATION 必须指向占位账号，不能写死 SYSDBA")
    void dmAuthorizationIsNotSysdba() throws IOException {
        String sql = executable(read(DM_DIR.resolve("001_schemas.sql")));

        assertFalse(sql.toUpperCase().contains("AUTHORIZATION SYSDBA"),
                "schema 若归 SYSDBA 所有，应用账号无权在内部建表，"
                        + "ETL 第一次写入就会报权限不足，而建库本身看起来是成功的。");
        assertTrue(sql.contains("AUTHORIZATION <RESEARCH_RW_USER>"),
                "CREATE SCHEMA 应带 AUTHORIZATION <RESEARCH_RW_USER>");
    }

    @Test
    @DisplayName("MySQL 建库必须指定 utf8mb4——默认 utf8mb3 存不下 μmol/L 等字符")
    void mysqlUsesUtf8mb4() throws IOException {
        String sql = executable(read(MYSQL_DIR.resolve("001_schemas.sql")));

        long createCount = Pattern.compile("CREATE\\s+DATABASE", Pattern.CASE_INSENSITIVE)
                .matcher(sql).results().count();
        long charsetCount = Pattern.compile("CHARACTER\\s+SET\\s+utf8mb4", Pattern.CASE_INSENSITIVE)
                .matcher(sql).results().count();

        assertEquals(1, createCount, "单库方案下应只创建 1 个 database");
        assertEquals(createCount, charsetCount,
                "每个 CREATE DATABASE 都要显式声明 utf8mb4。默认 utf8mb3 写入 μmol/L、"
                        + "生僻汉字会报 1366，而报错发生在 ETL 阶段，不是建库阶段。");
    }

    @Test
    @DisplayName("MySQL 侧用 IF NOT EXISTS，DM 侧不用——两侧方言差异必须显式记录")
    void idempotencyDiffersByDialect() throws IOException {
        String mysql = executable(read(MYSQL_DIR.resolve("001_schemas.sql")));
        String dm = executable(read(DM_DIR.resolve("001_schemas.sql")));

        assertTrue(mysql.toUpperCase().contains("IF NOT EXISTS"),
                "MySQL 侧应幂等：重跑建库脚本是常见操作（例如新增第四个库后整脚本再跑）");
        assertFalse(dm.toUpperCase().contains("CREATE SCHEMA IF NOT EXISTS"),
                "DM8 的 CREATE SCHEMA IF NOT EXISTS 未在冒烟清单中实测过"
                        + "（tools/dm-probe/smoke.txt 仅验证基础写法 A1），不得凭推测写进可执行脚本。");
    }

    @Test
    @DisplayName("建库脚本的 schema 名必须与 application.yml 逐字一致（含大小写）")
    void schemaNamesMatchConfiguration() throws IOException {
        Path yml = Path.of("src/main/resources/application.yml");
        assertTrue(Files.exists(yml), "配置文件不存在: " + yml);
        String config = Files.readString(yml, StandardCharsets.UTF_8);

        // 取出 schemas: 段下的四个值，保留原始大小写
        List<String> configured = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^\\s*(stg|core|derived|research):\\s*(\\S+)\\s*$").matcher(config);
        while (m.find()) {
            configured.add(m.group(2));
        }
        assertEquals(4, configured.size(),
                "application.yml 的 datasources.research.schemas 应有四个值，实际: " + configured);

        // 逐字比对（不做大小写归一）：这正是本测试要守的东西。
        // 大小写不匹配在 A 院 MariaDB（lower_case_table_names=0）下报 1146，
        // 在 =1 的实例上又被静默折叠、照样能用——于是同类问题只在某一家医院出现。
        for (String schema : configured) {
            assertTrue(schema.equals(schema.toLowerCase(java.util.Locale.ROOT)),
                    "配置中的 schema 名 '" + schema + "' 不是全小写。方案 §11 铁律⑤ 要求统一小写，"
                            + "小写是 MariaDB 两种 lower_case_table_names 配置下唯一安全的选择。");
        }

        // 建库脚本必须逐字使用同一批名字。
        // 关键：这里**不能**用 CASE_INSENSITIVE——本测试要守的恰恰是大小写本身。
        // 曾这么写错过一次：变异成 ICU_STG 后仍通过，因为正则把大小写差异吞掉了，
        // 等于这条断言只查"名字拼对"，没查"大小写对"。
        for (Path p : List.of(DM_DIR.resolve("001_schemas.sql"), MYSQL_DIR.resolve("001_schemas.sql"))) {
            String sql = executable(read(p));
            for (String schema : configured) {
                assertTrue(Pattern.compile("CREATE\\s+(SCHEMA|DATABASE)(\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                                + "(\"\\s*)?"
                                + Pattern.quote(schema) + "(\\s*\"?)")
                                .matcher(sql).find(),
                        p + " 未以配置中的名字 '" + schema + "' 建库（大小写必须逐字一致）。"
                                + "脚本与配置一旦不同名，启动自检可能在 toUpperCase 比较下通过，"
                                + "但实际查询在大小写敏感的实例上会报 1146。");
            }
        }
    }

    @Test
    @DisplayName("schema 名一律裸写，不得加双引号——引号会造出与建表/运行期不同的对象")
    void dmDoesNotQuoteSchemaNames() throws IOException {
        String sql = executable(read(DM_DIR.resolve("001_schemas.sql")));
        Matcher m = Pattern.compile("CREATE\\s+SCHEMA\\s+(\\S+)\\s+AUTHORIZATION", Pattern.CASE_INSENSITIVE)
                .matcher(sql);

        int count = 0;
        while (m.find()) {
            count++;
            String name = m.group(1);
            // 结论「必须裸写」成立，但理由不是「裸写会被折叠成大写」——那条已在实测中证伪：
            // DM 8.1.4.80 + CASE_SENSITIVE=0 上，CREATE SCHEMA icu_probe_tmp（裸写）
            // 在 SYS.SYSOBJECTS 中存储名就是 icu_probe_tmp，保持小写（见 001 顶部实测记录）。
            // 真正的判据是「三处写法要落在同一个对象上」：
            //   002~006 建表全部裸写，运行期 SqlTemplate 也只发裸标识符（禁引号）。
            // 于是只要 001 也裸写，无论实例折叠规则如何，三者必然指向同一对象；
            // 若只有 001 加引号，它就成了全仓唯一的不一致点，在敏感实例上
            // 建库看似成功、之后每条语句都报「模式不存在」。
            // 也就是说：这里守的是「一致性」，不是「必然转大写」。把它写成后者，
            // 会让人以为在非折叠实例上可以随意加引号——那正是最危险的读法。
            assertFalse(name.startsWith("\""),
                    "CREATE SCHEMA 的名字 " + name + " 带了双引号。"
                            + "002~006 建表与运行期 SqlTemplate 都只发裸标识符，"
                            + "只有 001 加引号就会成为全仓唯一的不一致点——"
                            + "在标识符折叠规则与建表侧不同的实例上，建库与建表会落到两个对象上。"
                            + "全仓必须统一裸写（这不是因为「裸写必然转大写」，那条已被实测证伪，"
                            + "而是因为三处必须同规则才必然同对象）。");
        }
        assertEquals(1, count, "单库方案下应恰好一条 CREATE SCHEMA");
    }

    @Test
    @DisplayName("建库与建表必须同一种标识符写法——001 裸写则 002~006 也不得加引号")
    void identifierStyleIsConsistentAcrossScripts() throws IOException {
        String schemaScript = executable(read(DM_DIR.resolve("001_schemas.sql")));
        assertFalse(Pattern.compile("CREATE\\s+SCHEMA\\s+\"").matcher(schemaScript).find(),
                "001 不得给 schema 名加引号");

        // 002~006 建表：既不允许引号，也必须带裸写的 schema 前缀。
        // 这里查的是「有没有引号」而不是「写没写 schema 前缀」——
        // 后者由 NameCheck 之类的规范校验负责，不重复。
        List<Path> ddlScripts = List.of(
                DM_DIR.resolve("002_p1_identity.sql"),
                DM_DIR.resolve("003_etl_queue.sql"),
                DM_DIR.resolve("004_p1_dims.sql"),
                DM_DIR.resolve("005_p2_facts.sql"),
                DM_DIR.resolve("006_p3_derived.sql"));

        for (Path p : ddlScripts) {
            String sql = executable(read(p));
            Matcher m = Pattern.compile("CREATE\\s+(TABLE|INDEX|SCHEMA)\\s+([^\s(]+)", Pattern.CASE_INSENSITIVE)
                    .matcher(sql);
            while (m.find()) {
                String ident = m.group(2);
                assertFalse(ident.contains("\""),
                        p.getFileName() + " 中的 " + ident + " 带引号。"
                                + "DM8 引号保留原样大小写、裸写折叠为大写，"
                                + "混用会让建库/建表/运行期落到不同对象上，"
                                + "且只在 CASE_SENSITIVE=1 的实例暴露。");
            }
        }
    }

    @Test
    @DisplayName("Docker 根上下文必须引用真实产物，部署说明必须包含脱敏密钥")
    void dockerBuildInputsAndRunbookAreComplete() throws IOException {
        String dockerfile = read(Path.of("deploy/Dockerfile"));
        assertTrue(dockerfile.contains("ARG APP_JAR=target/app.jar"),
                "默认 jar 路径应对应 pom.xml 的 target/app.jar");
        // 【断言已随设计变更修正，2026-11】
        // 原先要求有 ARG WEB_DIST=src/main/resources/static，即把静态资源单独 COPY。
        // 但 Dockerfile 已改为「静态资源由 mvn package 打进 jar 的
        // BOOT-INF/classes/static/，不再单独 COPY」—— 因为交付包里没有 src/，
        // 那条 COPY 会让现场构建镜像直接失败（镜像都出不来，容器模式无从谈起）。
        // 断言应与当前设计同向：这里改成「不得出现 WEB_DIST 的 COPY」，
        // 否则测试会把一个已被删除的、会导致构建失败的写法当成必须项。
        assertFalse(dockerfile.contains("ARG WEB_DIST="),
                "不应再要求 WEB_DIST：静态资源已随 mvn package 进 jar 的 "
                        + "BOOT-INF/classes/static/，交付包内无 src/ 时单独 COPY 会失败");
        assertTrue(dockerfile.contains("COPY --chown=10001:10001 ${APP_JAR}"),
                "jar 必须从构建上下文复制进镜像");
        assertTrue(dockerfile.contains("COPY --chown=10001:10001 deploy/entrypoint.sh"),
                "根目录构建上下文下，入口脚本必须带 deploy/ 前缀");
        assertTrue(dockerfile.contains("docker build -f deploy/Dockerfile"),
                "构建示例必须显式指定 Dockerfile 位置");

        String runbook = read(Path.of("deploy/README.md"));
        assertTrue(runbook.contains("CCR_DEID_KEY="),
                "环境变量示例缺少脱敏密钥时，应用会按预期拒绝启动");
        assertTrue(runbook.contains(TARGET),
                "部署说明必须使用当前单一科研库");
        assertFalse(runbook.contains("icu_stg/icu_core/icu_derived/icu_research"),
                "部署说明不得再引导 DBA 创建旧四库");
    }

    @Test
    @DisplayName("每个交付脚本的编号与文件名在两个方言目录必须成对出现")
    void scriptSetsAreSymmetric() throws IOException {
        List<String> dm = names(DM_DIR);
        List<String> my = names(MYSQL_DIR);

        // 【有意单侧的脚本，逐条登记理由】
        //
        // 这条门禁的目的是「防止某个方言漏了建表脚本」——部署时按方言目录
        // 整批执行，缺一份就会缺表。但它不该拦下「只对某个方言成立」的处置脚本，
        // 那类脚本在另一侧根本无从写起。
        //
        // 039：v1.4.8 的清库重搬处置。它清的是「旧口径遗留的错误水位线」，
        // 而这个缺陷只存在于达梦侧——A 院（MySQL）的源 id 是 BIGINT 自增，
        // 没有雪花 ID 与 UUID 混在同一 varchar 列的问题，游标口径无需变更。
        // 在 MySQL 侧放一份空的同号脚本是更坏的选择：它会让「两侧一致」
        // 这条断言通过，却制造出「A 院也有这个问题」的错觉。
        Set<String> dmOnlyByDesign = Set.of("039_v148_full_reload_prep.sql");

        Set<String> dmSet = new java.util.TreeSet<>(dm);
        Set<String> mySet = new java.util.TreeSet<>(my);
        dmSet.removeAll(dmOnlyByDesign);

        assertEquals(dmSet, mySet,
                "两个方言目录的脚本集合必须一致（除已登记的有意单侧脚本 "
                        + dmOnlyByDesign + "）。少一侧意味着该方言缺少建表脚本，"
                        + "而部署时是按方言目录整批执行的。DM=" + dm + " MySQL=" + my);

        // 已登记的单侧脚本必须真的只在一侧存在：若哪天有人在 MySQL 侧也补了一份，
        // 上面那句 removeAll 会把它掩盖掉，这里的断言负责把这种不一致暴露出来。
        for (String oneSided : dmOnlyByDesign) {
            assertTrue(dm.contains(oneSided), "登记为达梦单侧，但 dm 目录里没有: " + oneSided);
            assertFalse(my.contains(oneSided),
                    "登记为达梦单侧，但 MySQL 侧也出现了: " + oneSided
                            + "（要么删掉它，要么从 dmOnlyByDesign 移除）");
        }
    }

    private static List<String> names(Path dir) throws IOException {
        assertTrue(Files.isDirectory(dir), "目录不存在: " + dir);
        List<String> out = new ArrayList<>();
        try (var s = Files.list(dir)) {
            s.filter(f -> f.getFileName().toString().endsWith(".sql"))
                    .forEach(f -> out.add(f.getFileName().toString()));
        }
        return out;
    }
}

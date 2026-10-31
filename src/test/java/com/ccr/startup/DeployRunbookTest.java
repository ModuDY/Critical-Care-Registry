package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T1.1 执行记录模板的静态守护。
 * <p>
 * 模板是交给人照着做的操作指引，它写错了比没写更危险：DBA 会照着错的步骤做。
 * 而它自己不会编译、不会运行、也不在 CI 的可执行路径里——只能静态校验。
 * <p>
 * 这里守的是「模板与脚本是否仍然一致」，不是「模板写得好不好」：
 * 脚本一改（占位符换名、schema 改名、方言差异变化），模板若不跟着改，
 * 就会指向不存在的东西。
 */
class DeployRunbookTest {

    private static final Path RUNBOOK = Path.of("deploy/T1.1执行记录模板.md");
    private static final Path DM_001 = Path.of("deploy/sql/dm/001_schemas.sql");
    private static final Path MYSQL_001 = Path.of("deploy/sql/mysql/001_schemas.sql");
    private static final Path YML = Path.of("src/main/resources/application.yml");

    private static String read(Path p) throws IOException {
        assertTrue(Files.exists(p), "文件不存在: " + p);
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("模板存在，且声明了它只管 T1.1、不覆盖建表")
    void runbookExistsAndScoped() throws IOException {
        String md = read(RUNBOOK);

        assertTrue(md.contains("T1.1"),
                "模板标题应点明它覆盖的是 T1.1（建 schema），否则会被误当成完整部署手册");
        // 模板若声称"执行完即可用"，会让人跳过 002~006 建表
        assertTrue(md.contains("002") && md.contains("006"),
                "模板应明确建表由 002~006 负责。否则 DBA 以为建完 schema 就完成，"
                        + "应用启动后所有表都不存在。");
    }

    @Test
    @DisplayName("模板里的占位符名必须与脚本实际的占位符一致")
    void placeholderNameMatchesScript() throws IOException {
        String sql = read(DM_001);
        String md = read(RUNBOOK);

        // 从脚本取出真实的占位符名，而不是在模板里写死一个——脚本改名时本测试才有意义
        List<String> names = new ArrayList<>();
        Matcher m = Pattern.compile("<[A-Z_]+>").matcher(sql);
        while (m.find()) names.add(m.group());

        assertFalse(names.isEmpty(), "DM 建库脚本应保留账号占位符");
        String actual = names.get(0);

        assertTrue(md.contains(actual),
                "模板未提及脚本里真实的占位符 " + actual
                        + "。模板若写着别的名字，DBA 会去替换一个不存在的串。");
    }

    @Test
    @DisplayName("模板里的库名必须与建库脚本、配置三方一致")
    void schemaNamesMatchScriptAndConfig() throws IOException {
        String md = read(RUNBOOK);
        String dm = read(DM_001);
        String mysql = read(MYSQL_001);
        String yml = read(YML);

        List<String> configured = new ArrayList<>();
        Matcher cm = Pattern.compile("(?m)^\\s*(stg|core|derived|research):\\s*(\\S+)\\s*$").matcher(yml);
        while (cm.find()) configured.add(cm.group(2));

        assertEquals(4, configured.size(),
                "application.yml 的 schemas 应有四个值，实际: " + configured);

        // 单库方案下四个值应完全一致；取去重后的集合与三方比对，
        // 避免同一库名被断言四次（那会让「只改了一个字段」的情况看不出来）
        for (String s : new java.util.LinkedHashSet<>(configured)) {
            assertTrue(md.contains(s),
                    "模板未提到配置中的库名 '" + s + "'，DBA 无法逐条核对");
            assertTrue(dm.contains(s), "DM 建库脚本缺少 '" + s + "'");
            assertTrue(mysql.contains(s), "MySQL 建库脚本缺少 '" + s + "'");
        }
    }

    @Test
    @DisplayName("模板必须保留「执行前后都用 SELECT 验证」和权限探测——建库成功不等于可用")
    void runbookKeepsVerificationSteps() throws IOException {
        String md = read(RUNBOOK);

        // 执行前后各一次 ALL_SCHEMAS 查询：前者防重跑报「模式已存在」，后者验结果
        long schemaQueries = Pattern.compile("ALL_SCHEMAS").matcher(md).results().count();
        assertTrue(schemaQueries >= 2,
                "模板应包含执行前自检与执行后验证两次 ALL_SCHEMAS 查询，实际出现 " + schemaQueries + " 次。"
                        + "DM8 的 CREATE SCHEMA 不支持 IF NOT EXISTS，重跑会报「模式已存在」，"
                        + "故执行前必须先查已存在哪些。");

        // 权限探测是唯一能证明「应用账号真能写」的步骤
        assertTrue(md.contains("CREATE TABLE") && md.contains("DROP TABLE"),
                "模板应包含用应用账号建/删临时表的权限探测。"
                        + "AUTHORIZATION 写错时建库完全成功，只有应用首次写入才暴露——"
                        + "而那时已经导了半天数据。");
    }

    @Test
    @DisplayName("模板必须写明 DM 侧不可重复执行、MySQL 侧可重跑")
    void runbookStatesIdempotencyDiff() throws IOException {
        String md = read(RUNBOOK);

        assertTrue(md.contains("IF NOT EXISTS") || md.contains("不可重复执行"),
                "模板应说明 DM8 侧不支持 IF NOT EXISTS、脚本不可重跑。"
                        + "否则 DBA 习惯性重跑，第二次直接失败。");
    }

    @Test
    @DisplayName("模板必须记录 LENGTH_IN_CHAR——它决定 ×3 宽度假设是否成立")
    void runbookRecordsLengthInChar() throws IOException {
        String md = read(RUNBOOK);
        String dmDdl = read(Path.of("deploy/sql/dm/005_p2_facts.sql"));

        // 只有 DDL 真在用 ×3 时，模板记录 LENGTH_IN_CHAR 才是必要的；
        // 这里先确认前提成立，否则本断言会变成无意义的强制要求
        boolean ddlUsesTriple = dmDdl.contains("1500") || dmDdl.contains("×3") || dmDdl.contains("× 3");
        assertTrue(ddlUsesTriple,
                "前提变了：DM 侧 DDL 似乎不再按 ×3 声明宽度。"
                        + "若确实改了，请同步复核模板与 §17.6，而不是直接删掉本测试。");

        assertTrue(md.contains("LENGTH_IN_CHAR"),
                "模板必须让 DBA 记录 LENGTH_IN_CHAR 实测值。"
                        + "本仓 DM 侧中文字段按「字符数 ×3」声明，这个宽度假设正建立在该参数上；"
                        + "参数与假设不符时，缺陷不会在建库阶段暴露，而在 ETL 首次写入时截断。");
    }
}

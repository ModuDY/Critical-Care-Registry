package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 动态拼接的 SQL 里，列名必须真的存在于建表脚本中。
 *
 * <p><b>为什么需要这个测试（2026-11-05 实测事故）：</b>
 * {@code VariableCatalog} 给 {@code lab / io / drug} 三个模块的数值列写成了
 * {@code value_num}，而所有事实表实际叫 {@code item_value}。
 * MySQL 直接报 {@code 1054 Unknown column 'value_num'}，
 * 变量详情页与质量页在这三个模块上<b>全部打不开</b>。
 *
 * <p>这个 bug 躲过了 1074 个单测 —— 因为它们全是源码扫描或纯逻辑测试，
 * <b>没有一条真正执行 SQL</b>。列名拼错只有在真库上才暴露，
 * 而单测环境没有数据库。这是本项目反复出现的失效模式：
 * 「类型检查通过、逻辑测试通过、字面量是错的」。
 *
 * <p><b>本测试的做法：</b>不连库，而是
 * <ol>
 *   <li>从 {@code deploy/sql/mysql/*.sql} 解析出每张表实际有哪些列；</li>
 *   <li>从 Java 源码里找出「引用事实表」的 SQL 片段用到的列名；</li>
 *   <li>要求这些列名都能在 DDL 里找到。</li>
 * </ol>
 *
 * <p><b>它拦截的范围有限，这点必须说清：</b>只校验
 * {@code VariableCatalog} 这种「列名由代码里的常量决定、SQL 由字符串拼出来」的
 * 位置 —— 这类地方最容易把列名写错，且错了必然整页报错。
 * 它<b>不能</b>替代真库联调：手写 SQL 里的错误、权限问题、
 * 类型不匹配、DM8 方言差异都不在覆盖范围内。
 * 但它能把「列名拼写」这一类最廉价的错误挡在提交前。
 */
class SqlColumnMatchesDdlTest {

    private static final Path DDL = Path.of("deploy/sql/mysql/005_p2_facts.sql");

    /** 本次事故涉及的全部事实表 */
    private static final List<String> FACT_TABLES = List.of(
            "fact_lab", "fact_observation", "fact_bloodgas",
            "fact_input", "fact_output", "fact_medication");

    /**
     * 从 DDL 文本里解析出 {@code 表名 -> 列名集合}。
     *
     * <p>只认「行首缩进 + 标识符 + 类型关键字」这种形态，
     * 注释行（{@code --} 开头）与约束行（{@code PRIMARY KEY} / {@code KEY} /
     * {@code CONSTRAINT} 开头）都跳过。
     */
    private static Map<String, Set<String>> parseDdl(String ddl) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        // 每个 CREATE TABLE 到它自己的 ")" 结束
        Pattern tablePattern = Pattern.compile(
                "CREATE TABLE\\s+[^\\s]+?([A-Za-z0-9_]+)\\s*\\(", Pattern.CASE_INSENSITIVE);
        Matcher tm = tablePattern.matcher(ddl);

        while (tm.find()) {
            String table = tm.group(1);
            // 从表名后的左括号开始，逐行收集列定义，直到行首的 ")"
            int pos = tm.end();
            Set<String> cols = new LinkedHashSet<>();
            String rest = ddl.substring(pos);
            String[] lines = rest.split("\n");
            for (String raw : lines) {
                String line = raw.trim();
                if (line.startsWith(")")) {
                    break;
                }
                if (line.startsWith("--") || line.isEmpty()) {
                    continue;
                }
                // 约束行不是列定义
                if (line.matches("(?i)^(PRIMARY KEY|UNIQUE KEY|KEY|CONSTRAINT|INDEX|"
                        + "PARTITION|FOREIGN KEY|CHECK)\\b.*")) {
                    continue;
                }
                // 形如 "col_name TYPE..."，取第一个标识符
                Matcher cm = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s+"
                        + "[A-Za-z]").matcher(line);
                if (cm.find()) {
                    cols.add(cm.group(1).toLowerCase());
                }
            }
            out.put(table.toLowerCase(), cols);
        }
        return out;
    }

    @Test
    @DisplayName("DDL 能被正确解析——否则后续断言会因空集合而假通过")
    void ddlParses() throws Exception {
        Map<String, Set<String>> tables = parseDdl(
                Files.readString(DDL, StandardCharsets.UTF_8));

        for (String t : FACT_TABLES) {
            Set<String> cols = tables.get(t);
            assertNotNull(cols, "未能从 DDL 解析出表 " + t + "，请检查解析逻辑");
            assertTrue(cols.size() > 5, t + " 只解析出 " + cols.size() + " 列，明显不对");
            // 这几列是所有事实表共有的，解析对了必然包含
            for (String must : List.of("item_id", "del_flag", "load_batch")) {
                assertTrue(cols.contains(must),
                        t + " 缺少应有列 " + must + "，实际: " + cols);
            }
        }
    }

    @Test
    @DisplayName("事实表的数值列统一是 item_value——不存在 value_num")
    void numericColumnExists() throws Exception {
        Map<String, Set<String>> tables = parseDdl(
                Files.readString(DDL, StandardCharsets.UTF_8));

        for (String t : FACT_TABLES) {
            Set<String> cols = tables.get(t);
            assertTrue(cols.contains("item_value"),
                    t + " 必须有 item_value 列（数值部分）");
            assertFalse(cols.contains("value_num"),
                    t + " 不应有 value_num 列。若未来真的加了，"
                            + "请同步改 VariableCatalog.NUMERIC_COLUMN 与本测试");
        }
    }

    @Test
    @DisplayName("VariableCatalog 引用的数值列名必须真实存在")
    void catalogNumericColumnIsReal() throws Exception {
        Map<String, Set<String>> tables = parseDdl(
                Files.readString(DDL, StandardCharsets.UTF_8));

        // 取常量定义，确保不是随手写的字面量
        String catalog = Files.readString(
                Path.of("src/main/java/com/ccr/web/VariableCatalog.java"),
                StandardCharsets.UTF_8);
        Matcher m = Pattern.compile(
                "NUMERIC_COLUMN\\s*=\\s*\"([A-Za-z0-9_]+)\"").matcher(catalog);
        assertTrue(m.find(), "VariableCatalog 应定义 NUMERIC_COLUMN 常量");
        String column = m.group(1).toLowerCase();

        for (String t : FACT_TABLES) {
            assertTrue(tables.get(t).contains(column),
                    "VariableCatalog.NUMERIC_COLUMN=\"" + column + "\" 在表 " + t
                            + " 上不存在。实际列: " + tables.get(t)
                            + "。这正是 2026-11-05 报 1054 Unknown column 的原因");
        }
    }

    @Test
    @DisplayName("源码里不得再出现对事实表使用 value_num 的 SQL")
    void noStaleValueNumInSql() throws Exception {
        // 允许出现在注释里（纠正说明需要提到旧列名），故剥掉注释再判断
        String[] files = {
                "src/main/java/com/ccr/web/VariableCatalog.java",
                "src/main/java/com/ccr/web/ResearchQueryService.java",
                "src/main/java/com/ccr/web/VariableService.java",
        };
        for (String f : files) {
            String code = Files.readString(Path.of(f), StandardCharsets.UTF_8)
                    .lines()
                    .filter(l -> !l.trim().startsWith("//") && !l.trim().startsWith("*"))
                    .reduce("", (a, b) -> a + "\n" + b);

            assertFalse(code.contains("value_num"),
                    f + " 的代码（非注释）里仍引用了不存在的列 value_num。"
                            + "事实表统一用 item_value");
        }
    }
}

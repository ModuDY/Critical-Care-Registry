package com.ccr.dialect;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 模板渲染：占位符校验与注入防护。 */
class SqlTemplateTest {

    private static final Dialect DM = Dialect.DM;

    @Test
    @DisplayName("正常填充标识符")
    void rendersIdentifiers() {
        SqlTemplate t = new SqlTemplate("x", DM, "SELECT {cols} FROM {table}", "mem");

        String sql = t.render(Map.of("cols", "id, item_code", "table", "icu_stg.stg_x"));

        assertEquals("SELECT id, item_code FROM icu_stg.stg_x", sql);
    }

    @Test
    @DisplayName("含单引号的表名被拒绝——否则可提前闭合字符串字面量")
    void rejectsQuotedIdentifier() {
        SqlTemplate t = new SqlTemplate("x", DM, "SELECT 1 FROM {table}", "mem");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> t.render(Map.of("table", "t' WHERE 1=1 --")));

        assertTrue(ex.getMessage().contains("不得含引号"), ex.getMessage());
    }

    @Test
    @DisplayName("分号、注释符、括号被拒绝")
    void rejectsDangerousChars() {
        SqlTemplate t = new SqlTemplate("x", DM, "SELECT 1 FROM {table}", "mem");

        for (String bad : new String[]{"t; DROP TABLE x", "t -- c", "t/*c*/", "f(x)", "t WHERE 1=0"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> t.render(Map.of("table", bad)), bad);
        }
    }

    @Test
    @DisplayName("空值被拒绝——空占位符会生成语法错误的 SQL")
    void rejectsBlankValue() {
        SqlTemplate t = new SqlTemplate("x", DM, "SELECT 1 FROM {table}", "mem");

        assertThrows(IllegalArgumentException.class, () -> t.render(Map.of("table", "  ")));
        assertThrows(IllegalArgumentException.class, () -> t.render(Map.of("table", "")));
    }

    @Test
    @DisplayName("漏填占位符被拒绝，且报错点明是哪一项")
    void rejectsUnresolvedPlaceholder() {
        SqlTemplate t = new SqlTemplate("x", DM, "SELECT {a} FROM {table}", "mem");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> t.render(Map.of("table", "t")));
        assertTrue(ex.getMessage().contains("{a}"), ex.getMessage());
        assertTrue(ex.getMessage().contains("x"), "报错应含模板名: " + ex.getMessage());
    }

    @Test
    @DisplayName("days 只接受纯整数，不接受表达式")
    void daysMustBeInteger() {
        SqlTemplate t = new SqlTemplate("d", DM, "SELECT {col} + INTERVAL '{days}' DAY", "mem");

        assertEquals("SELECT item_time + INTERVAL '7' DAY",
                t.render(Map.of("col", "item_time", "days", "7")));

        assertThrows(IllegalArgumentException.class,
                () -> t.render(Map.of("col", "item_time", "days", "7) DAY")));
        assertThrows(IllegalArgumentException.class,
                () -> t.render(Map.of("col", "item_time", "days", "NULL")));
    }

    @Test
    @DisplayName("renderText 转义单引号，防止注释文本闭合字符串")
    void renderTextEscapesQuotes() {
        SqlTemplate t = new SqlTemplate("c", DM, "COMMENT ON TABLE {table} IS '{text}'", "mem");

        String sql = t.renderText(Map.of("table", "icu_stg.job_etl_task"),
                Map.of("text", "ETL 任务队列（称 '作业'）"));

        assertEquals("COMMENT ON TABLE icu_stg.job_etl_task IS 'ETL 任务队列（称 ''作业''）'", sql);
    }

    @Test
    @DisplayName("renderText 同时校验结构占位符")
    void renderTextStillChecksStructure() {
        SqlTemplate t = new SqlTemplate("c", DM, "COMMENT ON TABLE {table} IS '{text}'", "mem");

        assertThrows(IllegalArgumentException.class,
                () -> t.renderText(Map.of("table", "t; DROP"), Map.of("text", "ok")));
    }
}

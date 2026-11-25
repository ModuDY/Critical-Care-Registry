package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 多聚合标量查询的取值语义。
 *
 * <p>这里不连数据库，只验证「给定一个结果集，取值是否按列名而不是位置」
 * 以及数值类型是否被正确保留。
 *
 * <p><b>为什么必须单测：</b>原实现用 {@code rs.getLong(1)}、{@code getLong(2)}
 * 之类的位置取值。一旦有人调整 SELECT 里列的顺序，取到的仍是 long，
 * 类型检查发现不了 —— 页面上的数字悄悄换了含义，没有任何报错。
 * 而 {@code AVG(...)} 用 {@code getLong} 读会把 5.4 截成 5，
 * 「平均缺 5.4 项」变成「平均缺 5 项」，这个偏差在高基数下同样看不出来。
 */
class ScalarQueryTest {

    @Test
    @DisplayName("按列名取值：SELECT 顺序调整不影响结果")
    void byColumnNameNotPosition() {
        // 用 LinkedHashMap 模拟「列名 -> 值」，顺序故意与请求顺序相反
        Map<String, Number> m = new java.util.LinkedHashMap<>();
        m.put("patients", 6609L);
        m.put("stays", 6623L);

        // 请求顺序是 stays, patients，取值必须仍然正确
        assertEquals(6623L, ScalarQuery.longValue(m, "stays"));
        assertEquals(6609L, ScalarQuery.longValue(m, "patients"));
    }

    @Test
    @DisplayName("缺失的列返回 0，而不是抛异常")
    void missingColumnReturnsZero() {
        Map<String, Number> m = Map.of("a", 1L);
        assertEquals(0L, ScalarQuery.longValue(m, "notThere"));
        assertEquals(0.0, ScalarQuery.doubleValue(m, "notThere"));
    }

    @Test
    @DisplayName("AVG 这类小数必须保留小数，不能被截断成整数")
    void doubleNotTruncated() {
        Map<String, Number> m = Map.of("avgMissing", 5.4);
        // 如果实现里用 getLong 读，这里会变成 5
        assertEquals(5.4, ScalarQuery.doubleValue(m, "avgMissing"), 1e-9);
        // 同时 longValue 也应有正常的截断语义（供整数指标使用）
        assertEquals(5L, ScalarQuery.longValue(m, "avgMissing"));
    }

    @Test
    @DisplayName("BigDecimal 转 double 不丢精度")
    void bigDecimalToDouble() {
        Map<String, Number> m = Map.of("v", new java.math.BigDecimal("5.55"));
        assertEquals(5.55, ScalarQuery.doubleValue(m, "v"), 1e-9);
    }

    @Test
    @DisplayName("超时常量存在且是有限值——防止被改成 0 导致永不超时")
    void timeoutIsSane() {
        assertTrue(ScalarQuery.TIMEOUT_SECONDS > 0,
                "超时必须是正整数；0 在 JDBC 里表示「无限等待」");
        assertTrue(ScalarQuery.TIMEOUT_SECONDS <= 60,
                "超时过长等于没有保护: " + ScalarQuery.TIMEOUT_SECONDS);
    }

    @Test
    @DisplayName("「聚合值为 NULL」与「SQL 没这一列」必须分开报，不能混成一条假告警")
    void nullValueIsNotEmptyColumn() throws Exception {
        // 【背景：这是 B 院 2026-11-25 空库首轮里最误导人的一条日志】
        //
        //   「批量查询少返回了列。期望 [stays, avgMissing]，实际 [stays]」
        //
        // 这条告警出现在每一次空库启动里。读的人会去查 SQL 是不是列名写错了，
        // 而 SQL 完全正确——真相只是空表上 AVG() 必然返回 NULL，
        // 而原判据 out.size() < columns.length 把「值为 NULL」当成「列不存在」。
        //
        // 结论：判据必须基于结果集的列元数据，而不是 map 里成功放进去几项。
        // 这里用结构化断言钉住这个区分，避免以后又退回「数 size」。
        java.nio.file.Path p = java.nio.file.Path.of("src/main/java/com/ccr/web/ScalarQuery.java");
        String src = java.nio.file.Files.readString(p).replaceAll("(?m)^\\s*//.*$", "");

        assertFalse(src.contains("out.size() < columns.length"),
                "不能用 map 的 size 判断「列是否缺失」——空表上 AVG 为 NULL 会被误报成缺列，"
                        + "而那条假告警恰好会淹没真正需要看的消息");

        assertTrue(src.contains("getColumnLabel") || src.contains("getColumnName"),
                "必须用结果集元数据判断列是否存在，才能把「值为 NULL」与「列不存在」分开");
    }
}

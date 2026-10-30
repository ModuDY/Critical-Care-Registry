package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fact_lab} 的 DDL 与解析器的**跨语言契约**守护（方案 §4.4、列契约 §2.1）。
 * <p>
 * 这里测的不是"列名对不对"，而是<b>Java 侧枚举与 SQL 侧 CHECK 取值域是否同一套字面量</b>。
 * 这类约定最典型的失效方式：有人在 {@link LabParseStatus} 加了一个值，
 * 忘了同步 DDL 的 CHECK——于是新状态一旦出现，入库就被约束拒掉，
 * 而错误信息是一句 "CHECK 约束冲突"，完全不指向"枚举忘了同步"。
 */
class FactLabDdlTest {

    private static final Path DM = Path.of("deploy/sql/dm/005_p2_facts.sql");
    private static final Path MYSQL = Path.of("deploy/sql/mysql/005_p2_facts.sql");

    private static String sql(Path p) throws IOException {
        assertTrue(Files.exists(p), "DDL 不存在: " + p);
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("--.*$", "")
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 精确取出 fact_lab 的建表块。
     * <p>
     * 不能用「起点 + 固定长度截取」：DM 文件里 fact_lab 紧跟在
     * fact_observation 的索引语句之后，固定 2500 字符会把
     * {@code idx_fact_obs_item_time} 卷进来，于是"含 item_time"被误判——
     * 这正是本条测试第一次运行时报的假失败。
     * 改为按 CREATE TABLE 起点到下一个 CREATE/COMMENT/分号边界截取。
     */
    private static String factLabBlock(String ddl) {
        int start = ddl.indexOf("create table icu_core.fact_lab");
        assertTrue(start > 0, "找不到 fact_lab 建表语句");
        int end = ddl.length();
        for (String marker : new String[]{"create table", "create index"}) {
            int next = ddl.indexOf(marker, start + 1);
            if (next > 0) {
                end = Math.min(end, next);
            }
        }
        return ddl.substring(start, end);
    }

    /** 从 DDL 里抽出某条 CHECK 约束的允许值清单 */
    private static List<String> checkValues(String ddl, String constraint) {
        List<String> out = new ArrayList<>();
        int i = ddl.indexOf(constraint);
        if (i < 0) {
            return out;
        }
        int open = ddl.indexOf("check", i);
        int close = ddl.indexOf(")", open);
        // CHECK (col IN ('a','b',...)) 的结构里，值都在第一个 ')' 之前
        String seg = ddl.substring(open, close < 0 ? ddl.length() : close);
        Matcher m = Pattern.compile("'([^']*)'").matcher(seg);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    @Test
    @DisplayName("两个方言都必须建 fact_lab")
    void bothDialectsCreateTable() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            assertTrue(sql(p).contains("create table icu_core.fact_lab"), p + " 未建 fact_lab");
        }
    }

    @Test
    @DisplayName("parse_status 的 CHECK 取值域必须与 LabParseStatus 逐字一致")
    void parseStatusDomainMatchesEnum() throws IOException {
        List<String> expected = new ArrayList<>();
        for (LabParseStatus s : LabParseStatus.values()) {
            expected.add(s.code());
        }

        for (Path p : List.of(DM, MYSQL)) {
            List<String> actual = checkValues(sql(p), "ck_fact_lab_parse_status");

            assertEquals(new java.util.TreeSet<>(expected), new java.util.TreeSet<>(actual),
                    p + " 的 parse_status 取值域与 LabParseStatus 不一致。"
                            + "少一个 → 解析器标了该状态但入库被拒；"
                            + "多一个 → 库里存了 Java 侧不认识的值。实际：" + actual);
        }
    }

    @Test
    @DisplayName("comparator 的 CHECK 取值域必须与 LabComparator 逐字一致")
    void comparatorDomainMatchesEnum() throws IOException {
        List<String> expected = new ArrayList<>();
        for (LabComparator c : LabComparator.values()) {
            expected.add(c.code());
        }

        for (Path p : List.of(DM, MYSQL)) {
            List<String> actual = checkValues(sql(p), "ck_fact_lab_comparator");

            assertEquals(new java.util.TreeSet<>(expected), new java.util.TreeSet<>(actual),
                    p + " 的 comparator 取值域与 LabComparator 不一致，实际：" + actual);
        }
    }

    @Test
    @DisplayName("fact_lab 不得有 stay_id——检验是住院级，停留归属须由视图分配")
    void noStayIdColumn() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String ddl = sql(p);
            int start = ddl.indexOf("create table icu_core.fact_lab");
            assertTrue(start > 0, p + " 找不到 fact_lab");
            String block = ddl.substring(start, Math.min(ddl.length(), start + 2500));

            assertFalse(block.matches("(?s).*\\n\\s*stay_id\\s+bigint.*"),
                    p + " 的 fact_lab 含 stay_id。检验在源侧是住院级，"
                            + "强行落 stay_id 会把入 ICU 前的基线检验塞进某个停留，"
                            + "而基线肌酐是 KDIGO 分期最敏感的一步（方案 §4.4 规则 4）。");
        }
    }

    @Test
    @DisplayName("fact_lab 必须用 check_time 而非 item_time")
    void usesCheckTime() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String ddl = sql(p);
            int start = ddl.indexOf("create table icu_core.fact_lab");
            String block = ddl.substring(start, Math.min(ddl.length(), start + 2500));

            assertTrue(block.contains("check_time"), p + " 缺 check_time");
            // 只断言"没有 item_time 这一列"，而不是"没有 item_time 这个词"：
            // 注释里会写"替代 item_time"，索引名 idx_fact_lab_item_time 也照常沿用它。
            // 前者是说明文字，后者是"按 item_id 查"的索引命名习惯，都不是列定义。
            assertFalse(block.matches("(?s).*\\n\\s*item_time\\s+timestamp.*"),
                    p + " 把 item_time 当成了列。列契约 §2.1：检验用 check_time，"
                            + "item_time 不是通用时点列名，下游必须按表选列。");
        }
    }

    @Test
    @DisplayName("四个差异列必须齐全：raw_value / comparator / parse_status / lis_item_code")
    void hasAllDifferenceColumns() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String ddl = sql(p);
            int start = ddl.indexOf("create table icu_core.fact_lab");
            String block = ddl.substring(start, Math.min(ddl.length(), start + 2500));

            for (String col : List.of("raw_value", "comparator", "parse_status", "lis_item_code")) {
                assertTrue(block.contains(col), p + " 的 fact_lab 缺 " + col);
            }
        }
    }

    @Test
    @DisplayName("raw_value 必须留在骨架里且不被修剪——它是审计的唯一依据")
    void rawValueIsWide() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            Matcher m = Pattern.compile("raw_value\\s+varchar\\((\\d+)\\)")
                    .matcher(sql(p));
            assertTrue(m.find(), p + " 缺 raw_value");
            // 源列 varchar(500)：MySQL 至少 500，DM 至少 1500（×3）
            int len = Integer.parseInt(m.group(1));
            assertTrue(len >= 500, p + " 的 raw_value 宽度 " + len + " 小于源列 500，会截断原值");
        }
    }
}

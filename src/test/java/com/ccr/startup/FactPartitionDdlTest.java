package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事实表分区语法的守护测试。
 *
 * <p><b>为什么需要这个测试：</b>MariaDB 侧的 {@code fact_observation} 曾经
 * <b>一直没建成</b>，而两侧测试全绿、命名门禁也全绿。原因不在表结构，
 * 而在分区写法——三种看起来都可以的写法，只有一种能真的建出来，
 * 且报错信息完全不指向真实原因：
 *
 * <pre>
 *   PARTITION BY RANGE (item_time) + ('2025-01-01 ...')
 *       → 1697 "VALUES value for partition 'p_2024h2' must have type INT"
 *   PARTITION BY RANGE COLUMNS (item_time) 且列是 TIMESTAMP
 *       → 1659 "Field 'item_time' is of a not allowed type for this type of
 *               partitioning"（RANGE COLUMNS 不支持 TIMESTAMP）
 *   PARTITION BY RANGE COLUMNS (item_time) 且列改成 DATETIME
 *       → 能建成，但要违反"时间列一律 TIMESTAMP、禁 DATETIME"的规范
 *   PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) + 整数边界
 *       → 能建成，且保留 TIMESTAMP  ✅
 * </pre>
 *
 * <p>这类缺陷不连库根本发现不了，所以把它固化成静态断言：
 * 将来有人把分区写法"改得更标准"，测试会立刻失败，而不是等到建表时才报一句看不懂的 1697。
 */
class FactPartitionDdlTest {

    private static final Path DM = Paths.get("deploy/sql/dm/005_p2_facts.sql");
    private static final Path MYSQL = Paths.get("deploy/sql/mysql/005_p2_facts.sql");

    /** 带分区的事实表：按临床时点切年 */
    private static final List<String> PARTITIONED = List.of(
            "fact_observation", "fact_bloodgas", "fact_input", "fact_output", "fact_medication");

    /** 明确不分区的表（行数量级未到，分区只增加维护成本） */
    private static final List<String> UNPARTITIONED = List.of("fact_lab", "fact_score");

    /**
     * 取某张表的分区时间列。
     *
     * <p><b>为什么不能写死 {@code item_time}：</b>方案 §2.1 明确规定
     * 「{@code item_time} 不是通用时点列名」——检验用 {@code check_time}、
     * 医嘱用 {@code execute_time}、评分用 {@code score_time}。
     * 分区跟着各自的时点列走，把列名写死会让 {@code fact_medication}
     * 这类表无法纳入本测试的守护范围，而它恰恰是新加的表。
     */
    private static String partitionColumn(String sec) {
        Matcher m = Pattern.compile("(?i)PARTITION\\s+BY\\s+RANGE\\s*\\(\\s*"
                + "(?:UNIX_TIMESTAMP\\s*\\(\\s*)?([\\w_]+)").matcher(sec);
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    /** 读脚本并剥离注释，只保留可执行 SQL */
    private static String read(Path p) throws IOException {
        return stripComments(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
    }

    /**
     * 去掉 -- 行注释。
     * <p>
     * <b>必须先剥注释再判语法。</b>本文件的注释里故意记录了那几种建不起来的写法
     * （{@code RANGE (item_time)}、{@code RANGE COLUMNS}），
     * 若不剥注释，这些"反面教材"会被当成真实 SQL 而误报失败——
     * 测试的第一次运行就是这样挂的。
     */
    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "");
    }

    /** 取某张表从 CREATE TABLE 到脚本末尾的片段（够用：分区子句紧跟建表语句） */
    private static String tableSection(String sql, String table) {
        Matcher m = Pattern.compile("(?is)CREATE\\s+TABLE\\s+\\S+\\." + Pattern.quote(table) + "\\s*\\(")
                .matcher(sql);
        if (!m.find()) {
            return "";
        }
        int next = sql.indexOf("CREATE TABLE", m.end());
        return sql.substring(m.start(), next > 0 ? next : sql.length());
    }

    @Test
    @DisplayName("MySQL 分区必须用 RANGE + UNIX_TIMESTAMP(时间列) + 整数边界")
    void mysqlPartitionUsesIntegerExpression() throws IOException {
        String sql = read(MYSQL);
        List<String> bad = new ArrayList<>();

        for (String t : PARTITIONED) {
            String sec = tableSection(sql, t);
            if (sec.isEmpty()) {
                bad.add(t + "：脚本里找不到该表");
                continue;
            }

            // RANGE COLUMNS + TIMESTAMP 建不起来（1659）
            if (Pattern.compile("(?i)RANGE\\s+COLUMNS").matcher(sec).find()) {
                bad.add(t + "：用了 RANGE COLUMNS，MariaDB 10.5 下 TIMESTAMP 列不支持该分区类型");
            }
            // 纯 RANGE(时间列) 但边界是日期字符串，会报 1697「必须为 INT」
            // 分区列按表解析（方案 §2.1：item_time 不是通用列名）
            String clockCol = partitionColumn(sec);
            if (clockCol != null && Pattern.compile("(?i)RANGE\\s*\\(\\s*"
                    + Pattern.quote(clockCol) + "\\s*\\)").matcher(sec).find()) {
                bad.add(t + "：RANGE 直接分区时间列 " + clockCol
                        + "，边界必须是 INT，日期字面量会报 1697");
            }
            // 必须显式在注释或代码里写明为什么不用 DATETIME
            if (!Pattern.compile("(?i)UNIX_TIMESTAMP\\s*\\(").matcher(sec).find()) {
                bad.add(t + "：未使用 UNIX_TIMESTAMP 表达式分区");
            }
            // 边界必须是纯整数，不能是 '2025-01-01 ...' 这种字符串
            Matcher str = Pattern.compile("(?i)VALUES\\s+LESS\\s+THAN\\s*\\('").matcher(sec);
            if (str.find()) {
                bad.add(t + "：分区边界用了日期字符串，MySQL 要求整数");
            }
        }
        assertTrue(bad.isEmpty(), "MySQL 分区写法有问题：\n  " + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("时间列一律 TIMESTAMP，不得为分区而改成 DATETIME")
    void timeColumnsStayTimestamp() throws IOException {
        // RANGE COLUMNS 配 DATETIME 能建成，所以"为了让它能建"而改类型是很有诱惑力的错解。
        // 规范 §3.3 要求时间列统一 TIMESTAMP（DM 与 MySQL 的 DATETIME 精度不同）。
        List<String> bad = new ArrayList<>();
        for (Path p : List.of(DM, MYSQL)) {
            String sql = read(p);
            for (String t : PARTITIONED) {
                String sec = tableSection(sql, t);
                String clockCol = partitionColumn(sec);
                if (clockCol == null) {
                    bad.add(p.getFileName() + " " + t + "：解析不出分区时间列");
                    continue;
                }
                Matcher m = Pattern.compile("(?i)" + Pattern.quote(clockCol) + "\\s+DATETIME")
                        .matcher(sec);
                if (m.find()) {
                    bad.add(p.getFileName() + " " + t + "." + clockCol + " 被写成 DATETIME");
                }
            }
        }
        assertTrue(bad.isEmpty(), "时间列类型错误：\n  " + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("分区列必须参与主键——MySQL 的硬约束，否则建表直接失败")
    void partitionedColumnInPrimaryKey() throws IOException {
        String sql = read(MYSQL);
        List<String> bad = new ArrayList<>();
        for (String t : PARTITIONED) {
            String sec = tableSection(sql, t);
            Matcher pk = Pattern.compile("(?i)PRIMARY\\s+KEY\\s*\\(").matcher(sec);
            if (!pk.find()) {
                bad.add(t + "：没有主键");
                continue;
            }
            int start = pk.end();
            int depth = 1;
            int i = start;
            while (i < sec.length() && depth > 0) {
                char c = sec.charAt(i);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
                i++;
            }
            String cols = sec.substring(start, Math.min(i, sec.length()));
            String clockCol = partitionColumn(sec);
            if (clockCol == null) {
                bad.add(t + "：解析不出分区时间列");
            } else if (!cols.toLowerCase().contains(clockCol)) {
                bad.add(t + "：主键不含分区列 " + clockCol + "，MySQL 分区表建不出来");
            }
        }
        assertTrue(bad.isEmpty(), "主键与分区列不匹配：\n  " + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("声明为不分区的表就不能出现 PARTITION 子句")
    void unpartitionedTablesHaveNoPartitionClause() throws IOException {
        List<String> bad = new ArrayList<>();
        for (Path p : List.of(DM, MYSQL)) {
            String sql = read(p);
            for (String t : UNPARTITIONED) {
                String sec = tableSection(sql, t);
                if (Pattern.compile("(?i)PARTITION\\s+BY").matcher(sec).find()) {
                    bad.add(p.getFileName() + " " + t + "：声明不分区却出现 PARTITION BY");
                }
            }
        }
        assertTrue(bad.isEmpty(), "不分区表含分区子句：\n  " + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("已落地的事实表在两侧脚本里都必须存在，缺一张就说明脚本没跟上契约")
    void allFactTablesPresentInBothDialects() throws IOException {
        List<String> bad = new ArrayList<>();
        for (Path p : List.of(DM, MYSQL)) {
            String sql = read(p);
            for (String t : List.of("fact_observation", "fact_lab", "fact_bloodgas", "fact_score",
                    "fact_input", "fact_output", "fact_medication")) {
                if (!sql.contains("." + t + " (")) {
                    bad.add(p.getFileName() + "：缺少 " + t);
                }
            }
        }
        assertTrue(bad.isEmpty(), "两侧表集合不一致：\n  " + String.join("\n  ", bad));
    }
}

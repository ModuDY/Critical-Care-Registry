package com.ccr.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条 SQL 取多个标量聚合值。
 *
 * <p><b>为什么必须有这个类：</b>首页 {@code kpis()} 一次请求原来执行
 * <b>19 次</b> SQL —— 十几个 {@code scalar()} 串行，每张表都要单独往返一次。
 * 更糟的是 {@code dataNote()} 又把 {@code fact_lab / fact_input / fact_output}
 * 重新 {@code COUNT} 了一遍，<b>同一张百万行的表在同一请求内被数两次</b>。
 *
 * <p>串行往返的代价不只是次数：每次 {@code executeQuery} 都要走一次
 * 网络往返 + 语句解析 + 结果集初始化。19 次叠加起来，
 * 即使每次只有 30 ms，也是 570 ms 的纯开销，
 * 而这部分开销与数据量无关、完全可以消除。
 *
 * <p><b>合并的依据是「同一张表、同一 WHERE」：</b>
 * {@code SELECT COUNT(*), COUNT(DISTINCT patient_id) FROM dim_stay WHERE del_flag='0'}
 * 与原来分两次查，走的是同一个访问路径，扫描量完全相同 ——
 * 第二次查并不比第一次便宜，只是白付一次往返。
 * 故合并后总扫描量不变、往返次数减半，是纯收益。
 *
 * <p><b>不做的事：不跨表合并。</b>
 * 把 {@code fact_input} 与 {@code fact_output} 塞进一条 {@code UNION}
 * 并没有收益 —— 优化器照样要扫两张表，只是把两次往返变成一次、
 * 却让 SQL 复杂到难以核对。跨表合并只在「同一张表多次聚合」时做。
 *
 * <p><b>为什么按列名取值而不是按位置：</b>
 * 位置取值（{@code rs.getLong(1)}、{@code getLong(2)}）一旦有人调整
 * SELECT 里列的顺序，就会<b>静默取错值</b> —— 两个都是 long，
 * 类型检查发现不了，页面上的数字变了却看不出为什么。
 * 按列名取值让顺序无关。
 */
final class ScalarQuery {

    private static final Logger log = LoggerFactory.getLogger(ScalarQuery.class);

    /** 单条批量查询的超时（秒）。大表上宁可超时降级，也不让页面无限等待 */
    static final int TIMEOUT_SECONDS = 15;

    private ScalarQuery() {
    }

    /**
     * 执行多聚合 SQL，按列名返回数值。
     *
     * <p>缺失的列（SQL 没 select 该列）不会出现在结果里，调用方
     * 用 {@link #longValue} 取时会拿到默认值 —— 但这属于编码错误，
     * 故这里对「请求的列不存在」记 WARN，便于定位而不是静默吞掉。
     *
     * @param sql    形如 {@code SELECT COUNT(*) AS a, AVG(x) AS b FROM t WHERE ...}
     * @param columns 需要读取的列名，顺序无关
     */
    static Map<String, Number> values(Connection c, String sql, String... columns)
            throws SQLException {
        Map<String, Number> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return out;
                }
                ResultSetMetaData md = rs.getMetaData();
                for (String col : columns) {
                    // getObject 而不是 getLong：AVG 返回 double，
                    // 用 getLong 会把 5.4 截成 5，缺项数这类小数指标就失真了
                    Object v = rs.getObject(col);
                    if (v instanceof Number n) {
                        out.put(col, n);
                    } else if (v != null) {
                        // 极少数驱动对聚合列返回字符串，这里兜底转换
                        try {
                            out.put(col, new java.math.BigDecimal(v.toString()));
                        } catch (NumberFormatException e) {
                            log.warn("列 {} 的聚合值无法转为数值: {}", col, v);
                        }
                    }
                }
                // 【「列为 NULL」与「列不存在」必须分开报】
                //
                // 原判据是 out.size() < columns.length，把两者混为一谈。
                // 实测（B 院 2026-11-25 空库首轮）：表是空的，COUNT 返回 0、
                // AVG 返回 NULL，于是 avgMissing 没进 map，日志打出
                // 「批量查询少返回了列。期望 [stays, avgMissing]，实际 [stays]」——
                // 读的人会去查 SQL 是否写错列名，而 SQL 完全正确，
                // 真相只是「空表上 AVG 必然为 NULL」。这条假告警出现在
                // 每一次空库启动里，恰好会淹没真正需要看的那类消息。
                //
                // 正确判据：先看结果集里到底有没有这个列名。
                // 有而值为 NULL → 合法，用默认值即可（longValue/doubleValue 会返回 0）；
                // 没有 → 这才是编码错误（SQL 少 select 了列 / 别名写错）。
                java.util.Set<String> missing = new java.util.LinkedHashSet<>();
                java.util.Set<String> present = new java.util.HashSet<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    present.add(md.getColumnLabel(i));
                }
                for (String col : columns) {
                    if (!out.containsKey(col) && !present.contains(col)) {
                        missing.add(col);
                    }
                }
                if (!missing.isEmpty()) {
                    log.warn("批量查询缺少列（SQL 未 select 或别名不一致）。缺少 {}，结果集有 {}；SQL: {}",
                            missing, present, sql);
                }
            }
        }
        return out;
    }

    /** 取 long，缺列时返回 0（与原先 {@code scalar()} 的语义一致） */
    static long longValue(Map<String, Number> m, String col) {
        Number n = m.get(col);
        return n == null ? 0L : n.longValue();
    }

    /** 取 double，缺列时返回 0 */
    static double doubleValue(Map<String, Number> m, String col) {
        Number n = m.get(col);
        return n == null ? 0.0 : n.doubleValue();
    }

    /**
     * 判断一张表「有没有数据」，不数总量。
     *
     * <p><b>这是本轮最重要的一处语义区分：</b>
     * 「有没有」与「有多少」是两件事。前者拿到第一行就能停，后者必须扫完。
     * {@code dataNote()} 原来用 {@code COUNT(*) == 0} 判断，
     * 对 {@code fact_lab}（百万行）意味着每开一次首页就全表扫一遍 ——
     * 只为了在提示里决定要不要写「实验室检验未装载」。
     *
     * <p>改用存在性探测后，代价从「随表大小线性增长」变成常数。
     *
     * @return 表里有至少一行未删除数据时返回 true
     */
    static boolean hasAny(Connection c, String db, String table) throws SQLException {
        boolean mysql = QueryDialect.isMysql(c);
        // DM8 不支持 LIMIT；ROWNUM 必须出现在 WHERE 里
        String sql = mysql
                ? "SELECT 1 FROM " + db + "." + table + " LIMIT 1"
                : "SELECT * FROM (SELECT 1 AS one FROM " + db + "." + table
                        + ") WHERE ROWNUM <= 1";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}

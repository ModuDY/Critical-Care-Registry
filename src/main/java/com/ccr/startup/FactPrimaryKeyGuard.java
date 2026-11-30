package com.ccr.startup;

import com.ccr.dialect.Dialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 事实表主键一致性校验：主键<b>不得</b>包含 {@code load_batch}。
 *
 * <p><b>【为什么这条校验必须存在】</b>
 * 装载器的幂等覆盖按表主键判重（同一事务内先按业务键 DELETE 再 INSERT；
 * 达梦不支持 REPLACE INTO，2026-11-30 起不再使用它）。
 * 而 005_p2_facts.sql 的主键变更<b>只对新建库生效</b>——建表语句是裸 CREATE TABLE，
 * 表已存在就整条跳过。于是存量库会停在这样一个状态：
 * <pre>
 *   代码侧：按业务键 DELETE+INSERT，假设主键 = 业务键
 *   库侧：  PRIMARY KEY (业务键..., load_batch)
 * </pre>
 * 结果按业务键的 DELETE 命中 0 行、INSERT 又因含批号的旧主键不判重：
 * 不同批次的同一条业务记录仍算两行，
 * <b>跨批次重复原样回归，而且不报错</b>——查询时同一行被统计两遍。
 *
 * <p><b>【为什么不能只靠 BatchRetention 兜底】</b>
 * 该类已从「消除重复」降级为「清理历史标记」，且只在装载成功且对账通过后才动作。
 * 主键不一致时，重复在两次清理之间就已经被查询统计进去了。
 * 唯一可靠的约束是主键本身，所以这里在启动阶段硬拦。
 *
 * <p><b>【为什么用显式 SQL 而不是 DatabaseMetaData.getPrimaryKeys】</b>
 * 两家驱动对 schema/catalog 的语义正好相反（MariaDB 把 database 当 catalog，
 * 达梦把 schema 当 owner），{@link SchemaVerifier} 已经为此踩过一次坑。
 * 直接查各自系统视图，行为可预期得多，且与 020 脚本第 2 节的复核口径完全一致。
 *
 * <p><b>【表不存在时为什么静默放行】</b>
 * 查不到主键就说明表不存在或没建好，那属于「建表未完成」，
 * 由 install.sh 的 KEY_TABLES 复核与 ConnectionPool 的建表检查负责。
 * 本类只回答一个问题：<b>主键列里有没有 load_batch</b>。混进别的判断会让
 * 报错文案指向错误的方向。
 */
public final class FactPrimaryKeyGuard {

    /**
     * 需要校验的 7 张事实表。
     * <p>必须与 {@code 005_p2_facts.sql} 的建表清单、
     * {@code 020_fact_pk_drop_batch.sql} 的迁移清单三处保持一致。
     */
    public static final List<String> FACT_TABLES = List.of(
            "fact_observation", "fact_lab", "fact_bloodgas", "fact_score",
            "fact_input", "fact_output", "fact_medication");

    /** MySQL/MariaDB：主键在 KEY_COLUMN_USAGE 里以 CONSTRAINT_NAME='PRIMARY' 出现 */
    private static final String MYSQL_SQL =
            "SELECT TABLE_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY ORDINAL_POSITION)"
                    + " FROM information_schema.KEY_COLUMN_USAGE"
                    + " WHERE TABLE_SCHEMA = ? AND CONSTRAINT_NAME = 'PRIMARY'"
                    + " AND TABLE_NAME IN (" + inList(false) + ")"
                    + " GROUP BY TABLE_NAME";

    /** DM8：主键是约束，CONSTRAINT_TYPE='P'；列序在 ALL_CONS_COLUMNS.POSITION */
    private static final String DM_SQL =
            "SELECT c.TABLE_NAME, LISTAGG(c.COLUMN_NAME, ',')"
                    + " WITHIN GROUP (ORDER BY c.POSITION)"
                    + " FROM ALL_CONS_COLUMNS c"
                    + " JOIN ALL_CONSTRAINTS k"
                    + "   ON k.OWNER = c.OWNER AND k.CONSTRAINT_NAME = c.CONSTRAINT_NAME"
                    + " WHERE UPPER(c.OWNER) = UPPER(?) AND k.CONSTRAINT_TYPE = 'P'"
                    + " AND UPPER(c.TABLE_NAME) IN (" + inList(true) + ")"
                    + " GROUP BY c.TABLE_NAME";

    private FactPrimaryKeyGuard() {
    }

    /**
     * @return 违反约束的说明；为空表示通过
     */
    public static List<String> violations(Connection conn, Dialect dialect, String schema)
            throws SQLException {
        List<String> problems = new ArrayList<>();
        if (schema == null || schema.isBlank()) {
            // schema 未配置属于必填项校验的范围，不在这里重复报
            return problems;
        }

        String sql = dialect.isMysql() ? MYSQL_SQL : DM_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String table = rs.getString(1);
                    String columns = rs.getString(2);
                    if (columns == null) {
                        continue;
                    }
                    // 不区分大小写：达梦未加引号时列名自动转大写
                    if (columns.toLowerCase().contains("load_batch")) {
                        problems.add(describe(table, columns));
                    }
                }
            }
        }
        return problems;
    }

    /**
     * 报错文案要一步到位给出「怎么修」。
     * <p>现场看到「主键不一致」时最容易做的错事是手工 DELETE 数据去凑，
     * 而真正该做的是跑 020 脚本。文案必须把这一点说在明面上。
     *
     * <p><b>【路径为什么不能只写 deploy/sql/&lt;方言&gt;/】</b>
     * 那是**源码仓库**里的位置。交付包解压后是 {@code zing-ccr/sql/<方言>/}——
     * 没有 {@code deploy/} 这一层（打包时把 deploy/ 的内容平铺到包根）。
     * 原先只写源码仓库路径，B 院现场照着找会说「文件不存在」，
     * 于是一个必须人工执行的迁移连脚本都定位不到。两种布局都列出来。
     */
    private static String describe(String table, String columns) {
        return "事实表 " + table + " 的主键仍包含 load_batch（当前 PK = " + columns + "）。"
                + "装载器已改用按业务键的 DELETE+INSERT 幂等覆盖，主键未迁移会让跨批次重复静默回归"
                + "（不报错，只是查询时同一行被统计两遍）。"
                + "请停 ETL 后执行 020_fact_pk_drop_batch.sql 完成迁移"
                + "（交付包：sql/<方言>/020_fact_pk_drop_batch.sql；"
                + "源码仓库：deploy/sql/<方言>/020_fact_pk_drop_batch.sql）；"
                + "不要用 DELETE 数据来回避——那会丢真实记录。";
    }

    /** 拼 IN 列表：表名是编译期常量，不存在注入面 */
    private static String inList(boolean upper) {
        StringBuilder sb = new StringBuilder();
        for (String t : FACT_TABLES) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append('\'').append(upper ? t.toUpperCase(java.util.Locale.ROOT) : t).append('\'');
        }
        return sb.toString();
    }
}

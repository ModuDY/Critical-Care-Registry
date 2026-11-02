package com.ccr.etl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;

/**
 * 大表计数的预计算快照（{@code job_table_stat}）。
 *
 * <p><b>为什么需要它：</b>首页 KPI 要显示 {@code fact_observation} 的行数。
 * 该表装满后约 1,700 万行、8 GB，而院方 MariaDB 实例的
 * {@code innodb_buffer_pool_size} 仅 128 MB —— 对它做一次 {@code COUNT(*)}
 * 就是一次读盘的全表扫描。每打开一次首页就扫一遍。
 *
 * <p>这不是猜测：本轮实测装载吞吐只有 300–850 行/秒，原因正是
 * 「索引页放不进 buffer pool，每插一行都要读盘」。
 * 查询侧对它做 COUNT 会重复同一份伤害，唯一区别是伤害发生在读而不是写。
 *
 * <p><b>本类也要遵守自己立的规则。</b>{@code ProdGuard} 的第 3 条硬规则写着
 * 「禁止 {@code COUNT(*)} 扫千万级表」，而页面查询此前正是这么做的——
 * 护栏只拦住了装载工具，没拦住查询。这里补上的就是查询侧。
 *
 * <p><b>范围只覆盖真正超限的那一张：</b>其余事实表最大约 67 万行、几十 MB，
 * 直接 COUNT 约 1 秒，改它们没有收益。若将来别的表也长到千万级，
 * 在装载器里加一行 {@code write} 即可，不必改表结构。
 *
 * <p><b>计数怎么来：</b>不在查询时数，而在<b>装载时累加</b>。
 * 装载器每批提交后把本批累计行数写入快照，页面读这张只有几十行的表。
 * 查询复杂度从「随事实表线性增长」变成常数。
 *
 * <p><b>与直接 COUNT 的关系：</b>快照不是「估算」，它记录的是装载器
 * 真实写入的行数，与对账里的 {@code loadedCount} 同一来源。
 * 因此它既能用于展示，也能用于对账核对。
 * 若两者不一致（例如有人手工删了数据），那是数据事故，
 * 应当通过 {@code refresh_time} 过旧或与对账行数不符来暴露，
 * 而不该靠每次查询重算把它掩盖过去。
 *
 * <p><b>表不存在时降级为「读不到」而不是抛异常：</b>
 * 这张表是新增的，已有部署可能还没执行 012 脚本。
 * 此时页面应回退到原来的 COUNT 行为并如实标注，而不是整页报错——
 * 让「没跑 DDL」直接导致质量页打不开，比慢一点更糟。
 * 但回退必须被调用方知道（{@link #read} 返回 null），不能假装拿到了快照。
 */
public class TableStat {

    /** 快照表名（单库方案下与事实表同库） */
    static final String TABLE = "job_table_stat";

    private static final Logger log = LoggerFactory.getLogger(TableStat.class);

    private final String db;
    /** 是否 MariaDB/MySQL 方言；决定取一行的写法（LIMIT 1 vs ROWNUM） */
    private final boolean mysqlDialect;

    public TableStat(String db) {
        this(db, true);
    }

    public TableStat(String db, boolean mysqlDialect) {
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.db = db;
        this.mysqlDialect = mysqlDialect;
    }

    /**
     * 读某个表<b>最新一次装载</b>的行数快照。
     *
     * <p><b>为什么页面用这个而不是 {@link #read}：</b>页面不知道该用哪个批次——
     * 批号是运维概念，用户只看「观测记录有多少条」。取 refresh_time 最新的那条，
     * 语义就是「这张表最近一次装载装了多少」。
     *
     * <p>若同一张表有多个批次同时存在（换批号重跑但没清旧批），
     * 这里只返回最新批次的行数，不会把几个批次加总——
     * 加总会得出一个页面上没有对应含义的数字，且掩盖「旧批没清」这个真问题。
     *
     * @return 行数；无快照或表不存在时返回 {@code null}
     */
    public Long readLatest(Connection c, String tableName) throws SQLException {
        String select = "SELECT row_count FROM " + db + "." + TABLE
                + " WHERE table_name = ? AND del_flag = '0'"
                + " ORDER BY refresh_time DESC, id DESC";
        // DM8 不支持 LIMIT，用 ROWNUM 包一层；两侧都只取一行
        String sql = mysqlDialect
                ? select + " LIMIT 1"
                : "SELECT * FROM (" + select + ") WHERE ROWNUM <= 1";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("统计快照表 {}.{} 不存在，页面将回退到直接 COUNT；"
                                + "请执行 deploy/sql 下的 012_table_stat.sql。原因: {}",
                        db, TABLE, e.getMessage());
                return null;
            }
            throw e;
        }
    }

    /** 读某个表某批次的行数快照。
     *
     * @return 行数；无快照或快照表不存在时返回 {@code null}
     *         （调用方据此判断是否需要回退，而不是把 null 当成 0）
     */
    public Long read(Connection c, String tableName, String loadBatch) throws SQLException {
        String sql = "SELECT row_count FROM " + db + "." + TABLE
                + " WHERE table_name = ? AND load_batch = ? AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tableName);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("统计快照表 {}.{} 不存在，页面将回退到直接 COUNT；"
                                + "请执行 deploy/sql 下的 012_table_stat.sql。原因: {}",
                        db, TABLE, e.getMessage());
                return null;
            }
            throw e;
        }
    }

    /**
     * 读某个表在某批次下的行数；无快照时返回 {@code null}。
     *
     * <p>与 {@link #read} 的区别仅在于语义：本方法用于「这张表整体有多少行」，
     * 内部仍按 (table_name, load_batch) 精确匹配。之所以不给「按表名求和」的
     * 便捷方法，是因为多个批次同时存在时求和会把不同批的数据加在一起，
     * 得出一个页面上没有对应含义的数字。
     */
    public Long readBatch(Connection c, String tableName, String loadBatch) throws SQLException {
        return read(c, tableName, loadBatch);
    }

    /**
     * 写入（或更新）快照。
     *
     * <p><b>必须在数据提交之后调用</b>：顺序反了会记录一个「尚未落库」的行数，
     * 页面显示有数、实际查不到，而对账不会报错。
     *
     * @param rowCount 该表该批次当前的真实行数
     */
    public void write(Connection c, String tableName, String taskCode, String loadBatch,
                      long rowCount) throws SQLException {
        write(c, tableName, taskCode, loadBatch, rowCount, Instant.now());
    }

    /**
     * 写入（或更新）快照，并指定计数代表的时点。
     *
     * @param refreshAt 这批数据的统计时点。断点续跑时用装载开始时刻，
     *                  比用「写完的时刻」更能说明数据覆盖到什么时候
     */
    public void write(Connection c, String tableName, String taskCode, String loadBatch,
                      long rowCount, Instant refreshAt) throws SQLException {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName 不能为空");
        }
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        if (rowCount < 0) {
            throw new IllegalArgumentException("行数不能为负: " + rowCount);
        }
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(refreshAt == null ? now : refreshAt);

        // 先 UPDATE，影响 0 行再 INSERT：DM 与 MariaDB 都不支持通用 UPSERT，
        // 而 MERGE 在 DM 上对 IDENTITY 列有限制（同 EtlCheckpoint 的处理）
        String update = "UPDATE " + db + "." + TABLE
                + " SET task_code = ?, row_count = ?, refresh_time = ?, update_time = ?"
                + " WHERE table_name = ? AND load_batch = ?";
        String insert = "INSERT INTO " + db + "." + TABLE
                + " (table_name, task_code, load_batch, row_count, refresh_time,"
                + " update_time, del_flag, create_time) VALUES (?, ?, ?, ?, ?, ?, '0', ?)";
        try {
            int affected;
            try (PreparedStatement ps = c.prepareStatement(update)) {
                ps.setString(1, taskCode);
                ps.setLong(2, rowCount);
                ps.setTimestamp(3, ts);
                ps.setTimestamp(4, Timestamp.from(now));
                ps.setString(5, tableName);
                ps.setString(6, loadBatch);
                affected = ps.executeUpdate();
            }
            if (affected == 0) {
                try (PreparedStatement ps = c.prepareStatement(insert)) {
                    ps.setString(1, tableName);
                    ps.setString(2, taskCode);
                    ps.setString(3, loadBatch);
                    ps.setLong(4, rowCount);
                    ps.setTimestamp(5, ts);
                    ps.setTimestamp(6, Timestamp.from(now));
                    ps.setTimestamp(7, Timestamp.from(now));
                    ps.executeUpdate();
                }
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("统计快照表 {}.{} 不存在，跳过快照写入（装载本身已完成）。原因: {}",
                        db, TABLE, e.getMessage());
                return;
            }
            throw e;
        }
    }

    /** 表不存在：MariaDB 1146 / 42S02 / DM「无效的表或视图名」 */
    private static boolean isMissingTable(SQLException e) {
        String state = e.getSQLState();
        int code = e.getErrorCode();
        if ("42S02".equals(state) || code == 1146) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && (msg.contains("无效的表或视图名")
                || msg.contains("Table") && msg.contains("doesn't exist"));
    }
}

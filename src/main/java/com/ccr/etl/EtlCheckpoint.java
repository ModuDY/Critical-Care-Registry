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
 * 大表装载的断点续跑检查点（{@code job_etl_checkpoint}）。
 *
 * <p><b>不用它会发生什么：</b>{@code fact_observation} 的源是 STG 1,812 万行，
 * 按院方实例实测约 845 行/秒，单次全量约 6 小时。而装载器开头的语义是
 * 「按批号整批删除旧数据」，于是每次中断都从零开始。实测两次中断：
 *
 * <pre>
 *   第 1840 秒（30m40s）  Connection is closed  → Hikari maxLifetime 到点关连接
 *   第 5687 秒（1h35m）   Socket error           → 网络/服务端断连
 * </pre>
 *
 * 两次都装到约 190 万行然后归零。在 6 小时的任务上，
 * <b>「失败即清零」等价于「永远装不完」</b>——这与实例快慢无关，是流程缺陷。
 *
 * <p><b>为什么 watermark 存字符串：</b>各通道游标类型不同——
 * 观测 / 评分 / 出入量用 STG 的 {@code id}（BIGINT），
 * LIS 用 {@code check_time}（TIMESTAMP）。统一存字符串由调用方按需解析，
 * 两类都无损；统一存 BIGINT 会把时间戳压成纪元秒，丢掉精度后
 * 续跑边界会漏掉同一秒内的行。
 *
 * <p><b>为什么只记游标不记「已处理行数」做判断依据：</b>
 * 行数会因过滤/隔离规则变化而变，用它判断断点会在规则调整后错位。
 * 游标是源侧严格递增的位置，与处理规则无关，才是可靠边界。
 * {@code loaded_count} 只用于日志与运维观察。
 *
 * <p><b>写检查点必须与数据提交同事务或紧随其后：</b>
 * 若先写检查点再提交数据，崩溃后检查点会指向前方未落库的位置，
 * 续跑将永久跳过那一段。本类的调用约定是<b>先提交数据、再更新检查点</b>：
 * 万一在两者之间崩溃，续跑会重复处理最后一批——重复可被幂等键吸收，
 * 漏掉则不可恢复。宁可重做，不可跳过。
 */
public class EtlCheckpoint {

    /** 检查点表名（单库方案下与事实表同库） */
    static final String TABLE = "job_etl_checkpoint";

    private static final Logger log = LoggerFactory.getLogger(EtlCheckpoint.class);

    private final String db;

    public EtlCheckpoint(String db) {
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.db = db;
    }

    /**
     * 读本批已提交到的游标位置。
     *
     * <p><b>找不到检查点表时返回空而不是抛异常</b>：这张表是新增的，
     * 已有部署可能还没执行 011 脚本。此时装载应能正常从零开始，
     * 只是失去续跑能力——让它失败等于「没跑 DDL 就整条通道不能用」，
     * 而这条通道本来就是能跑的。但必须打 WARN，让人知道续跑没生效。
     *
     * @return 游标字符串；无检查点或表不存在时返回 {@code null}
     */
    public String read(Connection c, String taskCode, String loadBatch) throws SQLException {
        String sql = "SELECT watermark FROM " + db + "." + TABLE
                + " WHERE task_code = ? AND load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, taskCode);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("检查点表 {}.{} 不存在，本次装载无法断点续跑；"
                                + "请执行 deploy/sql 下的 011_etl_checkpoint.sql。原因: {}",
                        db, TABLE, e.getMessage());
                return null;
            }
            throw e;
        }
    }

    /** 读游标并解析成 long；无检查点或解析失败返回 0（即从零开始） */
    public long readLong(Connection c, String taskCode, String loadBatch) throws SQLException {
        String raw = read(c, taskCode, loadBatch);
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            // 存进去的不是数字，说明有人在别的通道复用了同一 (task_code, batch)
            // 却用了不同口径。不能猜，直接报错比静默从零开始安全——
            // 静默从零会重复处理全部数据，而重复插入可能撞主键导致整批失败。
            throw new SQLException("检查点游标不是数字形态，无法用于续跑: task="
                    + taskCode + " batch=" + loadBatch + " watermark=" + raw, e);
        }
    }

    /**
     * 记录本批推进到的游标。必须在<b>数据提交之后</b>调用。
     *
     * <p>表不存在时静默忽略（并打 WARN 一次即可，见 {@link #read}）。
     */
    public void write(Connection c, String taskCode, String loadBatch,
                      String watermark, long loadedCount) throws SQLException {
        if (watermark == null || watermark.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        // 先 UPDATE，影响 0 行再 INSERT：DM 与 MariaDB 都不支持通用的 UPSERT，
        // 而 MERGE 在 DM 上对 IDENTITY 列有限制（见 DimItemDictionaryLoader 的注释）
        String update = "UPDATE " + db + "." + TABLE
                + " SET watermark = ?, loaded_count = ?, update_time = ?"
                + " WHERE task_code = ? AND load_batch = ?";
        String insert = "INSERT INTO " + db + "." + TABLE
                + " (task_code, load_batch, watermark, loaded_count, del_flag, create_time,"
                + " update_time) VALUES (?, ?, ?, ?, '0', ?, ?)";
        try {
            int affected;
            try (PreparedStatement ps = c.prepareStatement(update)) {
                ps.setString(1, watermark);
                ps.setLong(2, loadedCount);
                ps.setTimestamp(3, Timestamp.from(now));
                ps.setString(4, taskCode);
                ps.setString(5, loadBatch);
                affected = ps.executeUpdate();
            }
            if (affected == 0) {
                try (PreparedStatement ps = c.prepareStatement(insert)) {
                    ps.setString(1, taskCode);
                    ps.setString(2, loadBatch);
                    ps.setString(3, watermark);
                    ps.setLong(4, loadedCount);
                    ps.setTimestamp(5, Timestamp.from(now));
                    ps.setTimestamp(6, Timestamp.from(now));
                    ps.executeUpdate();
                }
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("检查点表 {}.{} 不存在，跳过续跑记录（装载本身已完成）。原因: {}",
                        db, TABLE, e.getMessage());
                return;
            }
            throw e;
        }
    }

    /** 装载全部完成后清掉检查点，避免「已完成的批次」被误当作可续跑的中间态 */
    public void clear(Connection c, String taskCode, String loadBatch) throws SQLException {
        String sql = "DELETE FROM " + db + "." + TABLE
                + " WHERE task_code = ? AND load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, taskCode);
            ps.setString(2, loadBatch);
            ps.executeUpdate();
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return;
            }
            throw e;
        }
    }

    /** 表不存在：MariaDB 1146 / DM 报错文本含「无效的表或视图名」 */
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

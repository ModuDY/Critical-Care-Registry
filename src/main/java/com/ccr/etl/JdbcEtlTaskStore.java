package com.ccr.etl;

import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 基于 {@code ICU_STG.job_etl_task} 的任务队列实现。
 * <p>
 * <b>防重入靠 CAS，不靠"先查后改"</b>（方案 §660）：
 * 领取时的 {@code UPDATE ... WHERE id=? AND run_status='ready'} 是关键——
 * 即便两个线程读到同一个候选 id，也只有一方影响行数为 1，另一方拿到 0 后换下一个候选。
 * <p>
 * <b>SQL 写成 {@code static final} 常量</b>，是为了让「WHERE 里的守卫条件被误删」
 * 这件事能被单测拦住——它被删掉时功能不会立刻报错，只会在并发下偶发重复执行。
 */
@Component
public class JdbcEtlTaskStore implements EtlTaskStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcEtlTaskStore.class);

    /** last_error 列宽 2000。超长会让 UPDATE 直接失败，任务永远卡在 running */
    static final int LAST_ERROR_MAX = 2000;

    /** 单次 claim 最多尝试的候选数：防止大量 CAS 失败时把线程拖死 */
    private static final int CLAIM_ROUNDS = 20;

    static final String SQL_NEXT_READY_ID =
            "SELECT MIN(id) FROM ICU_STG.job_etl_task "
                    + "WHERE run_status = 'ready' AND del_flag = '0'";

    static final String SQL_CLAIM_CAS =
            "UPDATE ICU_STG.job_etl_task "
                    + "SET run_status = 'running', lease_owner = ?, lease_expire_time = ?, "
                    + "    attempt_count = attempt_count + 1, start_time = ?, update_time = ? "
                    + "WHERE id = ? AND run_status = 'ready'";

    static final String SQL_FIND_BY_ID =
            "SELECT id, task_code, load_batch, run_status, lease_owner, lease_expire_time, "
                    + "       attempt_count, last_error "
                    + "FROM ICU_STG.job_etl_task WHERE id = ?";

    static final String SQL_RECLAIM_EXPIRED =
            "UPDATE ICU_STG.job_etl_task "
                    + "SET run_status = 'ready', lease_owner = NULL, lease_expire_time = NULL, "
                    + "    update_time = ? "
                    + "WHERE run_status = 'running' AND lease_expire_time IS NOT NULL "
                    + "  AND lease_expire_time < ?";

    static final String SQL_MARK_SUCCESS =
            "UPDATE ICU_STG.job_etl_task "
                    + "SET run_status = 'success', end_time = ?, lease_owner = NULL, "
                    + "    lease_expire_time = NULL, update_time = ? "
                    + "WHERE id = ? AND run_status = 'running' AND lease_owner = ?";

    static final String SQL_MARK_FAILED =
            "UPDATE ICU_STG.job_etl_task "
                    + "SET run_status = 'failed', end_time = ?, last_error = ?, "
                    + "    lease_owner = NULL, lease_expire_time = NULL, update_time = ? "
                    + "WHERE id = ? AND run_status = 'running' AND lease_owner = ?";

    static final String SQL_ENQUEUE =
            "INSERT INTO ICU_STG.job_etl_task "
                    + "(task_code, load_batch, window_start_time, window_end_time, run_status, "
                    + " attempt_count, del_flag, create_time, update_time) "
                    + "VALUES (?, ?, ?, ?, 'ready', 0, '0', ?, ?)";

    private final DataSourceRegistry registry;

    public JdbcEtlTaskStore(DataSourceRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean enqueue(String taskCode, String loadBatch,
                           Instant windowStart, Instant windowEnd, Instant now) {
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_ENQUEUE)) {
            ps.setString(1, taskCode);
            ps.setString(2, loadBatch);
            ps.setTimestamp(3, Timestamp.from(windowStart));
            ps.setTimestamp(4, Timestamp.from(windowEnd));
            ps.setTimestamp(5, Timestamp.from(now));
            ps.setTimestamp(6, Timestamp.from(now));
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            // 唯一键冲突 = 任务已登记过。这是正常的幂等情形，不该当成错误打断调度。
            if (isDuplicateKey(e)) {
                log.debug("ETL 任务已存在，跳过登记: {} / {}", taskCode, loadBatch);
                return false;
            }
            throw new IllegalStateException("登记 ETL 任务失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<EtlTask> claim(String worker, Duration lease, Instant now) {
        DataSource ds = registry.getResearch();
        Instant expire = now.plus(lease);

        for (int round = 0; round < CLAIM_ROUNDS; round++) {
            Long candidateId = nextReadyId(ds);
            if (candidateId == null) {
                return Optional.empty();
            }
            try (Connection c = ds.getConnection();
                 PreparedStatement ps = c.prepareStatement(SQL_CLAIM_CAS)) {
                ps.setString(1, worker);
                ps.setTimestamp(2, Timestamp.from(expire));
                ps.setTimestamp(3, Timestamp.from(now));
                ps.setTimestamp(4, Timestamp.from(now));
                ps.setLong(5, candidateId);

                if (ps.executeUpdate() == 1) {
                    return findById(ds, candidateId);
                }
                // 0 行：候选被别的线程抢先，回到循环重新取最小 id
                log.debug("任务 {} 抢占失败，换下一候选", candidateId);
            } catch (SQLException e) {
                throw new IllegalStateException("抢占 ETL 任务失败: " + e.getMessage(), e);
            }
        }
        return Optional.empty();
    }

    @Override
    public int reclaimExpired(Instant now) {
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_RECLAIM_EXPIRED)) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setTimestamp(2, Timestamp.from(now));
            int n = ps.executeUpdate();
            if (n > 0) {
                log.warn("回收租约过期的 ETL 任务 {} 条（进程可能被 kill 或容器重启过）", n);
            }
            return n;
        } catch (SQLException e) {
            throw new IllegalStateException("回收过期 ETL 任务失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean markSuccess(long id, String worker, Instant now) {
        return finish(SQL_MARK_SUCCESS, id, worker, null, now);
    }

    @Override
    public boolean markFailed(long id, String worker, String error, Instant now) {
        return finish(SQL_MARK_FAILED, id, worker, truncate(error, LAST_ERROR_MAX), now);
    }

    private boolean finish(String sql, long id, String worker, String error, Instant now) {
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setTimestamp(i++, Timestamp.from(now));
            if (error != null) {
                ps.setString(i++, error);
            }
            ps.setTimestamp(i++, Timestamp.from(now));
            ps.setLong(i++, id);
            ps.setString(i++, worker);

            boolean ok = ps.executeUpdate() == 1;
            if (!ok) {
                // 租约被回收后原进程才回来，属正常竞态；记录以便区分「真失败」与「僵尸回写」
                log.warn("任务 {} 的结果未能回写（租约已被回收或状态已变），worker={}", id, worker);
            }
            return ok;
        } catch (SQLException e) {
            throw new IllegalStateException("回写 ETL 任务结果失败: " + e.getMessage(), e);
        }
    }

    private Long nextReadyId(DataSource ds) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_NEXT_READY_ID);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            long v = rs.getLong(1);
            return rs.wasNull() ? null : v; // MIN() 无行时返回 NULL，getLong 给 0
        } catch (SQLException e) {
            throw new IllegalStateException("查询待执行 ETL 任务失败: " + e.getMessage(), e);
        }
    }

    private Optional<EtlTask> findById(DataSource ds, long id) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(SQL_FIND_BY_ID)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Timestamp expire = rs.getTimestamp("lease_expire_time");
                return Optional.of(new EtlTask(
                        rs.getLong("id"),
                        rs.getString("task_code"),
                        rs.getString("load_batch"),
                        EtlTaskStatus.from(rs.getString("run_status")),
                        rs.getString("lease_owner"),
                        expire == null ? null : expire.toInstant(),
                        rs.getInt("attempt_count"),
                        rs.getString("last_error")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 ETL 任务失败: " + e.getMessage(), e);
        }
    }

    private boolean isDuplicateKey(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    /** 截断到列宽，避免异常消息过长导致 UPDATE 失败（那会让任务永远卡在 running） */
    static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}

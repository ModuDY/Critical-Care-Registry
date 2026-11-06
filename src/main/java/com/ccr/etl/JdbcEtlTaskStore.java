package com.ccr.etl;

import com.ccr.config.DataSourceProperties;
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

    /**
     * 表名的 schema 前缀占位符。
     * <p>
     * 不能写死 {@code ICU_STG}：README 铁律 1 要求「代码与镜像内不允许出现
     * 医院名、IP、schema 名」，而目标 schema 是配置项
     * （{@code datasources.research.schemas.stg}）。写死会让换一家医院改名后
     * 所有 ETL 队列操作以「表不存在」失败——而 ETL 是夜间跑的，
     * 问题要到第二天早上才会被发现。
     */
    private static final String SCHEMA_PLACEHOLDER = "{schema}";

    /**
     * 下一候选任务：<b>新批次优先，同批内按 id</b>。
     *
     * <p><b>为什么不能只按 {@code MIN(id)}（这是一个会让首轮失真的缺陷）：</b>
     * 早先的写法是 {@code SELECT MIN(id) ... WHERE run_status='ready'}，
     * 完全不看 {@code load_batch}。于是队列里只要残留昨天没跑完的 ready 任务，
     * 今夜的调度会<b>先连着把昨天的批号跑一遍</b>，今天的新批次排在它们后面。
     * 实测现场：某晚开工前队列里积着 {@code ready=19}（全部是昨天的批号），
     * 首轮实际执行的是「补跑昨天」，而不是当天的新批次。
     *
     * <p><b>为什么按批次倒序而不是直接禁止旧批次：</b>
     * 「昨天没跑完的要不要今天补」是业务判断，不该由取数逻辑单方面禁止——
     * 有些院确实需要补跑漏掉的批次。按批次倒序只调整<b>顺序</b>：
     * 当天批次先跑完，旧批次随后补，两者都保留。
     * 若某天旧批次特别多，仍然会在当天批次之后占用窗口——
     * 但此时「当天数据已完整」这一优先级已经得到保证。
     *
     * <p><b>为什么同批次内仍按 id 升序：</b>id 升序近似等价于通道拓扑序
     * （STG 先于 CORE，CORE 先于 FACT，FACT 先于 derived）。
     * 前置闸门（{@code unmetPredecessors}）会兜底，但按拓扑序领取
     * 能显著减少「前置未满足→本次直接失败→下轮又得重试」的无效轮次。
     *
     * <p><b>为什么 {@code load_batch} 不参与排序键的兜底：</b>
     * 它是 {@code VARCHAR}，字典序倒序即可满足「{@code 20261106} 排在
     * {@code 20261105} 之后」的需求——纯日期批号定长且高位在前，
     * 字典序与时间序一致。手工全量批（{@code full-...} / {@code prod-...}）
     * 字典序排在数字之后，会优先领取，这与它们的用途（手工指定批次）相符。
     */
    static final String SQL_NEXT_READY_ID =
            "SELECT MIN(id) FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "WHERE run_status = 'ready' AND del_flag = '0' "
                    + "  AND load_batch = ("
                    + "    SELECT MAX(load_batch) FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "    WHERE run_status = 'ready' AND del_flag = '0'"
                    + "  )";

    static final String SQL_CLAIM_CAS =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'running', lease_owner = ?, lease_expire_time = ?, "
                    + "    attempt_count = attempt_count + 1, start_time = ?, update_time = ? "
                    + "WHERE id = ? AND run_status = 'ready'";

    static final String SQL_FIND_BY_ID =
            "SELECT id, task_code, load_batch, run_status, lease_owner, lease_expire_time, "
                    + "       attempt_count, last_error "
                    + "FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task WHERE id = ?";

    static final String SQL_RECLAIM_EXPIRED =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'ready', lease_owner = NULL, lease_expire_time = NULL, "
                    + "    update_time = ? "
                    + "WHERE run_status = 'running' AND lease_expire_time IS NOT NULL "
                    + "  AND lease_expire_time < ?";

    static final String SQL_MARK_SUCCESS =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'success', end_time = ?, lease_owner = NULL, "
                    + "    lease_expire_time = NULL, update_time = ? "
                    + "WHERE id = ? AND run_status = 'running' AND lease_owner = ?";

    static final String SQL_MARK_FAILED =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'failed', end_time = ?, last_error = ?, "
                    + "    lease_owner = NULL, lease_expire_time = NULL, update_time = ? "
                    + "WHERE id = ? AND run_status = 'running' AND lease_owner = ?";

    /**
     * 把「比当前批更旧、且仍处于 ready」的任务显式置为 skipped。
     *
     * <p><b>为什么必须显式置 skip，而不是靠「只领最新批」自然挡住：</b>
     * 「只领 {@code MAX(load_batch)}」只保证当天批次优先。当天批次全部跑完后
     * （success/failed 都不再是 ready），{@code MAX(load_batch)} 里就只剩旧批的 ready 行，
     * 于是下一轮 tick 会开始领取旧批——<b>它们仍会被执行</b>，
     * 只是「晚一天」。而它们带的是旧批号，写进事实层后按批号统计会被当成当天的数据。
     *
     * <p><b>判据是「旧于当前批」而不是「所有非当前批」：</b>
     * 手工全量批（{@code full-*} / {@code prod-*}）与 {@code lis-verify-*} 的字典序
     * 排在数字之后，它们<b>比当前批更新</b>，属于人工显式发起的动作，绝不能跳过。
     * 因此条件用 {@code load_batch < 当前批}——只收那些「被时间抛下」的批次。
     *
     * <p><b>不改 attempt_count：</b>这个字段记录「实际执行过几次」。
     * 跳过的任务一次都没执行，把它加 1 会让运维误判成「跑过但失败」。
     *
     * <p><b>原因写进 last_error：</b>列名是历史包袱（它装的是「为什么不成功」），
     * 复用它而非新增列，避免动表结构。原因里带上具体批号，
     * 便于回溯「哪些批被系统主动放弃了」。
     */
    static final String SQL_SKIP_STALE =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'skipped', last_error = ?, "
                    + "    lease_owner = NULL, lease_expire_time = NULL, update_time = ? "
                    + "WHERE run_status = 'ready' AND del_flag = '0' "
                    + "  AND load_batch < ?";

    static final String SQL_ENQUEUE =
            "INSERT INTO " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "(task_code, load_batch, window_start_time, window_end_time, run_status, "
                    + " attempt_count, del_flag, create_time, update_time) "
                    + "VALUES (?, ?, ?, ?, 'ready', 0, '0', ?, ?)";

    /**
     * 按批次统计通道状态数。
     * <p>
     * 用 {@code IN (?)} 逐次拼占位符而不是把值拼进 SQL：
     * taskCode 来自配置与代码常量，理论上安全，但拼接是坏习惯——
     * 一旦哪天接了外部输入，这个习惯就成了注入点。
     */
    static final String SQL_COUNT_BY_STATUS =
            "SELECT COUNT(*) FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "WHERE load_batch = ? AND run_status = ? AND del_flag = '0'";

    private final DataSourceRegistry registry;

    /** 按配置填好 schema 名的最终 SQL，构造时替换一次 */
    private final String sqlNextReadyId;
    private final String sqlClaimCas;
    private final String sqlFindById;
    private final String sqlReclaimExpired;
    private final String sqlMarkSuccess;
    private final String sqlMarkFailed;
    private final String sqlEnqueue;
    private final String sqlCountByStatus;
    private final String sqlSkipStale;

    public JdbcEtlTaskStore(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        String schema = props.getResearch().getSchemas().getStg();
        if (schema == null || schema.isBlank()) {
            // 空值留到执行期会变成 "{schema}.job_etl_task" 这样的语法错误，
            // 报错信息完全不指向「配置少填了一项」
            throw new IllegalStateException(
                    "datasources.research.schemas.stg 未配置，无法定位 ETL 任务队列表");
        }
        this.sqlNextReadyId = bind(schema, SQL_NEXT_READY_ID);
        this.sqlClaimCas = bind(schema, SQL_CLAIM_CAS);
        this.sqlFindById = bind(schema, SQL_FIND_BY_ID);
        this.sqlReclaimExpired = bind(schema, SQL_RECLAIM_EXPIRED);
        this.sqlMarkSuccess = bind(schema, SQL_MARK_SUCCESS);
        this.sqlMarkFailed = bind(schema, SQL_MARK_FAILED);
        this.sqlEnqueue = bind(schema, SQL_ENQUEUE);
        this.sqlCountByStatus = bind(schema, SQL_COUNT_BY_STATUS);
        this.sqlSkipStale = bind(schema, SQL_SKIP_STALE);
    }

    /**
     * 把比 {@code currentBatch} 更旧的 ready 任务置为 skipped。
     *
     * @param currentBatch 当前批次（yyyyMMdd 或手工批号）
     * @return 被跳过的条数
     */
    @Override
    public int skipStaleBatch(String currentBatch, String reason, Instant now) {
        if (currentBatch == null || currentBatch.isBlank()) {
            throw new IllegalArgumentException("currentBatch 不能为空");
        }
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlSkipStale)) {
            // last_error 有列宽上限，超长会让 UPDATE 整体失败、这批旧任务永远留在 ready
            String why = truncate(reason == null || reason.isBlank()
                    ? "批号早于当前批 " + currentBatch + "，未执行"
                    : reason, LAST_ERROR_MAX);
            ps.setString(1, why);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setString(3, currentBatch);
            int n = ps.executeUpdate();
            if (n > 0) {
                log.warn("将 {} 条早于当前批 {} 的任务置为 skipped（旧批不再执行；原因已写入 last_error）",
                        n, currentBatch);
            }
            return n;
        } catch (SQLException e) {
            throw new IllegalStateException("跳过旧批 ETL 任务失败: " + e.getMessage(), e);
        }
    }

    /** 把模板里的 schema 占位符换成实际值 */
    static String bind(String schema, String template) {
        return template.replace(SCHEMA_PLACEHOLDER, schema);
    }

    @Override
    public boolean enqueue(String taskCode, String loadBatch,
                           Instant windowStart, Instant windowEnd, Instant now) {
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlEnqueue)) {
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
                 PreparedStatement ps = c.prepareStatement(sqlClaimCas)) {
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
             PreparedStatement ps = c.prepareStatement(sqlReclaimExpired)) {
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
        return finish(sqlMarkSuccess, id, worker, null, now);
    }

    @Override
    public boolean markFailed(long id, String worker, String error, Instant now) {
        return finish(sqlMarkFailed, id, worker, truncate(error, LAST_ERROR_MAX), now);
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
             PreparedStatement ps = c.prepareStatement(sqlNextReadyId);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            long v = rs.getLong(1);
            // 无候选行时 MIN() 返回 NULL，而 getLong 会把 NULL 读成 0，
            // 因此必须靠 wasNull 区分「没有任务」与「任务 id 为 0」（后者不该出现）
            return rs.wasNull() ? null : v;
        } catch (SQLException e) {
            throw new IllegalStateException("查询待执行 ETL 任务失败: " + e.getMessage(), e);
        }
    }

    private Optional<EtlTask> findById(DataSource ds, long id) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlFindById)) {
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

    @Override
    public int countByStatus(String loadBatch, EtlTaskStatus status,
                             java.util.Collection<String> taskCodes) {
        boolean filterCodes = taskCodes != null && !taskCodes.isEmpty();
        StringBuilder sql = new StringBuilder(sqlCountByStatus);
        if (filterCodes) {
            sql.append(" AND task_code IN (")
                    .append(String.join(",", java.util.Collections.nCopies(taskCodes.size(), "?")))
                    .append(')');
        }

        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int i = 1;
            ps.setString(i++, loadBatch);
            ps.setString(i++, status.code());
            if (filterCodes) {
                for (String code : taskCodes) {
                    ps.setString(i++, code);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("统计批次 " + loadBatch + " 的任务状态失败: "
                    + e.getMessage(), e);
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

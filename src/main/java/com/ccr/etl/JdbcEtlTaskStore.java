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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
     * 「人工补跑」标记，写在 {@code job_etl_task.status} 列上。
     *
     * <p><b>为什么需要它：</b>{@link #SQL_SKIP_STALE} 会把所有
     * {@code load_batch < 当前批} 的 ready 任务置为 skipped。这个清理本身是对的
     * （不清理的话旧批会在当天批次跑完后被领取、用旧批号写进事实层），
     * 但它让「人工补跑旧批」变成一件做不到的事：
     * 运维把旧批任务重置为 ready，下一次 tick 立刻又把它跳掉。
     * 现象是「点了重跑，状态又回到 skipped」，
     * 而日志里只有一条正常的「将 N 条旧批置 skipped」，
     * 看不出这条 UPDATE 抢的正是人工刚放行的那几条。
     *
     * <p><b>为什么用 {@code status} 而不是新增列：</b>这个列在调度路径上从不使用
     * （队列状态一律走 {@code run_status}），是现成的空闲字段。加列要改两套方言的
     * DDL 并保证两台现场都执行到，代价远大于收益；而这个标记的生命周期很短
     * （补跑完成即清除），不值得成为表结构的一部分。
     *
     * <p><b>为什么重置要显式带上标记：</b>若重置时不区分「人工补跑」与
     * 「租约回收」，那么回收器救回来的旧批任务也会被豁免清理，
     * 旧批就会在无人值守时自己跑起来 —— 那正是清理要防的事。
     */
    public static final String MANUAL_RERUN_MARK = "MANUAL_RERUN";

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
                    + "  AND ("
                    // 常规批次：只领最新批（当天数据优先）
                    + "    load_batch = ("
                    + "      SELECT MAX(load_batch) FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "      WHERE run_status = 'ready' AND del_flag = '0'"
                    + "    )"
                    // 【人工补跑】被标记为补跑的批次也可领取，不受「只领最新批」限制。
                    // 只加前半句的话，补跑同样走不通：人工重置的是旧批，
                    // 而 MIN(id) 的候选集被 MAX(load_batch) 限死在新批上，
                    // 旧批那几条 ready 永远不在候选里 —— 状态是 ready、却永远不被领取，
                    // 这是比「被再次跳过」更难查的一种失效（看起来一切正常，就是不跑）。
                    + "    OR status = '" + MANUAL_RERUN_MARK + "'"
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
                    // 【补跑标记随成功一并清除】不清的话这一行会永远带着豁免：
                    // 以后该批再有别的任务被重置，清理逻辑会跳过整行，
                    // 于是「人工放行一次」变成「该批永久免于清理」。
                    + "    status = NULL, "
                    + "    lease_expire_time = NULL, update_time = ? "
                    + "WHERE id = ? AND run_status = 'running' AND lease_owner = ?";

    static final String SQL_MARK_FAILED =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'failed', end_time = ?, last_error = ?, "
                    // 同 SQL_MARK_SUCCESS：一次性豁免不得残留。
                    // 失败后若保留标记，下一次重置会静默继承豁免，
                    // 而运维此时以为「这次是普通重跑」，不会预期它绕过批号清理。
                    + "    status = NULL, "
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
     *
     * <p><b>【2026-12-09 事故后】原因必须区分 STG 与下游，不能共用一个说法：</b>
     * 这两类跳过的后果<b>完全不同</b>，写同一句话等于把危险的那一半藏起来：
     * <ul>
     *   <li><b>STG 通道</b>（{@code etl_stg_*}）：跳过是<b>安全</b>的。表级水位线
     *       （{@code EtlWatermark}，键是 task_code+src_table，<b>不含批号</b>）不前进，
     *       下次抽取会从同一位置重捞，数据不会丢。</li>
     *   <li><b>下游通道</b>（CORE / FACT / derived）：跳过会让数据<b>永久搁浅</b>。
     *       下游装载器读 STG 是 {@code WHERE load_batch = ?}（只读本批），
     *       而 {@code deleteBatch} 又只删本批、不删历史批次 ——
     *       于是这批 STG 行留在表里，但<b>永远没有任务会来消费它</b>。
     *       现场 12-08 批的 4,197 行患者就是这么丢的：dim_patient 只剩 8 行，
     *       页面显示"7 个患者"，而两侧对账都显示通过、没有任何告警。</li>
     * </ul>
     *
     * <p><b>为什么用 CASE 而不是分两条 UPDATE：</b>
     * 两条语句会让"跳过"这个动作分成两次执行，中间若失败（库抖动、进程被杀），
     * 队列会停在"STG 已跳过、下游还没跳"的半状态，下一轮重新判断时集合已变。
     * 一条语句内用 CASE 保证原子性，与原来"一次 UPDATE 完成"的语义一致。
     *
     * <p>文案里带 {@code 【安全】}/{@code 【搁浅风险】} 前缀，是为了让人<b>扫一眼
     * 就能分流</b>：看到【安全】不必处理，看到【搁浅风险】必须核对。
     * 不带前缀的"批号早于当前批"两种都可能，正是本次事故里没人警觉的原因 ——
     * 24 条 skipped 里 19 条是危险的下游跳过，但看起来全都一样。
     *
     * <p><b>转义符用 {@code !} 而不是反斜杠：</b>{@code task_code} 里的下划线是
     * LIKE 的通配符，严格匹配需要 ESCAPE。若用反斜杠，Java 字符串与 SQL 字面量
     * 要各自转义一次（源码里得写四个反斜杠），任何一处漏写都会让整条 UPDATE
     * 语法错误 —— 而这条 UPDATE 失败的后果是<b>旧批任务永远留在 ready</b>，
     * 比现在的问题更糟。{@code !} 在两种方言里都不需转义，也没有歧义。
     * 必须真按字面量匹配 {@code etl_stg_}，否则 {@code etlXstgX} 也会被当成 STG 层。
     */
    static final String SQL_SKIP_STALE =
            "UPDATE " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "SET run_status = 'skipped', "
                    + "    last_error = CASE WHEN task_code LIKE 'etl!_stg!_%' ESCAPE '!' "
                    + "      THEN ? ELSE ? END, "
                    + "    lease_owner = NULL, lease_expire_time = NULL, update_time = ? "
                    + "WHERE run_status = 'ready' AND del_flag = '0' "
                    + "  AND load_batch < ? "
                    // 【人工补跑保护】被人工标记为补跑的批次不得再次被自动跳过。
                    // 没有这一条，重置补跑是「自我抵消」的：人工把旧批任务置回 ready，
                    // 下一次 tick 的这条 UPDATE 立刻按「早于当前批」把它重新置 skipped，
                    // 补跑永远跑不起来 —— 而运维看到的是「点了重跑，状态又变 skipped」，
                    // 只会怀疑按钮坏了，不会想到是这条自动清理在抢。
                    // status 列在调度路径上从不使用（队列状态一律走 run_status），
                    // 故用它承载这个标记不需要改表结构。
                    + "  AND (status IS NULL OR status <> '" + MANUAL_RERUN_MARK + "')";

    static final String SQL_ENQUEUE =
            "INSERT INTO " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "(task_code, load_batch, window_start_time, window_end_time, run_status, "
                    + " attempt_count, del_flag, create_time, update_time) "
                    + "VALUES (?, ?, ?, ?, 'ready', 0, '0', ?, ?)";

    static final String SQL_BATCH_STATUSES =
            "SELECT task_code, run_status FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "WHERE load_batch = ? AND del_flag = '0' AND task_code IN (";

    /**
     * 查出「下游被跳过」的批次 —— 这些批次的 STG 数据正在搁浅。
     *
     * <p><b>判据与 {@code deploy/sql/*&#47;050_stranded_check.sql} 判据 4 完全一致：</b>
     * 只数 {@code task_code NOT LIKE 'etl_stg_%'}。STG 层跳过是安全的（水位线不前进，
     * 下次重捞），把它算进来会产生大量噪音，最后没人看 —— 与判据 4 口径分叉更糟：
     * 同一件事在脚本里是 0、在健康检查里是 24，两边互相不认。
     *
     * <p><b>为什么只返回计数与最新批次，不返回全量清单：</b>
     * 健康检查被高频轮询（容器 HEALTHCHECK 通常 30 秒一次）。
     * 返回清单会让每次轮询都多传几十行，而运维真正需要的只是
     * 「有没有、哪一批」。要看明细直接跑 050 脚本。
     *
     * <p><b>走 idx_job_etl_task_status</b>（{@code run_status, lease_expire_time}）：
     * 条件以 {@code run_status = 'skipped'} 打头，能命中索引前缀，不是全表扫。
     *
     * <p><b>为什么不按「STG 有行」过滤：</b>那需要 JOIN 十几张 STG 表并各自 COUNT，
     * 1753 万行量级下每次轮询都跑不起。这里只回答任务层面的事实：
     * 「哪些批的下游被跳过了」。至于那批 STG 是否真有行，由 050 脚本按需核对。
     */
    static final String SQL_STRANDED_BATCHES =
            "SELECT load_batch, COUNT(*) AS cnt FROM " + SCHEMA_PLACEHOLDER + ".job_etl_task "
                    + "WHERE run_status = 'skipped' AND del_flag = '0' "
                    + "  AND task_code NOT LIKE 'etl!_stg!_%' ESCAPE '!' "
                    + "GROUP BY load_batch ORDER BY load_batch DESC";

    private final DataSourceRegistry registry;

    /** 按配置填好 schema 名的最终 SQL，构造时替换一次 */
    private final String sqlNextReadyId;
    private final String sqlClaimCas;
    private final String sqlFindById;
    private final String sqlReclaimExpired;
    private final String sqlMarkSuccess;
    private final String sqlMarkFailed;
    private final String sqlEnqueue;
    private final String sqlBatchStatuses;
    private final String sqlSkipStale;
    private final String sqlStrandedBatches;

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
        this.sqlBatchStatuses = bind(schema, SQL_BATCH_STATUSES);
        this.sqlSkipStale = bind(schema, SQL_SKIP_STALE);
        this.sqlStrandedBatches = bind(schema, SQL_STRANDED_BATCHES);
    }

    /**
     * 把比 {@code currentBatch} 更旧的 ready 任务置为 skipped，并<b>按层写入不同原因</b>。
     *
     * @param currentBatch     当前批次（yyyyMMdd 或手工批号）
     * @param stgReason        STG 层（{@code etl_stg_*}）的跳过原因，安全
     * @param downstreamReason 下游层（CORE/FACT/derived）的跳过原因，有搁浅风险
     * @return 被跳过的条数
     */
    @Override
    public int skipStaleBatch(String currentBatch, String stgReason, String downstreamReason,
                              Instant now) {
        if (currentBatch == null || currentBatch.isBlank()) {
            throw new IllegalArgumentException("currentBatch 不能为空");
        }
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlSkipStale)) {
            // last_error 有列宽上限，超长会让 UPDATE 整体失败、这批旧任务永远留在 ready
            String safe = truncate(stgReason == null || stgReason.isBlank()
                    ? defaultStgReason(currentBatch)
                    : stgReason, LAST_ERROR_MAX);
            String risk = truncate(downstreamReason == null || downstreamReason.isBlank()
                    ? defaultDownstreamReason(currentBatch)
                    : downstreamReason, LAST_ERROR_MAX);
            // 顺序必须与 SQL 里的 CASE 一致：THEN ?（STG）在前，ELSE ?（下游）在后
            ps.setString(1, safe);
            ps.setString(2, risk);
            ps.setTimestamp(3, Timestamp.from(now));
            ps.setString(4, currentBatch);
            int n = ps.executeUpdate();
            if (n > 0) {
                log.warn("将 {} 条早于当前批 {} 的任务置为 skipped。"
                                + "其中【安全】的 STG 通道跳过不丢数据（水位线不前进、下次重捞）；"
                                + "【搁浅风险】的下游通道跳过会让该批 STG 行无人消费，"
                                + "请用 deploy/sql/*/050_stranded_check.sql 判据 4 核对。",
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

    /**
     * STG 层跳过的默认原因：强调<b>不影响正确性</b>。
     *
     * <p>文案必须让人立刻判断"不用管"，否则运维会把安全的跳过也当成事故来排查，
     * 浪费窗口；更糟的是"见多了就都不管了"，等真正危险的下游跳过出现时也没人看。
     */
    static String defaultStgReason(String currentBatch) {
        return "【安全】批号早于当前批 " + currentBatch + "，STG 抽取未执行；"
                + "表级水位线不前进，下次抽取会从同一位置重捞，本批数据不会丢";
    }

    /**
     * 下游层跳过的默认原因：强调<b>数据会永久搁浅</b>。
     *
     * <p>这里必须把机理说出来，而不是只丢一句"未执行"：
     * 下游装载器只读本批（{@code load_batch = ?}），而历史批次不会被清理，
     * 所以这批 STG 行会一直躺在表里、没有任何任务会来消费 —— 现场就是这么丢了
     * 4,197 个患者，且两侧对账全部通过、零告警。
     */
    static String defaultDownstreamReason(String currentBatch) {
        return "【搁浅风险】批号早于当前批 " + currentBatch + "，下游装载未执行；"
                + "本批 STG 行不会被任何任务消费（下游只读本批、历史批次不清理），"
                + "该批数据将永久搁浅，需人工补跑";
    }

    /**
     * 查出「下游被跳过」的批次（批次 → 被跳过的通道数），按批次倒序。
     *
     * <p>供健康检查与日志使用。返回空 Map 表示没有搁浅批次。
     *
     * <p><b>口径与 050 判据 4 一致</b>：只数 {@code NOT LIKE 'etl_stg_%'}，
     * STG 层的安全跳过不计入 —— 否则每次跨天都会报一堆"搁浅"，
     * 几天后告警就被无视了，等真的搁浅时没人看。
     *
     * @return 有序 Map：批次 → 该批被跳过的下游通道数；空表示无搁浅
     * @throws IllegalStateException 查询失败（调用方决定是降级还是计入不健康）
     */
    public Map<String, Integer> strandedBatches() {
        DataSource ds = registry.getResearch();
        Map<String, Integer> out = new LinkedHashMap<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sqlStrandedBatches);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.put(rs.getString("load_batch"), rs.getInt("cnt"));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("查询搁浅批次失败: " + e.getMessage(), e);
        }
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
    public Map<String, String> statusesForBatch(String loadBatch, Set<String> taskCodes) {
        if (taskCodes.isEmpty()) {
            return Map.of();
        }
        String sql = sqlBatchStatuses + String.join(",", Collections.nCopies(taskCodes.size(), "?")) + ")";
        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            int i = 2;
            for (String code : taskCodes) {
                ps.setString(i++, code);
            }
            try (ResultSet rs = ps.executeQuery()) {
                Map<String, String> statuses = new HashMap<>();
                while (rs.next()) {
                    statuses.put(rs.getString("task_code"), rs.getString("run_status"));
                }
                return statuses;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取批次 " + loadBatch + " 的前置任务状态失败: "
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

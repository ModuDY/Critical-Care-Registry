package com.ccr.etl.stg;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlWatermark;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.function.Supplier;

/**
 * STG 抽取的通用执行器（任务 T2.5）。
 * <p>
 * <b>为什么用 {@code INSERT ... SELECT} 而不是「查出来再逐行写」：</b>
 * 实测 A 院观测表 1,810 万行、监测表 980 万行。把结果集拉到 JVM 里再写回，
 * 内存与 GC 都撑不住，且中途失败会留下半批数据。
 * {@code INSERT ... SELECT} 让搬迁在库内完成，JVM 只负责下发与计数。
 * 该语句已在两侧真机验证（MQ 侧 100 行、DM 侧 100 行，逐值比对一致）。
 *
 * <p><b>为什么按 load_batch 分批而不是一次性全量：</b>
 * 全量在单事务里跑，一个锁等待就能拖死整批，且失败后无法知道做到哪。
 * 分批后每批独立提交，失败只影响本批，且对账可以逐批做。
 *
 * <p><b>幂等靠唯一键 + 「先删本批」双重保证：</b>
 * 每张 STG 表都有 {@code (src_record_id, load_batch)} 唯一索引
 * （现场实测：{@code uq_stg_observe_src} / {@code uq_stg_io_src} /
 * {@code uq_stg_diagnosis_src} … 均为这两列，顺序一致）。
 * 同一批重跑时先删本批再插，等价于「重做这一批」；
 * 不同批次各自保留，历史可查（这正是 load_batch 存在的原因）。
 * 万一游标边界多算导致重复读，唯一索引会让那批插入直接报错——
 * 这是刻意保留的第二道闸：静默写进重复行比报错危险得多。
 * 不用 UPSERT：DM 的 MERGE 在千万行规模上比 DELETE+INSERT 慢得多。
 */
public class StgExtractor {

    private static final Logger log = LoggerFactory.getLogger(StgExtractor.class);

    /**
     * 单次 INSERT ... SELECT 的行数上限。
     * <p>
     * <b>取值依据（真机实测，A 院 MariaDB 10.5.6，abs 153 万行、5 万/批）：</b>
     * <pre>
     *   第 1 批（冷缓存）  INSERT 13.9 s + 游标 6.4 s ≈ 20 s
     *   第 2 批起           INSERT  5.0 s + 游标 3.5 s ≈  8.5 s
     * </pre>
     * 冷热差距来自源表与上级表的页缓存：首轮要读盘，之后命中
     * {@code innodb_buffer_pool_size=128MB}。5 万行时单批稳定在 20 秒以内，
     * 是一万行（14.7 秒，固定开销占大头）与十万行（未见收益、回滚段压力更大）之间的折中。
     * <p>
     * <b>不要把这个值当成「绕过超时」的手段。</b>曾经因为看到「5 万成功、10 万断开」
     * 就以为边界是单语句超时窗口，把批次调小当解法——那是误判。真正约束是 JDBC 的
     * {@code socketTimeout}，已在 {@link #insertInChunks} 的注释里写清：
     * 换用 {@code DataSourceRegistry.getEtl()} 后，同一条 5 万/批的语句
     * 可以 31 批连跑到底。
     */
    private static final int DEFAULT_CHUNK = 50_000;

    /**
     * 清理时的单批删除行数。
     *
     * <p>实测 LIS 分片一次删 15 万行会 {@code Socket timeout}（A 院约 15 秒窗口），
     * 2 万行的删除约 1–2 秒，安全。分批后总量再大也只是多循环几次。
     */
    private static final int DELETE_CHUNK = 20_000;

    /**
     * 目标库数据源的提供者。
     * <p>
     * <b>为什么存 Supplier 而不是 DataSource：</b>{@code DataSourceRegistry} 的
     * {@code getResearch()} 一旦调用就立刻建连接池（构造 HikariDataSource 会连库）。
     * 若在 Bean 构造时取，开发模式（{@code deployment.skip-db-checks=true}）
     * 会因为「库连不上」而无法启动——那正是开发模式要避免的事。
     * 改成取连接时才求值，启动期完全不碰数据库。
     */
    private final Supplier<DataSource> researchProvider;
    private final String researchDb;
    private final String sourceDb;
    private final boolean mysqlDialect;

    /**
     * 全局单批上限（{@code etl.batch-size}），对所有 STG 表生效。
     *
     * <p><b>为什么需要它——此前这个配置项是「写了但不生效」的：</b>
     * {@code StgExtractor} 只认 {@code mapping.chunkSize()}，
     * {@code etl.batch-size} 只在校验与启动自检里被读到。结果是运维
     * 把 50000 改成 5000 想减轻源库压力，<b>实际一点没变</b>，
     * 而这类「看起来生效其实没有」的配置比它不存在更危险：
     * 人会据此认为「我已经调小了，可以放心跑了」。
     *
     * <p><b>语义是上限而不是覆盖：</b>取 {@code min(mapping.chunkSize(), this)}
     * 而不是直接替换。理由：LIS 表已按实测把 chunkSize 降到 5,000
     * （50000 时单批 34.5 秒必 Socket error），若全局值改成一个较大的数
     * （例如有人想「加速」调到 100000），直接覆盖会把 LIS 重新推回超时，
     * 而且症状是「跑一半断开」、看不出是配置引起的。
     *
     * <p>默认 {@code Integer.MAX_VALUE} 表示不设上限，此时行为与改动前完全一致。
     */
    private int maxChunk = Integer.MAX_VALUE;

    /**
     * @param researchProvider 目标库数据源的惰性提供者
     * @param researchDb       目标库名（单库方案下四层同库）
     * @param sourceDb         源库名（配置给出，不写死）
     * @param mysqlDialect     源与目标是否都是 MySQL/MariaDB
     */
    public StgExtractor(Supplier<DataSource> researchProvider, String researchDb, String sourceDb,
                        boolean mysqlDialect) {
        this.researchProvider = researchProvider;
        this.researchDb = researchDb;
        this.sourceDb = sourceDb;
        this.mysqlDialect = mysqlDialect;
    }

    /** 设置全局单批上限（{@code etl.batch-size}）。非正数视为「不设上限」并抛错 */
    public void setMaxChunk(int maxChunk) {
        if (maxChunk <= 0) {
            throw new IllegalArgumentException("单批上限必须大于 0: " + maxChunk);
        }
        this.maxChunk = maxChunk;
    }

    /**
     * 本表实际使用的单批行数 = min(表级设定, 全局上限)。
     *
     * <p>见表级设定的说明：LIS 走源库 range 扫描 + 回表，5 万/批必超时；
     * 其余表在本库内搬，5 万/批稳定在 20 秒内。所以表级值优先，
     * 全局值只能往下压，不能往上抬。
     */
    private int effectiveChunk(StgMapping mapping) {
        return Math.min(mapping.chunkSize(), maxChunk);
    }

    /**
     * 从配置构造。
     * <p>
     * 源库与目标库是否同实例由 {@code deployment.mode} 决定，但抽取语句本身
     * 两种形态相同（同实例时是跨库 SELECT，分机时源表不在本实例、语句根本发不出去）。
     * 因此这里不做分机判断——分机部署需要同步工具（方案 §17.5），不在本类职责内。
     * <p>
     * <b>用 {@code registry.getEtl()} 而不是 {@code getResearch()}：</b>
     * 两者同库，但 ETL 连接的 {@code socketTimeout} 放宽到 10 分钟。
     * 站点 URL 通常按「页面查询」定为 15 秒，而单批 {@code INSERT ... SELECT}
     * 实测冷缓存要 20 秒——用 research 连接的话，大表第一批必被切断，
     * 症状是 {@code Socket timeout} 且怎么调批次大小都没用（详见
     * {@code DataSourceRegistry.ETL_SOCKET_TIMEOUT_MS}）。
     */
    public static StgExtractor from(DataSourceProperties props, DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getStg();
        String src = props.getIcu().getSchema();
        boolean mysql = props.getIcu().getUrl() != null
                && (props.getIcu().getUrl().startsWith("jdbc:mysql:")
                    || props.getIcu().getUrl().startsWith("jdbc:mariadb:"));
        return new StgExtractor(registry::getEtl, db, src, mysql);
    }

    /**
     * 从配置构造，并把 {@code etl.batch-size} 接成全局单批上限。
     *
     * <p>与 {@link #from(DataSourceProperties, DataSourceRegistry)} 分成两个重载，
     * 是为了不破坏已有调用方与单测：无 etlProps 时行为与改动前完全一致（不设上限）。
     */
    public static StgExtractor from(DataSourceProperties props, DataSourceRegistry registry,
                                    com.ccr.config.EtlProperties etlProps) {
        StgExtractor ex = from(props, registry);
        if (etlProps != null) {
            ex.setMaxChunk(etlProps.getBatchSize());
        }
        return ex;
    }

    /**
     * 执行一次抽取。
     * <p>
     * 顺序：先清本批 -> 分批插入 -> 计数 -> 对账。
     * 先清理而不是后清理，是为了让「重跑同一批」得到确定结果：
     * 若先插后删，中途失败会留下重复行，而唯一键会让第二次插入直接报错卡住。
     *
     * @param task   任务（提供 load_batch 与 taskCode）
     * @param mapping 表映射
     * @return 对账结果
     * @throws SQLException 任一环节失败即抛出，调度器会置任务为 failed
     */
    public Reconciliation extract(EtlTask task, StgMapping mapping) throws SQLException {
        if (!mapping.hasShards()) {
            return extractShard(task, mapping, -1);
        }
        // 分片执行：每片独立清理、独立提交、独立对账。
        //
        // 【为什么必须分片】同一份数据、同一索引，查询形状差一点就决定成败：
        //   lis_item_code = '502227' AND 时间窗 AND del_flag=0 → 140 万行，成功
        //   lis_item_code IN (三项)  AND 时间窗 AND del_flag=0 → Socket timeout
        // IN 把 ref 变成 range（预估扫 776 万行），回表量放大数倍后撞上 15 秒窗口。
        //
        // 【为什么要合并对账而不是逐片报】逐片报会让人看到三行数字却得不到总量，
        // 而「这一批一共搬了多少、丢了多少」才是运维真正要的答案。
        // 但合并时保留分片名，使某一小片异常仍能定位。
        long loaded = 0;
        long filtered = 0;
        long quarantined = 0;
        long sourceValid = 0;
        long outOfScope = 0;
        List<String> reasons = new java.util.ArrayList<>();
        for (int i = 0; i < mapping.scopeShards().size(); i++) {
            Reconciliation rec = extractShard(task, mapping, i);
            loaded += rec.loadedCount();
            filtered += rec.filteredCount();
            quarantined += rec.quarantinedCount();
            sourceValid += rec.sourceValidCount();
            outOfScope += rec.outOfScopeCount();
            for (String r : rec.reasons()) {
                // 分片名进原因，否则三个分片各自的过滤/隔离说明无法区分来源
                reasons.add("[分片 " + mapping.scopeShards().get(i) + "] " + r);
            }
            if (!rec.balanced()) {
                reasons.add("[分片 " + mapping.scopeShards().get(i) + "] 对账未通过: "
                        + rec.describeImbalance());
            }
        }
        Reconciliation merged = new Reconciliation(task.taskCode(), task.loadBatch(),
                sourceValid, loaded, filtered, quarantined, reasons,
                outOfScope, "分片: " + String.join(" | ", mapping.scopeShards()));
        if (!merged.balanced()) {
            log.error(merged.describeImbalance());
        } else {
            log.info("{} 抽取完成（{} 片）：{}", mapping.stgTable(),
                    mapping.scopeShards().size(), merged.describeImbalance());
        }
        return merged;
    }

    /**
     * 单片批号：{@code base}（不分片）或 {@code base@s0} / {@code base@s1} / ...
     *
     * <p><b>为什么必须给每片加不同后缀：</b>每片执行前会「清理本批」再插入。
     * 若三片共用同一个批号，第二片的清理会把第一片刚搬进来的行删掉，
     * 最后只留下一片的数据——而对账会报「入仓比源多 N 行」，
     * 提示「疑似重复写入」，把人引向完全错误的方向。
     *
     * <p><b>为什么不能用 id 范围区分：</b>分片是按 {@code item_code} 切的，
     * id 范围在片间不连续，无法用 id 定位「本片的行」。而 {@code load_batch}
     * 已在主键里，加后缀就让每片成为独立的幂等单元——重跑任一片不影响其余片。
     *
     * <p><b>【一个真实踩过的坑】</b>若调用方「逐片各传一个单分片映射」，
     * 每次 {@code shardIndex} 恒为 0，三片全落在 {@code @s0} 上，上面那个
     * 覆盖问题就会发生。正确用法是<b>一次传入完整的分片映射</b>，
     * 由 {@link #extract} 内部循环。测试 {@code StgShardBatchTest} 钉住这两点。
     *
     * @param base       任务批号
     * @param shardIndex 分片序号；{@code -1} 表示不分片
     */
    static String shardBatch(String base, int shardIndex) {
        return shardIndex < 0 ? base : base + "@s" + shardIndex;
    }

    /**
     * 对账分母：源表在抽取期间被改动时，取「跑前快照」与「游标界内现值」的较大者。
     *
     * <p><b>为什么取较大者：</b>本批真正处理过的行 = 游标推进过程中实际读到的行。
     * 源侧若在抽取期间<b>删除</b>了若干行，那些行在删除前已经被我们读进内存并插入
     * 目标表——它们既没丢也没被过滤，是等式里合法的入仓部分。事后重数会看不到
     * 它们，若用重数值当分母，等式必然差一截，且差额方向恰好表达为
     * 「入仓比源多 N 行，疑似重复写入」，指向一个根本不存在的问题。
     *
     * <p><b>实测案例：</b>B 院 {@code patient_advice_execute_drug} 抽取 41 秒，
     * 期间源侧从 955,334 减到 950,000（用药明细会随医嘱作废被清理），
     * 实际入仓 955,334。按旧口径报「重复写入 5,334 行」，
     * 按本口径闭合为 955,334 = 955,334。
     *
     * <p><b>为什么增长时也取较大者：</b>增长意味着游标之后有新行，
     * 那些行本批读不到，属于下一批。分母取大值会让对账显示「有 N 行未处理」，
     * 这是<b>如实</b>的——它们确实没进本批，而不是被静默丢弃。
     * 若取小值，等式反而会因为「分母小于实际可达行数」而虚高通过。
     *
     * @param beforeRun 开跑前数到的源行数
     * @param afterRun  游标界内、抽取结束后重数的源行数
     * @return 对账分母
     */
    static long reconcileDenominator(long beforeRun, long afterRun) {
        return Math.max(beforeRun, afterRun);
    }

    private Reconciliation extractShard(EtlTask task, StgMapping mapping, int shardIndex)
            throws SQLException {
        String batch = shardBatch(task.loadBatch(), shardIndex);
        String target = researchDb + "." + mapping.stgTable();
        String source = sourceDb + "." + mapping.srcTable();
        // 本片实际生效的 scope：分片时是「公共 scope + 本片条件」
        String effectiveScope = shardIndex < 0
                ? mapping.scopeFilter()
                : mapping.shardScope(shardIndex);

        long sourceValid;
        long filtered;
        long quarantined;
        // 【外层连接只做统计，且必须自动提交、不能开事务】
        // 它要一直活到对账结束（中间包含整表搬迁）。若这里 setAutoCommit(false)，
        // 就是一个跨越全部批次的长事务——而内层每批用新连接写同一张目标表，
        // 会与这个长事务的连接产生锁等待，实测让 A 院<b>所有表</b>（含 6,624 行的小表）
        // 都报 Socket timeout。关掉事务后各批互不干扰。
        //
        // 统计查询本身不需要事务一致性：源表是活库，本来就没有"同一时刻"可言
        // （活库校正逻辑见下方）。取连接时才建池，开发模式才能无库运行。
        //
        // 【这条连接不能跨越搬迁，必须在插入前还回池里】
        //
        // 早年这里是 `try (Connection c = ...)` 包住整个方法：从开跑前的统计
        // 一直持有到对账结束，中间横跨整表搬迁。小表只要几秒，看不出问题；
        // 但 LIS 单片实测约 3 小时、三片约 9 小时，而 Hikari 的 maxLifetime
        // （ETL 池取 7 小时）记的是**物理连接的年龄**，housekeeping 到点就关——
        // 哪怕此刻它正被这条「长期持有」的连接占着。
        // 于是装载跑了一半，下一条统计语句直接报 Connection is closed。
        //
        // 现场看到的正是这个：etl_stg_patient_info_lis_item 失败于
        // `java.sql.SQLException: Connection is closed`。
        // 而队列里所有任务的耗时都是 0 秒——那是旧版「整轮共用同一个 now」
        // 的计时缺陷，与真实耗时无关，不能据此判断「它跑得很快」。
        //
        // 正确形态：统计按需取连接、用完立刻归还。搬迁期间池里没有
        // 任何一条被这条路径长期占用的连接，寿命问题自然消失。
        Connection c = researchProvider.get().getConnection();
        try {
            // 【外层必须显式自动提交】统计语句之间不需要原子性，
            // 若这里是隐式事务，就是个存活数小时的长事务；内层每批用新连接
            // 写同一张目标表时，会与它争锁 → 实测 Lock wait timeout exceeded。
            c.setAutoCommit(true);
            try {
                // 【口径定义】三个计数必须让等式 sourceValid = loaded + filtered + quarantined
                // 成立，所以它们互不重叠：
                //
                //   sourceValid  = 源总行数（未经任何过滤的全部行）
                //   filtered     = sourceFilter 过滤掉的 + JOIN 丢掉且归因为「主动规则」的
                //   quarantined  = JOIN 丢掉且归因为「源缺陷」的
                //   loaded       = 实际插入（由目标表实测）
                //
                // 【为什么左边取源总行数】前两版都错在这，两次都被对账数字抓出来：
                // ① 取过滤后的行数 → stg_patient_info 报「入仓比源有效数多 1 行」
                //    （6,623 = 6,623 + 1）。那 1 行是被 del_flag 过滤掉的，
                //    它必须作为 filtered 出现在右边，才谈得上「等式闭合」。
                // ② 取 JOIN 之后的行数 → 血气报 -1,715，提示语是「疑似重复写入」，
                //    会把人引向一个根本不存在的问题。
                // 只有「源总行数」能让三类去向刚好填满。
                //
                // 【有取数范围时，分母改为 scope 内行数】
                // LIS 表 8,125 万行，而本课题只用血板/总胆红素/肌酐三项约 352 万行。
                // 若仍以全表为分母，每次对账都会报「7,773 万行被过滤」——
                // 一个数字巨大、每次都出现、无法处理的告警，等于训练所有人忽略对账。
                // 对账一旦被习惯性无视，它真正抓到问题（如少搬 88% 那次）时也没人看。
                // 故 scope 内行数作分母，范围外行数另作一个独立字段如实报告，不进等式。
                long sourceTotal;
                long outOfScope;
                if (mapping.hasScope()) {
                    sourceTotal = countSourceScoped(c, mapping, source, effectiveScope);
                    outOfScope = -1; // 下面补算
                } else {
                    sourceTotal = countSourceTotal(c, source);
                    outOfScope = 0;
                }

                // sourceFilter 过滤掉的行（如 del_flag<>0）
                String filter = mapping.sourceFilter();
                if (mapping.hasJoin() && !filter.isEmpty()) {
                    filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
                }
                // 【口径一致性】过滤数与归因数的分母必须与 sourceTotal 同一口径。
                // 有 scope 时 sourceTotal 已是 scope 内行数，若这里仍数「全表 + filter」，
                // 相减会得到巨大的负数或错值。故带 scope 时把 scope 一并拼进条件。
                // 游标边界要等插入结束后才知道，所以这四项都挪到插入之后计算（见下）。

                // ============================================================
                // 【增量起点：读表级水位线】
                // ============================================================
                //
                // 这是与「每天全量重搬」的分界点。
                //
                // 原行为：每次都从游标 0 扫到源表末尾，于是每天全量搬一遍。
                // 实测 STG 三批并存（20261101 / 20261105 / full-20261101），
                // stg_doc_record_score 的 src_record_id 有 2.99 倍重复。
                // 事实层因此叠出 560,051 行跨批重复（fact_score 重复率 98%）。
                //
                // 水位线键是 (task_code, src_table)，**不含 load_batch**：
                // 换批号不影响起点，抽取从上次停下的位置继续。
                //
                // 【首次运行为什么是「源表当前最大值」而不是 0】
                // 若首次从 0 开始，等于把历史数据全部重搬一遍，而库里已经有了。
                // 故首次把「现有数据」视为已完成，起点取源表当前游标最大值。
                // 这样上线当天不产生重搬，也不产生重复。
                //
                // 【为什么用独立连接读】外层连接 c 只做统计，且要活到对账结束；
                // 水位线读取必须看到「最新已提交」的值，走新连接更稳妥。
                String cursorType = mapping.cursorType();
                String startAfter = null;
                String watermarkHigh = null;
                // 跨批重复自检的下界，必须在抽取前取（见下面赋值处的说明）。
                // 声明在外层：自检在对账之后执行，那时 wmConn 已经关闭。
                String consumedBefore = null;
                try (Connection wmConn = researchProvider.get().getConnection()) {
                    wmConn.setAutoCommit(true);
                    EtlWatermark wm = new EtlWatermark(researchDb);
                    // 【必须按片读】三片共用一条水位线会让先跑完那片的 MAX 成为
                    // 其余两片的起点：区间间的历史被重搬、区间后的补录行被永久跳过。
                    startAfter = wm.read(wmConn, task.taskCode(), mapping.srcTable(),
                            cursorType, shardIndex);

                    // 【目标表实有数据：判断水位线是否自相矛盾】
                    //
                    // 一次「取一行」的存在性探测，问的是「这一份数据到底有没有进过表」。
                    // 它与水位线是两个独立事实，而两者矛盾的组合只有一种：
                    //   水位线有值（说「已经搬到 X 了」）+ 目标表 0 行（说「一行都没有」）
                    // 这个组合只可能来自「历史被跳过」：要么首跑把源表 MAX 当起点
                    // 写进了水位线（2026-11-25 B 院首轮的成因），要么表被清空过
                    // 而水位线没同步清。
                    //
                    // 【为什么不能只在 startAfter == null 的分支里判断】
                    // 已经踩过的这一轮，水位线里落了 13 条错误起点。
                    // 只修「首跑分支」的话，下次运行 startAfter 非 null，
                    // 直接走增量路径，仍然一行不搬——修复对现场不生效，
                    // 必须人工 DELETE 水位线才动。那种「代码修了但要手工擦库」
                    // 的修复在现场等于没修：没人知道要擦哪 13 行、擦键怎么写。
                    //
                    // 【为什么必须按分片判断，不能只看整表】
                    // LIS 是三分片表，三片各有独立水位线（键形如 patient_info_lis_item@s0）。
                    // 若只看「整表有没有行」：s0 搬成功后整表就非空了，
                    // 于是 s1/s2 即便水位线错到表尾也永远不会触发自愈——
                    // 它们会一行不搬、且永远一行不搬，而整表的非空恰好掩盖了这件事。
                    // 故探测条件跟着分片走：本片历史上到底有没有搬过东西。
                    //
                    // 【必须排除本批——否则「删水位线重跑」会把数据清零】
                    // 本批的行下面就要被 deleteBatch 删掉，它不能作为
                    // 「历史已搬完」的证据。2026-11-26 现场实测这个组合：
                    // LIS 失败后表里留着本批 378,883 行，按作业单删掉三条水位线重跑，
                    // 探到「本批残留」→ 判成老库升级 → 起点取源表 MAX
                    // → 紧接着本批被删干净 → 从表尾开抽，入仓 0 行
                    // → 分母按 scope 口径自洽给出 0，于是「对账通过：0 = 0」。
                    // 结果是 84 万行被清空、任务却报成功——比原来丢 19 行严重得多。
                    long existingRows = countTargetAnyBatch(wmConn, target, shardIndex, batch);

                    // 【跨批重复判据的下界，必须在<b>抽取前</b>取】
                    //
                    // 本批的数据马上就要写进来，之后再读「已消费到哪批」
                    // 会被下游并发推进干扰；更重要的是：判据要把
                    // 「水位线之后、本批之前」这段定性为「某下游已声明读过的范围」。
                    // 这个范围只取决于抽取开始时的状态，写完之后再取就已不是同一个基准。
                    consumedBefore = new EtlWatermark(researchDb)
                            .readMinConsumed(wmConn, mapping.stgTable());                    if (existingRows == 0 && startAfter != null) {
                        log.warn("{} 水位线={} 但本{}表 0 行：该位置的数据并不在表里"
                                        + "（历史被跳过的典型形态）。本次忽略该水位线、从零全量重搬；"
                                        + "水位线随后按本次真实进度重写",
                                mapping.stgTable(), startAfter,
                                shardIndex < 0 ? "表" : "分片 s" + shardIndex + " 的");
                        startAfter = null;
                    }

                    if (startAfter == null) {
                        // 【首次运行：必须区分「库里已有历史」与「库是空的」】
                        //
                        // 原逻辑一律把源表现有数据视为已完成，起点取当前最大值。
                        // 在「库里已经有历史数据」的升级场景下这是对的：避免重搬。
                        // 但在**全新装的库**上，它等于把全部历史一次性跳过——
                        // 目标表 0 行、水位线却已停在表尾，之后只增量抓新数据。
                        //
                        // 实测（B 院 2026-11-25 首轮 app-console.log）：
                        // 13 个 STG 通道全部报「首次增量：起点=<源表MAX>」，
                        // 随后每个都「对账通过：0 = 0（入仓）」——因为分母按
                        // 空区间算也是 0，等式天衣无缝地闭合。
                        // 结果：64 秒跑完 13 个通道，库里一行没进，
                        // 下游 CORE/DERIVED 全部空转，页面显示「无数据」。
                        // 这类失败不报错、不告警，只表现为「什么都没发生」。
                        //
                        // 判据用**目标表是否已有该表任一历史行**（不限批次），
                        // 该值已在上面算好（existingRows），这里直接复用。
                        // 有 → 老库升级，历史视为已完成；无 → 全新库，从零搬全。
                        if (existingRows > 0) {
                            watermarkHigh = currentSourceMax(wmConn, mapping, source, effectiveScope);
                        } else {
                            // 目标表一行都没有：本次必须是全量，起点取零哨兵
                            watermarkHigh = null;
                        }
                        // 【空表哨兵】源（scope 内）一行都没有时，起点取 0 / epoch 而不是 null。
                        // null 会让 INSERT 不带游标下界（从头扫），更糟的是水位线无从记录
                        // 「已完成到哪」——之后写入的每一行都会在下一轮「伪首跑」里被
                        // 当作历史跳过。哨兵让下界从 0 开始，之后的数据全部可被抓到。
                        startAfter = watermarkHigh != null
                                ? watermarkHigh : zeroCursor(cursorType);
                        log.info("{} 首次运行：起点={}（{}）", mapping.stgTable(), startAfter,
                                existingRows > 0
                                        ? "目标表已有 " + existingRows + " 行，历史视为已完成，不重搬"
                                        : watermarkHigh != null
                                                ? "目标表为空，从零搬全部历史"
                                                : "源表 scope 内无数据，空表哨兵，从零等待新数据");
                        // 【起点必须立即落库】
                        // 下面那次抽取通常 loaded=0（历史不重搬），而水位线只在 loaded>0
                        // 且对账通过后才推进——若不在这里写，「首次运行」这个状态
                        // 永远不会解除：之后每次跑都重新取「当时的最大值」当起点，
                        // 两次运行之间新写入的行全部被当作历史跳过。
                        // 实测（真库探针，见 P1 记录）：插入 5 行连跑 5 次，入仓 0 行；
                        // 且每次对账都报「源 5 行 / 入仓 0 行」不平衡——增量功能
                        // 以「上线即全红 + 数据静默丢失」的形态失效。
                        // 「历史已完成」这个判断本身必须持久化，而不是每次重新判定。
                        wm.advance(wmConn, task.taskCode(), mapping.srcTable(),
                                cursorType, startAfter, 0, shardIndex);
                    } else {
                        log.info("{} 增量抽取：从水位线 {} 之后开始（type={}）",
                                mapping.stgTable(), startAfter, cursorType);
                    }
                }

                // 清本批：重跑幂等的前提。
                //
                // 【必须用独立连接 + 立即提交】在这里用外层连接 c 会造成死锁：
                // c 一直持有「清理 → 搬完整表」的事务，而每批 INSERT 用新连接写同一张表，
                // 两者争同一批行 → 实测报 Lock wait timeout exceeded。
                // 分多次执行删除时这个窗口被拉得更长，冲突概率直接变成必然。
                //
                // 用独立连接并在删完后立刻提交，把锁的生命周期压缩到删除本身。
                //
                // 【搬迁开始前把统计连接还回池里】这是本次修复的核心：
                // 下面 insertInChunksDetailed 动辄数小时，若继续持有 c，
                // 它的物理连接会在 maxLifetime 到点时被 housekeeping 关掉，
                // 之后重建的那条再执行第一条统计就报 Connection is closed。
                // 统计本身按需再取即可，不值得为「少一次建连」冒这个险。
                c.close();
                long deleted;
                try (Connection delConn = researchProvider.get().getConnection()) {
                    delConn.setAutoCommit(true);
                    deleted = deleteBatch(delConn, target, batch);
                }
                if (deleted > 0) {
                    log.info("{} 清理本批旧数据 {} 行（batch={}）", mapping.stgTable(), deleted, batch);
                }

                ChunkedInsert ins = insertInChunksDetailed(mapping, target, source, batch,
                        effectiveScope, startAfter);
                long loaded = ins.loaded();
                String scannedTo = ins.scannedThroughId();

                // 【搬迁结束，重新取一条统计连接】
                // 上面那条已显式还回池里（见「搬迁开始前把统计连接还回池里」）。
                // 重新取的这条是新借出的，能拿到池里当前健康的物理连接——
                // 若沿用那条跨越数小时的旧连接，此刻它多半已被 maxLifetime 关闭。
                c = researchProvider.get().getConnection();
                c.setAutoCommit(true);

                // 【活库校正：用游标位置给分母定界，而不是重算全表总数】
                //
                // 源表在抽取期间仍在写入。早前用「插入后再数一次全表」来校正，
                // 结果血气这一轮报出 30 行「去向不明」：抽取 313 秒里源表从
                // 1,537,153 涨到 1,537,183，新增的 30 行 id 全部大于游标终点，
                // 本批<b>永远读不到</b>。它们没丢、没被过滤，只是属于下一批，
                // 却被记成了「出现了未声明的丢失原因」——一条会误导排查方向的告警。
                //
                // 正确口径：把「本批能读到的行」定义为「id <= 游标终点」的那些行。
                // 这样等式在任何时刻都成立，不依赖「抽取瞬间源表不动」这个
                // 在活库上根本不成立的前提。游标之后的新数据留给下一批，
                // 下次抽取自然覆盖。
                //
                // 五个数（分母 / 过滤 / 归因 / 隔离）必须用<b>同一个</b>边界。
                // 只给分母加界、归因仍数全表，分子就会包含游标之后的新行，
                // 出现「过滤数大于分母」这类看起来像重复写入的假象。
                long filterLoss;
                long concurrentInsert = 0;
                // 回读目标表与「已插入」不符的行数；非 0 说明写入被吞或主键冲突，
                // 这类差额必须进 reasons，否则会以另一种形式被算成「期间新增」。
                long conflicting = 0;
                // 提前声明：下面「源侧并发删除」分支要先往里追加原因，
                // 归因统计的 reasons 在更后面才产生，故从这里起用一个列表贯穿。
                List<String> reasons = new java.util.ArrayList<>();
                if (mapping.hasScope()) {
                    // 【scope 表（LIS）的分母在插入后自洽给出，不取任何时刻快照】
                    //
                    // LIS 的游标是 check_time（源 id 是随机 UUID，与时间无关），
                    // 因此「游标列 <= 游标终点」圈不住「本批已扫过的行」：
                    // 补录进来的检验时间戳可能落在区间中间，比游标终点还早。
                    // 实测 B 院三片各报「入仓比源多 3,141 / 1,661 / 2,084 行」，
                    // 而插入结束时源侧该范围是 363,156、实际入仓 363,146——
                    // 两者几乎相等，说明<b>入仓是对的，是开跑前的分母偏小</b>：
                    // 抽取耗时 8 分钟，期间源系统仍在写检验。
                    //
                    // 故这里直接以「入仓 + 归因过滤 + 隔离」为分母：这是本批
                    // 真实处理过的行，任何时刻都自洽。抽取期间新增的行另算，
                    // 它属于下次抽取范围，不是丢失。
                    filterLoss = 0;
                } else if (scannedTo != null) {
                    // 【增量口径：分母 = (起点, 终点] 区间内的源行数】
                    //
                    // 起点 = 本批增量下界 startAfter（表级水位线）。
                    // 全量模式下终点=表尾、区间≈全表，带不带下界等价；
                    // 增量模式下历史行全在区间之外，不带下界会把全部历史行
                    // 数进分母，等式永远差一大截。实测（探针 E6）：水位线=3、
                    // 正确搬入 4/5 两行，分母却按全表计 5 行 → 5≠2 → NG
                    // → 水位线不推进 → 增量失效。
                    long bounded = countSourceUpTo(c, mapping, source,
                            startAfter, scannedTo, effectiveScope);
                    // 【本批读到的行还剩下多少 —— 用它反推「读取后被源侧删掉的行」】
                    //
                    // 这里必须先量「区间内满足 filter 的行数」，再与 loaded 比。
                    // 不能用 `loaded - bounded` 当删除量：那个式子在
                    // 「删掉的都是被过滤的行」时恒为 0，于是删除量被漏掉，
                    // 而 filterLoss 仍按现存行数扣减，等式立刻变成负差额 ——
                    // 正是实跑里报「入仓数比源有效数多 543 行」的成因。
                    //
                    // 反例（真机形态，数字取小便于核对）：
                    //   区间原有 1,000 行，其中 10 行 del_flag<>0，入仓 990；
                    //   抽取期间源侧删掉 5 行 del_flag=0 的行。
                    //   插入结束后 bounded = 995（已不含那 5 行），
                    //   于是 loaded(990) < bounded(995)，`loaded - bounded` 为负被折成 0，
                    //   删除量记 0；而 filterLoss = 995 − 985 = 10；
                    //   等式 995 = 990 + 10 → −5，报「多写了 5 行」。
                    //   那 5 行确实写了、也确实存在过，只是现在不在源里了。
                    long present = countWithFilterUpTo(c, mapping, source, filter,
                            startAfter, scannedTo, effectiveScope);
                    // 读取时存在、现在已不在源里的行数：它们已合法入仓，必须计入分母。
                    long gone = Math.max(0, loaded - present);
                    if (gone > 0) {
                        // 【源侧并发删除，不是我们多写了】
                        //
                        // 实测 B 院用药明细报「入仓比源多 5,334 行」，措辞会把人
                        // 引向「重复写入」这个不存在的问题。真相是：抽取期间源系统
                        // 删掉了 5,334 行（用药明细会随医嘱作废被清理），
                        // 而我们在这之前已经把那些行读出并写入目标表。
                        log.warn("{} 源表在 ({} , {}] 区间现存满足过滤条件 {} 行 < 入仓 {} 行："
                                        + "源侧删除了 {} 行，这些行在删除前已被本批读出并入库。"
                                        + "对账分母已加回这些行，不计为重复写入",
                                mapping.stgTable(), startAfter, scannedTo, present, loaded, gone);
                        reasons.add(gone + " 行：抽取期间源侧删除"
                                + "（删除前已读出并入库，不是重复写入）");
                    }
                    // 分母 = 区间现存行数 + 读取后被源侧删掉的行数。
                    // 后者必须加回：它们进过目标表，是等式里合法的入仓部分，
                    // 事后重数看不到它们，不加回就必然差一截。
                    sourceTotal = bounded + gone;
                    // 【filterLoss 必须与分母同口径】
                    //
                    // 定义是「现存区间行数 − 现存且满足 filter 的行数」。
                    // 只看现存行（bounded 与 present 同口径），不再掺入删除量 ——
                    // 删除量已经整体加进分母，若这里再加一次就会被算成「过滤多算」。
                    filterLoss = bounded - present;
                } else if (startAfter != null) {
                    // 【游标区间为空：本批一条行都没读到】
                    //
                    // scannedTo 为空 ⟺ 第一批 INSERT 就查到 0 行
                    // ⟺ (startAfter, +∞) 在插入时没有任何行。
                    // 分母必须为 0：若按全表 COUNT，首跑「历史视为已完成」的批
                    // 会对账 NG（分母=历史行数、分子=0），而且此后每次空跑都会 NG，
                    // 把真实的差额告警淹没在每天必现的假告警里。
                    // 插入结束后才写入的行 id > startAfter，属下一批，不计入本批。
                    //
                    // 【但「读到 0 行」与「入仓 0 行」是两件事，不能混用一个分支】
                    // 本分支的前提是 scannedTo == null，它只能说明<b>游标查询</b>
                    // 没有返回位置，不能说明<b>INSERT 影响 0 行</b>。
                    // 反例：源表在该区间确实有行、INSERT 也确实写进去了，
                    // 但游标查询与 INSERT 不是同一个快照——若游标查询那一次
                    // 恰好读在源侧删除之后（或同一批行在两次查询之间被清掉），
                    // nextId 返回 NULL 而 loaded > 0。
                    // 此时把分母置 0，等式变成 0 = loaded + ... 必然为负差额，
                    // 报「入仓比源多 loaded 行」——而实际一行都没多写。
                    //
                    // 判据是 loaded：装载非 0 时本分支根本不成立，不能走到这里。
                    // 走到这里就必须让差额说清楚，而不是把矛盾留给对账。
                    sourceTotal = 0;
                    filterLoss = 0;
                    if (loaded > 0) {
                        // 装载了行却没有游标终点：分母无从确定。
                        // 【不能把分母折成 loaded 来「配平」】那会让 unexplianed 恒为 0，
                        // 正是本类最忌讳的恒等式——差额必须继续暴露出来。
                        // 但必须给出说清缘由的 reason，否则现场只会看到
                        // 「入仓比源多 N 行，疑似重复写入」，而去查一个并不存在的重复。
                        reasons.add("已入仓 " + loaded + " 行但游标终点为空（"
                                + mapping.stgTable() + "）：INSERT 有行、游标查询却返回空，"
                                + "两者不是同一快照；分母无法确定，差额不可解释，"
                                + "需检查游标列 " + mapping.cursorColumn() + " 在该区间是否可读");
                    }
                } else {
                    // 无下界且无终点的存量兼容路径（表空）：按原口径
                    filterLoss = filter.isEmpty() ? 0
                            : sourceTotal - countWithFilter(c, mapping, source, filter);
                }

                // 归因统计同样要带 scope：否则会把范围外的不匹配行算进隔离数，
                // 而分母（scope 内）根本不包含它们，等式立刻差一截。
                UnmatchedTally tally = tallyUnmatched(c, mapping, source, startAfter,
                        scannedTo, effectiveScope);
                filtered = filterLoss + tally.filtered();
                quarantined = tally.quarantined();
                // reasons 已在上面声明（「源侧并发删除」分支要先写进去），
                // 这里把归因统计的原因追加进来，保持原有顺序：删除原因在前。
                reasons.addAll(tally.reasons());

                if (mapping.hasScope()) {
                    // 【分母不能等于分子之和——那会让对账变成恒等式】
                    //
                    // 曾写成 `sourceTotal = loaded + filtered + quarantined`。
                    // 但 Reconciliation 的判据是
                    //   unexplained = sourceValid - loaded - explained
                    // 代入上式得
                    //   unexplained = (loaded+filtered+quarantined) - loaded
                    //                 - (filtered+quarantined) ≡ 0
                    // 即无论丢多少行、写失败多少次，对账都恒为「通过」。
                    // 这正是本类要抓的东西（少搬 88% 那次就是这么发现的），
                    // 所以分母必须来自独立测量，不能由分子反推。
                    //
                    // 难点在于 LIS 的游标是 check_time，源 id 是随机 UUID，
                    // 「check_time <= 终点」圈不住「本批已扫过的行」——
                    // 补录的检验时间会落在区间中间，比终点还早，于是
                    // 快照口径下会出现「入仓比源多」的假象。
                    //
                    // 解法不是放弃测量，而是换一把更硬的尺：
                    //   分母 = 插入结束时按同一 scope+filter 实点数
                    //   分子 = 回读目标表实际行数，必须等于 loaded
                    // 只要回读一致，就能确定 loaded 是真的落了库，
                    // 那么「实点数 − 已处理数」的差额确实是抽取期间新增的行，
                    // 而不是被静默丢掉的行。证据链完整，等式才不是空转。
                    long targetRows = countTargetBatch(c, target, batch);
                    if (targetRows != loaded) {
                        // 这是真问题：报告「已插入 N 行」但表里只有 M 行，
                        // 说明要么写入被吞、要么主键冲突被静默忽略。
                        conflicting = Math.abs(loaded - targetRows);
                        reasons.add("目标表实点 " + targetRows + " 行 ≠ 已插入 " + loaded
                                + " 行（差 " + conflicting + " 行）：写入被静默吞掉或主键冲突");
                        log.error("{} 回读不一致：入仓 {} / 实点 {}（batch={}）",
                                mapping.stgTable(), loaded, targetRows, batch);
                    }
                    long processed = loaded + filtered + quarantined;

                    long after = countSourceScoped(c, mapping, source, effectiveScope,
                            filter, startAfter);
                    sourceTotal = after;
                    concurrentInsert = Math.max(0, after - processed);
                    if (concurrentInsert > 0) {
                        log.info("{} 抽取期间源表新增 {} 行（scope 内、游标之后），"
                                        + "属下次抽取范围，不计为丢失",
                                mapping.stgTable(), concurrentInsert);
                    }
                }
                sourceValid = sourceTotal;

                // 这里不再需要 commit：insertInChunks 已按批提交。
                // 保留一次空提交是无害的，但删掉更清楚地表达「提交发生在批内」。

                // 归因覆盖检查必须在插入之后：要拿实际入仓数反推真实损失，
                // 而不是拿"预期入仓数"去猜。有 JOIN 却出现规则没覆盖的损失时，
                // 差额会留在对账里 → 任务标失败 → 有人补规则。
                if (mapping.hasJoin() && !mapping.hasScope()) {
                    long actualLoss = sourceTotal - loaded;
                    long explained = filtered + quarantined;
                    if (explained < actualLoss) {
                        reasons.add((actualLoss - explained)
                                + " 行：未归因（出现了未声明的丢失原因，需补充 unmatchedRules）");
                    }
                }

                // 抽取期间源侧新增：如实报出，让人知道「下次还要补多少」。
                // 不报的话，运维只会看到「这次搬了 36 万」，却不知道源侧已经 36.3 万了。
                if (concurrentInsert > 0) {
                    reasons.add(concurrentInsert + " 行：抽取期间源表新增（scope 内），"
                            + "属下次抽取范围，不计为丢失");
                }

                // 范围外行数：如实报到结果里，但不进对账等式。
                // 它的用途是让人一眼看到「本次只覆盖了源表的一部分」，
                // 而不是让人去追究那 7,700 万行为什么没进仓——那是有意为之。
                if (mapping.hasScope()) {
                    // 范围外 = 全表 − scope 内。scope 内的数用「入仓 + 过滤 + 隔离 + 期间新增」，
                    // 不能用 loaded（那只含本批，不含被过滤与新增）。
                    long scopedNow = sourceTotal + concurrentInsert;
                    long outside = countOutOfScope(c, source, effectiveScope, scopedNow,
                        shardIndex >= 0);
                    // countOutOfScope 取不到时给 -1（全表 COUNT 在 8,125 万行上会超时）。
                    // Reconciliation 拒绝负数，所以这里把「未知」折成 0【并记入 reasons】——
                    // 若直接静默折成 0，「范围外 0 行」会被读成「全表都取到了」，
                    // 恰好与事实相反。
                    if (outside < 0) {
                        outside = 0;
                        reasons.add("范围外行数未能统计（全表 COUNT 超时），"
                                + "不代表范围外为空——本次仅覆盖 scope 内部分");
                    }
                    outOfScope = outside;
                }

                Reconciliation rec = new Reconciliation(
                        task.taskCode(), batch, sourceValid, loaded, filtered, quarantined, reasons,
                        outOfScope, mapping.hasScope() ? mapping.scopeFilter() : "");
                if (!rec.balanced()) {
                    // 不抛异常：对账不通过要让任务标为失败并由人核查，
                    // 而不是让调度器重试——重试只会得到同样的结果。
                    log.error(rec.describeImbalance());
                } else {
                    log.info("{} 抽取完成：{}", mapping.stgTable(), rec.describeImbalance());
                }

                // ============================================================
                // 【推进水位线：只在对账通过后做】
                // ============================================================
                //
                // 水位线是「下次从这里继续」的唯一依据。若对账不通过就推进，
                // 差额里丢失的行会被永久跳过——而下次仍报「通过」，因为起点已越过它们。
                // 这是增量模式最危险的失效形态：不报错，只是慢慢少数据。
                //
                // 三个前提必须同时满足：
                //   ① 本次真的搬了行（空装载也推进会把起点推到表末尾）
                //   ② 对账通过
                //   ③ 拿到本次游标终点（scannedTo 非空）
                //
                // 【为什么用 scannedTo 而不是源表当前最大值】
                // 源是活库，抽取期间还在写入。若取当前最大值，那些「抽取期间写入、
                // 但本批没读到」的行会被永久跳过。scannedTo 是本批真正处理到的位置。
                if (loaded > 0 && rec.balanced() && scannedTo != null) {
                    try (Connection wmConn = researchProvider.get().getConnection()) {
                        wmConn.setAutoCommit(true);
                        new EtlWatermark(researchDb).advance(wmConn, task.taskCode(),
                                mapping.srcTable(), mapping.cursorType(), scannedTo, loaded,
                                shardIndex);
                        log.info("{} 水位线推进到 {}（本次 {} 行）",
                                mapping.stgTable(), scannedTo, loaded);
                    } catch (SQLException e) {
                        // 推进失败不改变抽取结论：数据已落库、对账已通过。
                        // 但下次会从旧起点重搬这段，产生重复——故必须 WARN 出来，
                        // 让人知道「这次成功但增量记录没更新」。
                        log.warn("{} 水位线推进失败（数据已落库，但下次会从旧起点重搬）: {}",
                                mapping.stgTable(), e.toString());
                    }
                } else if (loaded > 0 && !rec.balanced()) {
                    log.warn("{} 对账未通过，水位线不推进（差额中的行会被永久跳过）",
                            mapping.stgTable());
                }

                // ============================================================
                // 【跨批重复自检：方向 C 的前置条件】
                // ============================================================
                //
                // 事实层改成「区间取数」后，同一段 STG 若在多个批次里各存一份，
                // 会被双倍搬进事实表。而 STG 的唯一键是 (src_record_id, load_batch)
                // —— 含批号，所以跨批重复不报错也不冲突，只是行数悄悄膨胀。
                //
                // 2026-12-09 实测：观测表抽样 1,000 个 src_record_id，
                // 1,000 个在 12-08 与 12-09 两批里都存在。1,753 万行里约 750 万是重复。
                //
                // 判据用「存在性」而不是「行数算术」—— 后者恒为假，见
                // checkCrossBatchDuplication 的 JavaDoc（那里记了写错的过程）。
                checkCrossBatchDuplication(mapping, target, batch, loaded, consumedBefore);
                return rec;
            } catch (SQLException e) {
                // 无法整体回滚：每批用独立连接、独立事务，失败的批次由内层自行回滚，
                // 之前已成功的批次已经落库。靠 load_batch 保证幂等——
                // 重跑时 extract 开头会 DELETE 本批全部数据，再重新搬。
                // 若这里宣称「已整体回滚」，会让人以为失败是原子的从而不去重跑，
                // 那才会留下真正的数据缺口。
                log.error("{} 抽取失败，已落库的批次需重跑本批清理（batch={}）: {}",
                        mapping.stgTable(), batch, e.toString());
                throw e;
            }
        } finally {
            // c 在搬迁开始前就被显式还回池里（那里不关闭会跨越数小时），
            // 搬迁后又重新取了一条。这里兜底关闭：正常路径下它仍是那条新连接，
            // 若中途抛异常则可能是任意一条——都必须归还，否则池里 4 条连接
            // 会被失败的任务一条条耗干，后续任务全部卡在「获取连接超时 10 秒」。
            try {
                if (c != null && !c.isClosed()) {
                    c.close();
                }
            } catch (SQLException ignore) {
                // 关闭失败不影响抽取结论：任务已按失败/成功回写。
            }
        }
    }

    /** 归因结果：过滤数、隔离数、以及可读的原因清单 */
    private record UnmatchedTally(long filtered, long quarantined, List<String> reasons) {
    }

    /**
     * 源表当前游标最大值——首次增量运行的起点。
     *
     * <p><b>为什么首次不取 0：</b>取 0 等于把全部历史重搬一遍，而库里已经有了。
     * 上线当天就会产生一份 100% 重复的数据（实测 fact_score 重复率 98% 就是这么来的）。
     * 故首次把「现有数据」视为已完成，只搬它之后的新行。
     *
     * <p><b>为什么带 scope：</b>LIS 三片各一个 code，不带 scope 会让每片都拿到
     * 全表最大值，而本片的实际最大值可能小得多——起点偏高会漏掉数据，比重复危险。
     *
     * @return 游标最大值；源表（scope 内）为空时返回 {@code null}（表示从头搬，此时表是空的）
     */
    private String currentSourceMax(Connection c, StgMapping mapping, String source,
                                    String scope) throws SQLException {
        // 【不能再用 MAX(游标列)】这是本缺陷的源头之一：
        // B 院达梦 13 张源表的 id 是 VARCHAR(128)，MAX(id) 按字典序取到的是
        // 32 位 UUID（'F' > '2'），而不是最新写入的雪花 ID。
        // 换成「按游标次序倒序取第一行」——它同时给出了「时间 + id」两段，
        // 与后续增量比较同序，且与 SQL 的 ORDER BY 完全一致。
        StgCursor cursor = StgCursor.of(mapping);
        String cursorPrefix = mapping.hasJoin() ? "s." : "";
        String from = mapping.hasJoin() ? source + " s" : source;
        StringBuilder where = new StringBuilder();
        if (!scope.isEmpty()) {
            String s = scope;
            if (mapping.hasJoin()) {
                s = s.replaceAll("\\bdel_flag\\b", "s.del_flag");
            }
            where.append("(").append(s).append(")");
        }
        String cols = cursor.orderBy(cursorPrefix);
        String sql = mysqlDialect
                ? "SELECT " + cols + " FROM " + from
                  + (where.length() > 0 ? " WHERE " + where : "")
                  + " ORDER BY " + cursor.orderByDesc(cursorPrefix) + " LIMIT 1"
                : "SELECT * FROM (SELECT " + cols + " FROM " + from
                  + (where.length() > 0 ? " WHERE " + where : "")
                  + " ORDER BY " + cursor.orderByDesc(cursorPrefix)
                  + ") WHERE ROWNUM <= 1";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? cursor.read(rs) : null;
            }
        }
    }

    /**
     * 空表（scope 内无任何行）时首次增量的起点哨兵。
     *
     * <p>取「最小可能值」而不是 null：水位线落了哨兵之后，下次增量从 0 / epoch
     * 之后开始，源表此后写入的第一行就能被抓到。若返回 null，
     * 水位线无从落库（{@code advance} 对空值直接忽略），上面描述的丢失就会发生。
     */
    static String zeroCursor(String cursorType) {
        // 复合游标（time_id）与单列时间游标共用同一个 epoch 哨兵：
        // 它只有时间段、没有 id 段，下界会退化成「时间严格大于」——
        // 此后写入的第一行无论 id 是什么形态都落在水位线之后。
        // 若给 id 段填 '0'，以 '0' 开头的 32 位 UUID 会恰好等于边界而被跳过。
        if (EtlWatermark.TYPE_TIME_ID.equals(cursorType)) {
            return "1970-01-01 00:00:00";
        }
        return EtlWatermark.TYPE_TIME.equals(cursorType) ? "1970-01-01 00:00:00" : "0";
    }

    /**
     * 逐条统计「源行没进目标表」的原因。
     *
     * <p><b>为什么每条规则都单独 COUNT 而不是算总数再相减：</b>
     * 相减只能得到一个总数，说不出是什么原因。而对账的意义恰恰是
     * 「每一行没进仓的数据都能指到一个有名字的原因」——
     * 一个说不清构成的总数，与「去向不明」没有区别。
     *
     * <p><b>【关键】统计必须基于 JOIN 之前的源集。</b>
     * 我第一版用了和 insert 相同的 FROM（含 INNER JOIN）去数，
     * 结果两条规则都返回 0——因为 JOIN 已经把孤儿行丢掉了，
     * 再在结果集上判「NOT EXISTS 上级单」永远为假。
     * 归因的对象本来就是「被 JOIN 丢掉的那些行」，必须在丢之前数。
     *
     * @param mapping 映射（提供不匹配规则）
     * @param source  源表全名
     * @param afterId 游标下界（不含）；与对账分母同口径，见 {@link #countSourceUpTo}
     * @param upToId  游标终点（含）；为 {@code null} 表示空表、不加界。
     *                必须与对账分母用同一个边界，否则分子含游标之后的新行，
     *                会出现「过滤数大于分母」的假象。
     */
    private UnmatchedTally tallyUnmatched(Connection c, StgMapping mapping, String source,
                                          String afterId, String upToId, String scope)
            throws SQLException {
        if (mapping.unmatchedRules().isEmpty()) {
            return new UnmatchedTally(0, 0, List.of());
        }

        // 只取主表、不加 JOIN：统计的是「源行」的去向，不是「JOIN 结果」的去向
        String fromClause = mapping.hasJoin() ? source + " s" : source;
        String filter = mapping.sourceFilter();
        if (mapping.hasJoin() && !filter.isEmpty()) {
            filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }

        long filtered = 0;
        long quarantined = 0;
        List<String> reasons = new java.util.ArrayList<>();

        for (StgMapping.Unmatched rule : mapping.unmatchedRules()) {
            String predicate = rule.predicate().replace("{srcDb}", sourceDb);

            StringBuilder where = new StringBuilder();
            if (!filter.isEmpty()) {
                where.append("(").append(filter).append(") AND ");
            }
            // 分片时归因也必须限定在本片：三片各一个 code，
            // 若归因数了别的片的行，每片都会报出不属于自己的丢失原因。
            if (!scope.isEmpty()) {
                String s = scope;
                if (mapping.hasJoin()) {
                    s = s.replaceAll("\\bdel_flag\\b", "s.del_flag");
                }
                where.append("(").append(s).append(") AND ");
            }
            where.append("(").append(predicate).append(")");
            // 归因也受游标约束：与分母同一口径（原因见 insertInChunksDetailed 的注释）。
            // 游标边界必须走 StgCursor，不能各写一遍——六处 SQL 一旦口径不一致，
            // 分母与分子圈的不是同一批行，对账会报出看起来像丢数据的假差额。
            StgCursor cursor = StgCursor.of(mapping);
            String cursorPrefix = mapping.hasJoin() ? "s." : "";
            String lower = cursor.lowerBound(cursorPrefix, afterId);
            if (!lower.isEmpty()) {
                where.append(" AND ").append(lower);
            }
            String upper = cursor.notAfter(cursorPrefix, upToId);
            if (!upper.isEmpty()) {
                where.append(" AND ").append(upper);
            }

            String sql = "SELECT COUNT(*) FROM " + fromClause + " WHERE " + where;
            long n;
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                try (ResultSet rs = st.executeQuery(sql)) {
                    n = rs.next() ? rs.getLong(1) : 0;
                }
            }

            if (rule.quarantined()) {
                quarantined += n;
            } else {
                filtered += n;
            }
            if (n > 0) {
                reasons.add(n + " 行：" + rule.reason());
            }
            log.info("{} 归因「{}」= {} 行（{}）", mapping.stgTable(), rule.reason(), n,
                    rule.quarantined() ? "隔离" : "过滤");
        }
        return new UnmatchedTally(filtered, quarantined, reasons);
    }

    /**
     * 满足 {@code sourceFilter} 的源行数（不含 JOIN）。
     * <p>
     * 用于算「sourceFilter 过滤掉了多少」：{@code 源总行数 - 本方法的返回值}。
     * 刻意<b>不加 JOIN</b>——JOIN 丢掉的行由 {@code unmatchedRules} 归因，
     * 若这里也带 JOIN，那批行会被算两次（一次在 filterLoss，一次在 tally）。
     */
    /**
     * 满足 sourceFilter（且在有 scope 时同时满足 scope）的行数。
     *
     * @param filter 已做别名限定的 sourceFilter（可为空）
     */
    private long countWithFilter(Connection c, StgMapping mapping, String source, String filter)
            throws SQLException {
        String scope = mapping.scopeFilter();
        if (!scope.isEmpty() && mapping.hasJoin()) {
            scope = scope.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }
        StringBuilder where = new StringBuilder();
        if (!filter.isEmpty()) {
            where.append("(").append(filter).append(")");
        }
        if (!scope.isEmpty()) {
            if (where.length() > 0) {
                where.append(" AND ");
            }
            where.append("(").append(scope).append(")");
        }
        String from = mapping.hasJoin() ? source + " s" : source;
        String sql = "SELECT COUNT(*) FROM " + from
                + (where.length() > 0 ? " WHERE " + where : "");
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 源表在游标终点（含）之前的行数——对账分母的正确口径。
     *
     * <p>与 {@link #countSourceTotal} 的区别：后者数「此刻全表」，
     * 在活库上会包含抽取期间新写入、而本批游标永远读不到的行，
     * 把那部分算进分母就会得出「有 N 行去向不明」的假告警。
     * 本方法用 {@code 游标列 <= 游标终点} 把范围锁在「本批实际能读到的行」上，
     * 使等式不再依赖「抽取瞬间源表不动」这个不成立的前提。
     *
     * <p><b>必须带 scope：</b>分片表（LIS 三片，每片一个 code）逐片对账，
     * 分母若不带本片 scope，会把另外两片的行也算进来，
     * 每片都会报「有 N 行去向不明」——而真相是那些行归别的片。
     *
     * @param afterId 游标下界（不含）；本批起点 = 表级水位线。为 {@code null} 表示无下界
     *                （仅存量全量路径会出现；首跑起点落库后恒非空）。
     *                <b>增量模式必须带上：</b>不带下界时「id &lt;= 终点」会数进全部历史行，
     *                分母远大于本批增量行数，对账每次都报「有 N 行去向不明」。
     *                实测（探针 E6）：水位线=3、正确搬入 4/5 两行，
     *                分母却按 id&lt;=5 全表计 5 行 → 等式 5≠2 → NG → 水位线不推进。
     * @param upToId 游标终点（含），非空
     * @param scope  本片生效的 scope；为空表示无范围限制
     */
    private long countSourceUpTo(Connection c, StgMapping mapping, String source,
                                 String afterId, String upToId, String scope)
            throws SQLException {
        String from = mapping.hasJoin() ? source + " s" : source;
        // 游标边界统一走 StgCursor：复合游标的上下界必须严格互补
        // （下界 >、上界 <=），两者合起来把行切成「已处理/未处理」两段，不留缝不重叠。
        StgCursor cursor = StgCursor.of(mapping);
        String cursorPrefix = mapping.hasJoin() ? "s." : "";

        StringBuilder where = new StringBuilder();
        if (!scope.isEmpty()) {
            String s = scope;
            if (mapping.hasJoin()) {
                s = s.replaceAll("\\bdel_flag\\b", "s.del_flag");
            }
            where.append("(").append(s).append(") AND ");
        }
        String lower = cursor.lowerBound(cursorPrefix, afterId);
        if (!lower.isEmpty()) {
            where.append(lower).append(" AND ");
        }
        where.append(cursor.notAfter(cursorPrefix, upToId));

        String sql = "SELECT COUNT(*) FROM " + from + " WHERE " + where;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** {@link #countWithFilter} 的游标界定版本：只数 (起点, 终点] 区间、且在本片 scope 内的行 */
    private long countWithFilterUpTo(Connection c, StgMapping mapping, String source,
                                     String filter, String afterId, String upToId, String scope)
            throws SQLException {
        StringBuilder where = new StringBuilder();
        if (!filter.isEmpty()) {
            where.append("(").append(filter).append(")");
        }
        if (!scope.isEmpty()) {
            String s = scope;
            if (mapping.hasJoin()) {
                s = s.replaceAll("\\bdel_flag\\b", "s.del_flag");
            }
            if (where.length() > 0) {
                where.append(" AND ");
            }
            where.append("(").append(s).append(")");
        }
        if (where.length() > 0) {
            where.append(" AND ");
        }
        StgCursor cursor = StgCursor.of(mapping);
        String cursorPrefix = mapping.hasJoin() ? "s." : "";
        String lower = cursor.lowerBound(cursorPrefix, afterId);
        if (!lower.isEmpty()) {
            where.append(lower).append(" AND ");
        }
        where.append(cursor.notAfter(cursorPrefix, upToId));

        String from = mapping.hasJoin() ? source + " s" : source;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + from
                    + " WHERE " + where)) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 源侧总行数，用于算出被过滤掉多少（对账的「明确过滤数」） */
    private long countSourceTotal(Connection c, String source) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + source)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /**
     * 取数范围（scope）内的源行数——有 scope 时的对账分母。
     * <p>
     * <b>不能用「全表 COUNT 再减范围外」：</b>LIS 全表 COUNT 实测必超时
     * （8,125 万行，即便走索引也要十几秒以上）。只能正向数 scope 内。
     * <p>
     * 条件必须命中 {@code idx_pili_lic_ct (lis_item_code, check_time)}：
     * 单 code + 时间窗实测 2.1 秒。若 scope 写成 {@code LIKE '%肌酐%'}，
     * 会退化成全表扫并超时——因此 scope 由 StgMappings 用精确 code 拼出。
     */
    private long countSourceScoped(Connection c, StgMapping mapping, String source, String scope)
            throws SQLException {
        return countSourceScoped(c, mapping, source, scope, "", null);
    }

    /**
     * scope 内、且满足 {@code filter}、且游标在 {@code afterId} 之后的行数。
     *
     * <p>用于 scope 表（LIS）在插入结束后的分母重算：只有带上 filter，
     * 才能与「入仓 + 过滤」同口径比较。不带 filter 会把被过滤的行算进来，
     * 让差额虚高。
     *
     * <p><b>【为什么带游标下界、不带游标上界】</b>
     * LIS 的 INSERT 条件是 scope + filter + {@code cursor > 起点}（无上界），
     * 本批真正处理过的行集就是这个集合。分母必须与之同口径，
     * 否则历史行（游标 &lt;= 起点）会被数进分母——探针实测：
     * 正确搬入 2 行、分母却按全 history 计，等式必然 NG。
     * 不带上界则是因为补录行的时间戳可能落在区间中间
     * （见方法调用处的注释），它们确实被本批读到了。
     *
     * @param filter  已做别名限定的 sourceFilter（可为空）
     * @param afterId 游标下界（不含）；null 表示不限（存量兼容路径）
     */
    private long countSourceScoped(Connection c, StgMapping mapping, String source,
                                   String scope, String filter, String afterId)
            throws SQLException {
        if (mapping.hasJoin()) {
            scope = scope.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }
        StringBuilder where = new StringBuilder();
        if (!scope.isEmpty()) {
            where.append("(").append(scope).append(")");
        }
        if (!filter.isEmpty()) {
            if (where.length() > 0) {
                where.append(" AND ");
            }
            where.append("(").append(filter).append(")");
        }
        if (afterId != null) {
            StgCursor cursor = StgCursor.of(mapping);
            String cursorPrefix = mapping.hasJoin() ? "s." : "";
            String lower = cursor.lowerBound(cursorPrefix, afterId);
            if (!lower.isEmpty()) {
                if (where.length() > 0) {
                    where.append(" AND ");
                }
                where.append(lower);
            }
        }
        String from = mapping.hasJoin() ? source + " s" : source;
        String sql = "SELECT COUNT(*) FROM " + from
                + (where.length() > 0 ? " WHERE " + where : "");
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 回读目标表中本批实际落库的行数。
     *
     * <p><b>这道校验解决的是「我说插了 N 行，到底插进去没有」。</b>
     * 抽取器报告的 {@code loaded} 是自己数出来的，不是数据库说的。
     * 若写入被静默吞掉（主键冲突被忽略、批处理部分失败、连接在提交前断开），
     * 那么 {@code loaded} 会偏大，而下面的「实点数 − 已处理数」差额
     * 会被算成「抽取期间源表新增」——一个看起来很合理的解释，
     * 于是丢数据被伪装成正常现象。
     *
     * <p>回读一次目标表很便宜（按批号走 {@code idx_stg_lis_batch}），
     * 却能把这个伪装揭穿：两个数字对不上就报 {@code 回读不一致} 并计入 reasons。
     *
     * @param target 目标 STG 表（已带库名）
     * @param batch  本批批号（分片时含 {@code @s<i>} 后缀）
     */
    private long countTargetBatch(Connection c, String target, String batch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM " + target + " WHERE load_batch = ?")) {
            ps.setString(1, batch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 这份数据（整表或某个分片）是否已经搬进过目标表——用来判断「全新库还是老库升级」，
     * 以及「水位线是否已失效」。
     *
     * <p><b>为什么不能只看本批号的行数：</b>本批当然是空的（刚开始跑），
     * 那恒为 0，等于永远判成「全新库」，每次启动都会把历史重搬一遍——
     * 正是水位线机制要消灭的问题。
     *
     * <p><b>为什么要带分片条件：</b>LIS 三片各有独立水位线，但共用一个目标表。
     * 若只问「整表有没有行」，s0 搬成功后整表非空，s1/s2 的错误水位线
     * 就再也不会触发自愈——那两片的数据会永久缺失，而整表非空掩盖了这一点。
     * 分片批号是 {@code base@s<i>}，用前缀精确匹配本片，不会串到别片。
     *
     * <p><b>为什么用 {@code ROWNUM <= 1} / {@code LIMIT 1} 而不是 {@code COUNT(*)}：</b>
     * 目标 STG 表最大有 1,812 万行，{@code COUNT(*)} 在首跑路径上就是一次全表扫描，
     * 而这个问题只需要一个是/否。取一行即可停。
     *
     * @param batch  本批批号（分片时含 {@code @s<i>} 后缀）。<b>本批的行会被排除</b>——
     *               它们下面就要被 {@link #deleteBatch} 删掉，不能当作「历史已搬完」的证据
     * @return 是否有可用的行；{@code false} 表示这份数据从未搬入（或已被清空）
     */
    /**
     * 跨批重复自检：本批写入的 {@code src_record_id} 中，有多少在<b>别的批次</b>里也有一份。
     *
     * <p><b>为什么必须是「存在性」而不是「行数算术」——这条写错过一次，留作警示：</b>
     * 初版写的是 {@code total > (total - countThisBatch) + loaded}。
     * 看着合理，实际<b>恒为假</b>：本方法在 {@link #deleteBatch} 之后、
     * {@code insertInChunksDetailed} 之后被调用，此刻本批在表里的行
     * = 刚删完（0）+ 刚插入（loaded），即 {@code countThisBatch ≡ loaded}。
     * 代入后不等式化作 {@code total > total}，永远不成立。
     *
     * <p>这与对账里 {@code sourceTotal = loaded + filtered + quarantined}
     * 那个错误是同一类：<b>判据追的是存在性，分母却来自分子</b>。
     * 那次的教训写在 {@code extractShard} 的注释里，这里是它的第二次现形。
     * 因此改用 SQL 的 {@code EXISTS} 直接回答「这一行的 id 在别批有没有」。
     *
     * <p><b>为什么用水位线而不是「全表任意别的批次」：</b>
     * 本批之前的历史批次里有一份，是<b>正常</b>的——搁浅批被补搬时，
     * 同一段源数据本来就会出现在两个批里（12-08 的 4,197 行 + 12-09 的补搬）。
     * 真正有害的是<b>同一 id 出现在消费水位线之后还能再被抽一次</b>，
     * 那意味着「已消费的数据又写了一遍」，事实层按区间取数会双倍搬入。
     *
     * <p><b>为什么用抽样而不是全表：</b>观测表 1,812 万行，
     * {@code EXISTS} 若走不到索引就是逐行子查询。抽样 {@value #DUP_SAMPLE_LIMIT}
     * 条（{@code src_record_id} 是各表唯一键 {@code uq_stg_*_src} 的首列，
     * 探测能命中索引前缀），把代价压在单批一次索引查找的量级。
     *
     * <p><b>为什么只 WARN 不改对账结论：</b>重复是<b>数据质量问题</b>，
     * 不是本次抽取的对账错误——本次的 {@code source = loaded + filtered + quarantined}
     * 可能完全平衡（它算的是本批范围）。把重复塞进对账差额会让
     * 「本次搬得对不对」和「历史脏不脏」两件事混在一起，反而更难判读。
     *
     * <p><b>为什么不能简单 DELETE 掉旧批：</b>见 {@code docs/ETL跨批搁浅-根治方案.md}
     * §4.4 —— 观测表 12-08 批的 750 万行在 12-09 批里有等价副本（可删），
     * 但 {@code stg_patient_info} 的 4,197 行是<b>唯一</b>一份（删了患者就真丢了）。
     * 必须逐表判断，不能一刀切。
     *
     * @param consumedBefore 本批抽取<b>之前</b>该表的消费水位线值；
     *                       为 {@code null} 表示升级后首次运行、尚无消费水位线
     */
    private void checkCrossBatchDuplication(StgMapping mapping, String target, String batch,
                                            long loaded, String consumedBefore) {
        if (loaded <= 0) {
            return;
        }
        // 升级首跑没有消费水位线：此刻「水位线之后」无从定义。
        // 此时判据退化为「本批和任何别的批次重叠」——它会因搁浅补搬而必然命中，
        // 报出来只是噪音。宁可这次不判（并在 debug 里留痕），也不制造一条必然误报的告警，
        // 因为一旦这条告警「每天都有」，它就再也不会被人看了。
        if (consumedBefore == null || consumedBefore.isEmpty()) {
            log.debug("{} 跨批重复自检跳过：尚无消费水位线（升级首跑），"
                    + "本次补搬可能与历史批次重叠，无法区分「补搬」与「重复抽取」",
                    mapping.stgTable());
            return;
        }
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            long sampled = 0;
            long dup = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT src_record_id FROM " + target
                            + " WHERE load_batch = ? OR load_batch LIKE ?"
                            + " LIMIT " + DUP_SAMPLE_LIMIT)) {
                ps.setString(1, batch);
                ps.setString(2, batch + "@s%");
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        sampled++;
                        if (existsInConsumedRange(c, target,
                                rs.getString(1), batch, consumedBefore)) {
                            dup++;
                        }
                    }
                }
            }
            if (dup > 0) {
                log.warn("{} 跨批重复自检未通过：抽样 {} 行中有 {} 行的 src_record_id "
                                + "在消费水位线 {} 之后的历史批次里也存在。"
                                + "说明已消费过的数据又被抽了一遍——"
                                + "事实层改区间取数后，这部分会被双倍搬入。"
                                + "核对：deploy/sql/*/050_stranded_check.sql 判据 5；"
                                + "处置须逐表判断能否删旧批（见 docs/ETL跨批搁浅-根治方案.md §4.4，"
                                + "stg_patient_info 的旧批可能是唯一来源，删了就真丢）",
                        mapping.stgTable(), sampled, dup, consumedBefore);
            }
        } catch (SQLException e) {
            // 【算不出来也要留下痕迹】静默跳过等于「没报 = 没问题」，
            // 而这里恰恰是最需要知道「检查没做成」的地方。
            log.warn("{} 跨批重复自检未执行（不影响本次抽取结论）：{}",
                    mapping.stgTable(), e.toString());
        }
    }

    /** 自检抽样条数上限。见 {@link #checkCrossBatchDuplication} 里「为什么用抽样」 */
    private static final int DUP_SAMPLE_LIMIT = 1000;

    /**
     * 跨批重复探测的 SQL。抽成包私有静态方法，<b>为的是让测试直接调它</b>——
     * 若测试里另抄一份 SQL，主代码写错了测试照样绿，那等于没守。
     *
     * <p>与 {@code reconcileDenominator}、{@code shardBatch} 同一惯例：
     * 判据逻辑独立成方法，测试钉住文本与语义。
     *
     * <p><b>三个条件缺一不可，各自对应一种失效形态：</b>
     * <ul>
     *   <li>{@code src_record_id = ?} —— 问的是「这一行的来源行号」，
     *       不是行数。见 {@link #checkCrossBatchDuplication} 里「为什么必须是存在性」。</li>
     *   <li>{@code load_batch > ?} —— 只看消费水位线<b>之后</b>。
     *       水位线那一批本身是消费者已读过的边界，算进去会让每次补搬都误报。</li>
     *   <li>{@code NOT (load_batch = ? OR load_batch LIKE ?)} —— 排除本批（含分片后缀）。
     *       不排除则本批每一行都匹配到自己，100% 误报。</li>
     * </ul>
     *
     * @param target 含库名的完整表名或表名
     */
    static String dupProbeSql(String target) {
        return "SELECT 1 FROM " + target
                + " WHERE src_record_id = ?"
                + "   AND load_batch > ?"
                + "   AND NOT (load_batch = ? OR load_batch LIKE ?)"
                + " LIMIT 1";
    }

    /**
     * 该 {@code src_record_id} 是否在「别的批次、且在消费水位线之后」也有一份。
     *
     * <p>SQL 见 {@link #dupProbeSql}。
     */
    private boolean existsInConsumedRange(Connection c, String target, String srcRecordId,
                                         String batch, String consumedBefore) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(dupProbeSql(target))) {
            ps.setString(1, srcRecordId);
            ps.setString(2, consumedBefore);
            ps.setString(3, batch);
            ps.setString(4, batch + "@s%");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private long countTargetAnyBatch(Connection c, String target, int shardIndex, String batch)
            throws SQLException {
        // 【排除本批是本方法的正确性前提，不是优化】
        // 若不排除：失败重跑时本批残留会被当成历史，起点取源表 MAX，
        // 紧接着本批被删，于是从表尾开抽、入仓 0 行，而对账按 scope 口径
        // 自洽给出「0 = 0 通过」。现场表现为「重跑成功了，但新数据一行没进来」。
        // 2026-11-26 实测：LIS 失败后表里留着本批 378,883 行，
        // 按作业单删水位线重跑就会踩中这个组合，84 万行会被清空且报成功。
        //
        // 分片：批号形如 `20261125@s1`，用前缀 + 精确后缀匹配，避免 @s1 误中 @s10
        // 不分片：整表任意一行即可
        StringBuilder where = new StringBuilder();
        java.util.List<String> params = new java.util.ArrayList<>();
        if (shardIndex >= 0) {
            where.append(" WHERE load_batch LIKE ?");
            params.add("%" + EtlWatermark.SHARD_SEP + shardIndex);
            where.append(" AND load_batch <> ?");
            params.add(batch);
        } else if (batch != null) {
            where.append(" WHERE load_batch <> ?");
            params.add(batch);
        }
        String base = "SELECT 1 FROM " + target + where;
        String sql = mysqlDialect
                ? base + " LIMIT 1"
                : "SELECT * FROM (" + base + ") WHERE ROWNUM <= 1";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(120);
            for (int i = 0; i < params.size(); i++) {
                ps.setString(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                // 只关心有无，不数总量
                return rs.next() ? 1 : 0;
            }
        }
    }

    /**
     * 范围外的行数——如实报告，但不进对账等式。
     *
     * <p><b>分片时不计算，返回 -1（未统计）。</b>分片时对账分母是「单片内行数」，
     * 若再算「全表 − 单片」，得到的差值既包含其它两片、又包含范围外的行，
     * 这个数字没有任何含义，报出来只会误导。
     *
     * <p>取不到时也返回 {@code -1} 而不是 0：0 会被读成「范围外没有行」，
     * 与「算不出来」完全相反。
     */
     private long countOutOfScope(Connection c, String source, String scope,
                             long scopedTotal, boolean sharded) {
     // 分片时不算：分母已是单片内行数，「全表 − 单片」既含其它两片又含范围外，
     // 这个数字没有任何含义，报出来只会误导。
     // 有 scope 时也不算：全表 COUNT 在 8,125 万行的表上实测要 71 秒并会掐断连接，
     // 而它本身只是背景信息，不值得为它冒断连风险。
     if (sharded || !scope.isEmpty()) {
        return -1;
     }
        try {
            long all = countSourceTotal(c, source);
            return Math.max(0, all - scopedTotal);
        } catch (SQLException e) {
            // 全表 COUNT 在 8,125 万行的表上可能超时。这不影响对账本身
            // （对账分母已是 scope 内行数），只是少了一个背景数字。
            log.warn("范围外行数统计失败（不影响对账）：{}", e.toString());
            return -1;
        }
    }

    /**
     * 清理本批已落库的行，用于幂等重跑。
     *
     * <p><b>必须分批删，不能一条 DELETE 删完。</b>
     * 实测：LIS 分片一次删 15 万行直接 {@code Socket timeout}，
     * 而删除失败意味着整个抽取连第一条 INSERT 都进不去——
     * 表现为抽取失败、残留行留在表里、下次重跑又撞唯一键。
     *
     * <p>不分批时的恶性循环：清理超时 → INSERT 撞 {@code uq_stg_lis_src}
     * （残留行的 {@code src_record_id} 相同）→ 再重跑仍在旧残留上失败。
     * 本轮就在这里连续踩了三次，表里攒下 15 万行无法清掉的脏数据。
     *
     * <p>每批 {@code DELETE ... LIMIT 20000}：单批远小于 A 院约 15 秒窗口，
     * 循环直到本次删除返回 0 行。DM 不支持 {@code DELETE ... LIMIT}，
     * 故用带 {@code ROWNUM} 的子查询形式。
     */
    private long deleteBatch(Connection c, String target, String batch) throws SQLException {
        long removed = 0;
        while (true) {
            String sql = mysqlDialect
                    ? "DELETE FROM " + target + " WHERE load_batch = ? LIMIT " + DELETE_CHUNK
                    : "DELETE FROM " + target + " WHERE id IN ("
                      + "SELECT id FROM " + target + " WHERE load_batch = ?"
                      + " AND ROWNUM <= " + DELETE_CHUNK + ")";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, batch);
                int n = ps.executeUpdate();
                removed += n;
                if (n < DELETE_CHUNK) {
                    return removed;
                }
            }
        }
    }

    /**
     * 分批插入。
     *
     * <p><b>关于「每批用新连接」——这里曾经写过一个错误结论，保留原因以免重犯。</b>
     * <p>
     * 早前观察到「同一连接连续跑多批会在中途被切断」，据此推断
     * 「限制在单条连接的总生命周期（网络/中间层行为，非配置项）」，
     * 于是改成每批结束就关连接。改完 crrt（81 万）过了，abs（153 万）仍然失败。
     * <p>
     * 后来用对照实验推翻了它：同一连接连跑 4 批、累计存活 53 秒，
     * <b>全部成功</b>；autocommit 0/1 两种事务模式也都不影响。
     * 真正的根因是 JDBC 的 {@code socketTimeout=15000}——
     * 它限制的是「服务端多久没发出任何字节」，而 {@code INSERT ... SELECT}
     * 在整批写完之前不返回任何字节，所以任何超过 15 秒的批都会被切断。
     * 这也解释了「调小批次能过、调大就断」的假象：批次越小越快，越不容易越过 15 秒。
     * 换用 {@code registry.getEtl()}（socketTimeout 放宽到 10 分钟）后，
     * abs 31 批、318 秒全量通过。
     * <p>
     * <b>保留「每批新连接」的做法</b>：它并非解决该问题所必需，但代价极小
     * （每批数十毫秒建连），且能让每批的事务边界清晰地跟着连接走，
     * 不必担心池化连接上残留的会话状态。注释里不再声称「必须」，
     * 以免后来人把它当成解决超时的手段而忽略真正的 socketTimeout。
     *
     * <p><b>分页用主键游标，不用 OFFSET。</b>千万行表上 {@code OFFSET} 越翻越慢
     * （每次都要扫过前面所有行），实测观测表 1,810 万行，翻到第 100 页就已经不可接受。
     * 游标推进要求源表主键单调——实测两院核心表均为自增主键，成立。
     * <p>
     * <b>游标必须用源侧 {@code id}，不能用 {@code src_record_id} 字符串做比较。</b>
     * 若写成 {@code MAX(CAST(src_record_id AS VARCHAR)) > lastId}，那是<b>字典序</b>：
     * {@code '999' > '1000'} 为真，于是会跳过大量行、甚至永远推进不到终点。
     * 这是一个不报错、只静默丢数据的错误，因此这里对源表 {@code id} 取 MAX
     * 并把比较放在源侧（源 id 的物理类型上），不在字符串上做。
     */
    private long insertInChunks(StgMapping mapping, String target,
                                String source, String batch, String effectiveScope,
                                String startAfter)
            throws SQLException {
        ChunkedInsert r = insertInChunksDetailed(mapping, target, source, batch, effectiveScope,
                startAfter);
        return r.loaded();
    }

    /**
     * 分批插入的结果。
     *
     * @param loaded          实际插入行数
     * @param scannedThroughId 本批扫描到的游标位置（已处理过的最大源 id）；
     *                         表为空时为 {@code null}
     */
    private record ChunkedInsert(long loaded, String scannedThroughId) {
    }

    /**
     * 分批插入的实现，额外返回游标位置。
     * <p>
     * <b>为什么要把游标位置带出去：</b>对账的分母必须是「本批<b>能读到</b>的行数」，
     * 而不是「对账那一刻源表有多少行」。源是活库，抽取期间还在写入——
     * 实测血气这一轮：抽取耗时 313 秒，源表从 1,537,153 涨到 1,537,183，
     * 那 30 行新数据的 id 全都大于游标终点，本批<b>永远读不到</b>。
     * 若分母仍取「插入后重算的总数」，这 30 行就会被记成「去向不明」，
     * 而它们既没有丢失、也没有被过滤——只是属于下一批。
     * <p>
     * 用游标位置给分母定界后，等式变成「游标范围内的行 = 入仓 + 过滤 + 隔离」，
     * 这是任何时刻都成立的恒等式，不再依赖「抽取瞬间源表不动」这个不成立的前提。
     */
    private ChunkedInsert insertInChunksDetailed(StgMapping mapping, String target,
                                                 String source, String batch, String effectiveScope,
                                                 String startAfter)
            throws SQLException {
        long total = 0;
        String lastId = null;
        // 【增量下界：初始游标从这里开始，而不是从 0】
        //
        // startAfter 是上次抽取停下的位置（表级水位线），本次只搬它之后的行。
        // 首次运行时它是「源表当前最大值」（历史视为已完成），因此也不会重搬。
        //
        // 【为什么是「> 而不是 >=」】水位线记录的是「已处理到的最后一行」，
        // 该行已经在库里了。用 >= 会把这一行再搬一次。
        // 对 id 类游标这不致命（唯一键会挡住），但对 check_time 类游标
        // 会重复搬入同秒的所有行——故统一用严格大于。
        String cursorStart = startAfter;
        // 批量按表可调：LIS 必须降到 5,000。
        // 实测该表 INSERT ... SELECT ... ORDER BY check_time LIMIT 50000 需 34.5 秒，
        // 而 A 院单语句窗口约 15 秒 → 每批都 Socket error。
        // 其余表用默认 50,000 一直正常（它们只在本库内搬，不跨源库 range 扫描）。
        // 再叠一层全局上限 etl.batch-size，让运维可在不改代码的前提下再往下压。
        int chunk = effectiveChunk(mapping);

        // FROM 部分：有 JOIN 时给主表起别名 s，否则列名直接裸写。
        // 起别名的原因：JOIN 子句里已有别名 p（上级表），主表列若不限定，
        // 两边同名的列（如 del_flag、id）会产生歧义错误。
        String fromClause = mapping.hasJoin()
                ? source + " s " + mapping.joinClause().replace("{srcDb}", sourceDb)
                : source;

        // JOIN 场景下所有源侧列都要限定为 s.：
        // 过滤条件里的 del_flag 两边都有，不限定会报「ambiguous column」。
        String filter = mapping.sourceFilter();
        if (mapping.hasJoin() && !filter.isEmpty()) {
            filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }

        // 隔离规则必须真的从 SELECT 里排除，否则那批行照旧会被插入。
        // 实测 advice 的 1 行 3025 年会因 TIMESTAMP 上界让整批 106 万行全部失败——
        // 声明了规则却不排除，等于规则白写。
        String exclusion = mapping.insertExclusion().replace("{srcDb}", sourceDb);
        if (!exclusion.isEmpty()) {
            filter = filter.isEmpty() ? exclusion : filter + " AND " + exclusion;
        }

        // 取数范围：与 sourceFilter 语义不同（见 StgMapping 的 @param scopeFilter）。
        // 它参与 INSERT 的 WHERE，但【不进对账的「过滤数」】——
        // 范围外的行不是被过滤掉的无效行，只是本次不取。
        // 分片时用本片的 scope（公共 scope + 本片条件），否则每片都会插入全部三项。
        String scope = effectiveScope;
        if (mapping.hasJoin() && !scope.isEmpty()) {
            scope = scope.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }
        if (!scope.isEmpty()) {
            filter = filter.isEmpty() ? "(" + scope + ")" : filter + " AND (" + scope + ")";
        }
        // 游标列：默认走 (create_time, id) 复合；LIS 用 check_time 单列。
        // 【为什么默认不再是裸 id】B 院达梦 13 张源表的 id 全是 VARCHAR(128)，
        // 同一列混着 19 位雪花 ID 与 32 位大写 UUID（观测表 9,641,428 + 31 行）。
        // 字典序 'F'(0x46) > '2'(0x32)，MAX(id) 停在 UUID 组，此后新雪花 ID
        // 比它小、永远取不到——「抽取部分失败」的完整机制。
        // 按 LENGTH(id), id 排也躲不开：19 位全排在 32 位之前，搬完后水位线
        // 同样落在 UUID 组。只有换成随时间单调的 create_time 才与 id 形态脱钩；
        // 带 id 是因为实测同一秒最多 80 行，单列时间做边界必然丢行。
        // 详细论证见 StgCursor 类注释。
        StgCursor cursor = StgCursor.of(mapping);
        String cursorPrefix = mapping.hasJoin() ? "s." : "";

        while (true) {
            StringBuilder where = new StringBuilder();
            if (!filter.isEmpty()) {
                where.append("(").append(filter).append(")");
            }
            // 推进位置：批内用 lastId，首批用增量起点 cursorStart。
            // 两者都是「已处理到的最后一行」，故统一用严格大于。
            String after = lastId != null ? lastId : cursorStart;
            String lower = cursor.lowerBound(cursorPrefix, after);
            if (!lower.isEmpty()) {
                if (where.length() > 0) {
                    where.append(" AND ");
                }
                where.append(lower);
            }
            String whereClause = where.length() > 0 ? " WHERE " + where : "";

            // 列表达式原样使用：JOIN 场景由 StgMappings 在映射里写全限定名（s.xxx / p.xxx）。
            // 不在代码里用正则给裸列名加前缀——那会误伤 CAST(...) 里的列、
            // 字符串常量、以及 p.simple_time 这类已限定的表达式。
            String select = resolveBatch(mapping.selectExpressionList(), batch);

            String orderBy = cursor.orderBy(cursorPrefix);
            String sql = mysqlDialect
                    ? "INSERT INTO " + target + " (" + mapping.insertColumnList() + ")"
                      + " SELECT " + select + " FROM " + fromClause + whereClause
                      + " ORDER BY " + orderBy + " LIMIT " + chunk
                    : "INSERT INTO " + target + " (" + mapping.insertColumnList() + ")"
                      + " SELECT * FROM ("
                      + "   SELECT " + select + " FROM " + fromClause + whereClause
                      + "   ORDER BY " + orderBy
                      + " ) WHERE ROWNUM <= " + chunk;

            // 每批独立连接 + 独立事务：见方法头上方的实测说明
            int n;
            String nextCursor;
            try (Connection c = researchProvider.get().getConnection()) {
                c.setAutoCommit(false);
                try {
                    try (Statement st = c.createStatement()) {
                        st.setQueryTimeout(600);
                        n = st.executeUpdate(sql);
                    }

                    // 游标推进：取【本批最后一行的游标】，而不是全表 MAX。
                    //
                    // 【这是一个真机才暴露的严重缺陷】原写法取的是
                    //   SELECT MAX(s.id) FROM 源表 WHERE 过滤条件
                    // 那是全表最大值。第一轮插入 id 最小的 10 万行后，游标直接跳到全表最大 id，
                    // 第二轮 WHERE id > 全表最大 → 空集 → 退出。
                    // 结果是：814,427 行的表只搬了 100,000 行，然后对账报「71 万行去向不明」。
                    // 若没有对账，这批数据会以「跑成功了」的姿态少掉 88%。
                    //
                    // 正确写法：在【同样的 WHERE + ORDER BY + LIMIT】下取本批最后一行的游标。
                    // 达梦必须三层嵌套（内层排序、中层 ROWNUM 截断、外层倒序取 1），
                    // 因为 ROWNUM 在 ORDER BY 之前赋值。实测观测表 964 万行/5 万一批，3.1 秒。
                    //
                    // 列清单必须与 WHERE 用同一个前缀：JOIN 场景下上级表也有
                    // create_time，裸列名会报「ambiguous column」。
                    String tailSql = cursor.tailSql(
                            "SELECT " + cursor.orderBy(cursorPrefix) + " FROM " + fromClause
                                    + whereClause,
                            chunk, mysqlDialect);

                    try (Statement st = c.createStatement()) {
                        st.setQueryTimeout(600);
                        try (ResultSet rs = st.executeQuery(tailSql)) {
                            nextCursor = rs.next() ? cursor.read(rs) : null;
                        }
                    }
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                }
            }

            total += n;
            log.debug("{} 已插入 {} 行（本批 {}）", mapping.stgTable(), total, n);

            // 【单批装完也必须带回游标】
            //
            // 原写法在 n < chunk 时直接 break，lastId 保持 null（首轮）——
            // 游标查询明明返回了 nextId，却没被采纳。
            // 全量模式要跑很多轮，最后一轮之前的赋值已经生效，缺陷被掩盖；
            // 增量模式几乎总是单批完成（每次只搬几行到几万行），
            // 于是 scannedTo 恒为 null：对账进「区间为空」分支报 src=0 → NG，
            // 水位线推进条件（scannedTo 非空）永不满足 → 增量失效。
            // 实测（探针）：loaded=3、STG 落库 3 行，scannedTo 却是 null。
            if (n < chunk) {
                if (nextCursor != null) {
                    lastId = nextCursor;
                }
                break;
            }
            if (nextCursor == null || nextCursor.equals(lastId)) {
                // 拿不到新游标却继续循环，会每轮重复插 DEFAULT_CHUNK 行直到写满磁盘
                throw new SQLException("游标未推进（" + mapping.stgTable()
                        + "，上一游标=" + lastId + "），中止以免死循环");
            }
            lastId = nextCursor;
        }
        return new ChunkedInsert(total, lastId);
    }

    /**
     * 替换映射里的占位符。
     * <p>
     * 两个占位符：{@code {batch}} 是批次号，{@code {srcDb}} 是源库名。
     * 后者的存在原因：{@link StgMappings} 里有些列需要标量子查询关联上级表
     * （如血气的 sample_time 要从 patient_abs_record 取），
     * 而子查询里的表名同样必须带源库前缀——抽取连接用的是目标库，
     * 裸表名会按目标库解析，那里根本没有源表。
     */
    private String resolveBatch(String expr, String batch) {
        return expr
                .replace(StgMappings.batchPlaceholder(), quote(batch))
                .replace("{srcDb}", sourceDb);
    }

    private static String quote(String v) {
        return "'" + v.replace("'", "''") + "'";
    }
}

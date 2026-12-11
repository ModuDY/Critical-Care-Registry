package com.ccr.core;

import com.ccr.config.DiagnosisProperties;
import com.ccr.etl.EtlWatermark;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * {@code fact_diagnosis} 装载（源 {@code stg_diagnosis}）。
 *
 * <p><b>与 {@link FactMedicationLoader} 的关系：</b>骨架照抄——游标分页、按批清理、
 * 逐块提交、对账、BatchRetention 那套已经吃过亏的地方与业务无关，重写只会引入差异。
 * 业务侧比用药简单一大截：<b>没有多表拼接</b>，只有「建档停留 → 住院」一次解析
 * 加两个主要诊断标志。
 *
 * <p><b>【本表最容易写错的五件事，写在最前面】</b>
 * <ol>
 *   <li><b>行粒度是住院，不是 ICU 停留。</b>归属单位是 {@code encounter_id}，
 *       {@code stay_id} 只是溯源。</li>
 *   <li><b>两个时间窗必须分清（最容易搞错的一处）。</b>
 *       <ul>
 *         <li>✗ ICU 停留窗 {@code [in_depart_time, out_depart_time]}：按它过滤只剩
 *             619 条停留（9.3%）。被切掉的是出院诊断、他科会诊、入院前门诊诊断——
 *             那是<b>真实诊断</b>，绝不能切。</li>
 *         <li>✓ 住院窗 {@code [admit_time, discharge_time + 1 天]}：按它过滤剩
 *             1,941 条停留（29.3%）。被切掉的是<b>上一次住院</b>的诊断
 *             （行级实测占 50.7%，见下方对账口径），
 *             必须切——否则会把「股骨粗隆间骨折」写成这次因脓毒症入院的主要诊断。</li>
 *       </ul>
 *       故本装载器<b>按住院窗过滤，不按停留窗过滤</b>。</li>
 *   <li><b>不要按 {@code in_hospital_no} 关联。</b>A 院这一列是病案号，跨住院不变，
 *       同一患者多次入院共用一个号，按它关联会把不同住院的诊断串到一起。</li>
 *   <li><b>读 {@code dim_stay} / {@code dim_encounter} 都不加 {@code del_flag='0'} 过滤。</b>
 *       逻辑删除的停留/住院仍然属于真实医疗事件；加了会把一批本来能归属的诊断
 *       变成另一种理由的过滤，数字对不上却看不出原因。</li>
 *   <li><b>{@code is_primary} 与 {@code is_primary_final} 不是一回事。</b>
 *       前者是「该行的类型在 {@code diagnosis.primary-type-priority} 列表内」（可能多条），
 *       后者是每次住院按四键挑出的唯一一条，且<b>只从会入表的候选里挑</b>。</li>
 * </ol>
 *
 * <p><b>对账口径：</b>源总数取 {@code stg_diagnosis} 本批行数。
 * <b>过滤（{@code filtered}）在本表约占五成，这是正常形态，不是缺陷</b>
 * ——源表把该患者历次住院的诊断全堆在一个 {@code patient_info.id} 下，
 * 按住院窗切开后，被过滤的自然是「上一次住院」「入院前门诊」「出院很久之后的迟录」。
 *
 * <p><b>【A 院实测，批号 20261109，全链路闭合】</b>
 * <pre>
 *   源 patient_info_diagnosis   69,974 行
 *   STG 入仓                    69,973 行（1 行隔离：diag_time = 4025-07-11，已在 STG 侧修）
 *   事实层对账                  69,973 = 33,332（入仓）+ 35,508（过滤）+ 1,133（隔离）
 *   过滤构成                    35,507 行「早于入院时间（历次住院档案）」
 *                              + 1 行「晚于出院后 1 天」
 *   过滤占比                    35,508 / 69,973 = 50.7%
 *   隔离 1,133                  源停留不在 dim_stay，涉及约 40 个 src_patient_id
 *   停留覆盖                    1,941 / 6,623 = 29.3%
 *   每次住院主要诊断条数        1 条 1,803 个住院 / 2 条 29 个
 * </pre>
 * <p><b>【单位必须写清：1,941 是「条停留」，1,832 是「个住院」】</b>
 * 有主要诊断的停留 <b>1,941 条</b>（{@code dim_stay} 行数）/ <b>1,832 个住院</b>
 * （{@code COUNT(DISTINCT encounter_id)}）。两者差 109，<b>差额不是数据丢失</b>，
 * 全部来自「一次住院可以有多次 ICU 停留」：{@code dim_stay} 里 6,354 个住院各有 1 次停留、
 * 118 个有 2 次、11 个有 3 次（6,354×1 + 118×2 + 11×3 = 6,623 条停留 / 6,483 个住院）；
 * 同一次住院的多次停留共享同一份出院诊断，故每条停留都算「有主要诊断」。
 * 这 109 条差额也解释了为什么「1,941」旁边会挨着「1,803 + 29 = 1,832」——
 * 后来的人一定会去减这两个数，所以这里先写清：<b>它不是一个差集，是两个粒度</b>。
 *
 * <p><b>引用覆盖率时必须写明「条停留」</b>：按住院计 1,832 / 6,483 = <b>28.3%</b>，
 * 按停留计 1,941 / 6,623 = <b>29.3%</b>。两个都对，但<b>分母不同不能混算，也不能换算</b>。
 * 同一个库里三个分母同时存在：住院 6,483 / 停留 6,623 / 患者约 6,279 ——
 * 任何一个标错单位，论文里就会变成一句不自洽的话。
 * 队列页的口径是「{@code 例} 只留给患者数，停留一律叫『条停留』」，本表跟随该口径。
 * <b>别把 59% 当成行级比例引用</b>：那是勘查脚本
 * {@code tools/dm-probe/DiagEncounterWindow.java} 在
 * <b>(停留, 主要诊断) 配对子集</b>上的比例（4,532 个配对里 2,670 条），
 * 行级比例是 50.7%。两个口径都对，但分母不同，混着写会被论文引用成错的数。
 *
 * <p>三条原因必须分开计数（上面的实测数字就来自这个分组）：
 * <ol>
 *   <li>{@code 诊断时间早于本次住院入院时间（属历次住院档案）} —— 35,507 行，绝对多数；</li>
 *   <li>{@code 诊断时间晚于出院后 1 天} —— 1 行，口子必须留着：出院诊断迟录确实会晚几个小时。
 *       <b>不要把它和 STG 侧那行 4025 年的脏时间混为一谈</b>：那一行在 STG 就被隔离了
 *       （{@code 39ea3c6} 把它写进 INSERT 的 {@code NOT(...)} 条件），从来没进
 *       {@code stg_diagnosis}，本装载器压根看不到它；这里的 1 行是另一条真实的迟录诊断。</li>
 *   <li>{@code 诊断时间为空，无法判断归属住院} —— 独立一档，不能并进「早于入院」，
 *       否则院方按原因修数据时会找错方向。</li>
 * </ol>
 * 隔离则是源数据缺陷（{@code src_patient_id} 失效、列超宽），属院方要修的问题。
 * 两者必须分开计数，混算会让源问题永远看不见。
 *
 * <p><b>【{@code filtered} 突然变成 0 要当故障查】**：本表 filtered 占五成是设计使然。
 * 某一天它掉到 0（或只有个位数），只可能是住院窗没生效——{@code dim_encounter}
 * 读空、窗被写成 {@link FactDiagnosisMapper.EncounterWindow#OPEN_ENDED}、
 * 或有人把过滤条件删了。<b>此时对账仍然平衡、界面也没有异常，只有这一个数字变了</b>，
 * 故对账报告里必须带这一项，且看到它掉到 0 时按故障查，不要当成「数据变干净了」。
 *
 * <p><b>主要诊断索引为什么不再只取『主要诊断』那批（2026-12 口径改造）：</b>
 * 改造前写死 {@code diag_type_name='主要诊断'}（A 院 4,613 行）。B 院那一取值
 * <b>0 行</b>，于是 winner 表恒空、{@code is_primary_final} 全 {@code '0'}，
 * 队列页「主要诊断」覆盖 0/148。现在候选集由
 * {@code diagnosis.primary-type-priority} 的两侧 IN 列表决定
 * （{@code diag_type_name IN (…) OR diag_type_code IN (…)}）：
 * A 院命中第 1 条、B 院命中 {@code code='2'} 起的一串，两家都成立且不必改代码。
 * <p>
 * 排除「初步诊断(code=6)」不是一个随手取舍：它占源表 49%、覆盖 2,697/2,735 个住院，
 * 一旦纳入且排在前面，winner 就退化成「入院第一印象」（实测临床合理率 27/104），
 * 而覆盖率会从 0 跳到 100%，<b>看不出任何异常</b>。排除它之后覆盖率不变。
 */
public class FactDiagnosisLoader {

    public static final String TASK_CODE = "etl_fact_diagnosis";

    /** 目标事实表名（清理旧批次时用，避免拼写漂移） */
    static final String FACT_TABLE = "fact_diagnosis";

    /** 源 STG 表名 */
    static final String STG_TABLE = "stg_diagnosis";

    /** 游标分页大小 */
    static final int CHUNK_SIZE = 5_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactMedicationLoader} */
    static final int DELETE_CHUNK = 20_000;

    /**
     * 写入列，顺序即占位符下标（1 起）。与 026 的列顺序逐列一致。
     *
     * <p>单独抽成常量而不是拼在 SQL 字符串里，是为了让
     * {@code FactDiagnosisMapperTest} 能<b>数一遍</b>：
     * 本项目出过「插一列不报错，之后每个值整体错一位」的事故，
     * 那种错误在库里表现为「诊断名跑到编码列里」，且不报任何错。
     */
    static final List<String> INSERT_COLUMNS = List.of(
            "encounter_id",      // 1
            "patient_id",        // 2
            "stay_id",           // 3
            "diag_code",         // 4
            "diag_name",         // 5
            "diag_type_name",    // 6
            "diag_type_code",    // 7
            "diag_kind_name",    // 8
            "diag_level",        // 9
            "diag_time",         // 10
            "is_primary",        // 11
            "is_primary_final",  // 12
            "src_status",        // 13
            "del_flag",          // 14
            "src_record_id",     // 15
            "load_batch",        // 16
            "create_time");      // 17

    private static final int MAX_REASON_KINDS = 20;

    /**
     * {@code is_primary_final} 的挑选顺序（<b>四键，2026-12 口径改造后</b>）：
     * {@code (type_rank ASC, diag_time DESC, src_sort_no ASC, src_record_id DESC)}。
     *
     * <p><b>【首位是新键 {@code type_rank}，这是一处有意的语义变更】</b>
     * 改造前 {@code diag_time DESC} 是最强键，意味着「一条 late 的补充诊断可以顶掉出院诊断」。
     * 改造后<b>类型优先于时间</b>：一次住院的「主要诊断」由它在病案首页的类别决定，
     * 不由「最后被录入」决定。实测这台库的影响：出院诊断成为 83.9% 住院的 winner
     * （2,294/2,735），而改造前若只放开类型、仍让时间做主，会把大量「补充诊断」
     * 挑成主诊断（补充诊断 4,497 行、覆盖 2,647 个住院，时间普遍晚于出院诊断）。
     * <p>
     * 原来的 {@code DESC} 之所以看着能用，是因为 A 院的候选集<b>只有</b>
     * 『主要诊断』这一类，同一类内比较时间才勉强合理。
     *
     * <p><b>【A 院行为不变的证明（不是断言）】** 设 A 院某次住院在改造前的候选集
     * {@code C_old = {行 | diag_type_name='主要诊断' ∧ 窗内 ∧ 停留可解析}}：
     * <ol>
     *   <li>{@code C_old ⊆ C_new}：默认配置第 1 条是 {@code name:"主要诊断"}，
     *       {@code rankOf} 对这些行返回 1（{@code > 0}），改造后 SQL 的成员判定
     *       正是 {@code rankOf > 0}，故 {@code C_old} 的每一行都在 {@code C_new} 里；</li>
     *   <li>{@code C_old} 内所有行的 {@code type_rank} 都等于 1：{@code rankOf} 返回
     *       <b>首个</b>命中的 rank，第 1 条就命中，不会再往下走 {@code code:"2"} 等条目；</li>
     *   <li>同 rank 内比较 = 三键比较：四键比较器在第 1 键相等时，余下三键与改造前的
     *       {@code FINAL_PRIMARY_ORDER} <b>逐位相同且顺序相同</b>；</li>
     *   <li>于是 {@code argmin_{C_new}(四键)} 若落在 {@code type_rank=1} 的行上，
     *       它就是原来的三键 winner；若落在 {@code type_rank>1} 的行上，
     *       说明 {@code C_old} 为空——与前提矛盾。∎</li>
     * </ol>
     *
     * <p><b>{@code diag_time} 为 NULL 排最后</b>（{@link Comparator#nullsLast}）：
     * 缺失时间不等于最新时间。若把 NULL 当最新，一条没有时间的补充诊断
     * 会顶掉有明确时间的出院诊断，而这正是「主要诊断」这一列最不能出的错。
     *
     * <p>{@code src_sort_no} 为 NULL 同样排最后（记在已知序号之后）：
     * 源侧没给序号的行不应优先于明确给了序号的行。
     *
     * <p>末位用 {@code src_record_id DESC} 是为了<b>确定</b>：
     * 前三键全相同时若不定序，每次装载可能挑出不同的行，
     * 同一份数据在两次运行之间结论会变，且看不出来。
     */
    static final Comparator<PrimaryCandidate> FINAL_PRIMARY_ORDER = Comparator
            .comparingInt(PrimaryCandidate::typeRank)
            .thenComparing(PrimaryCandidate::diagTime,
                    Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
            .thenComparing(PrimaryCandidate::sortNo,
                    Comparator.nullsLast(Comparator.<Integer>naturalOrder()))
            .thenComparing(PrimaryCandidate::srcRecordId,
                    Comparator.nullsLast(Comparator.<String>reverseOrder()));

    private static final Logger log = LoggerFactory.getLogger(FactDiagnosisLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;
    /** 类型优先级的<b>唯一</b>判定来源；与 {@link FactDiagnosisMapper} 同源 */
    private final DiagnosisProperties diagnosis;

    /**
     * @param researchProvider 科研库连接池
     * @param db               科研库名
     * @param mysqlDialect     是否 MySQL 方言
     * @param diagnosis        类型优先级配置。<b>必填</b>（构造期 {@code requireNonNull}）：
     *                         做成可选就意味着有一条路径会用「没有配置」的状态跑，
     *                         那正是 {@code is_primary} 全 {@code '0'} 的那个 bug 的形态。
     */
    public FactDiagnosisLoader(Supplier<DataSource> researchProvider, String db,
                               boolean mysqlDialect, DiagnosisProperties diagnosis) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        if (diagnosis == null) {
            throw new IllegalArgumentException("diagnosis（类型优先级配置）不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.mysqlDialect = mysqlDialect;
        this.diagnosis = diagnosis;
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                // 区间下界：> 已消费、<= 本批（见 ConsumeStart）
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                        List.of(STG_TABLE), db);
                long source = countSource(c, from, loadBatch);
                if (source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                // 前置校验必须早于删除旧事实：顺序反了会先毁掉上一批再报错
                Map<Long, FactDiagnosisMapper.StayRef> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_diagnosis 源批次非空，但 dim_stay 为空；"
                            + "没有停留就无法定位住院（encounter_id 是 NOT NULL）。"
                            + "请先完成 CORE 维表（etl_core_dims）");
                }
                // 住院窗同样必须早于删除：它是「哪些诊断算本次住院」的唯一依据。
                // 空表时每行都会退化成「两端不设界」（见 OPEN_ENDED），
                // 于是历次住院的诊断会被原样全收——那比装出空表更糟：
                // 对账完全平衡，界面上满满当当，内容却是错的
                Map<Long, FactDiagnosisMapper.EncounterWindow> windows = readEncounters(c);
                if (windows.isEmpty()) {
                    throw new SQLException("fact_diagnosis 源批次非空，但 dim_encounter 为空；"
                            + "没有住院时间窗就无法判定诊断是否属于本次住院"
                            + "（本表只存住院窗内的诊断），全部行都会按「两端不设界」原样入表。"
                            + "请先完成 CORE 维表（etl_core_dims）");
                }

                // 有停留、却没有住院时间窗的住院：这些住院的诊断将按「两端不设界」
                // 全量入表（见 FactDiagnosisMapper.map）。缺口必须可见，否则
                // 「filtered 掉到 0」这件事只会表现为一个数字变小，没人能定位原因
                warnMissingWindows(stays, windows);

                // 主要诊断索引：候选集由 diagnosis.primary-type-priority 决定
                // （name IN … OR code IN …），可全量进内存；
                // **不按本批过滤**，理由见 readFinalPrimary 的注释
                Map<Long, String> finalPrimary = readFinalPrimary(c, stays, windows, source);

                long deleted = deleteBatch(c, from, loadBatch);
                if (deleted > 0) {
                    log.info("fact_diagnosis 清理批次区间 ({}, {}] 的旧数据 {} 行",
                            from, loadBatch, deleted);
                }

                FactDiagnosisMapper mapper =
                        new FactDiagnosisMapper(stays, windows, finalPrimary, loadBatch,
                                diagnosis);
                Tally tally = new Tally();
                long cursor = 0;
                while (true) {
                    List<SourceRow> rows = readChunkFresh(cursor, from, loadBatch);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(mapper, finalPrimary, rows, tally);
                }
                if (tally.demoted > 0) {
                    // 这条 INFO 是「跨批次 final 标记已收敛」的唯一凭据：
                    // 增量批每跑一次都可能留下上一批的旧 winner，数字归零说明本次没有
                    log.info("fact_diagnosis 降级跨批次残留的 is_primary_final='1' 共 {} 行",
                            tally.demoted);
                }

                // 【有行入表却一行 final 都没有 —— 必须 ERROR，不能静默】
                //
                // 这一档在页面上的表现只是「主要诊断」列空着，与「本院没采到诊断」
                // 外观完全一致，对账还完全平衡（filtered + loaded + quarantined 照样相等）。
                // 2026-12 B 院现场就是这样：82,564 行入表、0 行 final，没人报上来，
                // 直到有人打开队列页发现覆盖率 0/148。装载期自己喊出来，是这个 bug 的
                // 唯一低成本修法 —— 覆盖率 0 要有人正好打开那一页、并且知道 0 不正常。
                if (finalPrimary.isEmpty() && tally.loaded > 0) {
                    log.error("fact_diagnosis 本批写入 {} 行，但一行 is_primary_final='1' 都没有："
                                    + "候选集为空。请核对 diagnosis.primary-type-priority —— "
                                    + "当前生效 {}。排查用两分法查询（候选 0 还是 final 0）："
                                    + "SELECT SUM(CASE WHEN is_primary='1' THEN 1 ELSE 0 END) AS candidate_rows,"
                                    + " SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS final_rows"
                                    + " FROM {}.fact_diagnosis WHERE del_flag='0'",
                            tally.loaded, diagnosis.describe(), db);
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_diagnosis 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error("fact_diagnosis {}", rec.describeImbalance());
                }

                // 【消费水位线只在对账平衡时推进】推进早了会把没搬完的批次
                // 永久标成已消费，正是本版要修的失效形态。
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_TABLE, loadBatch);
                } else {
                    log.warn("fact_diagnosis 对账未通过，消费水位线不推进（本批下次重新消费）");
                }

                // 【清理旧批次】三前提与理由详见 {@link BatchRetention}。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, FACT_TABLE, loadBatch, mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_diagnosis 对账未通过，保留旧批次不清理（重复会留在表中）");
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 外层是自动提交连接，不能 rollback；各批已在自己的事务里提交或回滚。
                // 失败后以同批号重跑即可（开头会清理本批全部行）。
                log.error("fact_diagnosis 装载失败，已落库批次需以同批号重跑（batch={}）: {}",
                        loadBatch, e.toString());
                throw e;
            }
        }
    }

    /**
     * 统计「被停留引用、却在 {@code dim_encounter} 里查不到」的住院，warn 一次。
     *
     * <p><b>为什么是「不设界 + 告警」而不是「过滤」：</b>缺行属于<b>维表缺口</b>
     * （{@code etl_core_dims} 没覆盖到这次住院），不是源侧诊断有问题。
     * 按「主动不收」处理会把一整次住院的真实诊断从表里抹掉，而原因会被记成
     * 「无窗可判」——没人会因此去修维表。可见 + 不丢数据，优于静默地少一半病人。
     *
     * <p><b>只 warn 一次、不逐行刷</b>：本表源行 69,974 条，若逐行告警会把日志刷满，
     * 其他真正的错误就被埋掉了。这里报两个数：缺窗的<b>住院数</b>（去重）
     * 与<b>受影响停留数</b>——前者说明维表缺几行，后者说明波及面多大。
     *
     * <p><b>A 院实测（批号 20261109）这条 warn 没有触发，K = 0</b>：36,641 条未入表的行里
     * 没有一条的原因是「住院无窗」，装载器侧独立 SQL 与日志两边都是 0。
     * 所以「该 warn 出现了」本身就是一个强信号：说明 {@code dim_encounter} 掉了覆盖，
     * 而不是「本来就这样」。
     *
     * <p>用 {@code KeySet} 判定而不是 {@code get() != null}：{@code windows} 里的值
     * 永不为 null（{@link #readEncounters} 每行都 new 一个，两侧时间可为 null），
     * 故只要 key 在就是有窗，哪怕窗是 {@code (null, null)} 也属于「有记录、两端不设界」，
     * 与「没有记录」是两件事，不能混算进缺口。
     */
    private static void warnMissingWindows(
            Map<Long, FactDiagnosisMapper.StayRef> stays,
            Map<Long, FactDiagnosisMapper.EncounterWindow> windows) {
        Set<Long> missingEncounters = new LinkedHashSet<>();
        long affectedStays = 0;
        for (FactDiagnosisMapper.StayRef stay : stays.values()) {
            if (!windows.containsKey(stay.encounterId())) {
                missingEncounters.add(stay.encounterId());
                affectedStays++;
            }
        }
        if (missingEncounters.isEmpty()) {
            return;
        }
        log.warn("dim_encounter 缺少 {} 个住院的时间窗（涉 {} 条停留）；"
                        + "这些住院的诊断按「两端不设界」全量入表、不按住院窗过滤，"
                        + "本表会因此混入历次住院的诊断。属维表缺口（etl_core_dims 未覆盖），"
                        + "不是源侧诊断问题，请核对 dim_encounter 覆盖",
                missingEncounters.size(), affectedStays);
    }

    /**
     * 读全部住院的时间窗（{@code dim_encounter}）。
     *
     * <p><b>【这是本表唯一的时间过滤依据】**：判「这条诊断属不属于本次住院」
     * 只能用它，不能用 {@code dim_stay} 的入出科时间。两者的差别见类注释，
     * 一句话概括：住院窗滤掉的是上一次住院的诊断（必须滤），
     * 停留窗滤掉的是出院诊断与门诊诊断（绝不能滤）。
     *
     * <p><b>【刻意不加 {@code del_flag = '0'}】**：理由与 {@link #readStays} 相同——
     * 一次被标删的住院仍然是真实发生过的住院。更实际的一点是：若某次住院被标删，
     * 而这里把它排除，那次住院的诊断会从「按住院窗判定」退化成
     * 「缺窗 → 两端不设界」，于是<b>历次住院的诊断会被原样全收</b>；
     * 对账里看到的只是原因变了（filtered 变小），没人会想到是维表标删引起的。
     * 标删是「本平台是否还认这行」，不是「这次住院有没有发生过」。
     *
     * <p>两侧时间可以为 NULL，表示该侧不设界（见
     * {@link FactDiagnosisMapper.EncounterWindow}）。
     */
    private Map<Long, FactDiagnosisMapper.EncounterWindow> readEncounters(Connection c)
            throws SQLException {
        Map<Long, FactDiagnosisMapper.EncounterWindow> windows = new LinkedHashMap<>();
        String sql = "SELECT e.id AS encounter_id, e.admit_time, e.discharge_time"
                + " FROM " + db + ".dim_encounter e";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                windows.put(rs.getLong("encounter_id"),
                        new FactDiagnosisMapper.EncounterWindow(
                                instant(rs, "admit_time"), instant(rs, "discharge_time")));
            }
        }
        return windows;
    }

    private long countSource(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        // 分母按区间算，与 readChunk 的取数范围一致；否则入仓数会大于分母，
        // 对账永远不平衡，消费水位线也就永远不推进。
        String sql = "SELECT COUNT(*) FROM " + db + "." + STG_TABLE
                + " WHERE load_batch > ? AND load_batch <= ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 读全部停留的「源停留键 → 代理键 + 住院归属」。
     *
     * <p><b>【刻意不加 {@code del_flag = '0'}】**：{@code dim_stay} 里的逻辑删除
     * 是针对「维表行是否失效」，不是「这次住院是否发生过」。一条被标删的停留
     * 仍然对应一次真实住院，排除它只会把本来能正确归属的诊断推进隔离。
     *
     * <p><b>不取停留时间**：本表的时间判定用<b>住院窗</b>（{@link #readEncounters}），
     * 不用停留的入出科时间。这里若顺手把 {@code in_depart_time} 读出来，
     * 下一个人就会拿它去过滤——而按停留窗过滤会切掉 90.7% 的真实诊断。
     * 故本方法只返回代理键，连时间字段都不查询。
     */
    private Map<Long, FactDiagnosisMapper.StayRef> readStays(Connection c)
            throws SQLException {
        Map<Long, FactDiagnosisMapper.StayRef> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id, s.src_stay_id"
                + " FROM " + db + ".dim_stay s";
        int duplicates = 0;

        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Long key = FactScoreMapper.parseStayKey(rs.getString("src_stay_id"));
                if (key == null) {
                    // src_stay_id 为空或非雪花形态：无法与源 patient_info.id 对上
                    continue;
                }
                FactDiagnosisMapper.StayRef ref = new FactDiagnosisMapper.StayRef(
                        rs.getLong("stay_id"), rs.getLong("patient_id"),
                        rs.getLong("encounter_id"));
                FactDiagnosisMapper.StayRef previous = stays.putIfAbsent(key, ref);
                if (previous != null && previous.encounterId() != ref.encounterId()) {
                    // dim_stay 上有 uq_dim_stay_src 唯一键，正常不该出现。
                    // 真出现了说明维表被绕过唯一键写入（或 DM 侧未建该唯一索引），
                    // 那时「取第一条」是任意选择，必须留痕，否则诊断会被静默挂到错误住院
                    duplicates++;
                }
            }
        }
        if (duplicates > 0) {
            log.warn("dim_stay 有 {} 个 src_stay_id 对应多个住院，"
                    + "diagnosis 取首次出现的停留（该情形不应存在，请核对 uq_dim_stay_src）",
                    duplicates);
        }
        return stays;
    }

    /**
     * 构建「每次住院的唯一主要诊断」索引。
     *
     * <p><b>候选集由 {@code diagnosis.primary-type-priority} 决定</b>，判定式是
     * {@code (diag_type_name IN (names…) OR diag_type_code IN (codes…))}，
     * 两个 IN 列表与 {@code rankOf} <b>同源</b>（都来自同一份配置类）。
     * 改造前这里是写死的 {@code diag_type_name = '主要诊断'}：A 院 4,613 行能跑通，
     * B 院那台库该取值 <b>0 行</b>，于是 winner 表恒空、{@code is_primary_final} 全 {@code '0'}。
     *
     * <p><b>为什么两个条件用 OR 而不是各发一条 SQL：</b>「按 name 配」与「按 code 配」
     * 是同一条规则的两种写法（{@code TypeRule} 二选一已由配置校验保证），
     * 分两条 SQL 读再合并，会让「同一个 encounter 的候选分两次进内存」，
     * 一旦两批之间源表有增删，两次读到的集合就不一致——而这个不一致只表现为
     * 「winner 偶尔不同」，没有任何信号。
     *
     * <p><b>【刻意不加 {@code load_batch = ?}，这一条与其它装载步骤相反，必须留住】**：
     * {@code is_primary_final} 的语义是「<b>这次住院</b>的最终主要诊断」，
     * 它是<b>住院级派生属性</b>，不属于任何一批。STG 是增量<b>累积</b>的
     * （水位线只限制抽取范围，不删旧行），故全表候选都在库里，
     * 一次读完就得到全局唯一 winner。
     *
     * <p>若贪方便按本批过滤，会出两个错，且都不报错：
     * <ol>
     *   <li>本批没有某次住院的候选类型时，该住院的行全是 {@code '0'}，
     *       而上一批写的 winner 行还在表里——页面上「主要诊断」看似正常，
     *       但「本批新增的诊断行里没有 final」这个事实无从判断；</li>
     *   <li>【更严重】本批新增一条 rank 更高（或同 rank 但 {@code diag_time} 更新）的候选时，
     *       本批的行会被选成 winner，而上一批写入事实表的、priority 更低的
     *       winner 仍是 {@code '1'}（主键只含业务键，REPLACE 只覆盖同键行，
     *       不会碰上一批那一行）→ <b>一次住院出现两行 {@code '1'}</b>。
     *       队列页取主要诊断是 {@code MAX(diag_name)}，此时命中哪一条取决于是
     *       字典序，也就是随机。</li>
     * </ol>
     * 故 winner 必须按全表挑；本批行的 flag 由它决定，命中不了 winner 就是 {@code '0'}。
     * 残余的跨批次旧 {@code '1'} 由 {@link #demoteStaleFinal} 在每块写入后清掉，
     * 二者合起来才满足 026 表头承诺的「每次住院至多一行」。
     *
     * <p><b>{@code result} 为 encounter_id → winner 的 {@code src_record_id}：</b>
     * 用 encounter 做键而不是只用一个 Set，是为了在同一条源记录被重复挂到
     * 不同住院时仍能按住院各判一次，而不是两边都判成 winner。
     *
     * <p>解析不到停留的候选直接跳过：那行本身会在映射阶段被判隔离并计入对账，
     * 让它参与竞争只会把 winner 挪到一条进不了事实表的记录上。
     *
     * <p><b>【候选为空且源行 &gt; 0 时必须 ERROR，不能 INFO】** 改造前这里是一行 INFO
     * （「主要诊断候选 N 行，覆盖 M 次住院」），N=0 时照样 INFO，混在几百行日志里没人看。
     * 现在改成 ERROR 并点名配置键：<b>下一个院换第三套命名时，这条 ERROR 是唯一
     * 会主动喊出来的东西。</b>
     *
     * @param source 本批源行数，仅用于「0 候选但源非空」的判据
     */
    private Map<Long, String> readFinalPrimary(
            Connection c, Map<Long, FactDiagnosisMapper.StayRef> stays,
            Map<Long, FactDiagnosisMapper.EncounterWindow> windows, long source)
            throws SQLException {
        List<PrimaryCandidate> candidates = new ArrayList<>();
        List<String> names = diagnosis.configuredNames();
        List<String> codes = diagnosis.configuredCodes();

        // 【两个 IN 列表都必须有值】否则 SQL 会变成 `name IN ()` 之类的语法错误。
        // 正常情况下 validate() 在启动期已拒绝这种配置；这里留一条兜底，
        // 因为「启动自检被跳过」（skip-db-checks）的路径仍然会走到本方法。
        if (names.isEmpty() && codes.isEmpty()) {
            log.error("diagnosis.primary-type-priority 的 name 与 code 都为空，"
                    + "无法构造候选 SQL（IN 列表为空）。已跳过 winner 挑选，"
                    + "本次装载的全部行 is_primary_final 均为 '0'");
            return new LinkedHashMap<>();
        }

        List<String> where = new ArrayList<>();
        if (!names.isEmpty()) {
            where.add("diag_type_name IN (" + placeholders(names.size()) + ")");
        }
        if (!codes.isEmpty()) {
            // code 比较忽略大小写（实测存在 'A'），与 rankOf 的口径一致。
            // 用 UPPER 而不是 LOWER：'A' 这种单字母编码在两院的存储形态都是大写，
            // UPPER 在两院都不改变其值，而 LOWER 会把 A 院存的大写字母翻成小写。
            where.add("UPPER(diag_type_code) IN (" + placeholders(codes.size()) + ")");
        }
        String sql = "SELECT src_patient_id, src_record_id, diag_time, src_sort_no,"
                + " diag_type_name, diag_type_code"
                + " FROM " + db + "." + STG_TABLE
                + " WHERE (" + String.join(" OR ", where) + ")";

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int index = 1;
            for (String name : names) {
                ps.setString(index++, name);
            }
            for (String code : codes) {
                ps.setString(index++, code.toUpperCase());
            }
            ps.setFetchSize(CHUNK_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String srcRecordId = trim(rs.getString("src_record_id"));
                    if (srcRecordId == null || srcRecordId.isEmpty()) {
                        // 无主键的行无法成为 winner，也进不了事实表（映射阶段隔离）
                        continue;
                    }
                    Long stayKey = FactScoreMapper.parseStayKey(rs.getString("src_patient_id"));
                    if (stayKey == null) {
                        continue;
                    }
                    FactDiagnosisMapper.StayRef stay = stays.get(stayKey);
                    if (stay == null) {
                        continue;
                    }
                    Instant diagTime = instant(rs, "diag_time");
                    // 【这条限制守的是「候选集合必须与入表集合一致」——必须先过住院窗再竞争】
                    //
                    // winner 只能是「会真正入表」的那一行。把窗外候选算进来，候选集合里
                    // 就混进了两类最终不入表的行：晚于出院 +1 天的迟录诊断，以及映射阶段
                    // 会被列宽隔离的行。它们的 diag_time 只要更晚就会被选中，
                    // 而那行本身不入表 —— 该住院一条 is_primary_final='1' 都没有，
                    // 窗内那条真正该当 final 的被打成 '0'。
                    //
                    // 【影响规模：不可复算，故此处不写数字】
                    // 本节曾写「1,836 个有主要诊断的住院里有 4 个会挑到不入表的行」。
                    // 其中 1,836 是反事实数（只有去掉这条限制才会出现的住院数），
                    // 4 是推导值；两者都不在任何一次落盘输出里，无法由实测基数
                    // 6,623 / 6,483 / 1,941 / 1,832 加减复算。
                    // 一个不可复算的数写进注释比不写更糟：它看起来像实测，后来的人会引用它、
                    // 甚至拿它去估「这个坑值不值得修」。所以这里只留机制，不留量级。
                    //
                    // 【但「量级未知」不等于「可以靠巡检兜底」】这一档即便影响面很小，
                    // 页面上的表现也只是受影响的住院「主要诊断」列空着 ——
                    // 与「本院没采到」外观完全一致，没有任何人会把它报上来。
                    // 所以它必须是代码里的前置条件，而不是事后对账能发现的问题。
                    //
                    // 无窗的住院按「两端不设界」处理，与 Mapper 同一口径
                    // （缺 window 行是维表缺口，不是源侧诊断有问题）。
                    FactDiagnosisMapper.EncounterWindow window = windows.getOrDefault(
                            stay.encounterId(), FactDiagnosisMapper.EncounterWindow.OPEN_ENDED);
                    if (!window.contains(diagTime)) {
                        continue;
                    }
                    String diagTypeName = trim(rs.getString("diag_type_name"));
                    String diagTypeCode = trim(rs.getString("diag_type_code"));
                    int typeRank = diagnosis.rankOf(diagTypeName, diagTypeCode);
                    if (typeRank == DiagnosisProperties.UNRANKED) {
                        // SQL 用 IN 列表筛过一道，理论上不会再出现；真出现说明
                        // SQL 与 rankOf 的口径已分叉（例如 SQL 用 LOWER 而 rankOf 用
                        // equalsIgnoreCase 是等价的，但有人把 SQL 改成别的匹配方式就会分叉）。
                        // 这类行若进了候选集，winner 可能落在一条 is_primary='0' 的行上。
                        continue;
                    }
                    candidates.add(new PrimaryCandidate(stay.encounterId(), srcRecordId,
                            diagTime, nullableInt(rs, "src_sort_no"), typeRank));
                }
            }
        }

        if (candidates.isEmpty() && source > 0) {
            // 【ERROR 而非 INFO】见方法注释：0 候选是「口径配错」，与「源侧没数据」不同形。
            log.error("fact_diagnosis 主要诊断候选 0 行（本批源 {} 行）："
                            + "diagnosis.primary-type-priority 一条都没命中。"
                            + "当前生效 {}。请核对配置的类型 name/code 是否与源表实际取值一致"
                            + "（源表取值域可用：SELECT diag_type_code, diag_type_name, COUNT(*) "
                            + "FROM {}.{} GROUP BY 1,2 ORDER BY 3 DESC）",
                    source, diagnosis.describe(), db, STG_TABLE);
            return new LinkedHashMap<>();
        }

        Map<Long, String> finalPrimary = pickFinalPrimary(candidates);
        log.info("fact_diagnosis 主要诊断候选 {} 行，覆盖 {} 次住院", candidates.size(),
                finalPrimary.size());
        logRankHits(candidates);
        return finalPrimary;
    }

    /**
     * 打印「各 rank 命中住院数 top5」，供现场核对配置是否按预期生效。
     *
     * <p><b>为什么必须打这一行</b>：判据 4 要求 winner 的类型分布与配置<b>逐项</b>一致
     * （首行必须是 {@code code=2} 出院诊断 2,294 个住院、{@code code=6} 初步诊断必须缺席）。
     * 而那条判据要在升级作业单里手工跑 SQL 才看得到；现场装完第一眼能看到的是日志。
     * 有这一行，运维不必连库就能判断「配的类型到底有没有生效、有没有把初诊混进来」。
     *
     * <p>只打 top5：rank 有 17 个，全打会把日志刷长；而「有没有生效」只需看前几行。
     * 计数口径是<b>住院数</b>（去重 encounter），不是候选行数——
     * 后者受「每次住院多少条诊断」影响（出院诊断平均 9.6 条/住院），看着涨落很大。
     */
    private void logRankHits(List<PrimaryCandidate> candidates) {
        if (candidates.isEmpty()) {
            return;
        }
        Map<Integer, java.util.Set<Long>> encountersByRank = new LinkedHashMap<>();
        for (PrimaryCandidate candidate : candidates) {
            encountersByRank
                    .computeIfAbsent(candidate.typeRank(), k -> new LinkedHashSet<>())
                    .add(candidate.encounterId());
        }
        List<Map.Entry<Integer, java.util.Set<Long>>> ranked = new ArrayList<>(
                encountersByRank.entrySet());
        ranked.sort((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()));
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(5, ranked.size()); i++) {
            Map.Entry<Integer, java.util.Set<Long>> entry = ranked.get(i);
            parts.add(diagnosis.labelOf(entry.getKey()) + "=" + entry.getValue().size());
        }
        log.info("fact_diagnosis 各 rank 命中住院数 top{}：{}", parts.size(), String.join(" ", parts));
    }

    /**
     * 每次住院挑出唯一一条主要诊断。纯函数，可脱离数据库单测。
     *
     * <p>比较用的是 {@link #FINAL_PRIMARY_ORDER}（四键，{@code type_rank} 在首位）。
     * 候选的 {@code typeRank} 必须由 {@link DiagnosisProperties#rankOf} 求得，
     * 与 {@code is_primary} 的判定同源——否则 winner 可能落在一条
     * {@code is_primary='0'} 的行上（{@code is_primary_final ⊄ is_primary}）。
     *
     * @param candidates 已解析到住院、已过住院窗、且 {@code rankOf > 0} 的候选
     * @return encounter_id → winner 的 {@code src_record_id}
     */
    static Map<Long, String> pickFinalPrimary(Iterable<PrimaryCandidate> candidates) {
        Map<Long, PrimaryCandidate> winners = new LinkedHashMap<>();
        for (PrimaryCandidate candidate : candidates) {
            winners.merge(candidate.encounterId(), candidate,
                    (a, b) -> FINAL_PRIMARY_ORDER.compare(a, b) <= 0 ? a : b);
        }
        Map<Long, String> out = new LinkedHashMap<>();
        winners.forEach((encounterId, winner) -> out.put(encounterId, winner.srcRecordId()));
        return out;
    }

    /**
     * 清掉本批旧行。
     *
     * <p><b>必须每批提交、且与外层统计连接串行</b>：实测同类表
     * （{@code fact_input}）因清理与插入并发在同一索引区间上而死锁。
     * 这里同样在<b>外层连接上串行执行完</b>全部清理（每批自动提交、不留事务），
     * 之后才用新连接插入，从结构上消除这类死锁。
     *
     * <p>DM 没有 {@code DELETE ... LIMIT}，用 {@code AND ROWNUM <= n} 等价的限流；
     * 本表没有自增 {@code id} 列，故不能照抄 {@code BatchRetention} 的
     * {@code WHERE id IN (SELECT ...)} 写法。
     */
    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与读取范围严格对齐（只删本次要重写的那段，不动已消费的历史）
        String sql = mysqlDialect
                ? "DELETE FROM " + db + "." + FACT_TABLE
                  + " WHERE load_batch > ? AND load_batch <= ? LIMIT "
                  + DELETE_CHUNK
                : "DELETE FROM " + db + "." + FACT_TABLE
                  + " WHERE load_batch > ? AND load_batch <= ?"
                  + " AND ROWNUM <= " + DELETE_CHUNK;
        while (true) {
            int n;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, fromBatch);
                ps.setString(2, loadBatch);
                n = ps.executeUpdate();
            }
            total += n;
            if (n < DELETE_CHUNK) {
                break;
            }
        }
        return total;
    }

    /** 用新连接读一批，避免单连接跨批存活 */
    private List<SourceRow> readChunkFresh(long cursor, String fromBatch, String loadBatch)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            return readChunk(c, fromBatch, loadBatch, cursor);
        }
    }

    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor) throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, diag_code, diag_name,"
                + " diag_type_name, diag_type_code, diag_kind_name, diag_level, diag_time,"
                + " src_status"
                + " FROM " + db + "." + STG_TABLE
                // 区间取数：> 已消费、<= 本批（见 ConsumeStart）
                + " WHERE load_batch > ? AND load_batch <= ? AND id > ? ORDER BY id";
        // 分页必须区分方言：DM8 不支持 LIMIT
        String sql = mysqlDialect
                ? select + " LIMIT " + CHUNK_SIZE
                : "SELECT * FROM (" + select + ") WHERE ROWNUM <= " + CHUNK_SIZE;

        List<SourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            ps.setLong(3, cursor);
            ps.setFetchSize(CHUNK_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new SourceRow(rs.getLong("id"), rs.getString("src_record_id"),
                            rs.getString("src_patient_id"), rs.getString("diag_code"),
                            rs.getString("diag_name"), rs.getString("diag_type_name"),
                            rs.getString("diag_type_code"), rs.getString("diag_kind_name"),
                            rs.getString("diag_level"), instant(rs, "diag_time"),
                            rs.getString("src_status")));
                }
            }
        }
        return rows;
    }

    /** 用新连接写一批；块内一个事务，失败整块回滚后以同批号重跑 */
    private void insertChunkFresh(FactDiagnosisMapper mapper, Map<Long, String> finalPrimary,
                                 List<SourceRow> rows, Tally tally) throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                insertChunk(c, mapper, finalPrimary, rows, tally);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                // 回滚不能覆盖主因（连接断掉时回滚也会失败），详见 SafeRollback
                SafeRollback.attempt(c, e);
                throw e;
            }
        }
    }

    /**
     * 写入一块。
     *
     * <p><b>【DELETE+INSERT 而不是 REPLACE INTO】</b>主键只含业务键
     * （{@code (encounter_id, src_record_id)}），同业务键重复写入会撞主键。
     * 幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，但达梦不支持该语法
     * （B 院生产实测解析报错），仓库既有约定（dialect/common/replace_row.sql）
     * 正是「DM 用 DELETE+INSERT」。故在同一事务内先按业务键删本块命中的旧行、
     * 再整块插入：同键存在即覆盖、不存在即普通插入；全部列显式给值，不会抹成 NULL。
     *
     * <p><b>【事务边界】</b>DELETE 与 INSERT 在同一连接、同一事务里
     * （见 {@code insertChunkFresh}），要么一起提交、要么一起回滚，
     * 不会出现「删了没插」的中间态。
     *
     * <p><b>【块内同键去重，后者为准】</b>REPLACE 对块内重复业务键是
     * 「后写覆盖先写」，纯 INSERT 会撞主键；故按业务键去重
     * （LinkedHashMap 保序、同键留最后一条）。对账口径不变：
     * 每个 ACCEPTED 源行仍各计一次 loaded。
     *
     * <p><b>【列必须与占位符逐个数对齐】</b>本项目出过「插一列不报错，
     * 之后每个值整体错一位」的事故，故此处下标写在 {@link #bind} 里，
     * 列清单由 {@link #INSERT_COLUMNS} 单一来源生成，
     * 并由单测核对「列数 = 问号数 = 026 的列数」。
     *
     * <p>写完立即调 {@link #demoteStaleFinal}：{@code is_primary_final} 是住院级
     * 派生属性，跨批次遗留的 {@code '1'} 必须在同一事务里降级，否则一次住院会有两行。
     */
    private void insertChunk(Connection c, FactDiagnosisMapper mapper,
                             Map<Long, String> finalPrimary, List<SourceRow> rows, Tally tally)
            throws SQLException {
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < INSERT_COLUMNS.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append('?');
        }
        String deleteSql = "DELETE FROM " + db + "." + FACT_TABLE
                + " WHERE encounter_id = ? AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + "." + FACT_TABLE
                + " (" + String.join(", ", INSERT_COLUMNS) + ")"
                + " VALUES (" + placeholders + ")";
        Instant loadedAt = Instant.now();
        // 本块落库行涉及的住院：只有这些住院的 final 标记需要复查
        Set<Long> touchedEncounters = new LinkedHashSet<>();

        Map<BusinessKey, FactDiagnosisMapper.FactRow> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            FactDiagnosisMapper.Outcome outcome = mapper.map(source.toStgRow(), loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactDiagnosisMapper.FactRow fact = outcome.fact();
                    accepted.put(new BusinessKey(fact.encounterId(), fact.srcRecordId()), fact);
                    tally.loaded++;
                    touchedEncounters.add(fact.encounterId());
                }
                case FILTERED -> {
                    // 主动不收：诊断时间为空，或不在住院窗内（上一次住院 / 出院后迟录）。
                    // 本表 filtered 占五成（A 院实测 35,508/69,973 = 50.7%），
                    // 是正常形态（见类注释）；
                    // 三条原因是固定文案、由 Tally 分组计数，
                    // 所以对账里能看出到底丢在哪一段，而不是一个笼统的「过滤」。
                    tally.filtered++;
                    tally.note("过滤", outcome.reason());
                }
                case QUARANTINED -> {
                    tally.quarantined++;
                    tally.note("隔离", outcome.reason());
                }
            }
        }
        if (!accepted.isEmpty()) {
            // 先删（按业务键）后插，两步同事务提交，见本方法头注释
            try (PreparedStatement del = c.prepareStatement(deleteSql)) {
                for (BusinessKey key : accepted.keySet()) {
                    del.setLong(1, key.encounterId());
                    del.setString(2, key.srcRecordId());
                    del.addBatch();
                }
                del.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement(insertSql)) {
                for (FactDiagnosisMapper.FactRow row : accepted.values()) {
                    bind(ps, row);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        tally.demoted += demoteStaleFinal(c, finalPrimary, touchedEncounters);
    }

    /** {@code fact_diagnosis} 的业务键（= 表主键，026 建表即只含业务键）。 */
    private record BusinessKey(long encounterId, String srcRecordId) {
    }

    /**
     * 把「本块涉及的住院」里那些<b>不是当前 winner</b> 却仍是 {@code '1'} 的行降级为 {@code '0'}。
     *
     * <p><b>【为什么必须有这一步】</b>{@code is_primary_final} 是<b>住院级</b>派生属性
     * （026 表头承诺「每次住院至多一行」），而事实表是跨批次累积的：
     * <pre>
     *   第 1 天  住院 E 的主要诊断只有 D1(D1 是 winner) → fact 里 D1.is_primary_final='1'
     *   第 2 天  源侧补录 D2，且 D2 的 diag_time 更新           → D2 成为 winner
     *            本批写入 D2('1')，但 D1 那一行属于上一批，
     *            主键 (encounter_id, src_record_id) 不同、按业务键的 DELETE 不会碰它
     *            → 住院 E 出现两行 '1'
     * </pre>
     * 后果不是报错，而是队列页取主要诊断时（{@code MAX(diag_name)} /
     * {@code ORDER BY ... LIMIT 1}）随机命中其一——两个都是真实诊断，
     * 所以谁看都不会觉得可疑。降级语句只碰「本块涉及的住院」，
     * 且带 {@code is_primary_final='1'} 条件，走
     * {@code idx_fact_diagnosis_primary (encounter_id, is_primary_final)} 的定值定位，
     * 每块至多「块内行数」条，代价可忽略。
     *
     * <p>不改 {@code load_batch}：这一行的来源批次是<b>历史事实</b>，
     * 它确实由那一批写入；改它会让「这行是哪个批次写的」这条追溯线索失真。
     *
     * @return 实际降级的行数（用于 INFO 日志，不进入对账——它不是源行）
     */
    private long demoteStaleFinal(Connection c, Map<Long, String> finalPrimary,
                                  Set<Long> touchedEncounters) throws SQLException {
        if (touchedEncounters.isEmpty() || finalPrimary.isEmpty()) {
            return 0;
        }
        List<Long> targets = new ArrayList<>();
        for (Long encounterId : touchedEncounters) {
            if (finalPrimary.containsKey(encounterId)) {
                targets.add(encounterId);
            }
        }
        if (targets.isEmpty()) {
            // 本块涉及的住院在本表里一条主要诊断都没有 → 无从判断谁是 final，
            // 保持原样比"猜一个"安全
            return 0;
        }
        String sql = "UPDATE " + db + "." + FACT_TABLE
                + " SET is_primary_final = '" + FactDiagnosisMapper.FLAG_NO + "'"
                + " WHERE encounter_id = ?"
                + " AND is_primary_final = '" + FactDiagnosisMapper.FLAG_YES + "'"
                + " AND src_record_id <> ?";
        long demoted = 0;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (Long encounterId : targets) {
                ps.setLong(1, encounterId);
                ps.setString(2, finalPrimary.get(encounterId));
                ps.addBatch();
            }
            for (int n : ps.executeBatch()) {
                if (n > 0) {
                    demoted += n;
                }
            }
        }
        return demoted;
    }

    /**
     * 绑定一行。下标与 {@link #INSERT_COLUMNS} 一一对应：
     * <pre>
     *   1 encounter_id      2 patient_id        3 stay_id（可空）
     *   4 diag_code         5 diag_name         6 diag_type_name
     *   7 diag_type_code    8 diag_kind_name    9 diag_level
     *  10 diag_time（可空） 11 is_primary       12 is_primary_final
     *  13 src_status       14 del_flag         15 src_record_id
     *  16 load_batch       17 create_time
     * </pre>
     */
    private static void bind(PreparedStatement ps, FactDiagnosisMapper.FactRow row)
            throws SQLException {
        ps.setLong(1, row.encounterId());
        ps.setLong(2, row.patientId());
        // stay_id 允许 NULL：本表只在解析到停留时才会入仓（解析不到即隔离），
        // 故正常恒有值；仍按可空绑定，避免将来放宽归属规则时静默写 0
        if (row.stayId() == null) {
            ps.setNull(3, Types.BIGINT);
        } else {
            ps.setLong(3, row.stayId());
        }
        ps.setString(4, row.diagCode());
        ps.setString(5, row.diagName());
        ps.setString(6, row.diagTypeName());
        ps.setString(7, row.diagTypeCode());
        ps.setString(8, row.diagKindName());
        ps.setString(9, row.diagLevel());
        if (row.diagTime() == null) {
            ps.setNull(10, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(10, Timestamp.from(row.diagTime()));
        }
        ps.setString(11, row.isPrimary());
        ps.setString(12, row.isPrimaryFinal());
        ps.setString(13, row.srcStatus());
        ps.setString(14, row.delFlag());
        ps.setString(15, row.srcRecordId());
        ps.setString(16, row.loadBatch());
        if (row.createTime() == null) {
            ps.setNull(17, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(17, Timestamp.from(row.createTime()));
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    /**
     * 生成 {@code n} 个逗号分隔的问号，用于拼 {@code IN (?, ?, …)}。
     *
     * <p>占位符个数必须由列表长度生成，不能手写：手写串与列表是两个来源，
     * 改一处忘另一处就是「绑定下标整体错一位」——本项目出过同类事故
     * （见 {@link #INSERT_COLUMNS} 的注释）。
     */
    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        return sb.toString();
    }

    /**
     * {@code is_primary_final} 的候选：一条<b>类型在优先级列表内</b>的源行。
     *
     * <p><b>【为什么保留 4 参构造】** {@code FactDiagnosisMapperTest} 有 9 处既有调用点
     * 只关心「三键 tie-breaker」的行为（{@code diag_time DESC} / {@code sort_no ASC} /
     * {@code record_id DESC}），与类型优先级无关。让它们全改一遍只会把不相关的改动
     * 混进口径改造的 diff。4 参构造把 {@code typeRank} 记为
     * {@link DiagnosisProperties#UNRANKED}，于是所有候选同 rank，
     * 四键行为退化为原来的三键行为——<b>一字不变</b>。
     *
     * <p>⚠ 生产路径<b>只用 5 参构造</b>（{@code readFinalPrimary} 带 rank）。
     * 4 参构造出现在生产代码里就说明有人漏了 {@code rankOf}，
     * 那会让「类型优先于时间」这条新口径失效而不报错。
     *
     * @param encounterId 已解析出的住院代理键
     * @param srcRecordId 源主键，作为排序末位与 winner 标识
     * @param diagTime    诊断时间；可空（空值排序时视为最旧）
     * @param sortNo      源 {@code sort_no}；可空
     * @param typeRank    类型优先级（1 起，越小越优先）；{@link DiagnosisProperties#UNRANKED}
     *                    表示「不参与竞争」——但候选集里不该出现这种行
     */
    record PrimaryCandidate(long encounterId, String srcRecordId, Instant diagTime,
                            Integer sortNo, int typeRank) {

        /** 兼容构造：同 rank（{@code UNRANKED}），用于只验证三键 tie-breaker 的既有用例 */
        PrimaryCandidate(long encounterId, String srcRecordId, Instant diagTime, Integer sortNo) {
            this(encounterId, srcRecordId, diagTime, sortNo, DiagnosisProperties.UNRANKED);
        }
    }

    /** 一行 STG 诊断（带上自增 id 供游标分页） */
    private record SourceRow(long id, String srcRecordId, String srcPatientId, String diagCode,
                             String diagName, String diagTypeName, String diagTypeCode,
                             String diagKindName, String diagLevel, Instant diagTime,
                             String srcStatus) {
        FactDiagnosisMapper.SourceRow toStgRow() {
            return new FactDiagnosisMapper.SourceRow(srcRecordId, srcPatientId, diagCode,
                    diagName, diagTypeName, diagTypeCode, diagKindName, diagLevel, diagTime,
                    srcStatus);
        }
    }

    private static final class Tally {
        private long loaded;
        private long filtered;
        private long quarantined;
        /** 跨批次残留的 is_primary_final='1' 被降级的行数；不进对账（不是源行） */
        private long demoted;
        private final Map<String, Long> reasonCounts = new LinkedHashMap<>();
        private long omittedReasonRows;

        private void note(String category, String reason) {
            String key = category + "：" + reason;
            if (!reasonCounts.containsKey(key) && reasonCounts.size() >= MAX_REASON_KINDS) {
                omittedReasonRows++;
                return;
            }
            reasonCounts.merge(key, 1L, Long::sum);
        }

        private List<String> reasons() {
            List<String> out = new ArrayList<>();
            reasonCounts.forEach((reason, count) -> out.add(count + " 行：" + reason));
            if (omittedReasonRows > 0) {
                out.add("另有 " + omittedReasonRows + " 行未展开原因（原因种类超过 "
                        + MAX_REASON_KINDS + "，行数已计入对账）");
            }
            return out;
        }
    }
}

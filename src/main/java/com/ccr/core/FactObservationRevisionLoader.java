package com.ccr.core;

import com.ccr.etl.EtlWatermark;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * {@code fact_observation_revision} 装载（T3.1 修订层）。
 *
 * <p><b>本层只回答一个问题：某一时点「曾经记的是什么」。</b>
 * 护士改数时源系统把旧值追加进 {@code *_module_item_history}，并在
 * {@code _record} 里原地更新。当前值取 {@code _record}（见
 * {@link FactObservationMapper}），旧值进本表——两者不重叠、不可混用。
 *
 * <p><b>为什么只收 observe 和 io 两张、不收 measure / crrt / ecmo：</b>
 * <pre>
 * 模块      record      history     history-record
 * observe  13,851,032  15,146,547      +1,295,515
 * measure   7,561,818   7,489,020         −72,798  ← history 比 record 还少
 * io          977,302   1,139,317        +162,015
 * crrt        634,834     661,485         +26,651
 * ecmo         54,987      57,601          +2,614
 * </pre>
 * <ul>
 *   <li><b>measure</b>：history 覆盖不全（少 7.3 万行），意味着「改成现在的值之前
 *       是什么」有一部分根本不在 history 里。建进来会产出一张看似完整、实际有洞的表，
 *       比没有这张表更危险——研究者无法从数据本身看出缺口。</li>
 *   <li><b>crrt / ecmo</b>：{@code dim_item} 没有这两个模块的字典
 *       （现有模块只有 lab / abs / observe / io / drug），拿不到 {@code item_id}，
 *       无法与事实层按项目对齐。它们的旧值合计仅 2.9 万行，占比 2%，
 *       为此新增两套字典同步通道不划算。</li>
 * </ul>
 * 两者都记入 {@link #EXCLUDED_MODULES}，让「为什么缺」在代码里可查，
 * 而不是留在某次会议纪要里。
 *
 * <p><b>为什么按患者流式处理，而不是像其余事实表先落 STG：</b>
 * 两张 history 合计约 1,629 万行，落 STG 要占十几 GB，而它唯一用途是筛出
 * 约 146 万行旧值——为 9% 的结果付 100% 的存储，还要多扫一遍全表。
 * 因此直接按患者读源、在内存里按业务键去重后写目标表。
 * 代价是失去 STG 的可重放性，故幂等必须由本类自己保证：
 * <b>先按 load_batch 清理，再插入</b>，与其余事实表同一语义。
 *
 * <p><b>「旧值」的判定必须与当前值口径互斥：</b>同一业务键
 * {@code (patient_id, item_code, item_time)} 在 history 里有多行，
 * 排序取<b>第一行</b>当当前值（它等价于 record 的当前值），其余才是旧值。
 * 排序判据只能用 history 真有的列：observe / measure 的 history
 * 没有 {@code update_time}，因此统一用 {@code create_time DESC, id DESC}。
 * 末位 {@code id} 是确定性 tie-breaker——同秒批量写入完全可能，
 * 只按时间排会让「保留哪一条」取决于物理扫描顺序，两次重跑结果不同。
 *
 * <p><b>对账口径（与其余事实表一致）：</b>
 * <pre>
 *   源有效数 = 入仓 + 明确过滤 + 隔离
 * </pre>
 * 源有效数取「history 中除每组最新版本外的行数」——最新版本属于当前值，
 * 由 fact_observation 承载，不该混进本层的分母，否则每次都会报
 * 「大量行未入仓」。
 */
public class FactObservationRevisionLoader {

    public static final String TASK_CODE = "etl_fact_observation_revision";

    /** 主 STG 表（与 io 表同为闸门来源）；消费水位线的键绑在它上面 */
    private static final String STG_OBSERVE_TABLE = "stg_observe_module_item_record";

    /** 目标表 */
    static final String TARGET = "fact_observation_revision";

    /**
     * 参与修订层的模块（源侧基名），必须与 {@code dim_item.source_module} 一一对应。
     *
     * <p>只收这两个：measure 的 history 覆盖不全；crrt / ecmo 没有字典。
     * 详见类注释。
     */
    static final List<String> MODULES = List.of("observe", "io");

    /**
     * 显式记录的排除项，让「为什么缺」在代码里可查。
     *
     * <p>键是源侧模块基名，值是原因。装载时会打进日志。
     */
    static final Map<String, String> EXCLUDED_MODULES = Map.of(
            "measure", "history 7,489,020 < record 7,561,818，覆盖不全，旧值无法完整还原",
            "crrt", "dim_item 无 crrt 模块字典，取不到 item_id（旧值仅 26,651 行）",
            "ecmo", "dim_item 无 ecmo 模块字典，取不到 item_id（旧值仅 2,614 行）");

    /** 单患者读取上限：正常患者远小于此，纯防御 */
    static final int PATIENT_ROW_CAP = 20_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactScoreLoader} */
    static final int DELETE_CHUNK = 20_000;

    /** 源侧游标每轮读取行数 */
    private static final int CURSOR_STEP = 2_000;

    private static final Logger log = LoggerFactory.getLogger(FactObservationRevisionLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final String sourceDb;
    private final boolean mysqlDialect;

    public FactObservationRevisionLoader(Supplier<DataSource> researchProvider, String db,
                                         String sourceDb, boolean mysqlDialect) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        if (sourceDb == null || sourceDb.isBlank()) {
            throw new IllegalArgumentException("源库名不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.sourceDb = sourceDb;
        this.mysqlDialect = mysqlDialect;
    }

    /**
     * 装载本批修订数据。
     *
     * @param loadBatch 批次
     */
    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        log.info("fact_observation_revision 开始装载批次 {}：模块 {}，排除 {}（{}）",
                loadBatch, MODULES, EXCLUDED_MODULES.keySet(), EXCLUDED_MODULES.values());

        // 外层：统计与清理，保持自动提交（理由同 FactObservationLoader：
        // 单连接跨全程的长事务会被服务端切断）
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);

            // 【源批次为空的闸门，必须先于清理与任何源库遍历】
            // 见 countFreshObservation：本层不读 STG（它读源库 history），
            // 因此判据取「STG 本批是否有新观测行」——observe / io 两路都没有新行时，
            // 源侧不可能产生新的「被改写掉的旧版本」，本批必然 0 行。
            // 没有这道闸会怎样：STG 空跑的那些批次，本层仍会遍历
            // 6,600+ 患者 × 2 模块 × 3 条查询（单条超时 600s），
            // 成为整条链路最慢的通道，能把 01:00–06:00 整个窗口吃掉，
            // 后面排队的通道全部等到窗口关闭。
            String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                    List.of(STG_OBSERVE_TABLE), db);
            long fresh = countFreshObservation(c, from, loadBatch);
            if (fresh == 0) {
                log.info("fact_observation_revision 跳过批次 {}：STG 本批无新观测（observe/io 均为 0 行）",
                        loadBatch);
                return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                        List.of("源批次为空（STG observe/io 本批 0 行）"));
            }

            // 前置校验必须早于删除：顺序反了会先毁掉上一批再报错
            Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
            if (stays.isEmpty()) {
                throw new SQLException("dim_stay 为空；修订层依赖与事实层同一套停留窗口，"
                        + "请先完成 CORE 维表");
            }
            Map<String, Map<String, Long>> itemsByModule = readItems(c);

            long deleted = deleteBatch(c, from, loadBatch);
            if (deleted > 0) {
                log.info("fact_observation_revision 清理批次 {} 的旧数据 {} 行",
                        loadBatch, deleted);
            }

            Tally tally = new Tally();
            for (String module : MODULES) {
                Map<String, Long> items = itemsByModule.getOrDefault(module, Map.of());
                if (items.isEmpty()) {
                    // 字典没同步 ≠ 本模块没有旧值。静默跳过会让「修订层是空的」
                    // 被误读成「源侧没有改数」。
                    tally.addReason("模块 " + module + " 在 dim_item 里没有对应项目，已跳过"
                            + "（不代表源侧无旧值，需先同步该模块字典）");
                    log.warn("模块 {} 缺少字典项，跳过", module);
                    continue;
                }
                loadModule(module, items, stays, loadBatch, tally);
            }

            Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch,
                    tally.sourceValid, tally.loaded, tally.filtered, tally.quarantined,
                    tally.reasons());
            if (rec.balanced()) {
                log.info("fact_observation_revision 装载完成：{}", rec.describeImbalance());
            } else {
                log.error(rec.describeImbalance());
            }
            // 消费水位线只在对账平衡时推进
            if (rec.balanced()) {
                new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_OBSERVE_TABLE, loadBatch);
            } else {
                log.warn("fact_observation_revision 对账未通过，消费水位线不推进");
            }
            return rec;
        }
    }

    /**
     * STG 本批是否有新观测行（observe 或 io 任一路非空即视为有）。
     *
     * <p><b>为什么用 STG 行数当判据，而不是源库 history 行数：</b>
     * 本层的数据源是<b>源库 history 表</b>，没有 {@code load_batch} 概念，
     * 无法像其余六个装载器那样直接 {@code SELECT COUNT(*) ... WHERE load_batch = ?}。
     * 但它的语义可以由 STG 推导：修订层存的都是「被后续版本改写掉的旧值」，
     * 而新观测行只有在本次抽取搬来新数据时才可能出现。STG 本批 0 行
     * ⇒ 源侧在本批没有新写入 ⇒ 不可能产生新的旧值。
     *
     * <p><b>为什么不查 history 表的『近 24h 增量』：</b>
     * history 的写入时间只能靠 {@code create_time}，而老数据补录、源表回灌
     * 都会让 {@code create_time} 落在近期——按时间过滤会把历史旧值当新数据，
     * 既慢又不准。STG 批号是「本次抽取搬了什么」的权威记录。
     *
     * <p><b>分批求和而非一次 COUNT：</b>observe 的 STG 是 1,812 万行。
     * 走 {@code load_batch} 索引的 COUNT 本身不慢，但两条语句合起来仍可能
     * 撞上院方实例的语句超时窗口；分开执行并单独设超时，某一路慢时
     * 仍能给出「另一路是否为空」的确定结论。
     */
    private long countFreshObservation(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long observe = countBatch(c, "stg_observe_module_item_record", fromBatch, loadBatch);
        long io = countBatch(c, "stg_io_module_item_record", fromBatch, loadBatch);
        return hasFreshObservation(observe, io) ? observe + io : 0;
    }

    /**
     * 判据本体（纯函数，便于单测钉住）。
     *
     * <p><b>任一路非空即视为有新观测：</b>同理「只有 io 有、observe 没有」
     * 也是有效的新数据——io 的旧值同样需要进修订层，不能因为 observe 空就跳过。
     * 只有两路<b>都为 0</b> 才说明本批确实没有可产生旧值的新写入。
     */
    static boolean hasFreshObservation(long observeRows, long ioRows) {
        return observeRows > 0 || ioRows > 0;
    }

    /**
     * 单表待消费区间行数。
     *
     * <p><b>必须是区间而不是本批：</b>本方法只回答「源侧是否有新写入、本层该不该跑」。
     * 若仍按本批算，跨批积压的场景下会得出「本批 0 行 → 跳过」，
     * 而积压那批的旧值修订就永远不会被补算 —— 与事实层搁浅是同一个形态。
     * 改成区间后，有积压时本层会跟着补跑，这正是期望行为。
     */
    private long countBatch(Connection c, String table, String fromBatch, String loadBatch)
            throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + db + "." + table
                + " WHERE load_batch > ? AND load_batch <= ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 单模块：按患者搬运，内存中去重后写目标表 */
    private void loadModule(String module, Map<String, Long> items,
                            Map<Long, List<FactScoreMapper.StayWindow>> stays,
                            String loadBatch, Tally tally) throws SQLException {
        String srcTable = "patient_" + module + "_module_item_history";
        String recTable = "patient_" + module + "_module_item_record";

        List<String> patients = readPatients(recTable);
        log.info("模块 {}：待处理患者 {} 人", module, patients.size());

        int done = 0;
        for (String patientId : patients) {
            // 【一个患者只借一次连接】早先读 history、读 record、写目标表各借一次，
            // 6,623 个患者 × 每模块就是两万多次借还。池里只有几条连接，
            // 每次都走一遍 borrow/return 与连接有效性检查，纯开销。
            // 合并成一次后，三类语句共享同一连接的会话状态。
            try (Connection c = researchProvider.get().getConnection()) {
                c.setAutoCommit(true);
                List<HistoryRow> rows = readHistory(c, patientId, srcTable);
                if (rows.isEmpty()) {
                    continue;
                }
                // 已按 (item_code, item_time, create_time DESC, id DESC) 排序，
                // 所以同一业务键的第一行就是最新版本 = 当前值。
                Map<String, List<HistoryRow>> byKey = new LinkedHashMap<>();
                for (HistoryRow r : rows) {
                    byKey.computeIfAbsent(businessKey(r), k -> new ArrayList<>()).add(r);
                }
                Map<String, RecordExtra> extras = readRecordExtras(c, patientId, recTable);
                insertPatient(c, module, byKey, extras, items, stays, loadBatch, tally);
            }
            if (++done % 500 == 0) {
                log.info("模块 {} 进度：{}/{} 患者（本层累计入仓 {} 行）",
                        module, done, patients.size(), tally.loaded);
            }
        }
    }

    /** 写单个患者的旧值。逐患者独立提交，失败只影响本患者 */
    private void insertPatient(Connection c, String module, Map<String, List<HistoryRow>> byKey,
                               Map<String, RecordExtra> extras, Map<String, Long> items,
                               Map<Long, List<FactScoreMapper.StayWindow>> stays,
                               String loadBatch, Tally tally) throws SQLException {
        String sql = "INSERT INTO " + db + "." + TARGET
                + " (stay_id, patient_id, encounter_id, item_id, module, item_time,"
                + "  record_time, item_value, item_json_value, item_unit, source_type,"
                + "  superseded_time, src_record_id, load_batch)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        List<Outcome> batch = new ArrayList<>();
        // 先把本患者映射完，再决定要不要开事务：全部被过滤时省掉一次提交
        for (Map.Entry<String, List<HistoryRow>> e : byKey.entrySet()) {
            List<HistoryRow> versions = e.getValue();
            // 第 0 行是最新版本（当前值），由 fact_observation 承载，不进本层分母
            for (int i = 1; i < versions.size(); i++) {
                tally.sourceValid++;
                HistoryRow v = versions.get(i);
                Outcome o = mapOne(module, v, versions.get(i - 1),
                        extras.get(e.getKey()), items, stays);
                if (o.reason != null) {
                    if (o.filtered) {
                        tally.filtered++;
                    } else {
                        tally.quarantined++;
                    }
                    tally.addReason(o.reason);
                    continue;
                }
                batch.add(o);
            }
        }
        if (batch.isEmpty()) {
            return;
        }
        // 用同一个连接开事务：连接已在调用方借好，这里只切提交模式。
        // finally 里恢复自动提交——连接要还给池，带事务状态还回去会污染下一个借用者。
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (Outcome o : batch) {
                bind(ps, o, loadBatch);
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
            tally.loaded += batch.size();
        } catch (SQLException | RuntimeException ex) {
            try {
                c.rollback();
            } catch (SQLException ignore) {
                // 回滚失败不能盖住主因，见 SafeRollback 的注释
            }
            throw ex;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** 把一条源历史行映射成目标行；无法入仓时给出明确原因 */
    private Outcome mapOne(String module, HistoryRow v, HistoryRow newer,
                           RecordExtra extra, Map<String, Long> items,
                           Map<Long, List<FactScoreMapper.StayWindow>> stays) {
        Long itemId = items.get(trim(v.itemCode));
        if (itemId == null) {
            // 与事实层同一规则：非白名单不进仓，属「明确过滤」而非异常
            return Outcome.filtered("非本模块白名单 item_code: " + v.itemCode);
        }
        if (v.itemTime() == null) {
            return Outcome.quarantined("item_time 为空，无法判定临床时点");
        }
        String patientRaw = trim(v.patientId);
        if (patientRaw == null || patientRaw.isEmpty()) {
            return Outcome.quarantined("patient_id 为空，源系统未写入患者标识");
        }
        Long patientKey = FactScoreMapper.parseStayKey(patientRaw);
        if (patientKey == null) {
            return Outcome.quarantined("patient_id 形态无法识别: " + patientRaw);
        }
        List<FactScoreMapper.StayWindow> windows = stays.get(patientKey);
        if (windows == null || windows.isEmpty()) {
            return Outcome.filtered("患者 " + patientKey + " 无 ICU 停留记录，不属于 ICU 白名单");
        }
        FactScoreMapper.StayWindow stay = null;
        for (FactScoreMapper.StayWindow s : windows) {
            if (s.contains(v.itemTime())) {
                stay = s;
                break;
            }
        }
        if (stay == null) {
            return Outcome.filtered("时点不在任何 ICU 停留窗口内");
        }
        BigDecimal value = parseNumber(v.itemValue);
        String raw = v.itemValue;
        if (value == null && (raw == null || raw.isBlank())) {
            return Outcome.quarantined("item_value 为空，无可入仓的值");
        }
        if (raw != null && raw.length() > 500) {
            return Outcome.quarantined("item_value 超过 500 字符，禁止静默截断");
        }
        // 越界值：本层唯一能装它的数值列装不下。
        // 【这里选隔离，而不是像 fact_observation 那样「置空 + 原文进文本列」】
        // 原因有二：① 本表是修订层，统计一律走 fact_observation，当前值不会因此丢；
        // ② 本装载器从不写 item_json_value（observe 的 history 没有这一列），
        //    为越界行单独开一条文本回退，等于让这一列的语义随行变化——读的人
        //    无法分辨「文本观测值」与「装不下的数值」，比丢一条修订更难排查。
        // 隔离会在装载报告里留一行计数，可追。
        Outcome overflow = valueOverflow(value);
        if (overflow != null) {
            return overflow;
        }
        // item_unit / is_auto 来自 record（history 没有这两列）；补不到就留空，
        // 不填默认值——把「源侧没有」写成 nurse 会让改数分析得出相反结论。
        return Outcome.ok(stay.stayId(), stay.patientId(), stay.encounterId(), itemId,
                module, v.itemTime(), v.createTime(), value,
                truncate(extra == null ? null : extra.itemUnit(), 32),
                truncate(extra == null ? null : extra.isAuto(), 16),
                newer == null ? null : newer.createTime(), trim(v.id));
    }

    /**
     * 装不进 {@code DECIMAL(12,4)} 的旧值：返回隔离结果，装得下返回 {@code null}。
     *
     * <p>单独成方法是为了能被直接断言。判据本身在 {@link DecimalFit}，
     * 这里只决定本层的处置口径（隔离，不开文本回退）。若这条口径与
     * {@code fact_observation} 的「置空 + 原文」混在一起写成内联分支，
     * 日后有人为了「别丢数据」把本层也改成置空，就没人能看出这处差异是有意的。
     */
    static Outcome valueOverflow(BigDecimal value) {
        DecimalFit.Verdict fit = DecimalFit.check(value, VALUE_PRECISION, VALUE_SCALE);
        if (fit == DecimalFit.Verdict.OK) {
            return null;
        }
        return Outcome.quarantined(DecimalFit.describe("item_value", value,
                VALUE_PRECISION, VALUE_SCALE, fit, "整行隔离、不写入修订层（本表无文本列可退）"));
    }

    private void bind(PreparedStatement ps, Outcome o, String loadBatch) throws SQLException {
        ps.setLong(1, o.stayId);
        ps.setLong(2, o.patientId);
        ps.setLong(3, o.encounterId);
        ps.setLong(4, o.itemId);
        ps.setString(5, o.module);
        ps.setTimestamp(6, ts(o.itemTime));
        ps.setTimestamp(7, ts(o.recordTime));
        if (o.value == null) {
            ps.setNull(8, java.sql.Types.DECIMAL);
        } else {
            ps.setBigDecimal(8, o.value);
        }
        ps.setString(9, null);
        ps.setString(10, o.unit);
        ps.setString(11, o.sourceType);
        ps.setTimestamp(12, ts(o.supersededTime));
        ps.setString(13, o.srcRecordId);
        ps.setString(14, loadBatch);
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private String businessKey(HistoryRow r) {
        return trim(r.patientId()) + "|" + trim(r.itemCode()) + "|" + r.itemTime();
    }

    /**
     * 取患者清单（走当前值表的主键游标）。
     *
     * <p><b>为什么不用 {@code SELECT DISTINCT patient_id}：</b>实测在 1,385 万行上
     * 触发服务端 {@code max_statement_time exceeded}（错误 1969）。
     * 主键游标每轮只读 2,000 行，稳定的索引顺序扫描。
     *
     * <p><b>为什么从 record 取而不是 history：</b>record 每个患者都有一份当前值；
     * history 只覆盖「被改过的人」，用它取会漏掉「改完又被删干净」的患者。
     */
    private List<String> readPatients(String recTable) throws SQLException {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        String rec = sourceDb + "." + recTable;
        String cursor = null;
        // 游标循环用同一个连接：每轮借还一次在千万行表上会走几十次，
        // 而这条查询本身是顺序扫主键，不需要事务语义。
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            while (true) {
                String sql = "SELECT id, patient_id FROM " + rec
                        + (cursor == null ? "" : " WHERE id > ?")
                        + " ORDER BY id LIMIT " + CURSOR_STEP;
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setQueryTimeout(600);
                    if (cursor != null) {
                        ps.setString(1, cursor);
                    }
                    int n = 0;
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            cursor = rs.getString(1);
                            String pid = rs.getString(2);
                            if (pid != null && !pid.isBlank()) {
                                seen.add(pid.trim());
                            }
                            n++;
                        }
                    }
                    if (n < CURSOR_STEP) {
                        break;
                    }
                }
            }
        }
        return new ArrayList<>(seen);
    }

    /**
     * 读某患者的 history 全版本（已排序）。
     *
     * @param c 调用方借好的连接——本方法不再自己借还，见 {@link #loadModule} 的说明
     */
    private List<HistoryRow> readHistory(Connection c, String patientId, String srcTable)
            throws SQLException {
        // 排序在 SQL 内完成：同一业务键的版本顺序就是「谁是当前值、谁是旧值」的定义，
        // 放到 Java 里排会多一次全量 materialize，且容易与去重口径分叉。
        String sql = "SELECT id, patient_id, item_code, item_value, item_time, create_time"
                + " FROM " + sourceDb + "." + srcTable
                + " WHERE patient_id = ?"
                + " ORDER BY item_code, item_time, create_time DESC, id DESC"
                + " LIMIT " + PATIENT_ROW_CAP;
        List<HistoryRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(600);
            ps.setString(1, patientId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new HistoryRow(
                            rs.getString("id"),
                            rs.getString("patient_id"),
                            rs.getString("item_code"),
                            rs.getString("item_value"),
                            instant(rs, "item_time"),
                            instant(rs, "create_time")));
                }
            }
        }
        return rows;
    }

    /** 从 record 补 history 缺的列（item_unit / is_auto），按业务键索引 */
    private Map<String, RecordExtra> readRecordExtras(Connection c, String patientId,
                                                      String recTable) throws SQLException {
        Map<String, RecordExtra> map = new LinkedHashMap<>();
        String sql = "SELECT item_code, item_time, item_unit, is_auto"
                + " FROM " + sourceDb + "." + recTable
                + " WHERE patient_id = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(600);
            ps.setString(1, patientId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(trim(patientId) + "|" + trim(rs.getString("item_code"))
                                    + "|" + instant(rs, "item_time"),
                            new RecordExtra(rs.getString("item_unit"), rs.getString("is_auto")));
                }
            }
        }
        return map;
    }

    private Map<Long, List<FactScoreMapper.StayWindow>> readStays(Connection c)
            throws SQLException {
        Map<Long, List<FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + db + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Long key = FactScoreMapper.parseStayKey(rs.getString("src_stay_id"));
                if (key == null) {
                    continue;
                }
                stays.computeIfAbsent(key, k -> new ArrayList<>()).add(
                        new FactScoreMapper.StayWindow(
                                rs.getLong("stay_id"), rs.getLong("patient_id"),
                                rs.getLong("encounter_id"),
                                instant(rs, "in_depart_time"), instant(rs, "out_depart_time")));
            }
        }
        return stays;
    }

    /** 各模块的 item_code -> item_id；key 与 dim_item.source_module 一致 */
    private Map<String, Map<String, Long>> readItems(Connection c) throws SQLException {
        Map<String, Map<String, Long>> byModule = new LinkedHashMap<>();
        String sql = "SELECT source_module, item_code, id FROM " + db + ".dim_item"
                + " WHERE del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String module = trim(rs.getString("source_module"));
                String code = trim(rs.getString("item_code"));
                if (module == null || code == null) {
                    continue;
                }
                byModule.computeIfAbsent(module, k -> new LinkedHashMap<>())
                        .put(code, rs.getLong("id"));
            }
        }
        return byModule;
    }

    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与本次重写的范围对齐（不动已消费的历史批次）
        String sql = "DELETE FROM " + db + "." + TARGET
                + " WHERE load_batch > ? AND load_batch <= ? LIMIT " + DELETE_CHUNK;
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

    // ---------- 小工具 ----------

    private static Instant instant(ResultSet rs, String col) {
        try {
            Timestamp t = rs.getTimestamp(col);
            return t == null ? null : t.toInstant();
        } catch (SQLException e) {
            return null;
        }
    }

    /**
     * {@code fact_observation_revision.item_value} 的列定义：DECIMAL(12,4)。
     * 与 {@code fact_observation} 同一个宽度，判据也共用 {@link DecimalFit}。
     */
    private static final int VALUE_PRECISION = 12;
    private static final int VALUE_SCALE = 4;

    static BigDecimal parseNumber(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** 源侧一条 history 行 */
    record HistoryRow(String id, String patientId, String itemCode, String itemValue,
                      Instant itemTime, Instant createTime) {
    }

    /** record 里补出来的两列 */
    record RecordExtra(String itemUnit, String isAuto) {
    }

    /** 映射结果：成功时各字段有值，失败时 reason 非空 */
    static final class Outcome {
        final long stayId;
        final long patientId;
        final long encounterId;
        final long itemId;
        final String module;
        final Instant itemTime;
        final Instant recordTime;
        final BigDecimal value;
        final String unit;
        final String sourceType;
        final Instant supersededTime;
        final String srcRecordId;

        /** 非空表示这条没能入仓 */
        final String reason;
        /** reason 非空时区分「明确过滤」（true）与「隔离」（false） */
        final boolean filtered;

        private Outcome(long stayId, long patientId, long encounterId, long itemId,
                        String module, Instant itemTime, Instant recordTime, BigDecimal value,
                        String unit, String sourceType, Instant supersededTime,
                        String srcRecordId, String reason, boolean filtered) {
            this.stayId = stayId;
            this.patientId = patientId;
            this.encounterId = encounterId;
            this.itemId = itemId;
            this.module = module;
            this.itemTime = itemTime;
            this.recordTime = recordTime;
            this.value = value;
            this.unit = unit;
            this.sourceType = sourceType;
            this.supersededTime = supersededTime;
            this.srcRecordId = srcRecordId;
            this.reason = reason;
            this.filtered = filtered;
        }

        static Outcome ok(long stayId, long patientId, long encounterId, long itemId,
                          String module, Instant itemTime, Instant recordTime, BigDecimal value,
                          String unit, String sourceType, Instant supersededTime,
                          String srcRecordId) {
            return new Outcome(stayId, patientId, encounterId, itemId, module, itemTime,
                    recordTime, value, unit, sourceType, supersededTime, srcRecordId,
                    null, false);
        }

        static Outcome filtered(String reason) {
            return new Outcome(0, 0, 0, 0, null, null, null, null, null, null, null, null,
                    reason, true);
        }

        static Outcome quarantined(String reason) {
            return new Outcome(0, 0, 0, 0, null, null, null, null, null, null, null, null,
                    reason, false);
        }
    }

    /** 对账累计 */
    static final class Tally {
        long sourceValid;
        long loaded;
        long filtered;
        long quarantined;
        private final Map<String, Integer> reasonCount = new LinkedHashMap<>();
        private static final int MAX_KINDS = 20;

        /**
         * 记一条原因，按种类去重累计。
         *
         * <p>不逐行记：130 万行会产生几十万条重复文本，日志与结果都装不下。
         * 上限 {@code MAX_KINDS} 是为了防「每个患者一条」把结果撑爆——
         * 超出的种类只计数不列出，总量仍在 filtered/quarantined 里准确体现。
         */
        void addReason(String r) {
            Integer n = reasonCount.get(r);
            if (n == null && reasonCount.size() >= MAX_KINDS) {
                return;
            }
            reasonCount.put(r, n == null ? 1 : n + 1);
        }

        List<String> reasons() {
            List<String> out = new ArrayList<>();
            reasonCount.forEach((k, v) -> out.add(v + " 行：" + k));
            return out;
        }
    }
}

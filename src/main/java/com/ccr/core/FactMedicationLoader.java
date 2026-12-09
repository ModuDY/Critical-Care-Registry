package com.ccr.core;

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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * {@code fact_medication} 装载（T3.2）。
 *
 * <p><b>为什么不能直接复用 {@link FactIoLoader}：</b>
 * 出入量是「一张 STG 表 → 一张事实表」的一对一搬运，而药品是
 * 「{@code stg_advice_execute_drug} 明细 + {@code stg_advice_execute} 时点/泵速」
 * 两表拼接。拼接逻辑（按 {@code execute_id} 预取执行信息）在这里，
 * 而游标分页、按批清理、逐块提交这套已经吃过亏的骨架照抄 {@code FactIoLoader}——
 * 那部分与业务无关，重写一遍只会引入差异。
 *
 * <p><b>为什么执行信息要预取到内存而不是 SQL 里 JOIN：</b>
 * {@code stg_advice_execute} 本批 106 万行，若在分页 SQL 里 JOIN，
 * 每页都要重算一次连接（实测同类 JOIN 让单批从 13.8 秒涨到 88 秒）。
 * 而实际需要的只是「本批药品明细涉及的那部分 execute」，
 * 实测 124 万个 {@code execute_id}，按 (id → 时点,泵速,group_id) 装载
 * 约 200MB 以内，一次性读入即可。
 *
 * <p><b>对账口径：</b>源总数取 {@code stg_advice_execute_drug} 本批行数。
 * 「上级执行记录不存在」与「上级无 start_time」计入<b>隔离</b>（源数据缺陷，需人工核查）；
 * 「不在停留窗内」计入<b>过滤</b>（主动不收，非 ICU 白名单或时点错位）。
 * 两者混算会让「14.2% 的孤儿」与「正常排除」变成同一个数，
 * 前者其实是院方要修的源问题。
 */
public class FactMedicationLoader {

    public static final String TASK_CODE = "etl_fact_medication";

    /** 本装载器读的主 STG 表；消费水位线的键与它绑定 */
    private static final String STG_TABLE = "stg_advice_execute_drug";

    /** 游标分页大小 */
    static final int CHUNK_SIZE = 5_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactIoLoader} */
    static final int DELETE_CHUNK = 20_000;

    /** 药品字典在 {@code dim_item} 的模块名 */
    static final String ITEM_SOURCE_MODULE = "drug";

    private static final int MAX_REASON_KINDS = 20;

    private static final Logger log = LoggerFactory.getLogger(FactMedicationLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

    public FactMedicationLoader(Supplier<DataSource> researchProvider, String db,
                                boolean mysqlDialect) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.mysqlDialect = mysqlDialect;
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                        List.of(STG_TABLE), db);
                long source = countSource(c, from, loadBatch);
                if (source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                // 前置校验必须早于删除旧事实：顺序反了会先毁掉上一批再报错
                Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_medication 源批次非空，但 dim_stay 为空；"
                            + "请先完成 CORE 维表");
                }
                // 只做「是否存在」的廉价探针，不把 106 万行宽行拉进内存：
                // 实测整批读入 stg_advice_execute 400+ 秒仍未结束，
                // 而按块只取本块引用到的 execute，代价从线性大表传输降到索引点查
                if (!hasAnyExecutes(c, from, loadBatch)) {
                    throw new SQLException("stg_advice_execute 本批为空，药品明细无从确定给药时点；"
                            + "请先跑 etl_stg_advice_execute。"
                            + "注意这不是可以跳过的一步——跳过会让全部明细判隔离");
                }
                Map<String, Long> items = readItems(c);

                long deleted = deleteBatch(c, from, loadBatch);
                if (deleted > 0) {
                    log.info("fact_medication 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                long cursor = 0;
                while (true) {
                    List<SourceRow> rows = readChunkFresh(cursor, from, loadBatch);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(stays, items, rows, tally, from, loadBatch);
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_medication 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }

                // 消费水位线只在对账平衡时推进（推进早了会把没搬完的批次永久标成已消费）
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_TABLE, loadBatch);
                } else {
                    log.warn("fact_medication 对账未通过，消费水位线不推进");
                }

                // 【清理旧批次】理由与三前提详见 {@link BatchRetention}。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, "fact_medication", loadBatch,
                            mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_medication 对账未通过，保留旧批次不清理（重复会留在表中）");
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 外层是自动提交连接，不能 rollback；各批已在自己的事务里提交或回滚。
                // 失败后以同批号重跑即可（开头会清理本批全部行）。
                log.error("fact_medication 装载失败，已落库批次需以同批号重跑（batch={}）: {}",
                        loadBatch, e.toString());
                throw e;
            }
        }
    }

    private long countSource(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        // 分母按区间算，与 readChunk 一致（见 ConsumeStart）
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_advice_execute_drug"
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
     * 读停留窗口。与 {@code FactScoreLoader}/{@code FactIoLoader} 同一套口径——
     * 五类事实表都要处理「一个患者多段停留」，口径不一致会让同一时点
     * 在不同事实表归到不同停留。
     */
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

    /**
     * 待消费区间内 {@code stg_advice_execute} 是否有数据（廉价探针，不拉宽行）。
     *
     * <p>用 {@code EXISTS} 而不是 {@code COUNT(*)}：后者在 106 万行上仍要扫全批，
     * 而这里只需要知道「有没有」。
     *
     * <p><b>必须是区间而不是本批：</b>补消费历史批次时，
     * 执行记录可能只在旧批次里（那批的 {@code etl_stg_advice_execute} 成功了，
     * 而被跳过的是下游任务）。若这里仍判「本批」，会得出「本批为空」并抛异常，
     * 把一个本可自愈的补消费挡在门口 —— 而那正是本版要修的场景。
     */
    private boolean hasAnyExecutes(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        String sql = "SELECT 1 FROM " + db + ".stg_advice_execute"
                + " WHERE load_batch > ? AND load_batch <= ? LIMIT 1";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * 按块预取该块明细引用到的给药执行信息。
     *
     * <p><b>为什么按块而不是一次性读整批：</b>实测一次性读 106 万行
     * {@code stg_advice_execute}（行宽含 1500 字符 {@code name}）
     * 跑 400+ 秒仍未结束，装载在第一步就卡死。按块只取本块用到的
     * {@code execute_id}（每块 5,000 条明细，通常涉及远少于 5,000 个 execute），
     * 走 {@code stg_advice_execute} 主键点查，代价大幅下降。
     *
     * <p>{@code start_time} 为空的行也必须读进来——它们要被判为隔离并计入对账。
     * 若在 SQL 里过滤掉，那些明细会以「上级不存在」的名义被归到另一个原因上，
     * 导致「时点缺失」这个数字永远看不到。
     */
    private Map<String, FactMedicationMapper.ExecuteInfo> readExecutesFor(
            Connection c, String fromBatch, String loadBatch, Set<String> executeIds)
            throws SQLException {
        Map<String, FactMedicationMapper.ExecuteInfo> executes = new LinkedHashMap<>();
        if (executeIds.isEmpty()) {
            return executes;
        }
        // 分片查询：单条 SQL 的参数个数上限在两侧都有限（DM 更紧），
        // 一块 5,000 条明细去重后仍可能上千个 id，超限时会让整批以
        // 语法错误失败，且错误信息看不出是「参数太多」
        List<String> ids = new ArrayList<>(executeIds);
        for (int from = 0; from < ids.size(); from += MAX_IN_CLAUSE) {
            int to = Math.min(from + MAX_IN_CLAUSE, ids.size());
            readExecutesSlice(c, fromBatch, loadBatch, ids.subList(from, to), executes);
        }
        return executes;
    }

    /** 单条 IN 查询的 id 上限 */
    private static final int MAX_IN_CLAUSE = 1_000;

    private void readExecutesSlice(Connection c, String fromBatch, String loadBatch,
                                   List<String> ids,
                                   Map<String, FactMedicationMapper.ExecuteInfo> into)
            throws SQLException {
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                in.append(',');
            }
            in.append('?');
        }
        // 区间与主表一致：主表（stg_advice_execute_drug）读 (from, 本批]，
        // 关联的执行记录也必须按同一区间取。若这里留裸等值，
        // 补消费历史批次时明细会找不到对应的执行记录 → 全部判隔离。
        String sql = "SELECT src_record_id, start_time, drug_now_speed, drug_speed_unit,"
                + " group_id, name FROM " + db + ".stg_advice_execute"
                + " WHERE load_batch > ? AND load_batch <= ? AND src_record_id IN (" + in + ")";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            for (int i = 0; i < ids.size(); i++) {
                ps.setString(i + 3, ids.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = trim(rs.getString("src_record_id"));
                    if (id == null || id.isEmpty()) {
                        continue;
                    }
                    into.put(id, new FactMedicationMapper.ExecuteInfo(
                            instant(rs, "start_time"), rs.getString("drug_now_speed"),
                            rs.getString("drug_speed_unit"), rs.getString("name"),
                            rs.getString("group_id")));
                }
            }
        }
    }

    /**
     * 读药品项目白名单（{@code dim_item(source_module='drug')}）。
     *
     * <p><b>为空时不抛异常，这是与出入量装载器的关键差异：</b>
     * 药品字典 {@code config_drug} 实测只在 A 院存在，且即使有字典，
     * {@code drug_code} 行级命中 97%——剩下 3% 本来就是配方串，永远对不上。
     * 若这里照抄出入量的「白名单为空就抛异常」，会变成「字典没同步就整表装不了」。
     * 正确做法是允许空：{@code item_id} 列本就允许 NULL，
     * 事实层以 {@code drug_code / drug_name} 为准，字典只用来补可读名称。
     */
    private Map<String, Long> readItems(Connection c) throws SQLException {
        Map<String, Long> items = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + db + ".dim_item"
                + " WHERE source_module = '" + ITEM_SOURCE_MODULE + "' AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = rs.getString("item_code");
                if (code == null || code.isBlank()) {
                    continue;
                }
                items.put(code.trim(), rs.getLong("id"));
            }
        }
        if (items.isEmpty()) {
            log.warn("dim_item 没有 source_module='{}' 的项目，fact_medication 的 item_id "
                    + "将全部为 NULL。这不影响 drug_code/drug_name 的可用性，"
                    + "但按项目名分组的报表会拿不到名称——"
                    + "需要跑 {} 同步药品字典", ITEM_SOURCE_MODULE, DimItemEtlConfig.DRUG_TASK_CODE);
        }
        return items;
    }

    /**
     * 清掉本批旧行。
     *
     * <p><b>必须每批提交、且与外层统计连接串行</b>：实测同类表
     * （{@code fact_input}）因清理与插入并发在同一索引区间上而死锁。
     * 这里同样在<b>外层连接上串行执行完</b>全部清理（每批自动提交、不留事务），
     * 之后才用新连接插入，从结构上消除这类死锁。
     */
    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与读取范围对齐（不动已消费的历史批次）
        String sql = "DELETE FROM " + db + ".fact_medication"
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

    /** 用新连接读一批，避免单连接跨批存活 */
    private List<SourceRow> readChunkFresh(long cursor, String fromBatch, String loadBatch)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            return readChunk(c, fromBatch, loadBatch, cursor);
        }
    }

    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor) throws SQLException {
        String select = "SELECT id, src_record_id, src_execute_id, src_patient_id, drug_code,"
                + " drug_name, drug_dose, drug_dose_unit, liquid_amount, is_master"
                + " FROM " + db + ".stg_advice_execute_drug"
                // 区间取数：> 已消费、<= 本批（见 ConsumeStart）
                + " WHERE load_batch > ? AND load_batch <= ? AND id > ? ORDER BY id";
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
                            rs.getString("src_execute_id"), rs.getString("src_patient_id"),
                            rs.getString("drug_code"), rs.getString("drug_name"),
                            rs.getString("drug_dose"), rs.getString("drug_dose_unit"),
                            nullableDouble(rs, "liquid_amount"),
                            nullableInt(rs, "is_master")));
                }
            }
        }
        return rows;
    }

    /** 用新连接写一批；在同一连接内先预取本块的 execute，再独立事务写入 */
    private void insertChunkFresh(Map<Long, List<FactScoreMapper.StayWindow>> stays,
                                  Map<String, Long> items, List<SourceRow> rows, Tally tally,
                                  String fromBatch, String loadBatch) throws SQLException {
        // 每块只预取本块引用到的 execute。实测一次性读全批 106 万行宽记录
        // 400+ 秒仍未结束，是整条链路的唯一瓶颈。
        // 必须去重：一条 execute 通常挂多条明细，不去重会让 IN 列表翻数倍，
        // 既拖慢查询也容易撞到 SQL 长度与参数个数上限
        Set<String> executeIds = new LinkedHashSet<>();
        for (SourceRow row : rows) {
            String id = trim(row.executeId());
            if (id != null && !id.isEmpty()) {
                executeIds.add(id);
            }
        }
        try (Connection c = researchProvider.get().getConnection()) {
            Map<String, FactMedicationMapper.ExecuteInfo> executes =
                    readExecutesFor(c, fromBatch, loadBatch, executeIds);
            FactMedicationMapper mapper = new FactMedicationMapper(stays, items, executes,
                    loadBatch);

            c.setAutoCommit(false);
            try {
                insertChunk(c, mapper, rows, tally);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                // 回滚不能覆盖主因（连接断掉时回滚也会失败），详见 SafeRollback
                SafeRollback.attempt(c, e);
                throw e;
            }
        }
    }

    private void insertChunk(Connection c, FactMedicationMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        // 【DELETE+INSERT 而不是 REPLACE INTO】主键已改为只含业务键（2026-11-05），
        // 同业务键重复写入会撞主键。幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，
        // 但达梦不支持该语法（B 院生产实测解析报错），仓库既有约定
        // （dialect/common/replace_row.sql）正是「DM 用 DELETE+INSERT」。
        // 故在同一事务内先按业务键删本块命中的旧行、再整块插入：
        // 同键存在即覆盖、不存在即普通插入；全部列显式给值，不会抹成 NULL。
        //
        // 【事务边界】本方法在调用方开启的事务里执行（autoCommit=false，
        // insertChunk 返回后才 commit），DELETE 与 INSERT 要么一起提交、
        // 要么一起回滚，不会出现「删了没插」的中间态。
        //
        // 【块内同键去重，后者为准】REPLACE 对块内重复业务键是「后写覆盖先写」，
        // 纯 INSERT 会撞主键；故按业务键去重（LinkedHashMap 保序、同键留最后一条）。
        // 对账口径不变：每个 ACCEPTED 源行仍各计一次 loaded。
        String deleteSql = "DELETE FROM " + db + ".fact_medication"
                + " WHERE stay_id = ? AND execute_time = ? AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + ".fact_medication (stay_id, patient_id,"
                + " encounter_id, item_id, execute_time, store_time, item_value,"
                + " item_json_value, item_unit, advice_id, group_id, execute_id, drug_code,"
                + " drug_name, drug_dose, drug_dose_unit, speed, speed_unit, speed_derivable,"
                + " del_flag, src_record_id, load_batch)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        Map<BusinessKey, FactMedicationMapper.FactRow> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            FactMedicationMapper.Outcome outcome = mapper.map(source.toStgRow(), loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactMedicationMapper.FactRow fact = outcome.fact();
                    accepted.put(new BusinessKey(fact.stayId(), fact.executeTime(),
                            fact.srcRecordId()), fact);
                    tally.loaded++;
                }
                case FILTERED -> {
                    tally.filtered++;
                    tally.note("过滤", outcome.reason());
                }
                case QUARANTINED -> {
                    tally.quarantined++;
                    tally.note("隔离", outcome.reason());
                }
            }
        }
        if (accepted.isEmpty()) {
            return;
        }

        // 先删（按业务键）后插，两步同事务提交，见本方法头注释
        try (PreparedStatement del = c.prepareStatement(deleteSql)) {
            for (BusinessKey key : accepted.keySet()) {
                del.setLong(1, key.stayId());
                del.setTimestamp(2, Timestamp.from(key.executeTime()));
                del.setString(3, key.srcRecordId());
                del.addBatch();
            }
            del.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            for (FactMedicationMapper.FactRow row : accepted.values()) {
                bind(ps, row);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** {@code fact_medication} 的业务键（= 表主键，2026-11-05 起不再含 load_batch）。 */
    private record BusinessKey(long stayId, Instant executeTime, String srcRecordId) {
    }

    private static void bind(PreparedStatement ps, FactMedicationMapper.FactRow row)
            throws SQLException {
        ps.setLong(1, row.stayId());
        ps.setLong(2, row.patientId());
        ps.setLong(3, row.encounterId());
        // item_id 允许 NULL：drug_code 未命中字典的行如实留空（见 Mapper 类注释）
        if (row.itemId() == null) {
            ps.setNull(4, Types.BIGINT);
        } else {
            ps.setLong(4, row.itemId());
        }
        ps.setTimestamp(5, Timestamp.from(row.executeTime()));
        if (row.storeTime() == null) {
            ps.setNull(6, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(6, Timestamp.from(row.storeTime()));
        }
        setDecimal(ps, 7, row.itemValue());
        ps.setString(8, row.itemJsonValue());
        ps.setString(9, row.itemUnit());
        ps.setString(10, row.adviceId());
        ps.setString(11, row.groupId());
        ps.setString(12, row.executeId());
        ps.setString(13, row.drugCode());
        ps.setString(14, row.drugName());
        setDecimal(ps, 15, row.drugDose());
        ps.setString(16, row.drugDoseUnit());
        setDecimal(ps, 17, row.speed());
        ps.setString(18, row.speedUnit());
        ps.setString(19, row.speedDerivable());
        ps.setString(20, row.delFlag());
        ps.setString(21, row.srcRecordId());
        ps.setString(22, row.loadBatch());
    }

    private static void setDecimal(PreparedStatement ps, int index, java.math.BigDecimal value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Double nullableDouble(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    /** 一行 STG 药品明细 */
    private record SourceRow(long id, String srcRecordId, String executeId, String patientId,
                             String drugCode, String drugName, String drugDose,
                             String drugDoseUnit, Double liquidAmount, Integer isMaster) {
        FactMedicationMapper.SourceRow toStgRow() {
            return new FactMedicationMapper.SourceRow(srcRecordId, executeId, patientId,
                    drugCode, drugName, drugDose, drugDoseUnit, liquidAmount, isMaster);
        }
    }

    private static final class Tally {
        private long loaded;
        private long filtered;
        private long quarantined;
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

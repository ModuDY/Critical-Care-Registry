package com.ccr.core;

import com.ccr.etl.EtlCheckpoint;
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
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 将本批 {@code stg_patient_info_lis_item} 写入住院级 {@code fact_lab}。 */
public class FactLabLoader {

    public static final String TASK_CODE = "etl_fact_lab";

    /** 本装载器读的 STG 表；消费水位线的键与它绑定 */
    private static final String STG_TABLE = "stg_patient_info_lis_item";
    static final int CHUNK_SIZE = 5_000;
    private static final int MAX_REASON_KINDS = 20;
    private static final Logger log = LoggerFactory.getLogger(FactLabLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;
    private final EtlCheckpoint checkpoint;

    public FactLabLoader(Supplier<DataSource> researchProvider, String db, boolean mysqlDialect) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.mysqlDialect = mysqlDialect;
        this.checkpoint = new EtlCheckpoint(db);
    }

    /**
     * 装载本批检验事实。中断后以同批号重跑会从检查点继续（详见 {@link EtlCheckpoint}）。
     * 每 5000 行提交一次，避免百万级检验形成单个超长事务；失败任务不会被下游领取。
     */
    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                // 区间下界：> 已消费、<= 本批（见 ConsumeStart）
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                        List.of(STG_TABLE), db);
                long source = countSource(c, from, loadBatch);
                if (source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                Context context = readContext(c);
                if (context.encounters().isEmpty()) {
                    throw new SQLException("fact_lab 源批次非空，但 ICU 住院白名单为空；请先完成 CORE 维表");
                }
                if (context.items().isEmpty()) {
                    throw new SQLException("fact_lab 源批次非空，但 dim_item 没有 source_module=lab 的项目");
                }
                FactLabMapper mapper = new FactLabMapper(
                        context.encounters(), context.items(), loadBatch);

                // 【断点续跑】与 FactObservationLoader 同一套机制（详见 EtlCheckpoint 注释）。
                // fact_lab 的 STG 源 206 万行，同样属于「跑很久、中途一断就归零」的量级。
                long resumeFrom = checkpoint.readLong(c, TASK_CODE, loadBatch);
                if (resumeFrom > 0) {
                    log.info("fact_lab 断点续跑：批次 {} 从源 id > {} 继续", loadBatch, resumeFrom);
                } else {
                    long deleted = deleteBatch(c, from, loadBatch);
                    if (deleted > 0) {
                        log.info("fact_lab 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                    }
                }

                Tally tally = new Tally();
                long cursor = resumeFrom;
                while (true) {
                    List<SourceRow> rows = readChunk(c, from, loadBatch, cursor);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunk(c, mapper, rows, tally);
                    c.commit();
                    // 数据已提交后再记检查点：反了会永久跳过一段（详见 EtlCheckpoint）
                    checkpoint.write(c, TASK_CODE, loadBatch, String.valueOf(cursor),
                            tally.loaded);
                }

                // 源侧逻辑删除的行必须计入「明确过滤」，否则对账永远差这一截。
                // 它们是 STG 里有、但读取时被 src_del_flag='0' 排除掉的行。
                long srcDeleted = countSrcDeleted(c, from, loadBatch);
                List<String> reasons = new java.util.ArrayList<>(tally.reasons());
                if (srcDeleted > 0) {
                    reasons.add(srcDeleted + " 行：源侧已逻辑删除（src_del_flag<>0），"
                            + "STG 阶段按该列过滤源表要慢 77–260 倍，故在此排除");
                }
                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered + srcDeleted, tally.quarantined, reasons);
                if (rec.balanced()) {
                    log.info("fact_lab 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }

                // 消费水位线只在对账平衡时推进。fact_lab 的 STG 源 206 万行，
                // 推进早了会让漏掉的那段永远不再被读。
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_TABLE, loadBatch);
                } else {
                    log.warn("fact_lab 对账未通过，消费水位线不推进");
                }
                // 【清理旧批次，需在 commit 前】理由与三前提详见 {@link BatchRetention}：
                // 批号按日期生成，而装载只删本批，换批号重跑会让新旧批次
                // 在表里静默共存（主键含 load_batch，不报错也不冲突），
                // 查询时同一行被算两遍。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, "fact_lab", loadBatch, mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_lab 对账未通过，保留旧批次不清理（重复会留在表中）");
                }
                // 【clear 之后必须 commit】
                // 外层连接是 autoCommit=false，clear 的 DELETE 若不提交，
                // 连接关闭时会回滚，检查点就留在最后一批的位置上。
                // 后果极隐蔽：下次同批重跑会认为「已经跑到 cursor=X」，
                // 于是从 X 之后开始，前面全部数据被静默跳过，
                // 而对账依然通过（分母也按同一游标算）。实测踩到过一次：
                // A 院 fact_lab 跑完后残留 cursor=5735213 / loaded=76,262。
                //
                // 注意：purgeOtherBatches 的 DELETE 与外层连接共用这个事务，
                // 一并由下面这行 commit 提交；漏掉 commit 会让清理静默失效。
                checkpoint.clear(c, TASK_CODE, loadBatch);
                c.commit();
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 回滚不能覆盖主因（连接断掉时回滚也会失败），详见 SafeRollback
                SafeRollback.attempt(c, e);
                throw e;
            }
        }
    }

    /** STG 待消费区间全部行数（对账分母，含源侧已逻辑删除的行） */
    private long countSource(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_patient_info_lis_item"
                + " WHERE " + batchRangePredicate();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindBatchRange(ps, 1, fromBatch, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * STG 的批号匹配条件：兼容分片批号。
     *
     * <p>LIS 的 STG 抽取按 {@code lis_item_code} 分成三片，每片的 {@code load_batch}
     * 是 {@code <批次>@s0 / @s1 / @s2}（见 {@code StgExtractor} 注释：分片必须用独立批号，
     * 否则第二片清理会把第一片的行删掉）。
     *
     * <p><b>若仍写死等值匹配 {@code = base}，事实层只能看到基础批号的行</b>
     * ——分片抽取下这样的行一行都没有，结果是「抽取成功、事实层 0 行」且不报错。
     *
     * <p><b>不用 {@code LIKE 'base%'}：</b>那会误匹配 {@code base} 后面跟任意字符的批号，
     * 例如 {@code base-old}、{@code base2}。分片后缀一定以 {@code @s} 开头，
     * 因此用「等值 或 等值 + {@code @s} 开头的任意后缀」两个条件，边界明确。
     *
     * <p><b>后缀必须允许出现多次（{@code @s%} 而不是 {@code @s_}）：</b>
     * 实测出现过 {@code lis-verify-20261101@s2@s0}——补抽单片时调用方手工拼了一层，
     * {@code StgExtractor} 又按分片下标加了一层。只匹配单层后缀会让这一整片
     * 检验（41 万行肌酐）永远装不进 {@code fact_lab}，而对账显示「源 0 = 入仓 0，通过」。
     *
     * @return 含两个 {@code ?} 占位符的条件
     */
    private static String batchPredicate() {
        return "(load_batch = ? OR load_batch LIKE ?)";
    }

    /**
     * 区间 + 分片后缀的批号条件（消费水位线版）。
     *
     * <p><b>为什么不能直接把 {@code batchPredicate()} 换成 {@code load_batch > ? AND <= ?}：</b>
     * 分片批号带 {@code @s<i>} 后缀，而 {@code '@'}(0x40) 小于任何数字，
     * 于是字典序下 {@code 20261208@s0} 排在 {@code 20261208} 与 {@code 20261209} 之间 ——
     * 但 {@code 20261207@s0} 会大于 {@code 20261207}，被误纳入下界之上；
     * 反之 {@code 20261209@s0} 会大于 {@code 20261209}，被上界漏掉。
     * 这两侧各错一次，实测推演已确认（{@code 20261207@s0} 误纳、{@code 20261209@s0} 漏读）。
     *
     * <p>故写成「基础批号落在开区间内」<b>或</b>「恰好是本批的分片」：
     * <pre>
     *   (load_batch > ?  AND load_batch NOT LIKE ?)      -- 严格大于下界基础批号，且不是它的分片
     *   AND (load_batch &lt; ? OR load_batch = ? OR load_batch LIKE ?)  -- 小于上界，或是上界本身/其分片
     * </pre>
     * 第一个 {@code NOT LIKE ?} 是关键：它把「下界那一批的分片」排除掉，
     * 因为那一批已经消费过了（水位线记的是基础批号，分片属于同一批）。
     *
     * @return 含 5 个占位符的条件
     */
    private static String batchRangePredicate() {
        return "(load_batch > ? AND load_batch NOT LIKE ?)"
                + " AND (load_batch < ? OR load_batch = ? OR load_batch LIKE ?)";
    }

    /**
     * 绑定 {@link #batchRangePredicate()} 的五个参数。
     *
     * @param fromBatch 已消费到的批号（不含）；空串表示不限下界
     */
    private static void bindBatchRange(PreparedStatement ps, int startIndex,
                                       String fromBatch, String loadBatch) throws SQLException {
        String baseFrom = baseBatch(fromBatch);
        String baseTo = baseBatch(loadBatch);
        ps.setString(startIndex, baseFrom == null ? "" : baseFrom);
        // 下界那一批的分片要排除（它属于已消费的批次）
        ps.setString(startIndex + 1, (baseFrom == null ? "" : baseFrom) + "@s%");
        ps.setString(startIndex + 2, baseTo);
        ps.setString(startIndex + 3, baseTo);
        // 上界那一批的分片（可多层后缀，见 batchPredicate 注释）
        ps.setString(startIndex + 4, baseTo + "@s%");
    }

    /** 绑定 {@link #batchPredicate()} 的两个参数 */
    private static void bindBatch(PreparedStatement ps, String loadBatch) throws SQLException {
        String base = baseBatch(loadBatch);
        ps.setString(1, base);
        // 以 @s 开头即可（可多层），不会误匹配 base_other 这类批号
        ps.setString(2, base + "@s%");
    }

    /**
     * 基础批号：去掉全部 {@code @s<i>} 分片后缀。
     *
     * <p><b>必须去掉「全部」而不是只截第一个 {@code @}。</b>这一点踩过：
     * 补抽单片时若调用方手工拼了批号（{@code base@s2}），
     * {@code StgExtractor} 会再按分片下标加一层（{@code @s0}），
     * 落库成 {@code base@s2@s0}。只截第一个 {@code @} 得 {@code base}，
     * 而匹配条件 {@code base} / {@code base@s_} 都匹配不到 {@code base@s2@s0}，
     * 于是那一整片检验虽然抽进来了、却永远装不进 {@code fact_lab}——
     * 对账仍平衡、没有报错，只有「某个编码一行都没有」这一个症状。
     *
     * <p>去掉全部后缀后，无论批号被拼了几层都能匹配上。
     */
    static String baseBatch(String loadBatch) {
        if (loadBatch == null) {
            return null;
        }
        String s = loadBatch;
        while (true) {
            int at = s.lastIndexOf('@');
            if (at < 0) {
                return s;
            }
            String suffix = s.substring(at + 1);
            if (suffix.matches("s\\d+")) {
                s = s.substring(0, at);
            } else {
                // 结尾不是分片后缀，说明 @ 是批号本身的一部分
                return s;
            }
        }
    }

    /**
     * 源侧逻辑删除、因而在读取时被排除的行数。
     *
     * <p>必须单独数而不是让差额悬空：STG 阶段无法按 {@code del_flag} 过滤源表
     * （实测慢 77–260 倍，详见 {@link #readChunk}），所以这些行会躺在 STG 里。
     * 它们不会进 fact_lab，但对账必须能指认它们去哪了——
     * 否则每次都会报「N 行去向不明」，而对账一旦有常态差额，就再也发现不了真问题。
     */
    private long countSrcDeleted(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_patient_info_lis_item"
                + " WHERE " + batchRangePredicate() + " AND src_del_flag <> '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindBatchRange(ps, 1, fromBatch, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    private Context readContext(Connection c) throws SQLException {
        Map<String, List<FactLabMapper.EncounterLink>> encounters = new LinkedHashMap<>();
        String encounterSql = "SELECT m.in_hospital_serial_no, m.patient_id, e.id AS encounter_id"
                + " FROM " + db + ".map_encounter m"
                + " JOIN " + db + ".dim_encounter e"
                + " ON e.patient_id = m.patient_id"
                + " AND e.in_hospital_serial_no = m.in_hospital_serial_no"
                + " WHERE m.match_status = 'matched' AND m.del_flag = '0' AND e.del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(encounterSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String serial = rs.getString("in_hospital_serial_no");
                FactLabMapper.EncounterLink link = new FactLabMapper.EncounterLink(
                        rs.getLong("patient_id"), rs.getLong("encounter_id"));
                encounters.computeIfAbsent(serial, k -> new ArrayList<>()).add(link);
            }
        }

        Map<String, Long> items = new LinkedHashMap<>();
        String itemSql = "SELECT item_code, id FROM " + db + ".dim_item"
                + " WHERE source_module = 'lab'";
        try (PreparedStatement ps = c.prepareStatement(itemSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                items.put(rs.getString("item_code"), rs.getLong("id"));
            }
        }
        return new Context(encounters, items);
    }

    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        // 区间 + 分片后缀，与读取范围严格对齐
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM " + db + ".fact_lab WHERE " + batchRangePredicate())) {
            bindBatchRange(ps, 1, fromBatch, loadBatch);
            return ps.executeUpdate();
        }
    }

    /**
     * 两种方言都使用主键游标，避免大表 OFFSET 越翻越慢。
     *
     * <p><b>{@code src_del_flag} 过滤必须在这里做，而不是在 STG 抽取时。</b>
     * 干净连接逐项实测（同一数据、同行数，只差 WHERE 里有没有 del_flag）：
     * 无 del_flag 1.3–3.1 秒；带 del_flag 232–334 秒（77–260 倍）。
     * 行数完全相同说明该表几乎没有已删除行，过滤什么都没排除却极贵。
     * 故 STG 阶段不过滤、原样搬到 {@code src_del_flag}，由这里在 STG 上过滤。
     *
     * <p>漏掉这个过滤的后果是：源侧逻辑删除的检验会静默进入 fact_lab，
     * 而 CORE 以上再无任何地方检查它。
     *
     * <p><b>批号用 {@link #batchPredicate()} 而不是等值匹配</b>：LIS 的 STG 按
     * {@code lis_item_code} 分成三片，每片的 {@code load_batch} 带 {@code @s<i>} 后缀
     * （分片必须用独立批号，否则第二片清理会删掉第一片的行）。
     * 若这里写死 {@code load_batch = ?}，事实层在分片抽取下一行都读不到——
     * 表现为「抽取成功、事实层 0 行」且不报错。
     */
    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor) throws SQLException {
        String select = "SELECT id, src_record_id, in_hospital_serial_no, lis_item_code,"
                + " lis_item_result, lis_item_unit, check_time"
                + " FROM " + db + ".stg_patient_info_lis_item"
                // 区间 + 分片后缀，见 batchRangePredicate 的注释
                + " WHERE " + batchRangePredicate() + " AND id > ? AND src_del_flag = '0'"
                + " ORDER BY id";
        String sql = mysqlDialect
                ? select + " LIMIT " + CHUNK_SIZE
                : "SELECT * FROM (" + select + ") WHERE ROWNUM <= " + CHUNK_SIZE;

        List<SourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            // 批号区间条件占 5 个占位符，游标是第 6 个
            bindBatchRange(ps, 1, fromBatch, loadBatch);
            ps.setLong(6, cursor);
            ps.setFetchSize(CHUNK_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new SourceRow(rs.getLong("id"), rs.getString("src_record_id"),
                            rs.getString("in_hospital_serial_no"), rs.getString("lis_item_code"),
                            rs.getString("lis_item_result"), rs.getString("lis_item_unit"),
                            instant(rs, "check_time")));
                }
            }
        }
        return rows;
    }

    private void insertChunk(Connection c, FactLabMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        // 【DELETE+INSERT 而不是 REPLACE INTO】主键已改为只含业务键（2026-11-05），
        // 同业务键重复写入会撞主键。幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，
        // 但达梦不支持该语法（B 院生产实测解析报错），仓库既有约定
        // （dialect/common/replace_row.sql）正是「DM 用 DELETE+INSERT」。
        // 故在同一事务内先按业务键删本块命中的旧行、再整块插入：
        // 同键存在即覆盖、不存在即普通插入；全部列显式给值，不会抹成 NULL。
        //
        // 【事务边界】本方法在外层连接的事务里执行（load() 里 autoCommit=false，
        // 每个 chunk 写完才 commit），DELETE 与 INSERT 要么一起提交、要么一起回滚，
        // 不会出现「删了没插」的中间态。
        //
        // 【块内同键去重，后者为准】REPLACE 对块内重复业务键是「后写覆盖先写」，
        // 纯 INSERT 会撞主键；故按业务键去重（LinkedHashMap 保序、同键留最后一条）。
        // 对账口径不变：每个 ACCEPTED 源行仍各计一次 loaded。
        String deleteSql = "DELETE FROM " + db + ".fact_lab"
                + " WHERE encounter_id = ? AND item_id = ? AND check_time = ?"
                + " AND source_type = ? AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + ".fact_lab (patient_id, encounter_id, item_id,"
                + " check_time, store_time, item_value, item_json_value, item_unit, raw_value,"
                + " comparator, parse_status, lis_item_code, source_type, del_flag,"
                + " src_record_id, load_batch) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        Map<BusinessKey, FactLabMapper.FactRow> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            FactLabMapper.StgRow row = new FactLabMapper.StgRow(source.srcRecordId(),
                    source.serialNo(), source.itemCode(), source.rawValue(), source.itemUnit(),
                    source.checkTime());
            FactLabMapper.Outcome outcome = mapper.map(row, loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactLabMapper.FactRow fact = outcome.row();
                    accepted.put(new BusinessKey(fact.encounterId(), fact.itemId(),
                            fact.checkTime(), fact.sourceType(), fact.srcRecordId()), fact);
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
                del.setLong(1, key.encounterId());
                del.setLong(2, key.itemId());
                del.setTimestamp(3, Timestamp.from(key.checkTime()));
                del.setString(4, key.sourceType());
                del.setString(5, key.srcRecordId());
                del.addBatch();
            }
            del.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            for (FactLabMapper.FactRow row : accepted.values()) {
                bind(ps, row);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** {@code fact_lab} 的业务键（= 表主键，2026-11-05 起不再含 load_batch）。 */
    private record BusinessKey(long encounterId, long itemId, Instant checkTime,
                               String sourceType, String srcRecordId) {
    }

    private static void bind(PreparedStatement ps, FactLabMapper.FactRow row) throws SQLException {
        ps.setLong(1, row.patientId());
        ps.setLong(2, row.encounterId());
        ps.setLong(3, row.itemId());
        ps.setTimestamp(4, Timestamp.from(row.checkTime()));
        ps.setTimestamp(5, Timestamp.from(row.storeTime()));
        if (row.itemValue() == null) {
            ps.setNull(6, Types.DECIMAL);
        } else {
            ps.setBigDecimal(6, row.itemValue());
        }
        ps.setString(7, row.itemJsonValue());
        ps.setString(8, row.itemUnit());
        ps.setString(9, row.rawValue());
        ps.setString(10, row.comparator() == null ? null : row.comparator().code());
        ps.setString(11, row.parseStatus().code());
        ps.setString(12, row.lisItemCode());
        ps.setString(13, row.sourceType());
        ps.setString(14, row.delFlag());
        ps.setString(15, row.srcRecordId());
        ps.setString(16, row.loadBatch());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private record Context(Map<String, List<FactLabMapper.EncounterLink>> encounters,
                           Map<String, Long> items) {
    }

    private record SourceRow(long id, String srcRecordId, String serialNo, String itemCode,
                             String rawValue, String itemUnit, Instant checkTime) {
    }

    /** 对账总数完整累计；原因种类限制展开数量，避免未知项目过多撑大任务日志。 */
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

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
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 将本批 {@code stg_abs_record_item} 写入住院级 {@code fact_bloodgas}（任务 T3.1）。
 *
 * <p>装载骨架与 {@link FactScoreLoader} / {@link FactLabLoader} 一致
 * （主键游标分页、同批幂等、逐块提交、对账），差异在三处：
 * 归属靠患者 + 时间窗、指标走 {@code dim_item(source_module='abs')} 白名单、
 * 时点缺失一律隔离。
 *
 * <p><b>【对账口径的关键点】源总数必须覆盖整个批次，包括不在取数范围的那 11 项。</b>
 * 血气面板实测 14 项、单表 153 万行，本层只收 3 项。若把「源总数」定义成
 * 「面板三项的行数」，那 122 万行非取数项就<b>既不进任一桶、也不出现在原因里</b>——
 * 对账等式永远对不上，而且没人知道差额去哪了。正确做法是把它们作为
 * 「明确过滤」计入：这是我们主动决定的取数范围，不是丢数据。
 */
public class FactBloodgasLoader {

    public static final String TASK_CODE = "etl_fact_bloodgas";

    /** 本装载器读的 STG 表；消费水位线的键与它绑定 */
    private static final String STG_TABLE = "stg_abs_record_item";

    /** dim_item 里血气字典的模块名，与 {@code DimAbsItemLoader.SOURCE_MODULE} 必须一致 */
    public static final String ITEM_SOURCE_MODULE = "abs";

    static final int CHUNK_SIZE = 5_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactScoreLoader} */
    static final int DELETE_CHUNK = 20_000;
    private static final int MAX_REASON_KINDS = 20;
    private static final Logger log = LoggerFactory.getLogger(FactBloodgasLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

    public FactBloodgasLoader(Supplier<DataSource> researchProvider, String db,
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

        // 外层只做统计与清理，保持自动提交；每批读写在独立连接内完成，
        // 避免「单连接总生命周期过长被服务端切断」（同 FactScoreLoader 的实测结论）
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                        List.of(STG_TABLE), db);
                long source = countSource(c, from, loadBatch, null);
                if (source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                // 前置校验必须早于删除旧事实：顺序反了会先毁掉上一批再报错
                Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_bloodgas 源批次非空，但 dim_stay 为空；请先完成 CORE 维表");
                }
                DictionarySnapshot dictionary = readDictionary(c);
                Map<String, Long> items = dictionary.itemIdsByCode();
                if (items.isEmpty()) {
                    throw new SQLException("dim_item 没有 source_module=abs 的项目；"
                            + "请先跑 etl_dim_abs_items 同步血气字典");
                }
                // 【按角色解析，不按硬编码编码】两院血气字典编码体系完全不同：
                // A 院 PaO2=502842 / FiO2=11010272 / Lac=505845；
                // B 院 p02=103 / 无 FiO2 项 / Lac=108。
                // 硬编码在 B 院一项都命中不了，且不报错，只是血气整段为空。
                BloodgasItemResolver.Resolution resolution = dictionary.resolution();
                if (!resolution.complete()) {
                    throw new SQLException("dim_item(abs) 缺少血气必需项 "
                            + resolution.missingRequired()
                            + "（已解析到的编码: " + resolution.codeByRole() + "）；"
                            + "缺项会让该指标整段丢失且不报错，故直接失败。"
                            + "请检查 config_abs_item 后重跑 etl_dim_abs_items");
                }
                for (String code : resolution.panelCodes()) {
                    if (!items.containsKey(code)) {
                        throw new SQLException("血气面板解析出编码 " + code
                                + "，但 dim_item(abs) 里没有它；请重跑 etl_dim_abs_items");
                    }
                }
                for (String note : resolution.notes()) {
                    log.info("fact_bloodgas 面板解析：{}", note);
                }

                FactBloodgasMapper mapper = new FactBloodgasMapper(stays, items, resolution,
                        loadBatch);

                long deleted = deleteBatch(c, from, loadBatch);
                if (deleted > 0) {
                    log.info("fact_bloodgas 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                // 非取数面板项：明确过滤，计入对账，不让差额悬空。
                // 用解析出的真实编码集合统计，而不是 A 院硬编码——
                // 否则在 B 院会把「面板外项」永远算成整批，等式虽平衡但过滤口径是错的。
                List<String> panelCodes = new ArrayList<>(resolution.panelCodes());
                long outOfPanel = source - countSource(c, from, loadBatch, panelCodes);
                if (outOfPanel > 0) {
                    tally.filtered += outOfPanel;
                    tally.note("过滤", "血气面板其余项不在本层取数范围（只收 "
                            + resolution.codeByRole() + " 对应项）");
                }

                long cursor = 0;
                while (true) {
                    List<SourceRow> rows = readChunkFresh(cursor, from, loadBatch, panelCodes);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(mapper, rows, tally);
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_bloodgas 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }

                // 消费水位线只在对账平衡时推进（推进早了会把没搬完的批次永久标成已消费）
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_TABLE, loadBatch);
                } else {
                    log.warn("fact_bloodgas 对账未通过，消费水位线不推进");
                }

                // 【清理旧批次】理由与三前提详见 {@link BatchRetention} 与
                // FactScoreLoader 同处注释。实测真库两张批次共存：
                // full-20261101 307,669 行 + prod-20261101 9,474 行，
                // 业务键 307,669 —— 那 9,474 行是重复。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, "fact_bloodgas", loadBatch,
                            mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_bloodgas 对账未通过，保留旧批次不清理（重复会留在表中）");
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 外层是自动提交连接，不能 rollback；各批已在自己的事务里提交或回滚。
                // 失败后以同批号重跑即可（开头会清理本批全部行）。
                log.error("fact_bloodgas 装载失败，已落库批次需以同批号重跑（batch={}）: {}",
                        loadBatch, e.toString());
                throw e;
            }
        }
    }

    /**
     * 统计本批行数。
     *
     * @param panelCodes 为 {@code null} 表示整批；否则只统计这些编码
     */
    private long countSource(Connection c, String fromBatch, String loadBatch,
                             List<String> panelCodes) throws SQLException {
        // 分母按区间算，与 readChunk 的取数范围一致（见 ConsumeStart）
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_abs_record_item"
                + " WHERE load_batch > ? AND load_batch <= ?"
                + (panelCodes == null ? ""
                : " AND item_code IN ('" + String.join("','", panelCodes) + "')");
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 读停留窗口。与 {@link FactScoreLoader} 完全同一套口径——
     * 评分与血气都要处理「一个患者多段停留」，两处若口径不一致，
     * 同一患者在两张事实表里会被归到不同停留，交叉分析就错了。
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
     * 一次查询读出字典项目：编码 → 代理键，同时组成解析器所需的 {@link BloodgasItemResolver.ItemRef}。
     *
     * <p><b>为什么只查一次：</b>编码解析与代理键查找读的是同一张表、同一批行。
     * 分两次查会在两次之间可能出现字典变更（任务并发），
     * 解析用旧集合、写库用新集合，结果就是「解析出的编码在代理键表里没有」。
     *
     * <p><b>必须带 item_name：</b>未登记编码的新院区靠名称兜底，
     * 只查编码会让「编码体系不同」变成永久性失配。
     */
    private DictionarySnapshot readDictionary(Connection c) throws SQLException {
        Map<String, Long> items = new LinkedHashMap<>();
        List<BloodgasItemResolver.ItemRef> refs = new ArrayList<>();
        String sql = "SELECT item_code, item_name, id FROM " + db + ".dim_item"
                + " WHERE source_module = '" + ITEM_SOURCE_MODULE + "' AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = rs.getString("item_code");
                if (code == null || code.isBlank()) {
                    continue;
                }
                String trimmed = code.trim();
                long id = rs.getLong("id");
                items.put(trimmed, id);
                refs.add(new BloodgasItemResolver.ItemRef(trimmed, rs.getString("item_name"), id));
            }
        }
        return new DictionarySnapshot(items, BloodgasItemResolver.resolve(refs));
    }

    /** 字典一次性快照：代理键表 + 面板解析结果。 */
    private record DictionarySnapshot(Map<String, Long> itemIdsByCode,
                                      BloodgasItemResolver.Resolution resolution) {
    }

    /** 用新连接读一批，避免单连接跨批存活 */
    private List<SourceRow> readChunkFresh(long cursor, String fromBatch, String loadBatch,
                                           List<String> panelCodes) throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            return readChunk(c, fromBatch, loadBatch, cursor, panelCodes);
        }
    }

    /** 用新连接写一批；独立事务，写完即提交 */
    private void insertChunkFresh(FactBloodgasMapper mapper, List<SourceRow> rows, Tally tally)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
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

    /**
     * 分批清理本批旧数据，理由同 {@code FactScoreLoader.deleteBatch()}：
     * 重跑时本批可能有数十万行，单条 DELETE 会撞 A 院约 15 秒的单语句窗口。
     */
    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与读取范围对齐（不动已消费的历史批次）
        String sql = "DELETE FROM " + db + ".fact_bloodgas"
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

    /**
     * 分页读 STG 血气。
     *
     * <p><b>只取面板三项，过滤放在 SQL 里：</b>STG 血气表实测 153 万行、
     * 14 项面板。全量读进来再在 Java 里筛会让装载时间放大 4 倍以上，
     * 且毫无收益。放 SQL 里后通道从「读 153 万」降到「读 31 万」。
     *
     * <p><b>{@code src_patient_id} 必须由 STG 提供</b>（见 {@code StgMappings.abs()}）：
     * 源明细表 21 列里既无 {@code patient_id} 也无时间列，两者都在上级单。
     * 若 STG 没有铺平这一列，本层就只能再关联一次源库，而那条关联键
     * 在源侧没有索引——实测 200 行要 8 秒。
     */
    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor, List<String> panelCodes) throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, abs_patient_count,"
                + " src_abs_record_id, sample_time, item_code, item_value, item_unit"
                + " FROM " + db + ".stg_abs_record_item"
                // 区间取数：> 已消费、<= 本批（见 ConsumeStart）
                + " WHERE load_batch > ? AND load_batch <= ? AND id > ? AND item_code IN ('"
                + String.join("','", panelCodes) + "') ORDER BY id";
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
                            rs.getString("src_patient_id"),
                            intOrNull(rs, "abs_patient_count"),
                            rs.getString("src_abs_record_id"),
                            rs.getString("item_code"), rs.getString("item_value"),
                            rs.getString("item_unit"), instant(rs, "sample_time")));
                }
            }
        }
        return rows;
    }

    private static Integer intOrNull(ResultSet rs, String column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : Integer.valueOf(v);
    }

    private void insertChunk(Connection c, FactBloodgasMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        // 【DELETE+INSERT 而不是 REPLACE INTO】
        // 主键已改为只含业务键（2026-11-05），批号退出唯一性判定；
        // 同业务键重复写入会撞主键，而重跑与增量追加都会遇到。
        // 幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，但达梦不支持该语法
        // （B 院生产实测解析报错），仓库既有约定（dialect/common/replace_row.sql）
        // 正是「DM 用 DELETE+INSERT」。故在同一事务内先按业务键删本块命中的旧行、
        // 再整块插入：同键存在即覆盖、不存在即普通插入；全部列显式给值，不会抹成 NULL。
        //
        // 【事务边界】DELETE 与 INSERT 在同一连接、同一事务里（见 insertChunkFresh），
        // 要么一起提交、要么一起回滚，不会出现「删了没插」的中间态。
        //
        // 【块内同键去重，后者为准】REPLACE 对块内重复业务键是「后写覆盖先写」，
        // 纯 INSERT 会撞主键；故按业务键去重（LinkedHashMap 保序、同键留最后一条）。
        // 对账口径不变：每个 ACCEPTED 源行仍各计一次 loaded。
        String deleteSql = "DELETE FROM " + db + ".fact_bloodgas"
                + " WHERE stay_id = ? AND item_id = ? AND item_time = ?"
                + " AND source_type = ? AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + ".fact_bloodgas (stay_id, patient_id, encounter_id,"
                + " item_id, item_time, store_time, item_value, item_json_value, item_unit,"
                + " source_type, del_flag, src_record_id, load_batch)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        Map<BusinessKey, FactBloodgasMapper.FactRow> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            FactBloodgasMapper.Outcome outcome = mapper.map(source.toStgRow(), loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactBloodgasMapper.FactRow fact = outcome.row();
                    accepted.put(new BusinessKey(fact.stayId(), fact.itemId(),
                            fact.itemTime(), fact.sourceType(), fact.srcRecordId()), fact);
                    tally.loaded++;
                    if (outcome.reason() != null) {
                        tally.note("DQ标记", outcome.reason());
                    }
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
                del.setLong(2, key.itemId());
                del.setTimestamp(3, Timestamp.from(key.itemTime()));
                del.setString(4, key.sourceType());
                del.setString(5, key.srcRecordId());
                del.addBatch();
            }
            del.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            for (FactBloodgasMapper.FactRow row : accepted.values()) {
                bind(ps, row);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** {@code fact_bloodgas} 的业务键（= 表主键，2026-11-05 起不再含 load_batch）。 */
    private record BusinessKey(long stayId, long itemId, Instant itemTime, String sourceType,
                               String srcRecordId) {
    }

    private static void bind(PreparedStatement ps, FactBloodgasMapper.FactRow row)
            throws SQLException {
        ps.setLong(1, row.stayId());
        ps.setLong(2, row.patientId());
        ps.setLong(3, row.encounterId());
        ps.setLong(4, row.itemId());
        ps.setTimestamp(5, Timestamp.from(row.itemTime()));
        if (row.storeTime() == null) {
            ps.setNull(6, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(6, Timestamp.from(row.storeTime()));
        }
        if (row.itemValue() == null) {
            ps.setNull(7, Types.DECIMAL);
        } else {
            ps.setBigDecimal(7, row.itemValue());
        }
        ps.setString(8, row.itemJsonValue());
        ps.setString(9, row.itemUnit());
        ps.setString(10, row.sourceType());
        ps.setString(11, row.delFlag());
        ps.setString(12, row.srcRecordId());
        ps.setString(13, row.loadBatch());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** 一行 STG 血气；{@code patientId} 由 STG 铺平的上级 {@code patient_id}。 */
    private record SourceRow(long id, String srcRecordId, String patientId,
                             Integer absPatientCount, String srcAbsRecordId, String itemCode,
                             String itemValue, String itemUnit, Instant sampleTime) {
        FactBloodgasMapper.StgRow toStgRow() {
            return new FactBloodgasMapper.StgRow(srcRecordId, patientId, absPatientCount,
                    srcAbsRecordId, itemCode, itemValue, itemUnit, sampleTime);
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

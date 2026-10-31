package com.ccr.core;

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
    static final int CHUNK_SIZE = 5_000;
    private static final int MAX_REASON_KINDS = 20;
    private static final Logger log = LoggerFactory.getLogger(FactLabLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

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
    }

    /**
     * 同批重跑先删除本批事实，再按 STG 主键游标重做。
     * 每 5000 行提交一次，避免百万级检验形成单个超长事务；失败任务不会被下游领取。
     */
    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                long source = countSource(c, loadBatch);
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

                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("fact_lab 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                long cursor = 0;
                while (true) {
                    List<SourceRow> rows = readChunk(c, loadBatch, cursor);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunk(c, mapper, rows, tally);
                    c.commit();
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_lab 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private long countSource(Connection c, String loadBatch) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_patient_info_lis_item WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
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
                + " WHERE source_module = 'lab' AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(itemSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                items.put(rs.getString("item_code"), rs.getLong("id"));
            }
        }
        return new Context(encounters, items);
    }

    private long deleteBatch(Connection c, String loadBatch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM " + db + ".fact_lab WHERE load_batch = ?")) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    /** 两种方言都使用主键游标，避免大表 OFFSET 越翻越慢。 */
    private List<SourceRow> readChunk(Connection c, String loadBatch, long cursor)
            throws SQLException {
        String select = "SELECT id, src_record_id, in_hospital_serial_no, lis_item_code,"
                + " lis_item_result, lis_item_unit, check_time"
                + " FROM " + db + ".stg_patient_info_lis_item"
                + " WHERE load_batch = ? AND id > ? ORDER BY id";
        String sql = mysqlDialect
                ? select + " LIMIT " + CHUNK_SIZE
                : "SELECT * FROM (" + select + ") WHERE ROWNUM <= " + CHUNK_SIZE;

        List<SourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            ps.setLong(2, cursor);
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
        String sql = "INSERT INTO " + db + ".fact_lab (patient_id, encounter_id, item_id,"
                + " check_time, store_time, item_value, item_json_value, item_unit, raw_value,"
                + " comparator, parse_status, lis_item_code, source_type, del_flag,"
                + " src_record_id, load_batch) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int pending = 0;
            for (SourceRow source : rows) {
                FactLabMapper.StgRow row = new FactLabMapper.StgRow(source.srcRecordId(),
                        source.serialNo(), source.itemCode(), source.rawValue(), source.itemUnit(),
                        source.checkTime());
                FactLabMapper.Outcome outcome = mapper.map(row, loadedAt);
                switch (outcome.status()) {
                    case ACCEPTED -> {
                        bind(ps, outcome.row());
                        ps.addBatch();
                        pending++;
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
            if (pending > 0) {
                ps.executeBatch();
            }
        }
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

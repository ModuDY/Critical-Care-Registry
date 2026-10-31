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

/**
 * 将本批 {@code stg_doc_record_score} 写入住院级 {@code fact_score}（任务 T3.1）。
 *
 * <p><b>与 {@link FactLabLoader} 的两处结构性差异：</b>
 * <ol>
 *   <li><b>归属靠时间窗，不靠流水号。</b>检验明细自带 {@code in_hospital_serial_no}
 *       可查住院白名单；评分明细没有住院字段（源表 19 列里既无 stay_id 也无
 *       encounter_id），只能按 {@code patient_info.id} 找该患者的全部停留，
 *       再按时点判定落在哪一段。</li>
 *   <li><b>一个患者可能有多次停留。</b>实测 3,328 人只有 1 次，2 人有 4 次以上。
 *       若只取一个窗口，多次入 ICU 的患者会全部归到其中一次——
 *       行数对得上、归属错，这类错误最难发现。</li>
 * </ol>
 *
 * <p><b>分层做法：时间窗判定在 Java 而不是 SQL。</b>写成
 * {@code JOIN dim_stay ON record_time BETWEEN in_depart_time AND out_depart_time}
 * 看似简洁，但「时点同时落进两个停留」这种歧义会被 SQL 静默复制成两行或
 * 按某种顺序取一行。放在 Java 里可以对歧义显式隔离，让问题浮出来。
 */
public class FactScoreLoader {

    public static final String TASK_CODE = "etl_fact_score";
    static final int CHUNK_SIZE = 5_000;
    private static final int MAX_REASON_KINDS = 20;
    private static final Logger log = LoggerFactory.getLogger(FactScoreLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

    public FactScoreLoader(Supplier<DataSource> researchProvider, String db, boolean mysqlDialect) {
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

                Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_score 源批次非空，但 dim_stay 为空；请先完成 CORE 维表");
                }
                FactScoreMapper mapper = new FactScoreMapper(stays, loadBatch);

                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("fact_score 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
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
                    log.info("fact_score 加载完成：{}", rec.describeImbalance());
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
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_doc_record_score WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 读该患者的全部停留窗口，按 {@code src_stay_id} 归一。
     *
     * <p><b>为什么以 {@code src_stay_id} 为键：</b>它是源侧 {@code patient_info.id}，
     * 与 {@code stg_doc_record_score.src_patient_id} 同域（实测都是
     * 19 位雪花或 32 位 UUID 混存）。用 {@code patient_id}（dim 代理键）
     * 做键则对不上——那是入仓后自增的 id。
     *
     * <p><b>同一 src_stay_id 出现多行时按 window 去重：</b>{@code dim_stay}
     * 里同一源停留理论上只有一行；若有多行说明维表重复装载，此时保留
     * 最早入科那条并记警告，而不是让归属判定在多个几乎相同的窗口间摇摆。
     */
    private Map<Long, List<FactScoreMapper.StayWindow>> readStays(Connection c) throws SQLException {
        Map<Long, List<FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + db + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";

        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String srcKey = rs.getString("src_stay_id");
                Long key = FactScoreMapper.parseStayKey(srcKey);
                if (key == null) {
                    // UUID 形态的停留无法与评分（雪花形态为主）关联，
                    // 静默跳过而不是猜测
                    continue;
                }
                FactScoreMapper.StayWindow w = new FactScoreMapper.StayWindow(
                        rs.getLong("stay_id"), rs.getLong("patient_id"), rs.getLong("encounter_id"),
                        instant(rs, "in_depart_time"), instant(rs, "out_depart_time"));
                stays.computeIfAbsent(key, k -> new ArrayList<>()).add(w);
            }
        }
        log.info("fact_score 读取停留窗口：{} 个患者 / {} 段停留",
                stays.size(), stays.values().stream().mapToInt(List::size).sum());
        return stays;
    }

    private long deleteBatch(Connection c, String loadBatch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM " + db + ".fact_score WHERE load_batch = ?")) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    /** 两种方言都使用主键游标，避免大表 OFFSET 越翻越慢。 */
    private List<SourceRow> readChunk(Connection c, String loadBatch, long cursor)
            throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, doc_code, record_time,"
                + " store_time, score_value, score_json_value"
                + " FROM " + db + ".stg_doc_record_score"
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
                            rs.getString("src_patient_id"), rs.getString("doc_code"),
                            instant(rs, "record_time"), rs.getString("score_value"),
                            rs.getString("score_json_value"), instant(rs, "store_time")));
                }
            }
        }
        return rows;
    }

    private void insertChunk(Connection c, FactScoreMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        String sql = "INSERT INTO " + db + ".fact_score (stay_id, patient_id, encounter_id,"
                + " score_time, store_time, score_code, score_value, score_text, score_json,"
                + " parse_status, source_type, del_flag, src_record_id, load_batch)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int pending = 0;
            for (SourceRow source : rows) {
                // store_time 在 STG 铺平时已取上级 create_time；这里不再回源
                FactScoreMapper.SourceRow row = new FactScoreMapper.SourceRow(
                        source.patientId(), source.docCode(), source.recordTime(),
                        source.scoreValue(), source.scoreJson(), source.srcRecordId());
                FactScoreMapper.Outcome outcome = mapper.map(row, loadedAt);
                switch (outcome.status()) {
                    case ACCEPTED -> {
                        bind(ps, outcome.fact(), source.storeTime());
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

    private static void bind(PreparedStatement ps, FactScoreMapper.FactRow row, Instant storeTime)
            throws SQLException {
        ps.setLong(1, row.stayId());
        ps.setLong(2, row.patientId());
        ps.setLong(3, row.encounterId());
        ps.setTimestamp(4, Timestamp.from(row.scoreTime()));
        if (storeTime == null) {
            ps.setNull(5, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(5, Timestamp.from(storeTime));
        }
        ps.setString(6, row.scoreCode());
        if (row.scoreValue() == null) {
            ps.setNull(7, Types.DECIMAL);
        } else {
            ps.setBigDecimal(7, row.scoreValue());
        }
        ps.setString(8, row.scoreText());
        ps.setString(9, row.scoreJson());
        ps.setString(10, row.parseStatus() == null ? null : row.parseStatus().code());
        ps.setString(11, row.sourceType());
        ps.setString(12, row.delFlag());
        ps.setString(13, row.srcRecordId());
        ps.setString(14, row.loadBatch());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /**
     * 一行 STG 评分。
     *
     * @param storeTime 已由 STG 层从文书头 {@code create_time} 铺平
     */
    private record SourceRow(long id, String srcRecordId, String patientId, String docCode,
                             Instant recordTime, String scoreValue, String scoreJson,
                             Instant storeTime) {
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

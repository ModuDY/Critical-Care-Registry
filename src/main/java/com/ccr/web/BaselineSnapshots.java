package com.ccr.web;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.DatasetBuilderService.FreezeRequest;
import com.ccr.web.stats.Table1Service;
import com.ccr.web.stats.Table1Plan;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 与自定义宽表同版本的 Table 1。读取历史结果不依赖当前课题条件、派生表或统计算法。 */
public final class BaselineSnapshots {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String db;
    private final ManifestService manifest;
    private final Table1Service tables;

    BaselineSnapshots(String db, ManifestService manifest, Table1Service tables) {
        this.db = db;
        this.manifest = manifest;
        this.tables = tables;
    }

    public static void checkSchema(Connection c, String db) throws SQLException {
        try (var ps = c.prepareStatement("SELECT dataset_code, result_json, snapshot_hash FROM "
                + db + ".research_baseline_snapshot WHERE 1=0")) {
            ps.executeQuery().close();
        }
    }

    /** 直接读取物化结果的列序，兼容没有 information_schema 的环境。 */
    List<String> columns(Connection c, String table) throws SQLException {
        try (var ps = c.prepareStatement("SELECT * FROM " + db + "." + table + " WHERE 1=0");
             var rs = ps.executeQuery()) {
            var meta = rs.getMetaData();
            List<String> names = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                names.add(meta.getColumnName(i));
            }
            return names;
        }
    }

    void save(Connection c, String code, String table, Table1Plan plan, FreezeRequest freeze,
              CohortFilter filter, String batch, long rows) throws SQLException {
        var result = tables.fromWide(c, db, table, plan, filter, batch);
        if (result.containsKey("error")) {
            throw new IllegalStateException(result.get("error").toString());
        }
        if (rows != ((Number) result.get("total")).longValue()
                || result.get("resultFingerprint") == null) {
            throw new IllegalStateException("无法核对基线表分母或结果摘要");
        }
        if (freeze.expected() != null && !freeze.expected().equals(result.get("resultFingerprint"))) {
            throw new IllegalStateException("结果与预览不一致，请重新生成表 1 并复核");
        }
        // 课题检索词可能含患者号。复现只展示有此条件，结果指纹仍按原始口径核对。
        if (filter.keyword() != null) {
            result.put("filter", filter.describe().stream()
                    .map(item -> item.startsWith("关键词：") ? "关键词：已隐藏" : item).toList());
        }
        if (freeze.previewKey() != null) {
            result.put("outputHeaders", plan.headers());
            result.put("outputRules", freeze.rules());
            result.put("enrollment", freeze.scope().enrollment() == null ? "ICU入科" : freeze.scope().enrollment().toString());
            result.put("selectedStays", freeze.scope().selected().stream().map(Object::toString).toList());
        }
        String json;
        try {
            json = JSON.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw new SQLException("基线表结果序列化失败", e);
        }
        String hash;
        try (var ps = c.prepareStatement("SELECT content_hash, hash_columns, snapshot_batch, table_name FROM "
                + db + ".research_dataset_manifest WHERE dataset_code = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (var rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("缺少快照清单，无法冻结");
                hash = digest(rs, code, table, batch, json);
            }
        }
        try (var ps = c.prepareStatement("INSERT INTO " + db + ".research_baseline_snapshot"
                + " (dataset_code, result_json, snapshot_hash, create_by, create_time) VALUES (?,?,?,?,?)")) {
            ps.setString(1, code);
            ps.setString(2, json);
            ps.setString(3, hash);
            ps.setString(4, freeze.actor());
            ps.setTimestamp(5, java.sql.Timestamp.from(java.time.Instant.now()));
            ps.executeUpdate();
        }
    }

    private static String digest(ResultSet rs, String code, String table, String batch, String json) throws SQLException {
        String content = rs.getString("content_hash");
        String columns = rs.getString("hash_columns");
        if (content == null || !content.matches("[0-9a-f]{64}") || columns == null || columns.isBlank()
                || !table.equals(rs.getString("table_name")) || batch == null
                || !batch.equals(rs.getString("snapshot_batch"))) {
            throw new IllegalStateException("宽表清单、批次或内容摘要缺失或不一致");
        }
        return ManifestService.sha256(String.join("\n", "baseline-v1", code, table, batch, columns, content, json));
    }

    static List<String> exportHeaders(Connection c, String db, String code, String table, List<String> columns)
            throws SQLException, java.io.IOException {
        if (code == null || !table.startsWith("research_ds_t1_")) return columns;
        String sql = "SELECT m.table_name, m.content_hash, m.hash_columns, m.snapshot_batch, b.result_json, b.snapshot_hash"
                + " FROM " + db + ".research_dataset_manifest m JOIN " + db + ".research_baseline_snapshot b"
                + " ON m.dataset_code=b.dataset_code WHERE m.dataset_code=? AND m.del_flag='0' AND b.del_flag='0'";
        try (var ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (var rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("缺少宽表快照");
                String json = rs.getString("result_json");
                if (!digest(rs, code, table, rs.getString("snapshot_batch"), json).equals(rs.getString("snapshot_hash"))
                        || !String.join(",", columns).equalsIgnoreCase(rs.getString("hash_columns"))) {
                    throw new SQLException("宽表列与快照不一致");
                }
                var headers = JSON.readTree(json).get("outputHeaders");
                if (headers == null) return columns;
                if (!headers.isArray() || headers.size() != columns.size()) throw new SQLException("宽表列数不一致");
                List<String> labels = new ArrayList<>();
                headers.forEach(h -> labels.add(h.asText()));
                return labels;
            }
        }
    }

    Map<String, Object> read(Connection c, String code) throws SQLException {
        String sql = "SELECT d.dataset_code, d.dataset_name, d.table_name AS physical_name,"
                + " d.snapshot_batch AS dataset_batch, d.row_count, d.last_build_time, d.project_code,"
                + " m.table_name, m.content_hash, m.hash_columns, m.snapshot_batch, b.result_json, b.snapshot_hash"
                + " FROM " + db + ".research_dataset d JOIN " + db + ".research_dataset_manifest m"
                + " ON d.dataset_code=m.dataset_code JOIN " + db + ".research_baseline_snapshot b"
                + " ON d.dataset_code=b.dataset_code WHERE d.dataset_code=? AND d.del_flag='0'"
                + " AND m.del_flag='0' AND b.del_flag='0' AND d.build_status='ready'";
        try (var ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (var rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("此版本没有可读取的冻结基线表");
                String table = rs.getString("physical_name");
                String batch = rs.getString("dataset_batch");
                String json = rs.getString("result_json");
                if (table == null || !table.matches("research_ds_t1_[a-z0-9_]{1,48}")
                        || !digest(rs, rs.getString("dataset_code"), table, batch, json)
                        .equals(rs.getString("snapshot_hash"))) {
                    throw new IllegalStateException("版本摘要不一致，已停止复现");
                }
                var cols = columns(c, table);
                if (!String.join(",", cols).equals(rs.getString("hash_columns"))
                        || !rs.getString("content_hash").equals(manifest.contentHash(c, table, cols))) {
                    throw new IllegalStateException("宽表内容或列已变化，已停止复现");
                }
                Map<String, Object> result = JSON.readValue(json, new TypeReference<>() {});
                if (!Objects.equals(batch, result.get("snapshotBatch"))
                        || ((Number) result.get("total")).longValue() != rs.getLong("row_count")) {
                    throw new IllegalStateException("批次或样本量与登记不一致，已停止复现");
                }
                result.put("datasetCode", rs.getString("dataset_code"));
                result.put("datasetName", rs.getString("dataset_name"));
                result.put("projectCode", rs.getString("project_code"));
                result.put("frozenAt", rs.getTimestamp("last_build_time").toInstant().toString());
                return result;
            }
        } catch (JsonProcessingException e) {
            throw new SQLException("基线表快照格式异常", e);
        }
    }
}

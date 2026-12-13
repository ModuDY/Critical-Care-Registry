package com.ccr.web;

import com.ccr.core.FactLabLoader;
import com.ccr.etl.stg.StgMappings;
import com.ccr.web.cohort.DerivedSnapshot;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 检验暂存表按批号分片。住院、字典等关联仅在数据库内完成。 */
final class LabCoverageReview {
    private LabCoverageReview() {}

    /** 兼容原接口：最新写入批次，每片从头取样。 */
    static Map<String, Object> read(Connection c, String stg, String core) throws SQLException {
        return HistoryGapReview.read(c, stg, core, HistoryGapReview.Source.LAB, "latestBatch");
    }

    static List<String> parts(Connection c, String table, boolean earliest) throws SQLException {
        String latest;
        String order = earliest ? " ASC" : " DESC";
        try (var ps = c.prepareStatement(QueryDialect.limit(
                "SELECT load_batch FROM " + table + " ORDER BY id" + order, 1, QueryDialect.isMysql(c)))) {
            ps.setQueryTimeout(4);
            try (var rs = ps.executeQuery()) {
                if (!rs.next()) return List.of();
                latest = rs.getString(1);
            }
        }
        String batch = FactLabLoader.baseBatch(latest);
        if (!DerivedSnapshot.isSafeBatch(batch)) throw new SQLException("检验暂存批号无法识别");
        var parts = new LinkedHashSet<String>();
        parts.add(latest);
        parts.add(batch);
        for (int i = 0; i < StgMappings.lis().scopeShards().size(); i++) parts.add(batch + "@s" + i);
        return List.copyOf(parts);
    }

    static String sample(String table, String order, int limit, boolean mysql) {
        return QueryDialect.limit("SELECT id,load_batch,del_flag,src_record_id,in_hospital_serial_no,lis_item_code,"
                + "check_time,src_del_flag,LENGTH(lis_item_unit) AS unit_len,LENGTH(lis_item_result) AS raw_len"
                + " FROM " + table + " WHERE load_batch=? ORDER BY id" + order, limit, mysql);
    }

    static HistoryGapReview.Rules rules(String core) {
        String encounters = "SELECT TRIM(m.in_hospital_serial_no) AS serial_key,MIN(e.id) AS enc,"
                + " MIN(e.patient_id) AS pat,MIN(m.create_time) AS mapped_at,COUNT(DISTINCT e.id) AS links FROM " + core + ".map_encounter m"
                + " JOIN " + core + ".dim_encounter e ON e.patient_id=m.patient_id"
                + " AND e.in_hospital_serial_no=m.in_hospital_serial_no"
                + " WHERE m.match_status='matched' AND m.del_flag='0' AND e.del_flag='0'"
                + " GROUP BY TRIM(m.in_hospital_serial_no)";
        String items = "SELECT TRIM(item_code) AS code_key,MIN(id) AS item_key,COUNT(DISTINCT id) AS items FROM " + core
                + ".dim_item WHERE source_module='lab' AND del_flag='0'"
                + " GROUP BY TRIM(item_code)";
        String joins = " LEFT JOIN (" + encounters + ") x ON x.serial_key=TRIM(s.in_hospital_serial_no)"
                + " LEFT JOIN (" + items + ") i ON i.code_key=TRIM(s.lis_item_code)"
                + " LEFT JOIN " + core + ".fact_lab f ON f.encounter_id=x.enc AND f.item_id=i.item_key"
                + " AND f.check_time=s.check_time AND f.src_record_id=s.src_record_id AND f.source_type='lis'";
        return new HistoryGapReview.Rules(joins,
                "s.check_time IS NOT NULL AND LENGTH(TRIM(s.in_hospital_serial_no))>0"
                        + " AND LENGTH(TRIM(s.lis_item_code)) BETWEEN 1 AND 64"
                        + " AND COALESCE(s.unit_len,0)<=32 AND COALESCE(s.raw_len,0)<=255",
                "x.enc", "x.mapped_at", "x.links=1 AND i.items=1",
                "MAX(x.links)>1 OR MAX(i.items)>1", "f.patient_id=x.pat");
    }
}

package com.ccr.web;

import com.ccr.core.FactLabLoader;
import com.ccr.core.FactMedicationLoader;
import com.ccr.core.FactObservationLoader;
import com.ccr.core.FactObservationMapper;
import com.ccr.web.cohort.DerivedSnapshot;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按写入顺序截取暂存样本，按业务键排查缺口。数据库仅返回汇总计数和批次信息。 */
final class HistoryGapReview {
    private static final int LIMIT = 500;

    enum Source {
        LAB("stg_patient_info_lis_item", FactLabLoader.TASK_CODE),
        OBSERVE("stg_observe_module_item_record", FactObservationLoader.TASK_CODE),
        DRUG("stg_advice_execute_drug", FactMedicationLoader.TASK_CODE);

        final String table;
        final String task;

        Source(String table, String task) {
            this.table = table;
            this.task = task;
        }
    }

    /** 所有 SQL 片段由固定来源定义，批号单独绑定。 */
    record Rules(String joins, String valid, String entity, String mappedAt, String linked,
                 String ambiguity, String sameIdentity) {}

    private HistoryGapReview() {}

    static Map<String, Object> read(Connection c, String stg, String core, Source source, String position)
            throws SQLException {
        boolean mysql = QueryDialect.isMysql(c);
        String table = stg + "." + source.table;
        String order = "recent".equals(position) ? " DESC" : " ASC";
        List<String> parts = List.of();
        String sample;
        Rules rules;
        if (source == Source.LAB) {
            parts = LabCoverageReview.parts(c, table, "earliest".equals(position));
            if (parts.isEmpty()) return Map.of("note", "检验暂存表暂无记录。");
            String page = LabCoverageReview.sample(table, order, LIMIT, mysql);
            // 分片分别限量后合并，避免同一次住院在不同分片重复计入影响范围。
            sample = String.join(" UNION ALL ", Collections.nCopies(parts.size(), "SELECT * FROM (" + page + ") p"));
            rules = LabCoverageReview.rules(core);
        } else {
            // 观测和用药不依赖 load_batch 索引。先截取主键首尾，再做字典、停留和事实关联。
            String fields = source == Source.OBSERVE
                    ? "item_code,item_time,is_auto,item_unit,item_value,item_json_value"
                    : "src_execute_id,drug_code,drug_name,drug_dose,drug_dose_unit";
            sample = QueryDialect.limit("SELECT id,load_batch,del_flag,src_record_id,src_del_flag,src_patient_id,"
                    + fields + " FROM " + table + " ORDER BY id" + order, LIMIT, mysql);
            rules = stayRules(stg, core, source, mysql);
        }

        String sql = aggregateSql(sample, table, stg, source, rules);
        try (var ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(4);
            int parameter = 1;
            for (String part : parts) ps.setString(parameter++, part);
            ps.setString(parameter++, source.task);
            if (source == Source.LAB) ps.setString(parameter, FactLabLoader.baseBatch(parts.get(0)));
            try (var rs = ps.executeQuery()) {
                if (!rs.next() || rs.getLong("sampled") == 0) return Map.of("note", "当前范围没有可核对的暂存记录。");
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("limit", LIMIT);
                result.put("groups", rs.getInt("part_count"));
                String batch = source == Source.LAB ? FactLabLoader.baseBatch(parts.get(0)) : rs.getString("one_batch");
                if (DerivedSnapshot.isSafeBatch(batch)) result.put("batch", batch);
                for (String field : List.of("sampled", "matched", "gaps", "affected", "conflicts",
                        "repeated", "pending", "unlinked", "excluded", "late", "undated")) {
                    result.put(field, rs.getLong(field));
                }
                // 旧检验核对页的候选计数包含同业务键但患者不一致的行。新预览将其单列为冲突。
                result.put("candidates", rs.getLong("eligible_count"));
                Timestamp ended = rs.getTimestamp("completed_at");
                if (ended != null && result.containsKey("batch")) {
                    result.put("ended", ended.toLocalDateTime().toString().replace('T', ' '));
                    result.put("lateUnmatched", rs.getLong("late_unmatched"));
                }
                return result;
            }
        }
    }

    private static Rules stayRules(String stg, String core, Source source, boolean mysql) {
        boolean observe = source == Source.OBSERVE;
        String event = observe ? "s.item_time" : "a.start_time";
        String execute = observe ? "" : " LEFT JOIN " + stg + ".stg_advice_execute a"
                + " ON a.src_record_id=TRIM(s.src_execute_id) AND a.load_batch<=s.load_batch"
                + " AND a.src_del_flag='0' AND a.del_flag='0'";
        String stays = " LEFT JOIN " + core + ".dim_stay d ON d.src_stay_id=TRIM(s.src_patient_id)"
                + " AND d.del_flag='0' AND d.in_depart_time<=" + event
                + " AND (d.out_depart_time IS NULL OR d.out_depart_time>=" + event + ")";
        String key = mysql ? "TRIM(s.src_patient_id) REGEXP '^[0-9]{1,19}$'"
                : "REGEXP_LIKE(TRIM(s.src_patient_id),'^[0-9]{1,19}$')";
        String identity = "f.patient_id=d.patient_id AND f.encounter_id=d.encounter_id";
        if (observe) {
            String joins = stays + " LEFT JOIN " + core + ".dim_item i ON i.source_module='observe'"
                    + " AND i.del_flag='0' AND i.item_code=TRIM(s.item_code)"
                    + " LEFT JOIN " + core + ".fact_observation f ON f.stay_id=d.id AND f.item_id=i.id"
                    + " AND f.item_time=s.item_time AND f.src_record_id=s.src_record_id"
                    + " AND f.source_type=CASE TRIM(s.is_auto) WHEN '1' THEN '" + FactObservationMapper.SOURCE_DEVICE
                    + "' WHEN '0' THEN '" + FactObservationMapper.SOURCE_NURSE + "' END";
            return new Rules(joins, key + " AND s.item_time IS NOT NULL AND TRIM(s.is_auto) IN ('0','1')"
                    + " AND LENGTH(TRIM(s.item_code))>0 AND COALESCE(LENGTH(TRIM(s.item_unit)),0)<=32"
                    + " AND COALESCE(LENGTH(s.item_value),0)<=500"
                    + " AND LENGTH(COALESCE(NULLIF(TRIM(s.item_json_value),''),TRIM(s.item_value))) BETWEEN 1 AND 255",
                    "d.id", "d.create_time", "d.id IS NOT NULL AND i.id IS NOT NULL",
                    "COUNT(DISTINCT d.id)>1 OR COUNT(DISTINCT i.id)>1", identity);
        }
        String joins = execute + stays + " LEFT JOIN " + core + ".fact_medication f ON f.stay_id=d.id"
                + " AND f.execute_time=a.start_time AND f.src_record_id=s.src_record_id";
        return new Rules(joins, key + " AND LENGTH(TRIM(s.src_execute_id))>0"
                + " AND (LENGTH(TRIM(s.drug_code))>0 OR LENGTH(TRIM(s.drug_name))>0)"
                + " AND COALESCE(LENGTH(TRIM(s.drug_code)),0)<=96 AND COALESCE(LENGTH(TRIM(s.drug_name)),0)<=765"
                + " AND COALESCE(LENGTH(TRIM(s.drug_dose)),0)<=255 AND COALESCE(LENGTH(TRIM(s.drug_dose_unit)),0)<=32"
                + " AND COALESCE(LENGTH(TRIM(a.drug_speed_unit)),0)<=32",
                "d.id", "d.create_time", "d.id IS NOT NULL AND TRIM(a.src_patient_id)=TRIM(s.src_patient_id)",
                "COUNT(DISTINCT d.id)>1 OR COUNT(DISTINCT a.id)>1"
                        + " OR MAX(CASE WHEN TRIM(a.src_patient_id)<>TRIM(s.src_patient_id) THEN 1 ELSE 0 END)=1",
                identity + " AND f.execute_id=TRIM(s.src_execute_id)");
    }

    private static String aggregateSql(String sample, String table, String stg, Source source, Rules rules) {
        // 相同源标识在暂存层出现多次时，按原始行保留风险计数。任何关联扇出都先收回一行。
        String byRow = "SELECT s.id, s.load_batch, MAX(t.end_time) AS finished, MIN(" + rules.mappedAt + ") AS mapped_at,"
                + " MIN(" + rules.entity + ") AS entity_key,"
                + " MAX(CASE WHEN s.del_flag='0' AND s.src_del_flag='0' AND LENGTH(TRIM(s.src_record_id))>0"
                + " AND LENGTH(s.src_record_id)<=32 AND " + rules.valid + " THEN 1 ELSE 0 END) AS usable,"
                + " MAX(CASE WHEN " + rules.linked + " THEN 1 ELSE 0 END) AS linked,"
                + " CASE WHEN " + rules.ambiguity + " THEN 1 ELSE 0 END AS ambiguous_link,"
                + " MAX(CASE WHEN f.del_flag='0' AND " + rules.sameIdentity + " THEN 1 ELSE 0 END) AS found,"
                + " MAX(CASE WHEN f.src_record_id IS NULL THEN 0 WHEN f.del_flag='0' AND " + rules.sameIdentity
                + " THEN 0 ELSE 1 END) AS collision,"
                + " MAX(CASE WHEN other_row.id IS NULL THEN 0 ELSE 1 END) AS repeated_source"
                + " FROM (" + sample + ") s" + rules.joins
                + " LEFT JOIN " + table + " other_row ON other_row.src_record_id=s.src_record_id"
                + " AND other_row.id<>s.id AND other_row.del_flag='0' AND other_row.src_del_flag='0'"
                + " LEFT JOIN " + stg + ".job_etl_task t ON t.task_code=? AND t.load_batch="
                + (source == Source.LAB ? "?" : "s.load_batch")
                + " AND t.run_status='success' AND t.del_flag='0' GROUP BY s.id,s.load_batch";
        String classified = "SELECT r.*, CASE WHEN usable=0 THEN 'excluded'"
                + " WHEN ambiguous_link=1 OR collision=1 THEN 'conflicts' WHEN linked=0 THEN 'unlinked'"
                + " WHEN found=1 THEN 'matched' WHEN repeated_source=1 THEN 'repeated'"
                + " WHEN finished IS NULL THEN 'pending' ELSE 'gaps' END AS verdict FROM (" + byRow + ") r";
        return """
                SELECT COUNT(*) AS sampled,COUNT(DISTINCT load_batch) AS part_count,
                       CASE WHEN COUNT(DISTINCT load_batch)=1 THEN MIN(load_batch) END AS one_batch,
                       MAX(finished) AS completed_at,
                       COUNT(CASE WHEN usable=1 AND linked=1 AND ambiguous_link=0 THEN 1 END) AS eligible_count,
                       COUNT(CASE WHEN usable=1 AND linked=1 AND ambiguous_link=0 AND found=0
                                  AND mapped_at>finished THEN 1 END) AS late_unmatched,
                       COUNT(CASE WHEN verdict='matched' THEN 1 END) AS matched,
                       COUNT(CASE WHEN verdict='gaps' THEN 1 END) AS gaps,
                       COUNT(DISTINCT CASE WHEN verdict='gaps' THEN entity_key END) AS affected,
                       COUNT(CASE WHEN verdict='gaps' AND mapped_at>finished THEN 1 END) AS late,
                       COUNT(CASE WHEN verdict='gaps' AND mapped_at IS NULL THEN 1 END) AS undated,
                       COUNT(CASE WHEN verdict='conflicts' THEN 1 END) AS conflicts,
                       COUNT(CASE WHEN verdict='repeated' THEN 1 END) AS repeated,
                       COUNT(CASE WHEN verdict='pending' THEN 1 END) AS pending,
                       COUNT(CASE WHEN verdict='unlinked' THEN 1 END) AS unlinked,
                       COUNT(CASE WHEN verdict='excluded' THEN 1 END) AS excluded
                FROM (
                """ + classified + ") checked_rows";
    }
}

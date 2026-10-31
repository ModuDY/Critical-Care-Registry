import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;

/**
 * 评分链路真机端到端：源库文书评分 → stg_doc_record_score → fact_score。
 *
 * <p><b>为什么必须走真机：</b>单测用的是 JDBC 替身，它只证明「SQL 顺序符合预期」，
 * 不证明 SQL 能在 MariaDB 上跑通、不证明时间窗在真实停留数据上的归属正确。
 * 尤其两处：{@code dim_stay.src_stay_id} 与评分 {@code src_patient_id}
 * 的两种 ID 形态混存、以及一个患者多段停留——这两件事只有真机能暴露。
 *
 * <p>只抽取当天批次的一小部分（限 5 万行）以控制耗时，随后走完整装载。
 */
public class ScoreLoadE2E {

    private static final int EXTRACT_LIMIT = 50_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("score-load-e2e.txt"), StandardCharsets.UTF_8)) {

            // 1) 抽取：源库 → stg_doc_record_score
            long extracted;
            try (Connection src = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                extracted = extract(src, out);
            }

            // 2) 装载：stg → fact_score（直接复用生产 Loader）
            long loaded;
            long filtered;
            long quarantined;
            try (Connection tgt = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println();
                out.println("########## 装载前 dim_stay 概况");
                try (Statement st = tgt.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT COUNT(*) AS total,"
                             + " SUM(CASE WHEN LENGTH(src_stay_id)=19 THEN 1 ELSE 0 END) AS snow,"
                             + " SUM(CASE WHEN LENGTH(src_stay_id)=32 THEN 1 ELSE 0 END) AS uuid"
                             + " FROM zing_ccr_db_prod.dim_stay WHERE del_flag='0'")) {
                    if (rs.next()) {
                        out.println("  dim_stay 行数 = " + rs.getLong("total")
                                + "，雪花 = " + rs.getLong("snow")
                                + "，UUID = " + rs.getLong("uuid"));
                    }
                }

                com.ccr.core.FactScoreLoader loader = new com.ccr.core.FactScoreLoader(
                        () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                        "zing_ccr_db_prod", true);
                com.ccr.etl.Reconciliation rec = loader.load("e2e-score-20261101");
                loaded = rec.loadedCount();
                filtered = rec.filteredCount();
                quarantined = rec.quarantinedCount();

                out.println();
                out.println("########## 装载对账");
                out.println("  源有效行 = " + rec.sourceValidCount());
                out.println("  入仓 = " + loaded);
                out.println("  过滤 = " + filtered);
                out.println("  隔离 = " + quarantined);
                out.println("  平衡 = " + rec.balanced() + "  （" + rec.describeImbalance() + "）");
                out.println();
                out.println("########## 过滤/隔离原因");
                rec.reasons().forEach(r -> out.println("  " + r));

                // 3) 回读 fact_score，确认 parse_status 与分值分布
                out.println();
                out.println("########## fact_score 回读");
                readBack(tgt, out);
            }

            out.println();
            out.printf("抽取 %d 行 → 入仓 %d / 过滤 %d / 隔离 %d%n",
                    extracted, loaded, filtered, quarantined);
        }
        System.out.println("done");
    }

    private static long extract(Connection src, PrintWriter out) throws Exception {
        String insert = "INSERT INTO zing_ccr_db_prod.stg_doc_record_score"
                + " (src_record_id, src_doc_record_id, src_patient_id, doc_code, record_time,"
                + "  store_time, score_value, score_json_value, src_del_flag, src_del_time,"
                + "  load_batch, del_flag) VALUES (?,?,?,?,?,?,?,?,?,?,?,'0')";

        try (Statement st = src.createStatement()) {
            st.executeUpdate("DELETE FROM zing_ccr_db_prod.stg_doc_record_score");
        }

        String select = "SELECT s.id, s.doc_record_id, d.patient_id, d.doc_code, d.record_time,"
                + " d.create_time, s.score_value, s.score_json_value, s.del_flag, s.del_time"
                + " FROM zing_icu_db_prod.patient_doc_record_score s"
                + " JOIN zing_icu_db_prod.patient_doc_record d ON d.id = s.doc_record_id"
                + " WHERE s.del_flag = 0 AND d.del_flag = 0"
                + "   AND d.doc_code IN ('Z_ICU_GCS','Z_ICU_SCORE_CPOT','Z_ICU_ZWPF_CAM',"
                + "                       'Z_ICU_RASS','Z_ICU_SCORE_APACHE','Z_ICU_SCORE_SOFA')"
                + " LIMIT " + EXTRACT_LIMIT;

        long n = 0;
        long reported = 0;
        try (Connection tgt = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             PreparedStatement ps = tgt.prepareStatement(insert);
             Statement st = src.createStatement();
             ResultSet rs = st.executeQuery(select)) {
            int pending = 0;
            while (rs.next()) {
                n++;
                ps.setString(1, rs.getString(1));
                ps.setString(2, rs.getString(2));
                ps.setString(3, rs.getString(3));
                ps.setString(4, rs.getString(4));
                setTs(ps, 5, rs, 5);
                setTs(ps, 6, rs, 6);
                ps.setString(7, rs.getString(7));
                ps.setString(8, rs.getString(8));
                ps.setString(9, rs.getString(9));
                setTs(ps, 10, rs, 10);
                ps.setString(11, "e2e-score-20261101");
                ps.addBatch();
                pending++;
                reported++;
                if (pending >= 5_000) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) {
                ps.executeBatch();
            }
        }
        out.println("抽取写入 stg_doc_record_score = " + n + " 行（限 " + EXTRACT_LIMIT + "）");
        return n;
    }

    private static void setTs(PreparedStatement ps, int idx, ResultSet rs, int rsIdx)
            throws Exception {
        Timestamp t = rs.getTimestamp(rsIdx);
        if (t == null) {
            ps.setNull(idx, java.sql.Types.TIMESTAMP);
        } else {
            ps.setTimestamp(idx, t);
        }
    }

    private static void readBack(Connection c, PrintWriter out) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT score_code, parse_status, COUNT(*) AS n,"
                     + " SUM(CASE WHEN score_value IS NULL THEN 1 ELSE 0 END) AS null_value,"
                     + " MIN(score_value) AS minv, MAX(score_value) AS maxv"
                     + " FROM zing_ccr_db_prod.fact_score"
                     + " GROUP BY score_code, parse_status ORDER BY score_code, parse_status")) {
            while (rs.next()) {
                out.println(String.format("  %-22s %-16s %6d  值空%6d  范围[%s, %s]",
                        rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6)));
            }
        }

        out.println();
        out.println("########## 归属分布（stay_id 数 / 患者数）");
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(DISTINCT stay_id) AS stays,"
                     + " COUNT(DISTINCT patient_id) AS patients,"
                     + " COUNT(DISTINCT encounter_id) AS encounters"
                     + " FROM zing_ccr_db_prod.fact_score")) {
            if (rs.next()) {
                out.println("  停留 = " + rs.getLong("stays")
                        + "，患者 = " + rs.getLong("patients")
                        + "，住院 = " + rs.getLong("encounters"));
            }
        }
    }
}

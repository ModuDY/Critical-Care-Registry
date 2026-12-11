import java.sql.*;
import java.util.*;

/** 脓毒队列 104 住院按优先级挑出的 winner 清单（只读，用于人工判断合理性）。 */
public class DiagSepsisWinnerProbe {
    static Connection c;
    static void h(String s) { System.out.println("\n===== " + s + " ====="); }
    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-40s", md.getColumnLabel(i)));
            System.out.println("-- " + title); System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 38) v = v.substring(0, 38) + "...";
                    l.append(String.format("%-40s", v == null ? "(null)" : v));
                }
                System.out.println(l);
                if (++k > 120) { System.out.println("  ..."); break; }
            }
            if (k == 0) System.out.println("  (0 行)");
        } catch (SQLException e) { System.out.println("-- " + title + " [失败] " + e.getMessage()); }
    }

    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (java.io.FileInputStream in = new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")) { p.load(in); }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection conn = DriverManager.getConnection(p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {
            c = conn; c.setReadOnly(true);

            String prio = "CASE sg.diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 WHEN '3' THEN 6 WHEN '9' THEN 7 WHEN '13' THEN 8"
                    + " WHEN '11' THEN 9 WHEN '5' THEN 10 WHEN '10' THEN 11 WHEN '12' THEN 12"
                    + " WHEN '14' THEN 13 WHEN '55' THEN 14 WHEN '56' THEN 15 WHEN '52' THEN 16"
                    + " ELSE 999 END";

            h("1. 脓毒队列 104 住院的 winner 清单");
            q("winner", "SELECT * FROM ("
                + " SELECT ds.encounter_id, sg.diag_type_name AS winner_type, sg.diag_name AS winner_name,"
                + "   ROW_NUMBER() OVER (PARTITION BY ds.encounter_id ORDER BY " + prio + " ASC,"
                + "     sg.diag_time DESC, sg.src_record_id DESC) rn"
                + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + " WHERE sg.del_flag='0'"
                + "   AND ds.encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "     WHERE del_flag='0' AND diag_name LIKE '%脓毒%')"
                + ") t WHERE rn=1 ORDER BY encounter_id");

            h("2. 脓毒队列 winner 类型分布（统计口径）");
            q("类型分布", "SELECT winner_type, COUNT(*) AS enc_cnt FROM ("
                + " SELECT ds.encounter_id, sg.diag_type_name AS winner_type,"
                + "   ROW_NUMBER() OVER (PARTITION BY ds.encounter_id ORDER BY " + prio + " ASC,"
                + "     sg.diag_time DESC, sg.src_record_id DESC) rn"
                + " FROM zing_ccr_db_prod.stg_diagnosis sg"
                + " JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + " WHERE sg.del_flag='0'"
                + "   AND ds.encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "     WHERE del_flag='0' AND diag_name LIKE '%脓毒%')"
                + ") t WHERE rn=1 GROUP BY winner_type ORDER BY enc_cnt DESC");

            h("3. 148 条停留的 winner 覆盖（按 stay 计，队列页实际口径）");
            q("停留级覆盖", "SELECT COUNT(*) AS sepsis_stays,"
                + " SUM(CASE WHEN w.encounter_id IS NOT NULL THEN 1 ELSE 0 END) AS with_winner"
                + " FROM zing_ccr_db_prod.dim_stay s"
                + " LEFT JOIN (SELECT encounter_id FROM ("
                + "   SELECT ds.encounter_id, ROW_NUMBER() OVER (PARTITION BY ds.encounter_id ORDER BY "
                + prio + " ASC, sg.diag_time DESC, sg.src_record_id DESC) rn"
                + "   FROM zing_ccr_db_prod.stg_diagnosis sg"
                + "   JOIN zing_ccr_db_prod.dim_stay ds ON ds.src_stay_id = sg.src_patient_id"
                + "   WHERE sg.del_flag='0') x WHERE rn=1) w ON w.encounter_id = s.encounter_id"
                + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis dg"
                + "   WHERE dg.encounter_id=s.encounter_id AND dg.del_flag='0' AND dg.diag_name LIKE '%脓毒%')");

            h("4. 判据 SQL：修复后应返回的 is_primary_final 覆盖数（全库）");
            q("全库覆盖预期", "SELECT COUNT(DISTINCT encounter_id) AS enc_with_winner FROM ("
                + " SELECT encounter_id, ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY " + prio + " ASC,"
                + "   diag_time DESC, src_record_id DESC) rn"
                + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0') t WHERE rn=1");

            System.out.println("\n完成（全程只读）");
        }
    }
}

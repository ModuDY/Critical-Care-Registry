import java.sql.*;
import java.util.*;

/**
 * 核对 patient_info.diagnosis_content 与结构化诊断的关系（只读）。
 *
 * <p>要判定的问题：这个「一次停留一个诊断名」的字段到底等价于哪一类诊断？
 * 若它等于「入院诊断/初步诊断」，那它<b>不能</b>当主要诊断（那是入院印象，
 * 不是出院时的最终结论）；只有确认它等价于「出院诊断」，才可作候选。
 */
public class DiagContentMatchProbe {
    static Connection c;
    static void h(String s) { System.out.println("\n===== " + s + " ====="); }
    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-36s", md.getColumnLabel(i)));
            System.out.println("-- " + title); System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 34) v = v.substring(0, 34) + "...";
                    l.append(String.format("%-36s", v == null ? "(null)" : v));
                }
                System.out.println(l);
                if (++k > 30) { System.out.println("  ..."); break; }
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

            h("1. diagnosis_content 与各类 diag_type_name 的名称匹配率");
            q("匹配率（同一 patient_info_id 内，诊断名 = diagnosis_content 的类型分布）",
                "SELECT d.diag_type_code, d.diag_type_name, COUNT(*) AS matched_rows"
                    + " FROM zing_icu_db_prod.patient_info p"
                    + " JOIN zing_icu_db_prod.patient_info_diagnosis d ON d.patient_id = p.id"
                    + " WHERE p.del_flag=0 AND d.del_flag=0"
                    + "   AND p.diagnosis_content IS NOT NULL AND p.diagnosis_content <> ''"
                    + "   AND TRIM(d.diag_name) = TRIM(p.diagnosis_content)"
                    + " GROUP BY d.diag_type_code, d.diag_type_name ORDER BY matched_rows DESC");

            h("2. 有 diagnosis_content 但完全匹配不上任何结构化诊断的停留数");
            q("无匹配", "SELECT COUNT(*) AS no_match FROM zing_icu_db_prod.patient_info p"
                + " WHERE p.del_flag=0 AND p.diagnosis_content IS NOT NULL AND p.diagnosis_content <> ''"
                + "   AND NOT EXISTS (SELECT 1 FROM zing_icu_db_prod.patient_info_diagnosis d"
                + "     WHERE d.patient_id=p.id AND d.del_flag=0"
                + "       AND TRIM(d.diag_name)=TRIM(p.diagnosis_content))");

            h("3. 住院级：按优先级挑 winner 后，winner 是否与 diagnosis_content 一致");
            String prio = "CASE sg.diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 WHEN '3' THEN 6 WHEN '9' THEN 7 WHEN '13' THEN 8"
                    + " WHEN '11' THEN 9 WHEN '5' THEN 10 WHEN '10' THEN 11 WHEN '12' THEN 12"
                    + " WHEN '14' THEN 13 WHEN '55' THEN 14 WHEN '56' THEN 15 WHEN '52' THEN 16"
                    + " ELSE 999 END";
            q("winner 与 diagnosis_content 一致性（住院级抽样）",
                "SELECT COUNT(*) AS enc_cnt,"
                    + " SUM(CASE WHEN w.winner_name = TRIM(p.diagnosis_content) THEN 1 ELSE 0 END) AS same_as_content"
                    + " FROM (SELECT ds.encounter_id, ds.src_stay_id,"
                    + "        MIN(CASE WHEN rn=1 THEN sg.diag_name END) AS winner_name"
                    + "       FROM (SELECT ds0.encounter_id, ds0.src_stay_id, sg0.diag_name,"
                    + "               ROW_NUMBER() OVER (PARTITION BY ds0.encounter_id ORDER BY"
                    + "                 CASE sg0.diag_type_code"
                    + "                   WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + "                   WHEN '1' THEN 5 WHEN '3' THEN 6 WHEN '9' THEN 7 WHEN '13' THEN 8"
                    + "                   WHEN '11' THEN 9 WHEN '5' THEN 10 WHEN '10' THEN 11"
                    + "                   WHEN '12' THEN 12 WHEN '14' THEN 13 WHEN '55' THEN 14"
                    + "                   WHEN '56' THEN 15 WHEN '52' THEN 16 ELSE 999 END ASC,"
                    + "                 sg0.diag_time DESC, sg0.id DESC) rn"
                    + "              FROM zing_ccr_db_prod.stg_diagnosis sg0"
                    + "              JOIN zing_ccr_db_prod.dim_stay ds0 ON ds0.src_stay_id = sg0.src_patient_id"
                    + "              WHERE sg0.del_flag='0') sg"
                    + "       JOIN (SELECT DISTINCT encounter_id, src_stay_id FROM zing_ccr_db_prod.dim_stay) ds"
                    + "         ON ds.encounter_id = sg.encounter_id"
                    + "       GROUP BY ds.encounter_id, ds.src_stay_id) w"
                    + " JOIN zing_ccr_db_prod.dim_stay d ON d.encounter_id = w.encounter_id"
                    + " JOIN zing_icu_db_prod.patient_info p ON p.id = d.src_stay_id");

            h("4. 脓毒队列（104 住院）按优先级挑出的 winner 清单（人工判断合理性）");
            q("脓毒队列 winner", "SELECT w.encounter_id, w.winner_type, w.winner_name FROM ("
                + " SELECT ds.encounter_id,"
                + "  MIN(CASE WHEN rn=1 THEN sg.diag_type_name END) AS winner_type,"
                + "  MIN(CASE WHEN rn=1 THEN sg.diag_name END) AS winner_name"
                + " FROM (SELECT ds0.encounter_id, sg0.diag_name, sg0.diag_type_name,"
                + "         ROW_NUMBER() OVER (PARTITION BY ds0.encounter_id ORDER BY " + prio + " ASC,"
                + "           sg0.diag_time DESC, sg0.id DESC) rn"
                + "        FROM zing_ccr_db_prod.stg_diagnosis sg0"
                + "        JOIN zing_ccr_db_prod.dim_stay ds0 ON ds0.src_stay_id = sg0.src_patient_id"
                + "        WHERE sg0.del_flag='0') sg"
                + " JOIN (SELECT DISTINCT encounter_id FROM zing_ccr_db_prod.dim_stay) ds"
                + "   ON ds.encounter_id = sg.encounter_id"
                + " WHERE sg.encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "   WHERE del_flag='0' AND diag_name LIKE '%脓毒%')"
                + " GROUP BY ds.encounter_id) w ORDER BY w.encounter_id");

            System.out.println("\n完成（全程只读）");
        }
    }
}

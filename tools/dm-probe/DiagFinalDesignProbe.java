import java.sql.*;
import java.util.*;

/**
 * 验证「类型优先级 + 类型内排序方向」的最终设计（只读）。
 *
 * <p>核心假设：一次性住院的「出院诊断」是按主次顺序录入的，第一条即主要诊断。
 * 若成立，则同一类型内部应当 {@code diag_time ASC} 而不是现有的 {@code DESC}。
 *
 * <p>但 A 院的「主要诊断」类型内部恰好相反：一次住院 2 条主要诊断时，
 * 后录的是<b>修正后</b>的结论，应当 {@code DESC}。故排序方向必须<b>按类型</b>配，
 * 不能全局一个方向。
 */
public class DiagFinalDesignProbe {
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

            // 设计：类型优先级（code -> rank），且 rank=2（出院诊断）内部用 ASC，其余用 DESC
            String prio = "CASE sg.diag_type_code"
                    + " WHEN '2' THEN 1"
                    + " WHEN '4' THEN 2"
                    + " WHEN '8' THEN 3"
                    + " WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5"
                    + " WHEN '13' THEN 6"
                    + " WHEN '9' THEN 7"
                    + " WHEN '3' THEN 8"
                    + " WHEN '5' THEN 9"
                    + " WHEN '11' THEN 10"
                    + " WHEN '10' THEN 11"
                    + " WHEN '12' THEN 12"
                    + " WHEN '14' THEN 13"
                    + " WHEN '55' THEN 14 WHEN '56' THEN 15 WHEN '52' THEN 16"
                    + " WHEN '6' THEN 17"
                    + " ELSE 999 END";

            // 类型内方向：出院诊断(2) 用 ASC（主诊断先录）；其余用 DESC（修正优先）
            String dir = "CASE WHEN sg.diag_type_code='2' THEN sg.diag_time END ASC,"
                    + " CASE WHEN sg.diag_type_code<>'2' THEN sg.diag_time END DESC";

            h("1. 设计口径下：全库 winner 覆盖数");
            q("全库", "SELECT COUNT(*) AS enc_with_winner FROM ("
                + " SELECT encounter_id, ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "   " + prio.replace("sg.", "") + " ASC,"
                + "   CASE WHEN diag_type_code='2' THEN diag_time END ASC,"
                + "   CASE WHEN diag_type_code<>'2' THEN diag_time END DESC,"
                + "   src_record_id DESC) rn"
                + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0') t WHERE rn=1");

            h("2. 脓毒队列 104 住院：设计口径下的 winner 清单");
            q("winner", "SELECT * FROM (SELECT encounter_id, diag_type_name AS wtype, diag_name AS wname,"
                + "  ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "   " + prio.replace("sg.", "") + " ASC,"
                + "   CASE WHEN diag_type_code='2' THEN diag_time END ASC,"
                + "   CASE WHEN diag_type_code<>'2' THEN diag_time END DESC,"
                + "   src_record_id DESC) rn"
                + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'"
                + "    AND encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "      WHERE del_flag='0' AND diag_name LIKE '%脓毒%')) t"
                + " WHERE rn=1 ORDER BY encounter_id");

            h("3. 设计口径下 winner 是「脓毒相关」的住院数（临床合理性检验）");
            q("脓毒相关性", "SELECT COUNT(*) AS enc_total,"
                + " SUM(CASE WHEN wname LIKE '%脓毒%' OR wname LIKE '%感染%' OR wname LIKE '%肺炎%'"
                + "   OR wname LIKE '%休克%' OR wname LIKE '%呼吸衰竭%' THEN 1 ELSE 0 END) AS clinical_plausible"
                + " FROM (SELECT encounter_id, diag_name AS wname,"
                + "  ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "   " + prio.replace("sg.", "") + " ASC,"
                + "   CASE WHEN diag_type_code='2' THEN diag_time END ASC,"
                + "   CASE WHEN diag_type_code<>'2' THEN diag_time END DESC,"
                + "   src_record_id DESC) rn"
                + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'"
                + "    AND encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "      WHERE del_flag='0' AND diag_name LIKE '%脓毒%')) t WHERE rn=1");

            h("4. 对照：现有 DESC 口径下的同一指标（证明方向是关键）");
            q("对照 DESC", "SELECT COUNT(*) AS enc_total,"
                + " SUM(CASE WHEN wname LIKE '%脓毒%' OR wname LIKE '%感染%' OR wname LIKE '%肺炎%'"
                + "   OR wname LIKE '%休克%' OR wname LIKE '%呼吸衰竭%' THEN 1 ELSE 0 END) AS clinical_plausible"
                + " FROM (SELECT encounter_id, diag_name AS wname,"
                + "  ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "   " + prio.replace("sg.", "") + " ASC,"
                + "   diag_time DESC, src_record_id DESC) rn"
                + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'"
                + "    AND encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis"
                + "      WHERE del_flag='0' AND diag_name LIKE '%脓毒%')) t WHERE rn=1");

            h("5. 148 条停留覆盖（设计口径）");
            q("停留覆盖", "SELECT COUNT(*) AS sepsis_stays,"
                + " SUM(CASE WHEN w.encounter_id IS NOT NULL THEN 1 ELSE 0 END) AS with_winner"
                + " FROM zing_ccr_db_prod.dim_stay s"
                + " LEFT JOIN (SELECT encounter_id FROM (SELECT encounter_id,"
                + "   ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "     " + prio.replace("sg.", "") + " ASC,"
                + "     CASE WHEN diag_type_code='2' THEN diag_time END ASC,"
                + "     CASE WHEN diag_type_code<>'2' THEN diag_time END DESC,"
                + "     src_record_id DESC) rn"
                + "   FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0') x WHERE rn=1)"
                + " w ON w.encounter_id = s.encounter_id"
                + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis dg"
                + "   WHERE dg.encounter_id=s.encounter_id AND dg.del_flag='0' AND dg.diag_name LIKE '%脓毒%')");

            h("6. is_primary 在新口径下的语义候选：哪些类型算 primary（方案 A: 只 rank=1 的出院诊断）");
            q("is_primary 候选覆盖", "SELECT"
                + " COUNT(*) AS rows_total,"
                + " SUM(CASE WHEN diag_type_code IN ('2','4','8','7') THEN 1 ELSE 0 END) AS rows_ranked_top4,"
                + " COUNT(DISTINCT CASE WHEN diag_type_code IN ('2','4','8','7') THEN encounter_id END) AS enc_top4"
                + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            System.out.println("\n完成（全程只读）");
        }
    }
}

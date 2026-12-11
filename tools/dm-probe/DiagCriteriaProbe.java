import java.sql.*;
import java.util.*;

/**
 * 判据用数字（只读）。
 *
 * <p>既然实测证明「这台库源数据里没有主要诊断语义」，那么判据不能写成
 * 「is_primary_final='1' 必须覆盖 100%」——那只能靠猜实现。判据应写成：
 * <ol>
 *   <li>覆盖率必须从 0 **变成非 0**（证明口径接通了）；</li>
 *   <li>每个被挑出的 winner 必须能追溯到一条真实存在的、窗内的诊断行（证明没造假）；</li>
 *   <li>「诊断」列的非空率必须接近 100%（证明页面不再显示一串「—」）。</li>
 * </ol>
 * 本探针给出这三条各自的实测基线。
 */
public class DiagCriteriaProbe {
    static Connection c;
    static void h(String s) { System.out.println("\n===== " + s + " ====="); }
    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-34s", md.getColumnLabel(i)));
            System.out.println("-- " + title); System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 32) v = v.substring(0, 32) + "...";
                    l.append(String.format("%-34s", v == null ? "(null)" : v));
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

            h("A. 现状基线（修复前，作为判据的反向对照）");
            q("现状", "SELECT COUNT(*) AS rows_total,"
                + " COUNT(DISTINCT encounter_id) AS enc_total,"
                + " SUM(CASE WHEN is_primary='1' THEN 1 ELSE 0 END) AS is_primary_rows,"
                + " SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS final_rows,"
                + " COUNT(DISTINCT CASE WHEN is_primary_final='1' THEN encounter_id END) AS enc_final"
                + " FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0'");

            h("B. 判据 2：「诊断」列非空率 —— 只要该住院有任何一条诊断，就该有名字可显示");
            q("全库", "SELECT COUNT(*) AS enc_total,"
                + " SUM(CASE WHEN dg.n>0 THEN 1 ELSE 0 END) AS enc_with_any_diag,"
                + " SUM(CASE WHEN dg.named>0 THEN 1 ELSE 0 END) AS enc_with_named_diag"
                + " FROM (SELECT e.id AS enc_id FROM zing_ccr_db_prod.dim_encounter e) e"
                + " LEFT JOIN (SELECT encounter_id, COUNT(*) AS n,"
                + "     SUM(CASE WHEN diag_name IS NOT NULL AND diag_name<>'' THEN 1 ELSE 0 END) AS named"
                + "   FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0' GROUP BY encounter_id) dg"
                + "  ON dg.encounter_id = e.enc_id");

            q("队列停留口径", "SELECT COUNT(*) AS stays_total,"
                + " SUM(CASE WHEN dg.n>0 THEN 1 ELSE 0 END) AS stays_with_any_diag,"
                + " SUM(CASE WHEN dg.named>0 THEN 1 ELSE 0 END) AS stays_with_named"
                + " FROM zing_ccr_db_prod.dim_stay s"
                + " LEFT JOIN (SELECT encounter_id, COUNT(*) AS n,"
                + "     SUM(CASE WHEN diag_name IS NOT NULL AND diag_name<>'' THEN 1 ELSE 0 END) AS named"
                + "   FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0' GROUP BY encounter_id) dg"
                + "  ON dg.encounter_id = s.encounter_id WHERE s.del_flag='0'");

            h("C. 判据 3：脓毒队列 148 条停留的「诊断」列非空率");
            q("脓毒队列", "SELECT COUNT(*) AS stays_total,"
                + " SUM(CASE WHEN dg.named>0 THEN 1 ELSE 0 END) AS stays_with_named"
                + " FROM zing_ccr_db_prod.dim_stay s"
                + " LEFT JOIN (SELECT encounter_id,"
                + "     SUM(CASE WHEN diag_name IS NOT NULL AND diag_name<>'' THEN 1 ELSE 0 END) AS named"
                + "   FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0' GROUP BY encounter_id) dg"
                + "  ON dg.encounter_id = s.encounter_id"
                + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis d2"
                + "   WHERE d2.encounter_id=s.encounter_id AND d2.del_flag='0' AND d2.diag_name LIKE '%脓毒%')");

            h("D. 每住院诊断条数分布（决定列表列能显示几条）");
            q("条数分布", "SELECT n, COUNT(*) AS enc_cnt FROM ("
                + " SELECT encounter_id, COUNT(*) AS n FROM zing_ccr_db_prod.fact_diagnosis"
                + "  WHERE del_flag='0' GROUP BY encounter_id) t"
                + " GROUP BY n ORDER BY n");

            h("E. 若按「类型优先级 + 出院诊断内部 ASC」挑，winner 来源类型分布（供文档说明）");
            String prio = "CASE diag_type_code"
                    + " WHEN '2' THEN 1 WHEN '4' THEN 2 WHEN '8' THEN 3 WHEN '7' THEN 4"
                    + " WHEN '1' THEN 5 WHEN '13' THEN 6 WHEN '9' THEN 7 WHEN '3' THEN 8"
                    + " WHEN '5' THEN 9 WHEN '11' THEN 10 WHEN '10' THEN 11 WHEN '12' THEN 12"
                    + " WHEN '14' THEN 13 WHEN '55' THEN 14 WHEN '56' THEN 15 WHEN '52' THEN 16"
                    + " WHEN '6' THEN 17 ELSE 999 END";
            q("winner 类型分布", "SELECT diag_type_name, COUNT(*) AS enc_cnt FROM ("
                + " SELECT encounter_id, diag_type_name,"
                + "  ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY " + prio + " ASC,"
                + "   CASE WHEN diag_type_code='2' THEN diag_time END ASC,"
                + "   diag_time DESC, src_record_id DESC) rn"
                + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0') t"
                + " WHERE rn=1 GROUP BY diag_type_name ORDER BY enc_cnt DESC");

            h("F. 反向验证材料：把优先级倒过来（初步诊断优先），会挑出什么");
            q("反向", "SELECT diag_type_name, COUNT(*) AS enc_cnt FROM ("
                + " SELECT encounter_id, diag_type_name,"
                + "  ROW_NUMBER() OVER (PARTITION BY encounter_id ORDER BY"
                + "   CASE diag_type_code WHEN '6' THEN 1 WHEN '1' THEN 2 WHEN '2' THEN 3 ELSE 9 END ASC,"
                + "   diag_time DESC, src_record_id DESC) rn"
                + "  FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0') t"
                + " WHERE rn=1 GROUP BY diag_type_name ORDER BY enc_cnt DESC");

            System.out.println("\n完成（全程只读）");
        }
    }
}

import java.sql.*;
import java.util.*;

/** 看 patient_info.diagnosis_content（CLOB）的文本形态，判断是否含「主要诊断」结构（只读）。 */
public class DiagContentProbe {
    static Connection c;
    static void h(String s) { System.out.println("\n===== " + s + " ====="); }

    static void q(String title, String sql, int maxLen) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
            System.out.println("-- " + title);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > maxLen) v = v.substring(0, maxLen) + "...";
                    l.append("[").append(md.getColumnLabel(i)).append("] ").append(v).append("  ");
                }
                System.out.println(l);
                if (++k > 12) { System.out.println("  ..."); break; }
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

            h("1. diagnosis_content 样本（长度 + 内容）");
            q("样本", "SELECT id, LENGTH(diagnosis_content) AS len_, diagnosis_content AS txt"
                + " FROM zing_icu_db_prod.patient_info"
                + " WHERE del_flag=0 AND diagnosis_content IS NOT NULL AND diagnosis_content<>''"
                + " AND ROWNUM <= 10", 400);

            h("2. 含「主要」字样的有多少（关键判据）");
            q("含主要", "SELECT COUNT(*) AS total,"
                + " SUM(CASE WHEN diagnosis_content LIKE '%主要诊断%' THEN 1 ELSE 0 END) AS has_primary_word,"
                + " SUM(CASE WHEN diagnosis_content LIKE '%次要诊断%' THEN 1 ELSE 0 END) AS has_secondary_word,"
                + " SUM(CASE WHEN diagnosis_content LIKE '%初步诊断%' THEN 1 ELSE 0 END) AS has_initial,"
                + " SUM(CASE WHEN diagnosis_content LIKE '%出院诊断%' THEN 1 ELSE 0 END) AS has_discharge"
                + " FROM zing_icu_db_prod.patient_info"
                + " WHERE del_flag=0 AND diagnosis_content IS NOT NULL AND diagnosis_content<>''", 200);

            h("3. in_depart_diagnosis_content 样本");
            q("样本", "SELECT id, LENGTH(in_depart_diagnosis_content) AS len_, in_depart_diagnosis_content AS txt"
                + " FROM zing_icu_db_prod.patient_info"
                + " WHERE del_flag=0 AND in_depart_diagnosis_content IS NOT NULL AND in_depart_diagnosis_content<>''"
                + " AND ROWNUM <= 6", 400);

            h("4. 含「主要」字样的诊断内容样本（若有，看格式）");
            q("含主要样本", "SELECT id, diagnosis_content AS txt FROM zing_icu_db_prod.patient_info"
                + " WHERE del_flag=0 AND diagnosis_content LIKE '%主要诊断%' AND ROWNUM <= 6", 500);

            h("5. diagnosis_content 与 patient_info_diagnosis 的 id 关联性（能否对上 fact）");
            q("关联抽样", "SELECT COUNT(*) AS linked FROM zing_icu_db_prod.patient_info p"
                + " WHERE p.del_flag=0 AND p.diagnosis_content IS NOT NULL AND p.diagnosis_content<>''"
                + "   AND EXISTS (SELECT 1 FROM zing_icu_db_prod.patient_info_diagnosis d"
                + "     WHERE d.patient_id=p.id AND d.del_flag=0)", 120);

            h("6. CLOB 长度分布（决定能否解析）");
            q("长度分布", "SELECT CASE WHEN LENGTH(diagnosis_content)<=50 THEN '<=50'"
                + " WHEN LENGTH(diagnosis_content)<=200 THEN '51-200'"
                + " WHEN LENGTH(diagnosis_content)<=1000 THEN '201-1000'"
                + " ELSE '>1000' END AS bucket, COUNT(*) AS cnt"
                + " FROM zing_icu_db_prod.patient_info WHERE del_flag=0"
                + "   AND diagnosis_content IS NOT NULL AND diagnosis_content<>''"
                + " GROUP BY CASE WHEN LENGTH(diagnosis_content)<=50 THEN '<=50'"
                + " WHEN LENGTH(diagnosis_content)<=200 THEN '51-200'"
                + " WHEN LENGTH(diagnosis_content)<=1000 THEN '201-1000'"
                + " ELSE '>1000' END ORDER BY cnt DESC", 100);

            System.out.println("\n完成（全程只读）");
        }
    }
}

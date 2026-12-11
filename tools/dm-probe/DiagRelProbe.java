import java.sql.*;
import java.util.*;

/** 探查 patient_diagnosis_rel.diagnosis_type 与 patient_info 诊断文本列（只读）。 */
public class DiagRelProbe {
    static Connection c;
    static void h(String s) { System.out.println("\n===== " + s + " ====="); }
    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData(); int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-32s", md.getColumnLabel(i)));
            System.out.println("-- " + title); System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 30) v = v.substring(0, 30) + "...";
                    l.append(String.format("%-32s", v == null ? "(null)" : v));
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

            h("1. patient_diagnosis_rel 列结构");
            q("列", "SELECT column_name, data_type, data_length FROM all_tab_columns"
                + " WHERE owner='ZING_ICU_DB_PROD' AND table_name='PATIENT_DIAGNOSIS_REL' ORDER BY column_id");

            h("2. 行数");
            q("行数", "SELECT COUNT(*) AS cnt FROM zing_icu_db_prod.patient_diagnosis_rel");

            h("3. diagnosis_type 取值分布（关键：是不是主/次标志）");
            q("分布", "SELECT diagnosis_type, COUNT(*) AS cnt FROM zing_icu_db_prod.patient_diagnosis_rel"
                + " GROUP BY diagnosis_type ORDER BY cnt DESC");

            h("4. 样本行");
            q("样本", "SELECT * FROM zing_icu_db_prod.patient_diagnosis_rel WHERE ROWNUM <= 8");

            h("5. patient_info.out_hospital_diagnosis 样本（是否含「主要诊断」标记）");
            q("出院诊断样本", "SELECT id, out_hospital_diagnosis FROM zing_icu_db_prod.patient_info"
                + " WHERE out_hospital_diagnosis IS NOT NULL AND out_hospital_diagnosis <> '' AND ROWNUM <= 8");

            h("6. out_hospital_diagnosis 非空率");
            q("非空率", "SELECT COUNT(*) AS total,"
                + " SUM(CASE WHEN out_hospital_diagnosis IS NULL OR out_hospital_diagnosis='' THEN 1 ELSE 0 END) AS empty_cnt"
                + " FROM zing_icu_db_prod.patient_info WHERE del_flag=0");

            h("7. 其它诊断文本列非空率（找有没有带主/次结构的）");
            q("各列非空", "SELECT COUNT(*) AS total,"
                + " SUM(CASE WHEN diagnosis_content IS NOT NULL AND diagnosis_content<>'' THEN 1 ELSE 0 END) AS diag_content,"
                + " SUM(CASE WHEN in_depart_diagnosis_content IS NOT NULL AND in_depart_diagnosis_content<>'' THEN 1 ELSE 0 END) AS in_depart,"
                + " SUM(CASE WHEN new_diagnosis_content IS NOT NULL AND new_diagnosis_content<>'' THEN 1 ELSE 0 END) AS new_diag,"
                + " SUM(CASE WHEN post_diagnosis IS NOT NULL AND post_diagnosis<>'' THEN 1 ELSE 0 END) AS post_diag,"
                + " SUM(CASE WHEN tcm_diagnosis IS NOT NULL AND tcm_diagnosis<>'' THEN 1 ELSE 0 END) AS tcm"
                + " FROM zing_icu_db_prod.patient_info WHERE del_flag=0");

            h("8. 该库是否已有 diagnosis 的 rel 表数据与 fact 对齐（判断可用性）");
            q("rel 表的 key 结构", "SELECT COUNT(*) AS rows_cnt, COUNT(DISTINCT patient_id) AS patient_cnt"
                + " FROM zing_icu_db_prod.patient_diagnosis_rel");

            System.out.println("\n完成（全程只读）");
        }
    }
}

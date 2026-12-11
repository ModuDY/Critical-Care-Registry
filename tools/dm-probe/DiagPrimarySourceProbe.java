import java.sql.*;
import java.util.*;

/**
 * 探查「主要诊断」是否另有权威来源（只读）。
 *
 * <p>动机：{@code patient_info_diagnosis.diag_type_name} 里没有「主要诊断」这个取值，
 * 但 DRG/病案首页体系里「主要诊断」是一个独立字段。若院方在出院病案表里记了它，
 * 那就应当直接用它，而不是从诊断类型里猜一个。
 *
 * <p>候选表（来自 tools/dm-probe 既有勘查记录）：
 * {@code patient_doc_out_hospital_case}（出院病案/病案首页）。
 */
public class DiagPrimarySourceProbe {

    static Connection c;

    static void h(String s) { System.out.println("\n===== " + s + " ====="); }

    static void q(String title, String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder hd = new StringBuilder();
            for (int i = 1; i <= n; i++) hd.append(String.format("%-30s", md.getColumnLabel(i)));
            System.out.println("-- " + title);
            System.out.println(hd);
            int k = 0;
            while (rs.next()) {
                StringBuilder l = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 28) v = v.substring(0, 28) + "...";
                    l.append(String.format("%-30s", v == null ? "(null)" : v));
                }
                System.out.println(l);
                if (++k > 30) { System.out.println("  ..."); break; }
            }
            if (k == 0) System.out.println("  (0 行)");
        } catch (SQLException e) {
            System.out.println("-- " + title + " [失败] " + e.getMessage());
        }
    }

    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (java.io.FileInputStream in = new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")) {
            p.load(in);
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection conn = DriverManager.getConnection(
                p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {
            c = conn;
            c.setReadOnly(true);

            h("1. 源库全部含 'diagnos' / 'diag' 的表（找有没有别的诊断来源）");
            q("表清单",
                "SELECT owner, table_name FROM all_tables"
                    + " WHERE owner='ZING_ICU_DB_PROD'"
                    + "   AND (LOWER(table_name) LIKE '%diag%' OR LOWER(table_name) LIKE '%icd%'"
                    + "        OR LOWER(table_name) LIKE '%case%')"
                    + " ORDER BY table_name");

            h("2. patient_doc_out_hospital_case 是否存在及其列");
            q("列结构",
                "SELECT column_name, data_type, data_length FROM all_tab_columns"
                    + " WHERE owner='ZING_ICU_DB_PROD' AND table_name='PATIENT_DOC_OUT_HOSPITAL_CASE'"
                    + " ORDER BY column_id");

            h("3. 该表行数");
            q("行数", "SELECT COUNT(*) AS cnt FROM zing_icu_db_prod.patient_doc_out_hospital_case");

            h("4. 全库包含 'primary' / 'main' 语义的列（跨表搜主要诊断字段）");
            q("候选列",
                "SELECT owner, table_name, column_name, data_type FROM all_tab_columns"
                    + " WHERE owner='ZING_ICU_DB_PROD'"
                    + "   AND (LOWER(column_name) LIKE '%primary%' OR LOWER(column_name) LIKE '%main_diag%'"
                    + "        OR LOWER(column_name) LIKE '%zyzd%' OR LOWER(column_name) LIKE '%zd_order%')"
                    + " ORDER BY table_name, column_name");

            h("5. 所有含 diag_type 语义的列（确认没有第四种类型编码体系）");
            q("diag_type 相关列",
                "SELECT table_name, column_name, data_type, data_length FROM all_tab_columns"
                    + " WHERE owner='ZING_ICU_DB_PROD' AND LOWER(column_name) LIKE '%diag%'"
                    + " ORDER BY table_name, column_name");

            System.out.println("\n完成（全程只读）");
        }
    }
}

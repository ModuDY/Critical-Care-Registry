import java.sql.*;

/**
 * 只读：核查 patient_doc_out_hospital_case / record —— 真实出院结局是否在这里
 * 这是判定"死亡结局到底能不能做"的最后一步。
 */
public class DmOutcome {
    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("############ A 院 ############");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            tbls(c, true);
            q(c, "case-cnt", "SELECT COUNT(*) AS CNT FROM zing_icu_db_prod.patient_doc_out_hospital_case");
            q(c, "rec-cnt", "SELECT COUNT(*) AS CNT FROM zing_icu_db_prod.patient_doc_out_hospital_record");
            q(c, "rec-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='zing_icu_db_prod' " +
                    "AND TABLE_NAME='patient_doc_out_hospital_record' ORDER BY ORDINAL_POSITION");
            q(c, "case-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='zing_icu_db_prod' " +
                    "AND TABLE_NAME='patient_doc_out_hospital_case' ORDER BY ORDINAL_POSITION");
        }

        System.out.println();
        System.out.println("############ B 院 ############");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            tbls(c, false);
            q(c, "case-cnt", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_DOC_OUT_HOSPITAL_CASE");
            q(c, "rec-cnt", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_DOC_OUT_HOSPITAL_RECORD");
            q(c, "rec-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='ZING_ICU_DB_PROD' " +
                    "AND TABLE_NAME='PATIENT_DOC_OUT_HOSPITAL_RECORD' ORDER BY COLUMN_ID");
        }
    }

    static void tbls(Connection c, boolean mysql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(mysql
                ? "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME LIKE '%out_hospital%'"
                : "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME LIKE '%OUT_HOSPITAL%'")) {
            System.out.println("[tables]");
            while (rs.next()) System.out.println("  " + rs.getString(1));
        } catch (SQLException e) {
            System.out.println("  ERR " + one(e.getMessage()));
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 70) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 30) v = v.substring(0, 30) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("  (0 rows)");
        } catch (SQLException e) {
            System.out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 110 ? s.substring(0, 110) + "..." : s;
    }
}

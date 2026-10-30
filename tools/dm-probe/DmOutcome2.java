import java.sql.*;

/** 只读：真正查 patient_doc_out_hospital_record_v1 / v2 —— 结局的最后可能来源 */
public class DmOutcome2 {
    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("############ A 院 MariaDB ############");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            for (String t : new String[]{"patient_doc_out_hospital_record_v1", "patient_doc_out_hospital_record_v2"}) {
                q(c, t + "-cnt", "SELECT COUNT(*) AS CNT FROM zing_icu_db_prod." + t);
                q(c, t + "-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS " +
                        "WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME='" + t + "' ORDER BY ORDINAL_POSITION");
            }
            q(c, "v2-sample", "SELECT * FROM zing_icu_db_prod.patient_doc_out_hospital_record_v2 LIMIT 3");
            q(c, "v1-sample", "SELECT * FROM zing_icu_db_prod.patient_doc_out_hospital_record_v1 LIMIT 3");
        }

        System.out.println();
        System.out.println("############ B 院 DM8 ############");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            for (String t : new String[]{"PATIENT_DOC_OUT_HOSPITAL_RECORD_V1", "PATIENT_DOC_OUT_HOSPITAL_RECORD_V2"}) {
                q(c, t + "-cnt", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD." + t);
                q(c, t + "-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS " +
                        "WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME='" + t + "' ORDER BY COLUMN_ID");
            }
            q(c, "v2-sample", "SELECT * FROM ZING_ICU_DB_PROD.PATIENT_DOC_OUT_HOSPITAL_RECORD_V2 WHERE ROWNUM<=3");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 55) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 26) v = v.substring(0, 26) + "..";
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

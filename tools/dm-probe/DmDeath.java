import java.sql.*;

/** 只读：死亡口径终局核查 dead_rate / is_ards / is_sepsis_shock 两院分布 */
public class DmDeath {
    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("############ A 院 MariaDB : dead_rate 到底是什么 ############");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            q(c, "dead_rate-dist", "SELECT DEAD_RATE AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY DEAD_RATE ORDER BY CNT DESC");
            q(c, "dead_rate-sample", "SELECT ID, DEAD_RATE, OUT_VEST_TYPE, DIE_TIME, CURE_GRADE FROM zing_icu_db_prod.patient_info WHERE DEAD_RATE IS NOT NULL AND DEAD_RATE<>'' LIMIT 10");
            q(c, "ards-dist", "SELECT IS_ARDS AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY IS_ARDS");
            q(c, "sepsis-dist", "SELECT IS_SEPSIS_SHOCK AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY IS_SEPSIS_SHOCK");
            q(c, "is-in-depart", "SELECT IS_IN_DEPART AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY IS_IN_DEPART");
        }

        System.out.println();
        System.out.println("############ B 院 DM8 : 同上 ############");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            q(c, "dead_rate-dist", "SELECT DEAD_RATE AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY DEAD_RATE ORDER BY CNT DESC");
            q(c, "dead_rate-sample", "SELECT ID, DEAD_RATE, OUT_VEST_TYPE, DIE_TIME, CURE_GRADE FROM ZING_ICU_DB_PROD.PATIENT_INFO WHERE DEAD_RATE IS NOT NULL AND DEAD_RATE<>'' AND ROWNUM<=10");
            q(c, "ards-dist", "SELECT IS_ARDS AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY IS_ARDS");
            q(c, "sepsis-dist", "SELECT IS_SEPSIS_SHOCK AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY IS_SEPSIS_SHOCK");
            q(c, "is-in-depart", "SELECT IS_IN_DEPART AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY IS_IN_DEPART");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 25) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 32) v = v.substring(0, 32) + "..";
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

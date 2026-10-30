import java.sql.*;

/**
 * 只读：死亡数据是否"按月缺失"
 * 若 B 院近月死亡数趋零而收治量正常，则说明死亡登记未回填，而非真实病死率低。
 */
public class DmDeath2 {
    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("======== A 院：按月收治 / 死亡 ========");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            q(c, "A-by-month",
              "SELECT DATE_FORMAT(IN_DEPART_TIME,'%Y-%m') AS YM, COUNT(*) AS STAYS, " +
              "SUM(CASE WHEN OUT_VEST_TYPE=3 THEN 1 ELSE 0 END) AS DEATHS, " +
              "ROUND(100.0*SUM(CASE WHEN OUT_VEST_TYPE=3 THEN 1 ELSE 0 END)/COUNT(*),2) AS PCT " +
              "FROM zing_icu_db_prod.patient_info WHERE IN_DEPART_TIME IS NOT NULL " +
              "GROUP BY DATE_FORMAT(IN_DEPART_TIME,'%Y-%m') ORDER BY YM");
            q(c, "A-hosp-table",
              "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='zing_icu_db_prod' " +
              "AND (TABLE_NAME LIKE '%out_hospital%' OR TABLE_NAME LIKE '%discharge%' OR TABLE_NAME LIKE '%outcome%' OR TABLE_NAME LIKE '%death%')");
        }

        System.out.println();
        System.out.println("======== B 院：按月收治 / 死亡 ========");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            q(c, "B-by-month",
              "SELECT TO_CHAR(IN_DEPART_TIME,'YYYY-MM') AS YM, COUNT(*) AS STAYS, " +
              "SUM(CASE WHEN OUT_VEST_TYPE=3 THEN 1 ELSE 0 END) AS DEATHS, " +
              "ROUND(100.0*SUM(CASE WHEN OUT_VEST_TYPE=3 THEN 1 ELSE 0 END)/COUNT(*),2) AS PCT " +
              "FROM ZING_ICU_DB_PROD.PATIENT_INFO WHERE IN_DEPART_TIME IS NOT NULL " +
              "GROUP BY TO_CHAR(IN_DEPART_TIME,'YYYY-MM') ORDER BY YM");
            q(c, "B-hosp-table",
              "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_ICU_DB_PROD' " +
              "AND (TABLE_NAME LIKE '%OUT_HOSPITAL%' OR TABLE_NAME LIKE '%DISCHARGE%' OR TABLE_NAME LIKE '%OUTCOME%' OR TABLE_NAME LIKE '%DEATH%')");
            q(c, "B-out-vest-remark",
              "SELECT OUT_VEST_REMARK AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY OUT_VEST_REMARK ORDER BY CNT DESC");
        }
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 45) {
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

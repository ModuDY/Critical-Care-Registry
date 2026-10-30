import java.sql.*;

/**
 * 收尾只读核查：
 * 1. patient_info 行粒度（一行=一次ICU停留 还是 一次住院？）
 * 2. 两院死亡率是否真的偏低，还是有住院死亡字段被漏
 * 3. B 院 in_hospital_time 为 null 与年份分布对不上（3575 vs 3655）
 * 4. patient_advice 的真实内容列名
 */
public class DmFinal {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("################ A 院 MariaDB ################");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            a(c);
        }
        System.out.println();
        System.out.println("################ B 院 DM8 ################");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            b(c);
        }
    }

    // ---------- A ----------
    static void a(Connection c) {
        System.out.println("[A1 行粒度]");
        q(c, "total", "SELECT COUNT(*) AS TOTAL, COUNT(DISTINCT IN_HOSPITAL_HIS_NO) AS DIST_HISNO, COUNT(DISTINCT ID) AS DIST_ID FROM zing_icu_db_prod.patient_info");
        q(c, "one-hisno-multi", "SELECT ROW_CNT AS ROWS_PER_HISNO, COUNT(*) AS HOW_MANY FROM " +
                "(SELECT IN_HOSPITAL_HIS_NO, COUNT(*) AS ROW_CNT FROM zing_icu_db_prod.patient_info GROUP BY IN_HOSPITAL_HIS_NO) T " +
                "GROUP BY ROW_CNT ORDER BY ROW_CNT");

        System.out.println("[A2 结局字段总览]");
        q(c, "vest", "SELECT OUT_VEST_TYPE AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY OUT_VEST_TYPE ORDER BY V");
        q(c, "cure", "SELECT CURE_GRADE AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY CURE_GRADE ORDER BY CNT DESC");
        q(c, "die", "SELECT COUNT(*) AS DIE_TIME_NOTNULL FROM zing_icu_db_prod.patient_info WHERE DIE_TIME IS NOT NULL");
        q(c, "out-depart", "SELECT COUNT(*) AS OUT_DEPART_NOTNULL, SUM(CASE WHEN OUT_VEST_TYPE=3 THEN 1 ELSE 0 END) AS VEST3 FROM zing_icu_db_prod.patient_info WHERE OUT_DEPART_TIME IS NOT NULL");
        q(c, "cross", "SELECT OUT_VEST_TYPE AS V, COUNT(*) AS CNT, SUM(CASE WHEN DIE_TIME IS NOT NULL THEN 1 ELSE 0 END) AS HAS_DIE_TIME, " +
                "SUM(CASE WHEN CURE_GRADE IS NOT NULL THEN 1 ELSE 0 END) AS HAS_CURE FROM zing_icu_db_prod.patient_info GROUP BY OUT_VEST_TYPE ORDER BY V");

        System.out.println("[A3 是否有住院级死亡字段]");
        q(c, "cols-like-die", "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS " +
                "WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME='patient_info' AND (COLUMN_NAME LIKE '%die%' OR COLUMN_NAME LIKE '%dead%' OR COLUMN_NAME LIKE '%death%' OR COLUMN_NAME LIKE '%cure%' OR COLUMN_NAME LIKE '%vest%' OR COLUMN_NAME LIKE '%result%' OR COLUMN_NAME LIKE '%outcome%')");

        System.out.println("[A4 patient_advice 内容列]");
        q(c, "advice-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS " +
                "WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME='patient_advice' AND (COLUMN_NAME LIKE '%content%' OR COLUMN_NAME LIKE '%name%' OR COLUMN_NAME LIKE '%time%' OR COLUMN_NAME LIKE '%type%')");
    }

    // ---------- B ----------
    static void b(Connection c) {
        System.out.println("[B1 行粒度]");
        q(c, "total", "SELECT COUNT(*) AS TOTAL, COUNT(DISTINCT IN_HOSPITAL_HIS_NO) AS DIST_HISNO, COUNT(DISTINCT ID) AS DIST_ID FROM ZING_ICU_DB_PROD.PATIENT_INFO");
        q(c, "null-in-time", "SELECT COUNT(*) AS NULL_IN_TIME FROM ZING_ICU_DB_PROD.PATIENT_INFO WHERE IN_HOSPITAL_TIME IS NULL");

        System.out.println("[B2 结局字段总览]");
        q(c, "vest", "SELECT OUT_VEST_TYPE AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY OUT_VEST_TYPE ORDER BY V");
        q(c, "cure", "SELECT CURE_GRADE AS V, COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY CURE_GRADE ORDER BY CNT DESC");
        q(c, "cross", "SELECT OUT_VEST_TYPE AS V, COUNT(*) AS CNT, SUM(CASE WHEN DIE_TIME IS NOT NULL THEN 1 ELSE 0 END) AS HAS_DIE_TIME, " +
                "SUM(CASE WHEN CURE_GRADE IS NOT NULL THEN 1 ELSE 0 END) AS HAS_CURE FROM ZING_ICU_DB_PROD.PATIENT_INFO GROUP BY OUT_VEST_TYPE ORDER BY V");
        q(c, "out-depart", "SELECT COUNT(*) AS OUT_DEPART_NOTNULL FROM ZING_ICU_DB_PROD.PATIENT_INFO WHERE OUT_DEPART_TIME IS NOT NULL");

        System.out.println("[B3 patient_advice 内容列]");
        q(c, "advice-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME='PATIENT_ADVICE' " +
                "AND (COLUMN_NAME LIKE '%CONTENT%' OR COLUMN_NAME LIKE '%NAME%' OR COLUMN_NAME LIKE '%TIME%' OR COLUMN_NAME LIKE '%TYPE%')");
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("  [" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 40) {
                StringBuilder sb = new StringBuilder("    |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 34) v = v.substring(0, 34) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("    (0 rows)");
        } catch (SQLException e) {
            System.out.println("    ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }
}

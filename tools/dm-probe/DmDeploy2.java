import java.sql.*;

/**
 * 只读：配置驱动的三项关键技术验证（修正版）
 * 1. DM8 如何枚举 schema（ALL_USERS 看不到 ZING_*）
 * 2. 重症库 + 医生库 能否单连接 JOIN（真实表名）
 * 3. 方言自动识别：同一个探测语句在两种库上的行为
 */
public class DmDeploy2 {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("################ A 院 MariaDB ################");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            aSchemas(c);
            aCrossJoin(c);
            aDialect(c);
        }

        System.out.println();
        System.out.println("################ B 院 DM8 ################");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            bSchemas(c);
            bCrossJoin(c);
            bDialect(c);
        }
    }

    // ---------- A 院 ----------
    static void aSchemas(Connection c) {
        System.out.println("=== A1. schema 枚举 ===");
        q(c, "schemas", "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'zing%' ORDER BY SCHEMA_NAME");
        q(c, "sizes", "SELECT TABLE_SCHEMA, COUNT(*) AS N_TABLES FROM information_schema.TABLES " +
                "WHERE TABLE_SCHEMA LIKE 'zing%' GROUP BY TABLE_SCHEMA ORDER BY N_TABLES DESC");
    }

    static void aCrossJoin(Connection c) {
        System.out.println("=== A2. 重症库 + 医生库 单连接 JOIN（真实表）===");
        q(c, "sofa-join", "SELECT COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info p " +
                "JOIN zing_doctor_db_prod.patient_doc_sofa_score_record s " +
                "ON s.in_hospital_no = p.in_hospital_no");
        q(c, "apache-join", "SELECT COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info p " +
                "JOIN zing_doctor_db_prod.patient_doc_apache2_score_record a " +
                "ON a.in_hospital_no = p.in_hospital_no");
        q(c, "sci-db", "SELECT COUNT(*) AS N_TABLES FROM information_schema.TABLES WHERE TABLE_SCHEMA='zing_sci_db_prod'");
    }

    static void aDialect(Connection c) {
        System.out.println("=== A3. 方言识别指纹 ===");
        // ① 版本串 ② 同一条探测 SQL 的行为
        q(c, "ver", "SELECT VERSION() AS V");
        q(c, "probe-dm-only", "SELECT DB_VERSION() AS V FROM DUAL");            // DM 专有，MariaDB 应报错
        q(c, "probe-my-only", "SELECT @@sql_mode AS V");                        // MySQL 专有
        q(c, "probe-limit", "SELECT 1 AS V FROM DUAL LIMIT 1");
    }

    // ---------- B 院 ----------
    static void bSchemas(Connection c) {
        System.out.println("=== B1. schema 枚举（ALL_USERS 不够用，改用对象所有者）===");
        q(c, "owners", "SELECT DISTINCT OWNER FROM ALL_TABLES WHERE OWNER LIKE 'ZING%' ORDER BY OWNER");
        q(c, "sizes", "SELECT OWNER, COUNT(*) AS N_TABLES FROM ALL_TABLES WHERE OWNER LIKE 'ZING%' GROUP BY OWNER ORDER BY N_TABLES DESC");
        q(c, "sys-schemas", "SELECT NAME FROM SYSOBJECTS WHERE TYPE$='SCH' ORDER BY NAME");
    }

    static void bCrossJoin(Connection c) {
        System.out.println("=== B2. 重症库 + 医生库 单连接 JOIN（真实表）===");
        q(c, "sofa-join", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO P " +
                "JOIN ZING_DOCTOR_DB_PROD.PATIENT_DOC_SOFA_SCORE_RECORD S " +
                "ON S.IN_HOSPITAL_NO = P.IN_HOSPITAL_NO");
        q(c, "apache-join", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO P " +
                "JOIN ZING_DOCTOR_DB_PROD.PATIENT_DOC_APACHE2_SCORE_RECORD A " +
                "ON A.IN_HOSPITAL_NO = P.IN_HOSPITAL_NO");
        q(c, "sci-db", "SELECT COUNT(*) AS N_TABLES FROM ALL_TABLES WHERE OWNER='ZING_SCI_DB_PROD'");
    }

    static void bDialect(Connection c) {
        System.out.println("=== B3. 方言识别指纹 ===");
        q(c, "ver", "SELECT DB_VERSION() AS V");
        q(c, "probe-my-only", "SELECT @@sql_mode AS V FROM DUAL");
        q(c, "probe-limit", "SELECT 1 AS V FROM DUAL LIMIT 1");
        q(c, "probe-fetch", "SELECT 1 AS V FROM DUAL FETCH FIRST 1 ROWS ONLY");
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
                    if (v != null && v.length() > 32) v = v.substring(0, 32) + "..";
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

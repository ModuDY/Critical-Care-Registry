import java.sql.*;

/**
 * 只读：部署形态与配置驱动所需的探测手段验证
 * 1. 一个连接能否跨读 重症库 / 医生库 / 科研库
 * 2. 启动时能否自动识别"同实例"还是"异地部署"
 * 3. 方言能否自动识别（MariaDB vs DM8）
 * 4. 是否存在可用的科研库 schema
 */
public class DmDeploy {

    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser(), MY_PWD = DmEnv.myPwd();
    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser(), DM_PWD = DmEnv.dmPwd();

    public static void main(String[] x) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("################ A 院 MariaDB ################");
        try (Connection c = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            identity(c, true);
            schemas(c, true);
            crossRead(c, true);
        }

        System.out.println();
        System.out.println("################ B 院 DM8 ################");
        try (Connection c = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            identity(c, false);
            schemas(c, false);
            crossRead(c, false);
        }
    }

    // ---------- 1. 实例身份：用于判定"同实例/异地"与方言 ----------
    static void identity(Connection c, boolean mysql) {
        System.out.println("=== 1. 实例身份指纹 ===");
        if (mysql) {
            q(c, "fingerprint", "SELECT @@version AS VER, @@hostname AS HOST, @@port AS PORT, " +
                    "@@server_id AS SERVER_ID, CURRENT_USER() AS CUR_USER, @@datadir AS D_DATA");
        } else {
            q(c, "fingerprint", "SELECT DB_VERSION() AS VER, " +
                    "(SELECT PARA_VALUE FROM V$DM_INI WHERE PARA_NAME='INSTANCE_NAME') AS INST_NAME, " +
                    "USER AS CUR_USER, " +
                    "(SELECT PARA_VALUE FROM V$DM_INI WHERE PARA_NAME='PORT_NUM') AS PORT, " +
                    "SYSDATE AS NOW_T FROM DUAL");
            q(c, "db-name", "SELECT NAME AS DB_NAME, CREATE_TIME, TOTAL_SIZE AS PAGES FROM V$DATABASE");
        }
        System.out.println();
    }

    // ---------- 2. 三个库是否都在同一实例 ----------
    static void schemas(Connection c, boolean mysql) {
        System.out.println("=== 2. 三个业务库存在性（同实例判据）===");
        if (mysql) {
            q(c, "all-schemas", "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME");
        } else {
            q(c, "all-schemas", "SELECT USERNAME AS SCHEMA_NAME FROM ALL_USERS ORDER BY USERNAME");
        }
        System.out.println();
    }

    // ---------- 3. 单连接跨读 重症 + 医生 两库 ----------
    static void crossRead(Connection c, boolean mysql) {
        System.out.println("=== 3. 单连接跨读判据 ===");
        if (mysql) {
            // 重症库 + 医生库 同连接 JOIN
            q(c, "join-icu-doctor", "SELECT COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info p " +
                    "JOIN zing_doctor_db_prod.ic_quality_data q ON 1=1 LIMIT 1");
            q(c, "doctor-tables", "SELECT TABLE_NAME FROM information_schema.TABLES " +
                    "WHERE TABLE_SCHEMA='zing_doctor_db_prod' AND TABLE_NAME LIKE '%apache%' " +
                    "OR TABLE_SCHEMA='zing_doctor_db_prod' AND TABLE_NAME LIKE '%sofa%' LIMIT 8");
        } else {
            q(c, "join-icu-doctor", "SELECT COUNT(*) AS CNT FROM ZING_ICU_DB_PROD.PATIENT_INFO P " +
                    "JOIN ZING_DOCTOR_DB_PROD.IC_QUALITY_DATA Q ON 1=1 FETCH FIRST 1 ROWS ONLY");
            q(c, "doctor-tables", "SELECT TABLE_NAME FROM ALL_TABLES " +
                    "WHERE OWNER='ZING_DOCTOR_DB_PROD' AND (TABLE_NAME LIKE '%APACHE%' OR TABLE_NAME LIKE '%SOFA%')");
        }
        System.out.println();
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

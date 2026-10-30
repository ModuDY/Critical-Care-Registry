import java.sql.*;
import java.util.*;

/**
 * 达梦 DM8 环境探针
 * 用途：验证工程方案 §17 达梦适配前提（版本、字符集、LENGTH_IN_CHAR、CASE_SENSITIVE、PAGE_SIZE）
 * 运行：java -cp <DmJdbcDriver.jar> DmProbe.java  (JDK 11+ 单文件源码模式)
 */
public class DmProbe {

    static final String URL = DmEnv.dmUrl();
    static final String USER = System.getProperty("dm.user", "SYADBA");
    static final String PWD = DmEnv.dmPwd();

    public static void main(String[] args) {
        System.out.println("=== DM PROBE ===");
        System.out.println("URL  : " + URL);
        System.out.println("USER : " + USER);
        System.out.println("DRV  : " + driverInfo());
        System.out.println();

        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            printServerInfo(c);
            printKeyParams(c);
            printSchemas(c);
            printTables(c);
            printProbeNotes(c);
        } catch (SQLException e) {
            System.out.println("!!! CONNECT FAILED");
            System.out.println("  state=" + e.getSQLState() + " code=" + e.getErrorCode());
            System.out.println("  msg=" + e.getMessage());
            Throwable t = e;
            while (t.getCause() != null) {
                t = t.getCause();
                System.out.println("  cause=" + t.getClass().getName() + ": " + t.getMessage());
            }
        }
    }

    static String driverInfo() {
        try {
            Class<?> dc = Class.forName("dm.jdbc.driver.DmDriver");
            Driver d = (Driver) dc.getDeclaredConstructor().newInstance();
            return d.getMajorVersion() + "." + d.getMinorVersion() + " (" + dc.getProtectionDomain().getCodeSource().getLocation() + ")";
        } catch (Throwable e) {
            return "NOT LOADED: " + e;
        }
    }

    /** 一条查询独立失败，不阻断后续探查 */
    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        System.out.println("  sql: " + sql.replaceAll("\\s+", " ").trim());
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount();
            int rows = 0;
            while (rs.next() && rows < 200) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v == null ? "NULL" : v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("  (0 rows)");
        } catch (SQLException e) {
            System.out.println("  ERR code=" + e.getErrorCode() + " state=" + e.getSQLState() + " :: " + trim(e.getMessage()));
        }
        System.out.println();
    }

    static void printServerInfo(Connection c) {
        System.out.println("--- SERVER INFO ---");
        q(c, "version", "SELECT * FROM V$VERSION");
        q(c, "instance", "SELECT * FROM V$INSTANCE");
        q(c, "database", "SELECT * FROM V$DATABASE");
        System.out.println("  DatabaseMetaData.productName = " + safe(() -> c.getMetaData().getDatabaseProductName()));
        System.out.println("  DatabaseMetaData.productVersion = " + safe(() -> c.getMetaData().getDatabaseProductVersion()));
        System.out.println("  DatabaseMetaData.driverName = " + safe(() -> c.getMetaData().getDriverName()));
        System.out.println("  DatabaseMetaData.identifierQuote = " + safe(() -> c.getMetaData().getIdentifierQuoteString()));
        System.out.println("  DatabaseMetaData.supportsBatchUpdates = " + safe(() -> String.valueOf(c.getMetaData().supportsBatchUpdates())));
        System.out.println("  DatabaseMetaData.getMaxConnections = " + safe(() -> String.valueOf(c.getMetaData().getMaxConnections())));
        System.out.println("  current schema = " + safe(() -> c.getSchema()));
        System.out.println("  current user   = " + safe(() -> c.getMetaData().getUserName()));
        System.out.println("  catalog        = " + safe(() -> c.getCatalog()));
        System.out.println();
    }

    static void printKeyParams(Connection c) {
        System.out.println("--- KEY PARAMS (§17.6 建库后不可改) ---");
        // DM8 参数视图：V$DM_INI（需 DBA 权限），PARA_NAME / PARA_VALUE / PARA_DEFAULT
        q(c, "V$DM_INI(all-para-3.1)",
                "SELECT PARA_NAME, PARA_VALUE, PARA_DEFAULT FROM V$DM_INI " +
                "WHERE PARA_NAME IN ('LENGTH_IN_CHAR','CHARSET','CASE_SENSITIVE','PAGE_SIZE','BLANK_PAD_MODE','COMPATIBLE_MODE','UNICODE_FLAG')");
        // 兜底：函数取值（无需视图权限）
        q(c, "func LENGTH_IN_CHAR", "SELECT SF_GET_PARA_VALUE(1,'LENGTH_IN_CHAR') AS V FROM DUAL");
        q(c, "func CASE_SENSITIVE", "SELECT SF_GET_PARA_VALUE(1,'CASE_SENSITIVE') AS V FROM DUAL");
        q(c, "func PAGE_SIZE", "SELECT SF_GET_PARA_VALUE(1,'PAGE_SIZE') AS V FROM DUAL");
        q(c, "func CHARSET", "SELECT SF_GET_PARA_VALUE(1,'CHARSET') AS V FROM DUAL");
        q(c, "func BLANK_PAD_MODE", "SELECT SF_GET_PARA_VALUE(1,'BLANK_PAD_MODE') AS V FROM DUAL");
        q(c, "func COMPATIBLE_MODE", "SELECT SF_GET_PARA_VALUE(1,'COMPATIBLE_MODE') AS V FROM DUAL");
        // 实际字符集/大小写：用标识符与字符串实测
        q(c, "charset-probe", "SELECT LENGTH('中文测试') AS CHARS, LENGTHB('中文测试') AS BYTES FROM DUAL");
    }

    static void printSchemas(Connection c) {
        System.out.println("--- SCHEMAS ---");
        q(c, "schemas(SYSOBJECTS)",
                "SELECT NAME, TYPE$ FROM SYS.SYSOBJECTS WHERE TYPE$='SCH' AND NAME NOT LIKE 'SYS%' AND NAME NOT LIKE 'CTISYS%' ORDER BY NAME");
        q(c, "schemas(JDBC)",
                "SELECT 1 FROM DUAL"); // 占位，下面用 DatabaseMetaData
        try (ResultSet rs = c.getMetaData().getSchemas()) {
            List<String> list = new ArrayList<>();
            while (rs.next()) {
                String s = rs.getString(1);
                if (!s.startsWith("SYS") && !s.startsWith("CTISYS")) list.add(s);
            }
            System.out.println("  JDBC schemas(" + list.size() + "): " + list);
        } catch (SQLException e) {
            System.out.println("  ERR " + trim(e.getMessage()));
        }
        System.out.println();
    }

    static void printTables(Connection c) {
        System.out.println("--- TABLE COUNT BY SCHEMA ---");
        q(c, "count", "SELECT OWNER, COUNT(*) AS CNT FROM ALL_TABLES " +
                "WHERE OWNER NOT IN ('SYS','SYSAUDITOR','SYSSSO','CTISYS') GROUP BY OWNER ORDER BY CNT DESC");
        q(c, "top-tables", "SELECT OWNER, TABLE_NAME, NUM_ROWS FROM ALL_TABLES " +
                "WHERE OWNER NOT IN ('SYS','SYSAUDITOR','SYSSSO','CTISYS') AND ROWNUM <= 30 ORDER BY OWNER, TABLE_NAME");
        System.out.println("--- IF ICU / RESEARCH SCHEMA EXISTS ---");
        q(c, "icu-like", "SELECT OWNER, TABLE_NAME FROM ALL_TABLES WHERE UPPER(TABLE_NAME) LIKE '%ICU%' AND ROWNUM <= 20");
        q(c, "target-schema", "SELECT NAME FROM SYS.SYSOBJECTS WHERE TYPE$='SCH' " +
                "AND UPPER(NAME) IN ('ICU_STG','ICU_CORE','ICU_DERIVED','ICU_RESEARCH')");
        System.out.println();
    }

    static void printProbeNotes(Connection c) {
        System.out.println("--- FEATURE PROBES (§17.9 冒烟项) ---");
        q(c, "TS precision", "SELECT CAST('2026-10-29 14:30:05.123456' AS TIMESTAMP(6)) AS TS FROM DUAL");
        q(c, "DATETIME precision", "SELECT CAST(SYSDATE AS DATETIME) AS D FROM DUAL");
        q(c, "regexp_like", "SELECT REGEXP_LIKE('abc123','^[a-z]+[0-9]+$') AS OK FROM DUAL");
        q(c, "listagg", "SELECT LISTAGG(T,'|') WITHIN GROUP (ORDER BY T) AS V FROM (SELECT 'a' T FROM DUAL UNION ALL SELECT 'b' FROM DUAL)");
        q(c, "group_concat(mysql mode)", "SELECT GROUP_CONCAT(T) AS V FROM (SELECT 'a' T FROM DUAL UNION ALL SELECT 'b' FROM DUAL)");
        q(c, "date_sub(mysql mode)", "SELECT DATE_SUB(SYSDATE, INTERVAL 7 DAY) AS V FROM DUAL");
        q(c, "dateadd(pg mode)", "SELECT SYSDATE - INTERVAL '7' DAY AS V FROM DUAL");
        q(c, "timediff", "SELECT TIMESTAMPDIFF(SQL_TSI_HOUR, SYSDATE-1, SYSDATE) AS V FROM DUAL");
        q(c, "ifnull", "SELECT IFNULL(NULL,'x') AS V FROM DUAL");
        q(c, "nvl", "SELECT NVL(NULL,'x') AS V FROM DUAL");
        q(c, "identity-probe", "SELECT IDENTITY(1,1) AS V FROM DUAL"); // 预期语法错误，仅记录
        q(c, "json-probe", "SELECT '{}' AS V FROM DUAL");
        q(c, "boolean-probe", "SELECT CAST(1 AS BOOLEAN) AS V FROM DUAL"); // 预期不支持
        q(c, "temp-table", "SELECT COUNT(*) AS CNT FROM USER_TABLES WHERE TABLE_NAME LIKE 'X%'");
        q(c, "sequence-support", "SELECT NAME, SEQ_NAME FROM SYS.SYSOBJECTS WHERE TYPE$='SEQ' AND ROWNUM<=5");
        System.out.println("=== PROBE END ===");
    }

    static String trim(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 220 ? s.substring(0, 220) + "..." : s;
    }

    interface Sup {
        String get() throws Exception;
    }

    static String safe(Sup s) {
        try {
            return s.get();
        } catch (Exception e) {
            return "ERR(" + e.getClass().getSimpleName() + ": " + trim(e.getMessage()) + ")";
        }
    }
}

import java.sql.*;
import java.util.*;

/**
 * 双库结构对比：MariaDB(<MY_HOST>:<MY_PORT>) vs DM8(<DM_HOST>:<DM_PORT>)
 * 目的：确认两院部署是否同构。只读，不写任何对象。
 * 连接参数由 DmEnv 从环境变量或 dm-probe.local.properties 读取。
 */
public class DmCompare {

    // MariaDB Connector/J 3.x 只接受 jdbc:mariadb: 前缀
    static final String MY_URL = DmEnv.dmUrl();
    static final String MY_USER = DmEnv.myUser();
    static final String MY_PWD = DmEnv.myPwd();

    static final String DM_URL = DmEnv.dmUrl();
    static final String DM_USER = DmEnv.dmUser();
    static final String DM_PWD = DmEnv.dmPwd();

    public static void main(String[] a) throws Exception {
        // 显式注册驱动（部分 jar 无 META-INF/services/java.sql.Driver，自动注册会失败）
        for (String cls : new String[]{"org.mariadb.jdbc.Driver", "com.mysql.cj.jdbc.Driver", "dm.jdbc.driver.DmDriver"}) {
            try {
                Class.forName(cls);
                System.out.println("driver OK: " + cls);
            } catch (Throwable e) {
                System.out.println("driver -- : " + cls + " (" + e.getClass().getSimpleName() + ")");
            }
        }
        System.out.println();
        System.out.println("################ 1. MariaDB 连通性 ################");
        try (Connection m = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            System.out.println("CONNECTED: " + m.getMetaData().getDatabaseProductName() + " " + m.getMetaData().getDatabaseProductVersion());
            mysqlSchemas(m);
            mysqlTables(m);
            mysqlKeyTables(m);
            mysqlCounts(m);
            mysqlDeath(m);
            mysqlSpan(m);
        } catch (SQLException e) {
            System.out.println("!!! MariaDB FAILED code=" + e.getErrorCode() + " state=" + e.getSQLState() + " msg=" + e.getMessage());
        }

        System.out.println();
        System.out.println("################ 2. 两库结构差异 ################");
        compare();
    }

    static void mysqlSchemas(Connection m) {
        System.out.println("--- 数据库清单 ---");
        q(m, "schemas", "SELECT SCHEMA_NAME, DEFAULT_CHARACTER_SET_NAME, DEFAULT_COLLATION_NAME FROM information_schema.SCHEMATA " +
                "WHERE SCHEMA_NAME NOT IN ('mysql','information_schema','performance_schema','sys') ORDER BY SCHEMA_NAME");
        q(m, "version-vars", "SELECT @@version AS V, @@version_comment AS C, @@character_set_server AS CS, @@collation_server AS COLL, " +
                "@@sql_mode AS SQLMODE, @@lower_case_table_names AS LCTN");
        System.out.println();
    }

    static void mysqlTables(Connection m) {
        System.out.println("--- 表数量（按库）---");
        q(m, "tab-cnt", "SELECT TABLE_SCHEMA, COUNT(*) AS CNT, SUM(CASE WHEN TABLE_ROWS=0 THEN 1 ELSE 0 END) AS EMPTY, " +
                "SUM(TABLE_ROWS) AS SUM_ROWS FROM information_schema.TABLES WHERE TABLE_SCHEMA LIKE 'zing%' " +
                "GROUP BY TABLE_SCHEMA ORDER BY CNT DESC");
        System.out.println();
    }

    static void mysqlKeyTables(Connection m) {
        System.out.println("--- 关键表是否与 DM8 同名存在 ---");
        q(m, "key-tab", "SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES " +
                "WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME IN " +
                "('patient_info','patient_observe_module_item','patient_observe_module_item_record','patient_observe_module_item_history'," +
                "'patient_io_module_item_record','patient_io_module_item_history','patient_advice','patient_advice_execute_item'," +
                "'patient_measure_module_item_record','config_observe_item','config_io_item','config_unit') ORDER BY TABLE_NAME");
        System.out.println();
    }

    static void mysqlCounts(Connection m) {
        System.out.println("--- MariaDB 真实行数（COUNT 实测）---");
        q(m, "real", "SELECT 'patient_info' AS T, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info " +
                "UNION ALL SELECT 'observe_item_record', COUNT(*) FROM zing_icu_db_prod.patient_observe_module_item_record " +
                "UNION ALL SELECT 'observe_item_history', COUNT(*) FROM zing_icu_db_prod.patient_observe_module_item_history " +
                "UNION ALL SELECT 'io_item_record', COUNT(*) FROM zing_icu_db_prod.patient_io_module_item_record");
        System.out.println();
    }

    static void mysqlDeath(Connection m) {
        System.out.println("--- MariaDB 结局口径（最关键对比）---");
        q(m, "vest", "SELECT out_vest_type AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY out_vest_type ORDER BY V");
        q(m, "die", "SELECT COUNT(*) AS CNT_DIE FROM zing_icu_db_prod.patient_info WHERE die_time IS NOT NULL");
        q(m, "ards", "SELECT is_ards AS V, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY is_ards");
        System.out.println();
    }

    static void mysqlSpan(Connection m) {
        System.out.println("--- MariaDB 时间跨度（对比 DM8 的 2025-12 起）---");
        q(m, "obs-span", "SELECT COUNT(*) AS CNT, MIN(item_time) AS MIN_T, MAX(item_time) AS MAX_T FROM zing_icu_db_prod.patient_observe_module_item_record WHERE item_time IS NOT NULL");
        q(m, "obs-year", "SELECT YEAR(item_time) AS Y, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_observe_module_item_record " +
                "GROUP BY YEAR(item_time) ORDER BY Y");
        q(m, "patient-year", "SELECT YEAR(in_hospital_time) AS Y, COUNT(*) AS CNT FROM zing_icu_db_prod.patient_info GROUP BY YEAR(in_hospital_time) ORDER BY Y");
        q(m, "io-span", "SELECT COUNT(*) AS CNT, MIN(item_time) AS MIN_T, MAX(item_time) AS MAX_T FROM zing_icu_db_prod.patient_io_module_item_record WHERE item_time IS NOT NULL");
        System.out.println();
    }

    // ---------------- 结构对比 -----------------------------
    static void compare() throws Exception {
        Map<String, Set<String>> myTab = new LinkedHashMap<>();
        Map<String, Set<String>> dmTab = new LinkedHashMap<>();

        try (Connection m = DriverManager.getConnection(MY_URL, MY_USER, MY_PWD)) {
            for (String s : schemaList(m, true)) myTab.put(s, tableSet(m, s, true));
        } catch (SQLException e) {
            System.out.println("MariaDB 不可用于对比: " + e.getMessage());
            return;
        }
        try (Connection d = DriverManager.getConnection(DM_URL, DM_USER, DM_PWD)) {
            for (String s : schemaList(d, false)) {
                if (s.startsWith("zing")) dmTab.put(s, tableSet(d, s, false));
            }
        }

        System.out.println("--- 各 schema 表数量对比 ---");
        System.out.printf("%-24s %10s %10s %10s%n", "SCHEMA", "MariaDB", "DM8", "差异");
        Set<String> all = new TreeSet<>();
        all.addAll(myTab.keySet());
        all.addAll(dmTab.keySet());
        for (String s : all) {
            int mc = myTab.containsKey(s) ? myTab.get(s).size() : -1;
            int dc = dmTab.containsKey(s) ? dmTab.get(s).size() : -1;
            System.out.printf("%-24s %10s %10s %10s%n", s, mc < 0 ? "缺失" : mc, dc < 0 ? "缺失" : dc,
                    (mc >= 0 && dc >= 0 && mc == dc) ? "一致" : "不一致");
        }
        System.out.println();

        System.out.println("--- 表名差异明细（仅 zing_icu_db_prod）---");
        Set<String> mi = myTab.getOrDefault("zing_icu_db_prod", Collections.emptySet());
        Set<String> di = dmTab.getOrDefault("zing_icu_db_prod", Collections.emptySet());
        Set<String> onlyMy = new TreeSet<>(mi); onlyMy.removeAll(di);
        Set<String> onlyDm = new TreeSet<>(di); onlyDm.removeAll(mi);
        System.out.println("  仅 MariaDB 有(" + onlyMy.size() + "): " + head(onlyMy, 25));
        System.out.println("  仅 DM8 有(" + onlyDm.size() + "): " + head(onlyDm, 25));
        System.out.println("  两边都有: " + (mi.size() - onlyMy.size()) + " 张");
    }

    static String head(Set<String> s, int n) {
        if (s.isEmpty()) return "(无)";
        List<String> l = new ArrayList<>(s);
        return l.size() <= n ? l.toString() : l.subList(0, n) + " ...共 " + l.size() + " 张";
    }

    static List<String> schemaList(Connection c, boolean mysql) {
        List<String> r = new ArrayList<>();
        try {
            String sql = mysql
                    ? "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'zing%'"
                    : "SELECT NAME FROM SYS.SYSOBJECTS WHERE TYPE$='SCH' AND NAME LIKE 'zing%'";
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) r.add(rs.getString(1));
            }
        } catch (SQLException e) {
            System.out.println("  schemaList ERR " + e.getMessage());
        }
        return r;
    }

    static Set<String> tableSet(Connection c, String schema, boolean mysql) {
        Set<String> r = new TreeSet<>();
        try {
            String sql = mysql
                    ? "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + schema + "' AND TABLE_TYPE='BASE TABLE'"
                    : "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + schema + "'";
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) r.add(rs.getString(1).toLowerCase());
            }
        } catch (SQLException e) {
            System.out.println("  tableSet(" + schema + ") ERR " + e.getMessage());
        }
        return r;
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 60) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 46) v = v.substring(0, 46) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                System.out.println(sb);
                rows++;
            }
            if (rows == 0) System.out.println("  (0 rows)");
        } catch (SQLException e) {
            System.out.println("  ERR " + e.getErrorCode() + " :: " + trim(e.getMessage()));
        }
    }

    static String trim(String s) {
        if (s == null) return "null";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

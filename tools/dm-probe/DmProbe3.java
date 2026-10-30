import java.sql.*;
import java.util.*;

/** 第三轮：核对方案 §4 的 DDL 假设 vs 真实源表结构。只读 */
public class DmProbe3 {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();
    static final String OWNER = "zing_icu_db_prod";

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            moreParams(c);
            views(c);
            realCore(c);
            observeTables(c);
            configItem(c);
            outcomeFacts(c);
        }
    }

    static void moreParams(Connection c) {
        System.out.println("--- 其余建库参数 ---");
        q(c, "all-para-lite", "SELECT PARA_NAME, PARA_VALUE, PARA_TYPE FROM V$DM_INI " +
                "WHERE PARA_NAME IN ('PAGE_SIZE','CASE_SENSITIVE','CHARSET','UNICODE_FLAG','TEMP_SIZE','BUFFER','DJ_PASSWORD_POLICY') " +
                "OR PARA_NAME LIKE '%CHARSET%' OR PARA_NAME LIKE '%CASE%' OR PARA_NAME LIKE '%PAGE%'");
        q(c, "sysinfo", "SELECT * FROM V$SYSTEM_INFO WHERE ROWNUM<=1");
        System.out.println();
    }

    static void views(Connection c) {
        System.out.println("--- zing_icu_db_prod 的 18 个视图 ---");
        q(c, "views", "SELECT VIEW_NAME FROM ALL_VIEWS WHERE OWNER='" + OWNER + "' ORDER BY VIEW_NAME");
        System.out.println();
    }

    static void realCore(Connection c) {
        System.out.println("--- 真实核心表：patient_info 字段 ---");
        q(c, "patient_info-cols", "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH, NULLABLE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + OWNER + "' AND TABLE_NAME='patient_info' ORDER BY COLUMN_ID");
        System.out.println();
        System.out.println("--- patient_info 行数 ---");
        q(c, "patient_info-count", "SELECT COUNT(*) AS CNT FROM " + OWNER + ".patient_info");
        System.out.println();
    }

    static void observeTables(Connection c) {
        System.out.println("--- 观察数据两张主表：结构对比（record vs history）---");
        q(c, "observe-item-cols", "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + OWNER + "' AND TABLE_NAME IN ('patient_observe_module_item','patient_observe_module_item_record','patient_observe_module_item_history') " +
                "AND COLUMN_NAME IN ('ID','MODULE_ITEM_ID','ITEM_CODE','ITEM_NAME','ITEM_VALUE','VALUE','UNIT','OBSERVE_TIME','RECORD_TIME','PATIENT_ID','IN_HOSPITAL_ID','IS_DEL','CREATE_TIME','MODULE_ID') " +
                "ORDER BY TABLE_NAME, COLUMN_NAME");
        q(c, "observe-module-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + OWNER + "' AND TABLE_NAME='patient_observe_module' ORDER BY COLUMN_ID");
        System.out.println();
        System.out.println("--- 观察表行数与时间跨度（判断队列长度）---");
        q(c, "history-span", "SELECT COUNT(*) AS CNT, MIN(OBSERVE_TIME) AS MIN_T, MAX(OBSERVE_TIME) AS MAX_T " +
                "FROM " + OWNER + ".patient_observe_module_item_history WHERE ROWNUM<=1 OR OBSERVE_TIME IS NOT NULL");
        System.out.println();
    }

    static void configItem(Connection c) {
        System.out.println("--- 配置词典：config_observe_module_item（单位是否在此）---");
        q(c, "cfg-observe-cols", "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + OWNER + "' AND TABLE_NAME='config_observe_module_item' ORDER BY COLUMN_ID");
        q(c, "cfg-observe-count", "SELECT COUNT(*) AS CNT FROM " + OWNER + ".config_observe_module_item");
        System.out.println();
        System.out.println("--- 40+ 个 config_*_module_item 清单（对应模块）---");
        q(c, "config-list", "SELECT TABLE_NAME, NUM_ROWS FROM ALL_TABLES WHERE OWNER='" + OWNER + "' " +
                "AND TABLE_NAME LIKE 'config%module%' ORDER BY TABLE_NAME");
        System.out.println();
    }

    static void outcomeFacts(Connection c) {
        System.out.println("--- 结局口径：out_vest_type 分布 ---");
        q(c, "vest-dist", "SELECT OUT_VEST_TYPE AS V, COUNT(*) AS CNT FROM " + OWNER + ".patient_info " +
                "GROUP BY OUT_VEST_TYPE ORDER BY CNT DESC");
        q(c, "die-time-count", "SELECT COUNT(*) AS CNT_DIE_TIME FROM " + OWNER + ".patient_info WHERE DIE_TIME IS NOT NULL");
        System.out.println();
        System.out.println("--- 医嘱/出入量真实表名 ---");
        q(c, "advice-tables", "SELECT TABLE_NAME, NUM_ROWS FROM ALL_TABLES WHERE OWNER='" + OWNER + "' " +
                "AND (TABLE_NAME LIKE 'patient_advice%' OR TABLE_NAME LIKE '%io_module%' OR TABLE_NAME LIKE '%in_out%') " +
                "ORDER BY TABLE_NAME");
        System.out.println();
        System.out.println("--- 医嘱与执行表的时间跨度（判断 2024-10 起的说法）---");
        q(c, "advice-span", "SELECT MIN(START_TIME) AS MIN_T, MAX(START_TIME) AS MAX_T, COUNT(*) AS CNT " +
                "FROM " + OWNER + ".patient_advice WHERE START_TIME IS NOT NULL");
        System.out.println();
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 120) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 40) v = v.substring(0, 40) + "..";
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
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }
}

import java.sql.*;

/** 第四轮：只读。确认观察数据时间跨度、单位来源、record/history 语义、索引与分区 */
public class DmProbe4 {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();
    static final String O = "zing_icu_db_prod";

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            span(c);
            units(c);
            recHist(c);
            indexes(c);
            precomputed(c);
            caseTest(c);
        }
    }

    static void span(Connection c) {
        System.out.println("--- 时间跨度（决定能建多长的队列）---");
        q(c, "observe-hist-span", "SELECT COUNT(*) AS CNT, MIN(CREATE_TIME) AS MIN_T, MAX(CREATE_TIME) AS MAX_T FROM " + O + ".patient_observe_module_item_history");
        q(c, "observe-hist-years", "SELECT EXTRACT(YEAR FROM CREATE_TIME) AS Y, COUNT(*) AS CNT FROM " + O + ".patient_observe_module_item_history GROUP BY EXTRACT(YEAR FROM CREATE_TIME) ORDER BY Y");
        q(c, "io-hist-years", "SELECT EXTRACT(YEAR FROM CREATE_TIME) AS Y, COUNT(*) AS CNT FROM " + O + ".patient_io_module_item_history GROUP BY EXTRACT(YEAR FROM CREATE_TIME) ORDER BY Y");
        q(c, "patient-in-time", "SELECT EXTRACT(YEAR FROM IN_HOSPITAL_TIME) AS Y, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY EXTRACT(YEAR FROM IN_HOSPITAL_TIME) ORDER BY Y");
        System.out.println();
    }

    static void units(Connection c) {
        System.out.println("--- 单位到底在哪张表 ---");
        q(c, "tables-with-unit-col", "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + O + "' AND COLUMN_NAME IN ('UNIT','ITEM_UNIT','UNIT_NAME') AND TABLE_NAME LIKE 'config%' ORDER BY TABLE_NAME");
        q(c, "tables-with-unit-any", "SELECT TABLE_NAME, COLUMN_NAME FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + O + "' AND COLUMN_NAME LIKE '%UNIT%' AND TABLE_NAME NOT LIKE '%copy%' ORDER BY TABLE_NAME");
        System.out.println("  ↑ 若 config_*_module_item 无 unit，则单位可能来自 config_health_module_item 或独立字典");
        System.out.println();
        q(c, "health-item-cols", "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + O + "' AND TABLE_NAME='config_health_module_item' ORDER BY COLUMN_ID");
        System.out.println();
    }

    static void recHist(Connection c) {
        System.out.println("--- _record vs _history 语义（判断取哪张）---");
        q(c, "observe-item-count", "SELECT COUNT(*) AS CNT FROM " + O + ".patient_observe_module_item");
        q(c, "observe-rec-count", "SELECT COUNT(*) AS CNT FROM " + O + ".patient_observe_module_item_record");
        q(c, "observe-hist-count", "SELECT COUNT(*) AS CNT FROM " + O + ".patient_observe_module_item_history");
        q(c, "observe-item-vs-rec", "SELECT (SELECT COUNT(DISTINCT ID) FROM " + O + ".patient_observe_module_item) AS ITEM_ID_DIST, " +
                "(SELECT COUNT(DISTINCT MODULE_ITEM_ID) FROM " + O + ".patient_observe_module_item_record) AS REC_MI_DIST");
        System.out.println();
        q(c, "observe-rec-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='" + O + "' AND TABLE_NAME='patient_observe_module_item_record' ORDER BY COLUMN_ID");
        System.out.println();
    }

    static void indexes(Connection c) {
        System.out.println("--- 大表的索引与分区（决定 ETL 抽取方式）---");
        q(c, "idx-observe-hist", "SELECT INDEX_NAME, COLUMN_NAME, COLUMN_POSITION FROM ALL_IND_COLUMNS " +
                "WHERE TABLE_OWNER='" + O + "' AND TABLE_NAME='patient_observe_module_item_history' ORDER BY INDEX_NAME, COLUMN_POSITION");
        q(c, "idx-patient-info", "SELECT INDEX_NAME, COLUMN_NAME, COLUMN_POSITION FROM ALL_IND_COLUMNS " +
                "WHERE TABLE_OWNER='" + O + "' AND TABLE_NAME='patient_info' ORDER BY INDEX_NAME, COLUMN_POSITION");
        q(c, "part-tables", "SELECT TABLE_NAME, PARTITIONED FROM ALL_TABLES WHERE OWNER='" + O + "' AND PARTITIONED='YES'");
        System.out.println();
    }

    static void precomputed(Connection c) {
        System.out.println("--- 源库已预计算的标签（可直接用于建队列）---");
        q(c, "flags", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='" + O + "' " +
                "AND TABLE_NAME='patient_info' AND COLUMN_NAME IN ('IS_SEPSIS_SHOCK','IS_ARDS','IS_ACUTE_BRAIN_INJURY','APACHE_INFO','DEAD_RATE','IS_AGAIN48','IS_TRAUMA','CURE_GRADE','IN_TYPE')");
        q(c, "ards-dist", "SELECT IS_ARDS AS V, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY IS_ARDS");
        q(c, "sepsis-dist", "SELECT IS_SEPSIS_SHOCK AS V, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY IS_SEPSIS_SHOCK");
        q(c, "in-type-dist", "SELECT IN_TYPE AS V, COUNT(*) AS CNT FROM " + O + ".patient_info GROUP BY IN_TYPE");
        System.out.println();
        System.out.println("--- doctor 库 61 张表清单（核对 SOFA 对照表）---");
        q(c, "doctor-tables", "SELECT TABLE_NAME, NUM_ROWS FROM ALL_TABLES WHERE OWNER='zing_doctor_db_prod' AND NUM_ROWS>0 ORDER BY NUM_ROWS DESC");
        System.out.println();
    }

    static void caseTest(Connection c) {
        System.out.println("--- 大小写与标识符行为 ---");
        q(c, "case-tbl", "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + O + "' AND UPPER(TABLE_NAME)='PATIENT_INFO'");
        q(c, "case-str", "SELECT 'ABC'='abc' AS EQ_STR FROM DUAL");
        q(c, "quote-str", "SELECT \"ABC\"=\"abc\" AS EQ_Q FROM DUAL");
        q(c, "sysdate-prec", "SELECT SYSDATE AS V, CAST(SYSDATE AS TIMESTAMP(3)) AS V3 FROM DUAL");
        System.out.println();
    }

    static void q(Connection c, String label, String sql) {
        System.out.println("[" + label + "]");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData m = rs.getMetaData();
            int n = m.getColumnCount(), rows = 0;
            while (rs.next() && rows < 80) {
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
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }
}

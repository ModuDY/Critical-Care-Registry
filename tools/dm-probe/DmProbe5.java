import java.sql.*;

/** 第五轮：只读。核对 §5 取数规则的最大冲突 —— _record vs _history 到底该取谁 */
public class DmProbe5 {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();
    static final String O = "zing_icu_db_prod";

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
            c.setAutoCommit(true);
            histFullCols(c);
            recVsHist(c);
            emptyTables(c);
            totalRows(c);
        }
    }

    static void histFullCols(Connection c) {
        System.out.println("--- patient_observe_module_item_history 全字段 ---");
        q(c, "hist-cols", "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + O + "' AND TABLE_NAME='patient_observe_module_item_history' ORDER BY COLUMN_ID");
        System.out.println();
        System.out.println("--- patient_observe_module_item(29万) 全字段 ---");
        q(c, "item-cols", "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + O + "' AND TABLE_NAME='patient_observe_module_item' ORDER BY COLUMN_ID");
        System.out.println();
    }

    static void recVsHist(Connection c) {
        System.out.println("--- 三张观察表的时间字段与单位字段是否存在（决定性）---");
        q(c, "time-col-present", "SELECT TABLE_NAME, COLUMN_NAME FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='" + O + "' AND TABLE_NAME IN ('patient_observe_module_item','patient_observe_module_item_record','patient_observe_module_item_history') " +
                "AND (COLUMN_NAME LIKE '%TIME%' OR COLUMN_NAME LIKE '%UNIT%') ORDER BY TABLE_NAME, COLUMN_NAME");
        System.out.println();
        System.out.println("--- 样本数据：各表前 3 行（看真实内容）---");
        q(c, "sample-item", "SELECT * FROM (SELECT * FROM " + O + ".patient_observe_module_item WHERE ROWNUM<=2)");
        q(c, "sample-rec", "SELECT ID, PATIENT_ID, ITEM_CODE, ITEM_NAME, ITEM_VALUE, ITEM_UNIT, ITEM_TIME, CREATE_TIME FROM " +
                O + ".patient_observe_module_item_record WHERE ROWNUM<=3");
        q(c, "sample-hist", "SELECT ID, PATIENT_ID, ITEM_CODE, ITEM_NAME, ITEM_VALUE, CREATE_TIME FROM " +
                O + ".patient_observe_module_item_history WHERE ROWNUM<=3");
        System.out.println();
        System.out.println("--- 同一 patient 在三张表的记录数（判断哪张是明细）---");
        q(c, "per-patient", "SELECT PATIENT_ID, " +
                "(SELECT COUNT(*) FROM " + O + ".patient_observe_module_item_record R WHERE R.PATIENT_ID=T.PATIENT_ID) AS REC_CNT, " +
                "(SELECT COUNT(*) FROM " + O + ".patient_observe_module_item_history H WHERE H.PATIENT_ID=T.PATIENT_ID) AS HIST_CNT " +
                "FROM (SELECT PATIENT_ID FROM " + O + ".patient_observe_module_item_group_placeholder) T");
        System.out.println();
    }

    static void emptyTables(Connection c) {
        System.out.println("--- 空表统计（核对文档 61.4% 的说法）---");
        q(c, "empty-count", "SELECT COUNT(*) AS TOTAL, " +
                "SUM(CASE WHEN NUM_ROWS=0 THEN 1 ELSE 0 END) AS EMPTY, " +
                "SUM(CASE WHEN NUM_ROWS>0 THEN 1 ELSE 0 END) AS NONEMPTY " +
                "FROM ALL_TABLES WHERE OWNER='" + O + "' AND NUM_ROWS IS NOT NULL");
        q(c, "null-stats", "SELECT COUNT(*) AS CNT_NO_STATS FROM ALL_TABLES WHERE OWNER='" + O + "' AND NUM_ROWS IS NULL");
        System.out.println();
    }

    static void totalRows(Connection c) {
        System.out.println("--- 各库总计（SUM NUM_ROWS，估算口径）---");
        q(c, "sum-rows", "SELECT OWNER, COUNT(*) AS TAB, SUM(NUM_ROWS) AS SUM_ROWS FROM ALL_TABLES " +
                "WHERE OWNER LIKE 'zing_%' GROUP BY OWNER ORDER BY SUM_ROWS DESC");
        q(c, "top10", "SELECT OWNER, TABLE_NAME, NUM_ROWS FROM ALL_TABLES WHERE OWNER LIKE 'zing_%' " +
                "AND NUM_ROWS IS NOT NULL ORDER BY NUM_ROWS DESC FETCH FIRST 12 ROWS ONLY");
        System.out.println();
        System.out.println("--- 关键表真实行数（COUNT 实测，非统计值）---");
        q(c, "real-counts", "SELECT 'patient_info' AS T, COUNT(*) AS CNT FROM " + O + ".patient_info " +
                "UNION ALL SELECT 'patient_io_module_item_record', COUNT(*) FROM " + O + ".patient_io_module_item_record " +
                "UNION ALL SELECT 'patient_advice', COUNT(*) FROM " + O + ".patient_advice " +
                "UNION ALL SELECT 'patient_advice_execute_item', COUNT(*) FROM " + O + ".patient_advice_execute_item");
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
        return s.length() > 130 ? s.substring(0, 130) + "..." : s;
    }
}

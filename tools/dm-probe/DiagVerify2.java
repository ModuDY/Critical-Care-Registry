import java.sql.*;
import java.util.*;

/**
 * 确认 STG 跨批重复与事实层幂等性。只读。
 *
 * 前一轮查到：stg_observe 两批的 item_time 区间都从 2025-03-30 起 —— 疑似重复扫描。
 * 但要区分两种可能：
 *   a) 真的重复（同一业务键出现在两个批次）→ 水位线没推进
 *   b) 补录（同一 item_time 区间里确有不同记录）→ 正常
 *
 * 关键判据：STG 的业务唯一键是 (src_record_id, load_batch) 还是 (src_record_id)？
 * 若是前者，同一记录跨批出现是「设计允许」，事实层必须靠主键幂等去重。
 */
public class DiagVerify2 {
    static String url, user, pwd;
    static Connection c;

    static void h(String s) { System.out.println("\n========== " + s + " =========="); }
    static void sub(String s) { System.out.println("\n--- " + s + " ---"); }

    static void q(String title, String sql, int timeoutSec) {
        sub(title);
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(timeoutSec);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                StringBuilder head = new StringBuilder();
                for (int i = 1; i <= n; i++) head.append(String.format("%-30s", md.getColumnLabel(i)));
                System.out.println(head);
                int rows = 0;
                while (rs.next()) {
                    StringBuilder line = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        String v = rs.getString(i);
                        line.append(String.format("%-30s", v == null ? "(null)"
                                : (v.length() > 28 ? v.substring(0, 28) : v)));
                    }
                    System.out.println(line);
                    rows++;
                }
                if (rows == 0) System.out.println("  (0 行)");
                else System.out.println("  共 " + rows + " 行");
            }
        } catch (SQLException e) {
            System.out.println("  [查询失败] " + e.getMessage());
        }
    }

    public static void main(String[] a) throws Exception {
        url = System.getenv("DM_URL"); user = System.getenv("DM_USER"); pwd = System.getenv("DM_PWD");
        if (url == null) {
            Properties p = new Properties();
            try (java.io.FileInputStream in = new java.io.FileInputStream(
                    "tools/dm-probe/dm-probe.local.properties")) {
                p.load(in);
            }
            url = p.getProperty("dm.url"); user = p.getProperty("dm.user"); pwd = p.getProperty("dm.pwd");
        }
        System.out.println("连接 " + url + "（全程只读）");
        Class.forName("dm.jdbc.driver.DmDriver");
        c = DriverManager.getConnection(url, user, pwd);

        String db = "ZING_CCR_DB_PROD";
        String found = one("SELECT OWNER FROM ALL_TABLES WHERE TABLE_NAME='JOB_ETL_TASK' AND ROWNUM=1");
        if (found != null && !found.startsWith("ERR:")) { db = found; }

        h("1. stg_observe_module_item_record 的列清单");
        q("列名与类型",
                "SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH FROM ALL_TAB_COLUMNS "
                        + "WHERE OWNER='" + db + "' AND TABLE_NAME='STG_OBSERVE_MODULE_ITEM_RECORD' "
                        + "ORDER BY COLUMN_ID", 120);

        h("2. stg_observe_module_item_record 的索引/唯一键");
        q("索引与唯一性",
                "SELECT i.INDEX_NAME, i.UNIQUENESS, c.COLUMN_NAME, c.COLUMN_POSITION "
                        + "FROM ALL_INDEXES i JOIN ALL_IND_COLUMNS c "
                        + "  ON i.OWNER=c.INDEX_OWNER AND i.INDEX_NAME=c.INDEX_NAME "
                        + "WHERE i.TABLE_OWNER='" + db + "' AND i.TABLE_NAME='STG_OBSERVE_MODULE_ITEM_RECORD' "
                        + "ORDER BY i.INDEX_NAME, c.COLUMN_POSITION", 120);

        h("3. 12-08 批的 src_record_id 是否也出现在 12-09 批（抽样 1000 个判断）");
        q("取 12-08 批任一 1000 个 src_record_id，看有几个在 12-09 批也存在",
                "SELECT COUNT(*) AS 抽样数, "
                        + "SUM(CASE WHEN EXISTS (SELECT 1 FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD b "
                        + "  WHERE b.LOAD_BATCH='20261209' AND b.SRC_RECORD_ID = a.SRC_RECORD_ID) "
                        + "  THEN 1 ELSE 0 END) AS 也在1209批 "
                        + "FROM (SELECT SRC_RECORD_ID FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD "
                        + "      WHERE LOAD_BATCH='20261208' AND ROWNUM<=1000) a", 600);

        h("4. fact_observation 的主键是否含 load_batch（决定跨批重复是否被去重）");
        q("fact_observation 主键列",
                "SELECT c.COLUMN_NAME, c.POSITION FROM ALL_CONS_COLUMNS c "
                        + "JOIN ALL_CONSTRAINTS k ON k.OWNER=c.OWNER AND k.CONSTRAINT_NAME=c.CONSTRAINT_NAME "
                        + "WHERE UPPER(c.OWNER)=UPPER('" + db + "') AND k.CONSTRAINT_TYPE='P' "
                        + "  AND UPPER(c.TABLE_NAME)='FACT_OBSERVATION' ORDER BY c.POSITION", 120);

        h("5. dim_stay 的停留时间窗口（解释为何 1003 万行只入 596 行）");
        q("dim_stay 的入出科时间分布",
                "SELECT ID, PATIENT_ID, IN_DEPART_TIME, OUT_DEPART_TIME, OUTCOME "
                        + "FROM " + db + ".DIM_STAY ORDER BY ID", 120);

        c.close();
        System.out.println("\n确认完成（全程只读）");
    }

    static String one(String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) { return "ERR:" + e.getMessage(); }
    }
}

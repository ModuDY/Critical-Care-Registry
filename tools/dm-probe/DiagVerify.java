import java.sql.*;
import java.util.*;

/**
 * 校核方案文档里两处推断，避免把推测写成事实。只读。
 *
 * 待核：
 *   1. stg_patient_info 里到底有多少【不同患者】（决定 dim_patient 修复后的预期值）
 *   2. fact_observation 的 596 行 vs 12-09 批 STG 1003 万行观测 ——
 *      差额到底是「被隔离」还是「本来就只有这些」？有没有隔离表可查？
 */
public class DiagVerify {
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
                for (int i = 1; i <= n; i++) head.append(String.format("%-34s", md.getColumnLabel(i)));
                System.out.println(head);
                int rows = 0;
                while (rs.next()) {
                    StringBuilder line = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        String v = rs.getString(i);
                        line.append(String.format("%-34s", v == null ? "(null)"
                                : (v.length() > 32 ? v.substring(0, 32) : v)));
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
        System.out.println("科研库=" + db);

        h("1. stg_patient_info 到底有多少不同患者");
        q("按批的不同 src_record_id / in_hospital_no 数",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数, "
                        + "COUNT(DISTINCT SRC_RECORD_ID) AS 不同记录, "
                        + "COUNT(DISTINCT IN_HOSPITAL_NO) AS 不同住院号, "
                        + "COUNT(DISTINCT IN_HOSPITAL_SERIAL_NO) AS 不同流水号 "
                        + "FROM " + db + ".STG_PATIENT_INFO GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH", 300);
        q("跨批合计的不同键数（决定 dim_patient 预期）",
                "SELECT COUNT(DISTINCT SRC_RECORD_ID) AS 不同记录, "
                        + "COUNT(DISTINCT IN_HOSPITAL_NO) AS 不同住院号, "
                        + "COUNT(DISTINCT IN_HOSPITAL_SERIAL_NO) AS 不同流水号 "
                        + "FROM " + db + ".STG_PATIENT_INFO", 300);

        h("2. 有没有隔离/留痕表能解释观测表的差额");
        q("科研库里所有含 quarant / reject / isolate 字样的表",
                "SELECT OWNER, TABLE_NAME FROM ALL_TABLES "
                        + "WHERE UPPER(TABLE_NAME) LIKE '%QUARANT%' "
                        + "   OR UPPER(TABLE_NAME) LIKE '%REJECT%' "
                        + "   OR UPPER(TABLE_NAME) LIKE '%ISOLAT%' "
                        + "   OR UPPER(TABLE_NAME) LIKE '%MAP_%' ORDER BY TABLE_NAME", 120);
        q("全部表清单（找对账/统计类）",
                "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db + "' ORDER BY TABLE_NAME", 120);

        h("3. 12-09 批观测数据与 fact_observation 的关系");
        q("stg_observe 12-09 批的 item_time 范围（看是否含历史）",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数, MIN(ITEM_TIME) AS 最早, MAX(ITEM_TIME) AS 最晚 "
                        + "FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD "
                        + "GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH", 600);
        q("fact_observation 的 item_time 范围与不同停留",
                "SELECT COUNT(*) AS 行数, COUNT(DISTINCT STAY_ID) AS 停留数, "
                        + "MIN(ITEM_TIME) AS 最早, MAX(ITEM_TIME) AS 最晚 "
                        + "FROM " + db + ".FACT_OBSERVATION", 300);
        q("table_stat 统计快照（装载器自己记的口径）",
                "SELECT * FROM " + db + ".TABLE_STAT ORDER BY ID DESC", 120);

        c.close();
        System.out.println("\n校核完成（全程只读）");
    }

    static String one(String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) { return "ERR:" + e.getMessage(); }
    }
}

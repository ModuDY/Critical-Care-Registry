import java.sql.*;
import java.util.*;

/**
 * 搁浅取证第三轮（轻量版）：判断 STG 两批是否重叠、LIS 源表是否真无新数据。
 * 全部只读，且刻意避开 COUNT(DISTINCT) —— 观测表 1750 万行上实测会超时。
 *
 * 【只读约束】zing_icu_db_prod 与 zing_doctor_db_prod 严禁任何 DDL/DML。
 *
 * 判据用「游标区间是否相交」而不是「去重键数」：
 *   水位线是 (create_time, id) 复合游标，增量抽取的范围是 (上次水位线, 源表MAX]。
 *   若 12-08 批的 create_time 区间与 12-09 批的区间【相交】，说明两批扫了同一段，
 *   即 12-08 的抽取没有推进水位线就"成功"了 —— 这正是需要确认的事。
 */
public class DiagStranded3b {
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
                for (int i = 1; i <= n; i++) head.append(String.format("%-32s", md.getColumnLabel(i)));
                System.out.println(head);
                int rows = 0;
                while (rs.next()) {
                    StringBuilder line = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        String v = rs.getString(i);
                        line.append(String.format("%-32s", v == null ? "(null)"
                                : (v.length() > 30 ? v.substring(0, 30) : v)));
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
        String src = "ZING_ICU_DB_PROD";
        String found = one("SELECT OWNER FROM ALL_TABLES WHERE TABLE_NAME='JOB_ETL_TASK' AND ROWNUM=1");
        if (found != null && !found.startsWith("ERR:")) { db = found; }
        System.out.println("科研库=" + db + "  源库=" + src);

        // ===== 1. 观测表两批的 create_time 区间是否相交 =====
        h("1. stg_observe_module_item_record 两批的游标区间（判断是否重叠）");
        q("按批的 create_time 区间与行数",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数, "
                        + "MIN(CREATE_TIME) AS 最早, MAX(CREATE_TIME) AS 最晚 "
                        + "FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD "
                        + "GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH", 300);

        // 判据：12-08 批的 max 是否 >= 12-09 批的 min
        q("两批区间是否相交（相交=重复扫描）",
                "SELECT "
                        + "MAX(CASE WHEN LOAD_BATCH='20261208' THEN CREATE_TIME END) AS 批1208最大, "
                        + "MIN(CASE WHEN LOAD_BATCH='20261209' THEN CREATE_TIME END) AS 批1209最小, "
                        + "CASE WHEN MAX(CASE WHEN LOAD_BATCH='20261208' THEN CREATE_TIME END) "
                        + "        >= MIN(CASE WHEN LOAD_BATCH='20261209' THEN CREATE_TIME END) "
                        + "     THEN '相交-重复扫描' ELSE '不相交-正常增量' END AS 判定 "
                        + "FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD", 300);

        // ===== 2. 源 LIS 表是否真无新数据 =====
        h("2. 源 LIS 表在 2026-11-17 之后是否有新数据");
        q("源 patient_info_lis_item 范围与行数（大表，给 600s）",
                "SELECT COUNT(*) AS 行数, MIN(CHECK_TIME) AS 最早, MAX(CHECK_TIME) AS 最晚 "
                        + "FROM " + src + ".PATIENT_INFO_LIS_ITEM", 600);

        // ===== 3. 患者表差额：源 4217 vs STG 4205 =====
        h("3. 源 patient_info 4217 vs STG 4205 的 12 行差额");
        q("源表 del_flag 分布",
                "SELECT DEL_FLAG, COUNT(*) AS 行数 FROM " + src + ".PATIENT_INFO "
                        + "GROUP BY DEL_FLAG ORDER BY DEL_FLAG", 300);
        q("STG 患者表两批的 create_time 区间",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数, MIN(CREATE_TIME) AS 最早, "
                        + "MAX(CREATE_TIME) AS 最晚 FROM " + db + ".STG_PATIENT_INFO "
                        + "GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH", 120);

        // ===== 4. 各 STG 表两批区间一览（一次性看全，判断哪些表重叠） =====
        h("4. 其余 STG 表两批区间（一次性判断全表重叠情况）");
        String[][] tables = {
                {"stg_advice_execute", "CREATE_TIME"},
                {"stg_diagnosis", "CREATE_TIME"},
                {"stg_io_module_item_record", "CREATE_TIME"},
                {"stg_measure_module_item_record", "CREATE_TIME"},
                {"stg_crrt_module_item_record", "CREATE_TIME"},
                {"stg_tube_record", "CREATE_TIME"},
                {"stg_doc_record_score", "CREATE_TIME"},
                {"stg_ecmo_module_item_record", "CREATE_TIME"},
        };
        for (String[] t : tables) {
            sub(t[0]);
            q(t[0] + " 按批区间",
                    "SELECT LOAD_BATCH, COUNT(*) AS 行数, MIN(" + t[1] + ") AS 最早, "
                            + "MAX(" + t[1] + ") AS 最晚 FROM " + db + "." + t[0].toUpperCase()
                            + " GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH", 300);
        }

        c.close();
        System.out.println("\n第三轮取证完成（全程只读）");
    }

    static String one(String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) { return "ERR:" + e.getMessage(); }
    }
}

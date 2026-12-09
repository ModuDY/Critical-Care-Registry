import java.sql.*;
import java.util.*;

/**
 * 搁浅取证第三轮：确认 STG 跨批重复与两处存疑。只读。
 *
 * 【只读约束】zing_icu_db_prod 与 zing_doctor_db_prod 严禁任何 DDL/DML。
 *
 * 要回答：
 *   1. stg_observe_module_item_record 的 20261208 批 750 万行，与 20261209 批
 *      1003 万行是否重叠？（若重叠 = 12-08 抽取未推进水位线、12-09 从同一
 *      起点重搬，STG 存在跨批重复，CORE 只读本批所以看不见）
 *   2. 源 LIS 表在 2026-11-17 之后是否真的没有新数据（判断水位线停住是否正常）
 *   3. 源 patient_info 4217 行 vs STG 4205 行，差的 12 行去哪了
 */
public class DiagStranded3 {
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
        String src = "ZING_ICU_DB_PROD";
        String found = one("SELECT OWNER FROM ALL_TABLES WHERE TABLE_NAME='JOB_ETL_TASK' AND ROWNUM=1");
        if (found != null && !found.startsWith("ERR:")) { db = found; }
        System.out.println("科研库=" + db + "  源库=" + src);

        // ===== 1. 观测表跨批重复 =====
        h("1. stg_observe_module_item_record 跨批是否重复");
        q("按批的行数与去重键数",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数, COUNT(DISTINCT SRC_RECORD_ID) AS 去重键数 "
                        + "FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD "
                        + "GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH", 600);
        q("全表去重键数（与两批之和对比）",
                "SELECT COUNT(*) AS 全表行数, COUNT(DISTINCT SRC_RECORD_ID) AS 全表去重键数 "
                        + "FROM " + db + ".STG_OBSERVE_MODULE_ITEM_RECORD", 900);

        // ===== 2. 源 LIS 表时间范围 =====
        h("2. 源 LIS 表在 2026-11-17 之后是否有新数据");
        q("源 patient_info_lis_item 时间范围与行数",
                "SELECT COUNT(*) AS 行数, MIN(CHECK_TIME) AS 最早, MAX(CHECK_TIME) AS 最晚 "
                        + "FROM " + src + ".PATIENT_INFO_LIS_ITEM", 600);
        q("源 LIS 表 2026-11-17 之后的行数",
                "SELECT COUNT(*) AS 十一月十七日之后行数 FROM " + src + ".PATIENT_INFO_LIS_ITEM "
                        + "WHERE CHECK_TIME > TIMESTAMP '2026-11-17 15:14:20'", 600);

        // ===== 3. 患者表差额 =====
        h("3. 源 patient_info 4217 vs STG 4205，差的 12 行");
        q("源表按 create_time 分布（近 5 天）",
                "SELECT TO_CHAR(CREATE_TIME,'YYYY-MM-DD') AS 日期, COUNT(*) AS 行数 "
                        + "FROM " + src + ".PATIENT_INFO "
                        + "WHERE CREATE_TIME >= TIMESTAMP '2026-12-05 00:00:00' "
                        + "GROUP BY TO_CHAR(CREATE_TIME,'YYYY-MM-DD') ORDER BY 1", 300);
        q("STG 患者表按 create_time 分布（近 5 天）",
                "SELECT TO_CHAR(CREATE_TIME,'YYYY-MM-DD') AS 日期, LOAD_BATCH, COUNT(*) AS 行数 "
                        + "FROM " + db + ".STG_PATIENT_INFO "
                        + "WHERE CREATE_TIME >= TIMESTAMP '2026-12-05 00:00:00' "
                        + "GROUP BY TO_CHAR(CREATE_TIME,'YYYY-MM-DD'), LOAD_BATCH ORDER BY 1, 2", 300);
        q("源表 del_flag 分布（是否有被过滤的）",
                "SELECT DEL_FLAG, COUNT(*) AS 行数 FROM " + src + ".PATIENT_INFO "
                        + "GROUP BY DEL_FLAG ORDER BY DEL_FLAG", 300);

        c.close();
        System.out.println("\n第三轮取证完成（全程只读）");
    }

    static String one(String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) { return "ERR:" + e.getMessage(); }
    }
}

import java.sql.*;
import java.util.*;

/**
 * 搁浅取证补充：确认三处异常的真实成因。只读。
 *
 * 【只读约束】zing_icu_db_prod 与 zing_doctor_db_prod 严禁任何 DDL/DML。
 *
 * 补充三个问题：
 *   1. stg_abs_record_item 0 行 + 水位线零位 —— 源表到底有没有数据？
 *   2. stg_patient_info_lis_item 的水位线停在 2026-11-17，但表里有 20261209 的
 *      84 万行 —— 水位线为什么没推进到 12-09？
 *   3. 12-08 批成功的那 8 个通道，与搁浅数据的对应关系
 */
public class DiagStranded2 {
    static String url, user, pwd;
    static Connection c;

    static void h(String s) { System.out.println("\n========== " + s + " =========="); }
    static void sub(String s) { System.out.println("\n--- " + s + " ---"); }

    static void q(String title, String sql) {
        sub(title);
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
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
        } catch (SQLException e) {
            System.out.println("  [查询失败] " + e.getMessage());
        }
    }

    static String one(String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) { return "ERR:" + e.getMessage(); }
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
        System.out.println("科研库 = " + db + "  源库 = " + src);

        // ===== 1. abs_record_item 源表到底有没有数据 =====
        h("1. stg_abs_record_item 为什么 0 行");
        q("源表 patient_abs_record_item 行数",
                "SELECT COUNT(*) AS 源表行数 FROM " + src + ".PATIENT_ABS_RECORD_ITEM");
        q("源表时间范围与 del_flag 分布",
                "SELECT DEL_FLAG, COUNT(*) AS 行数, MIN(CREATE_TIME) AS 最早, MAX(CREATE_TIME) AS 最晚 "
                        + "FROM " + src + ".PATIENT_ABS_RECORD_ITEM GROUP BY DEL_FLAG");
        q("stg_abs_record_item 行数（确认）",
                "SELECT COUNT(*) AS 行数 FROM " + db + ".STG_ABS_RECORD_ITEM");

        // ===== 2. LIS 水位线为什么停在 11-17 =====
        h("2. LIS 水位线停在 2026-11-17 但表里有 12-09 的 84 万行");
        q("LIS 三片水位线",
                "SELECT TASK_CODE, SRC_TABLE, WATERMARK_TYPE, WATERMARK, LOADED_COUNT, UPDATE_TIME "
                        + "FROM " + db + ".JOB_ETL_WATERMARK WHERE SRC_TABLE LIKE 'patient_info_lis_item%' "
                        + "ORDER BY SRC_TABLE");
        q("stg_patient_info_lis_item 按批行数",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数, MIN(CHECK_TIME) AS 最早检验, MAX(CHECK_TIME) AS 最晚检验 "
                        + "FROM " + db + ".STG_PATIENT_INFO_LIS_ITEM GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH");
        q("stg_patient_info_lis_item 里 check_time 的全局范围",
                "SELECT MIN(CHECK_TIME) AS 最早, MAX(CHECK_TIME) AS 最晚, COUNT(*) AS 行数 "
                        + "FROM " + db + ".STG_PATIENT_INFO_LIS_ITEM");

        // ===== 3. 12-08 成功通道 vs 搁浅数据 =====
        h("3. 12-08 批成功的 8 个 STG 通道，产出了多少搁浅数据");
        q("12-08 批成功的通道清单",
                "SELECT TASK_CODE, RUN_STATUS, ATTEMPT_COUNT, START_TIME, END_TIME "
                        + "FROM " + db + ".JOB_ETL_TASK WHERE LOAD_BATCH='20261208' AND RUN_STATUS='success' "
                        + "ORDER BY TASK_CODE");
        q("12-08 批被跳过的通道清单",
                "SELECT TASK_CODE, RUN_STATUS, ATTEMPT_COUNT "
                        + "FROM " + db + ".JOB_ETL_TASK WHERE LOAD_BATCH='20261208' AND RUN_STATUS='skipped' "
                        + "ORDER BY TASK_CODE");

        // ===== 4. 12-08 批已成功通道对应的 STG 表，搁浅了多少行 =====
        h("4. 搁浅数据精确盘点（12-08 批 STG 有行、下游未消费）");
        q("stg_patient_info 12-08 批行数（维表只用了 12-09 的 8 行）",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数 FROM " + db + ".STG_PATIENT_INFO "
                        + "GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH");
        q("dim_patient 里那 7 个患者的来源批（map_patient 有 load_batch）",
                "SELECT LOAD_BATCH, COUNT(*) AS 行数 FROM " + db + ".MAP_PATIENT "
                        + "GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH");

        // ===== 5. 源库患者表总量（判断该有多少患者） =====
        h("5. 源库患者表（判断正确样本量）");
        q("源 patient_info 行数与时间范围",
                "SELECT COUNT(*) AS 行数, MIN(CREATE_TIME) AS 最早, MAX(CREATE_TIME) AS 最晚 "
                        + "FROM " + src + ".PATIENT_INFO");

        // ===== 6. fact_observation 的患者覆盖 =====
        h("6. 事实层实际覆盖的患者数");
        q("fact_observation 涉及的患者与停留",
                "SELECT COUNT(*) AS 事实行数, COUNT(DISTINCT STAY_ID) AS 停留数 "
                        + "FROM " + db + ".FACT_OBSERVATION");
        q("dim_stay 的患者数",
                "SELECT COUNT(*) AS 停留数, COUNT(DISTINCT PATIENT_ID) AS 患者数 "
                        + "FROM " + db + ".DIM_STAY");

        c.close();
        System.out.println("\n补充取证完成（全程只读）");
    }
}

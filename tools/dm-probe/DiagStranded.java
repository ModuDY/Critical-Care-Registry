import java.sql.*;
import java.util.*;

/**
 * 根治方案的前置取证：只读。
 *
 * 【只读约束】zing_icu_db_prod 与 zing_doctor_db_prod 严禁任何 DDL/DML。
 * 本程序只发 SELECT。
 *
 * 要回答的三个问题（决定方案能不能落地）：
 *   A. 12-08 批到底哪些通道成功、哪些被跳过 —— 决定补跑范围
 *   B. 每张 STG 表按 load_batch 的行数分布 —— 决定「搁浅数据」到底有多少
 *   C. 事实表/维表当前按批的行数 —— 决定「已装载」与「搁浅」的差额
 */
public class DiagStranded {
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
        System.out.println("连接 " + url + "  用户 " + user);
        Class.forName("dm.jdbc.driver.DmDriver");
        c = DriverManager.getConnection(url, user, pwd);
        System.out.println("连接成功（全程只读）");

        String db = "ZING_CCR_DB_PROD";
        String found = one("SELECT OWNER FROM ALL_TABLES WHERE TABLE_NAME='JOB_ETL_TASK' AND ROWNUM=1");
        if (found != null && !found.startsWith("ERR:")) { db = found; }
        System.out.println("科研库 = " + db);

        // ============ A. 12-08 批逐通道状态 ============
        h("A. 各批次逐通道状态（决定补跑范围）");
        q("全部批次的通道状态明细",
                "SELECT LOAD_BATCH, TASK_CODE, RUN_STATUS, ATTEMPT_COUNT, "
                        + "SUBSTR(LAST_ERROR,1,60) AS 原因前60字 "
                        + "FROM " + db + ".JOB_ETL_TASK WHERE DEL_FLAG='0' "
                        + "ORDER BY LOAD_BATCH, TASK_CODE");

        q("按批次+状态汇总",
                "SELECT LOAD_BATCH, RUN_STATUS, COUNT(*) AS 条数 "
                        + "FROM " + db + ".JOB_ETL_TASK WHERE DEL_FLAG='0' "
                        + "GROUP BY LOAD_BATCH, RUN_STATUS ORDER BY LOAD_BATCH, RUN_STATUS");

        // ============ B. STG 各表按批行数 ============
        h("B. STG 各表按 load_batch 的行数（搁浅数据盘点）");
        List<String> stg = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db
                     + "' AND TABLE_NAME LIKE 'STG\\_%' ESCAPE '\\' ORDER BY TABLE_NAME")) {
            while (rs.next()) stg.add(rs.getString(1));
        }
        System.out.println("发现 STG 表 " + stg.size() + " 张");

        for (String t : stg) {
            sub(t);
            q(t + " 按批行数",
                    "SELECT LOAD_BATCH, COUNT(*) AS 行数 FROM " + db + "." + t
                            + " GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH");
        }

        // ============ C. 事实表/维表按批行数 ============
        h("C. 事实表按 load_batch 行数（已装载盘点）");
        List<String> facts = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db
                     + "' AND TABLE_NAME LIKE 'FACT\\_%' ESCAPE '\\' ORDER BY TABLE_NAME")) {
            while (rs.next()) facts.add(rs.getString(1));
        }
        for (String t : facts) {
            sub(t);
            q(t + " 按批行数",
                    "SELECT LOAD_BATCH, COUNT(*) AS 行数 FROM " + db + "." + t
                            + " GROUP BY LOAD_BATCH ORDER BY LOAD_BATCH");
        }

        // ============ D. 维表与映射表行数（无批次列，只看总量） ============
        h("D. 维表 / 映射表总量");
        List<String> dims = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db
                     + "' AND (TABLE_NAME LIKE 'DIM\\_%' ESCAPE '\\' OR TABLE_NAME LIKE 'MAP\\_%' ESCAPE '\\') "
                     + "ORDER BY TABLE_NAME")) {
            while (rs.next()) dims.add(rs.getString(1));
        }
        for (String t : dims) {
            String v = one("SELECT COUNT(*) FROM " + db + "." + t);
            System.out.println(String.format("  %-40s %s", t, v));
        }

        // ============ E. 水位线现状 ============
        h("E. 水位线现状（判断 STG 是否还会重捞）");
        q("水位线全部内容",
                "SELECT TASK_CODE, SRC_TABLE, WATERMARK_TYPE, WATERMARK, UPDATE_TIME "
                        + "FROM " + db + ".JOB_ETL_WATERMARK ORDER BY TASK_CODE, SRC_TABLE");

        // ============ F. 关键判据：搁浅数据 ============
        h("F. 关键判据汇总");
        System.out.println("判据 1：STG 里有行、但对应批次的下游任务被 skipped 的数据 = 搁浅");
        System.out.println("判据 2：dim_patient 行数 vs stg_patient_info 总行数");
        String dp = one("SELECT COUNT(*) FROM " + db + ".DIM_PATIENT");
        String sp = one("SELECT COUNT(*) FROM " + db + ".STG_PATIENT_INFO");
        System.out.println("  dim_patient      = " + dp);
        System.out.println("  stg_patient_info = " + sp);
        System.out.println("  差额（搁浅）     = " + (tryLong(sp) - tryLong(dp)));

        c.close();
        System.out.println("\n取证完成（全程只读，未做任何写入）");
    }

    static long tryLong(String s) {
        if (s == null || s.startsWith("ERR:")) return -1;
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return -1; }
    }
}

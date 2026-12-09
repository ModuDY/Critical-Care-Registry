import java.sql.*;
import java.util.*;

/**
 * 现场「感觉少数据」只读诊断。
 *
 * 【只读约束】zing_icu_db_prod 与 zing_doctor_db_prod 严禁任何 DDL/DML。
 * 本程序只发 SELECT，且只查科研目标 schema 与系统表。
 */
public class DiagMissing {
    static String url, user, pwd;
    static Connection c;

    static void h(String s) { System.out.println("\n========== " + s + " =========="); }
    static void sub(String s) { System.out.println("\n--- " + s + " ---"); }

    /** 执行查询并打印表格 */
    static void q(String title, String sql) {
        sub(title);
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= n; i++) head.append(String.format("%-28s", md.getColumnLabel(i)));
            System.out.println(head);
            int rows = 0;
            while (rs.next()) {
                StringBuilder line = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    line.append(String.format("%-28s", v == null ? "(null)" : (v.length() > 26 ? v.substring(0, 26) : v)));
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

    /** 单值查询 */
    static String one(String sql) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) { return "ERR:" + e.getMessage(); }
    }

    static long cnt(String schema, String table) {
        String v = one("SELECT COUNT(*) FROM " + schema + "." + table);
        if (v == null || v.startsWith("ERR:")) return -1;
        try { return Long.parseLong(v.trim()); } catch (Exception e) { return -1; }
    }

    public static void main(String[] a) throws Exception {
        url = System.getenv("DM_URL"); user = System.getenv("DM_USER"); pwd = System.getenv("DM_PWD");
        if (url == null) {
            Properties p = new Properties();
            try (java.io.FileInputStream in = new java.io.FileInputStream("tools/dm-probe/dm-probe.local.properties")) {
                p.load(in);
            }
            url = p.getProperty("dm.url"); user = p.getProperty("dm.user"); pwd = p.getProperty("dm.pwd");
        }
        System.out.println("连接 " + url + "  用户 " + user);
        Class.forName("dm.jdbc.driver.DmDriver");
        c = DriverManager.getConnection(url, user, pwd);
        System.out.println("连接成功");

        h("0. 环境确认");
        q("当前库与版本", "SELECT DATABASE() AS 当前库, USER AS 当前用户, (SELECT BANNER FROM V$VERSION WHERE ROWNUM=1) AS 版本");

        // 找出科研库名
        String db = "ZING_CCR_DB_PROD";
        String found = one("SELECT OWNER FROM ALL_TABLES WHERE TABLE_NAME='JOB_ETL_WATERMARK' AND ROWNUM=1");
        if (found != null && !found.startsWith("ERR:")) { db = found; System.out.println("科研库 = " + db); }
        else System.out.println("未找到 JOB_ETL_WATERMARK，暂用 " + db);

        h("1. 【最关键】水位线 vs STG 表行数");
        q("水位线表全部内容", "SELECT TASK_CODE, SRC_TABLE, WATERMARK_TYPE, WATERMARK, DELTA_ROWS, UPDATE_TIME FROM " + db + ".JOB_ETL_WATERMARK ORDER BY TASK_CODE, SRC_TABLE");

        sub("水位线状态判定");
        q("水位线是否在零位", "SELECT TASK_CODE, SRC_TABLE, WATERMARK_TYPE, WATERMARK, "
            + "CASE WHEN WATERMARK_TYPE='id' AND WATERMARK='0' THEN '零位-正常' "
            + "     WHEN WATERMARK_TYPE='check_time' AND WATERMARK LIKE '1970%' THEN '零位-正常' "
            + "     ELSE '已推进-需核对' END AS 状态 "
            + "FROM " + db + ".JOB_ETL_WATERMARK ORDER BY TASK_CODE");

        h("1b. 各 STG 表实际行数");
        // 动态列出所有 stg_ 表
        List<String> stg = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db + "' AND TABLE_NAME LIKE 'STG\\_%' ESCAPE '\\' ORDER BY TABLE_NAME")) {
            while (rs.next()) stg.add(rs.getString(1));
        }
        System.out.println("发现 STG 表 " + stg.size() + " 张");
        sub("STG 表行数（0 行需重点看）");
        for (String t : stg) {
            long n = cnt(db, t);
            String mark = n == 0 ? "  <<< 0 行！" : (n < 0 ? "  (读取失败)" : "");
            System.out.println(String.format("  %-42s %12d%s", t, n, mark));
        }

        h("2. 任务状态分布");
        q("近 7 天按批号+状态", "SELECT LOAD_BATCH, RUN_STATUS, COUNT(*) AS 条数, "
            + "MIN(UPDATE_TIME) AS 最早, MAX(UPDATE_TIME) AS 最晚 "
            + "FROM " + db + ".JOB_ETL_TASK WHERE DEL_FLAG='0' "
            + "GROUP BY LOAD_BATCH, RUN_STATUS ORDER BY LOAD_BATCH DESC, RUN_STATUS");

        q("失败任务错误原文（最近 20 条）", "SELECT TASK_CODE, LOAD_BATCH, ATTEMPT_COUNT, UPDATE_TIME, LAST_ERROR FROM ("
            + "SELECT TASK_CODE, LOAD_BATCH, ATTEMPT_COUNT, UPDATE_TIME, LAST_ERROR FROM " + db + ".JOB_ETL_TASK "
            + "WHERE RUN_STATUS='failed' AND DEL_FLAG='0' ORDER BY UPDATE_TIME DESC) WHERE ROWNUM<=20");

        q("长期停在 ready 的任务（可能被跳过未跑）", "SELECT TASK_CODE, LOAD_BATCH, RUN_STATUS, ATTEMPT_COUNT, CREATE_TIME, UPDATE_TIME FROM ("
            + "SELECT TASK_CODE, LOAD_BATCH, RUN_STATUS, ATTEMPT_COUNT, CREATE_TIME, UPDATE_TIME FROM " + db + ".JOB_ETL_TASK "
            + "WHERE RUN_STATUS='ready' AND DEL_FLAG='0' ORDER BY CREATE_TIME) WHERE ROWNUM<=20");

        q("跳过任务的错误原文统计", "SELECT SUBSTR(LAST_ERROR,1,80) AS 跳过原因, COUNT(*) AS 条数 FROM "
            + db + ".JOB_ETL_TASK WHERE RUN_STATUS='skipped' AND DEL_FLAG='0' GROUP BY SUBSTR(LAST_ERROR,1,80) ORDER BY 2 DESC");

        h("3. 【1.9.0 权限过滤】课题成员覆盖");
        q("课题与成员覆盖", "SELECT "
            + "(SELECT COUNT(*) FROM " + db + ".RESEARCH_PROJECT WHERE DEL_FLAG='0') AS 课题总数, "
            + "(SELECT COUNT(DISTINCT PROJECT_CODE) FROM " + db + ".RESEARCH_PROJECT_MEMBER WHERE DEL_FLAG='0') AS 已配成员课题数, "
            + "(SELECT COUNT(DISTINCT USERNAME) FROM " + db + ".RESEARCH_PROJECT_MEMBER WHERE DEL_FLAG='0') AS 已配成员用户数, "
            + "(SELECT COUNT(*) FROM " + db + ".JOB_SYS_USER WHERE DEL_FLAG='0') AS 系统用户总数 "
            + "FROM DUAL");

        q("未配置任何成员的课题（非管理员完全不可见）", "SELECT PROJECT_CODE, PROJECT_NAME, CREATE_BY FROM " + db + ".RESEARCH_PROJECT P "
            + "WHERE P.DEL_FLAG='0' AND NOT EXISTS (SELECT 1 FROM " + db + ".RESEARCH_PROJECT_MEMBER M "
            + "WHERE M.PROJECT_CODE=P.PROJECT_CODE AND M.DEL_FLAG='0') ORDER BY PROJECT_CODE");

        q("系统用户及其角色", "SELECT USERNAME, ROLE, DEL_FLAG, CREATE_TIME FROM " + db + ".JOB_SYS_USER ORDER BY ROLE, USERNAME");

        q("课题成员明细", "SELECT PROJECT_CODE, USERNAME, MEMBER_ROLE, DEL_FLAG FROM " + db + ".RESEARCH_PROJECT_MEMBER ORDER BY PROJECT_CODE, USERNAME");

        h("4. 下游事实表与维度表行数");
        sub("事实表");
        List<String> facts = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db + "' AND TABLE_NAME LIKE 'FACT\\_%' ESCAPE '\\' ORDER BY TABLE_NAME")) {
            while (rs.next()) facts.add(rs.getString(1));
        }
        for (String t : facts) System.out.println(String.format("  %-42s %12d", t, cnt(db, t)));

        sub("维度表");
        List<String> dims = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + db + "' AND (TABLE_NAME LIKE 'DIM\\_%' ESCAPE '\\' OR TABLE_NAME='CORE_DIMS') ORDER BY TABLE_NAME")) {
            while (rs.next()) dims.add(rs.getString(1));
        }
        for (String t : dims) System.out.println(String.format("  %-42s %12d", t, cnt(db, t)));

        h("5. 关键判据汇总");
        long stgZero = 0, stgNonZero = 0;
        for (String t : stg) { long n = cnt(db, t); if (n == 0) stgZero++; else if (n > 0) stgNonZero++; }
        System.out.println("STG 表：0 行 " + stgZero + " 张 / 有数据 " + stgNonZero + " 张");
        String proj = one("SELECT COUNT(*) FROM " + db + ".RESEARCH_PROJECT WHERE DEL_FLAG='0'");
        String projWithMem = one("SELECT COUNT(DISTINCT PROJECT_CODE) FROM " + db + ".RESEARCH_PROJECT_MEMBER WHERE DEL_FLAG='0'");
        System.out.println("课题 " + proj + " 个，其中已配成员 " + projWithMem + " 个");
        try {
            long pv = Long.parseLong(proj.trim()), pm = Long.parseLong(projWithMem.trim());
            if (pv > 0 && pm < pv) {
                System.out.println(">>> 有 " + (pv - pm) + " 个课题没配成员，非管理员用户看不到它们");
                System.out.println(">>> 这就是 1.9.0 权限过滤导致「少数据」的最可能原因");
            }
        } catch (Exception ignore) {}

        c.close();
        System.out.println("\n诊断完成（全程只读）");
    }
}

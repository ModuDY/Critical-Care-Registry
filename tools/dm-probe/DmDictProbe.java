import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：探测 DM8 数据字典的可见性与结构。
 *
 * <p>用途：{@link DmSchemaStatus} 里写的 {@code ALL_SCHEMAS} 在本实例报「无效的表或视图」，
 * {@code V$DM_INI} 也只返回 7 项中的 3 项。不同 DM 小版本与权限配置下，
 * 字典视图名和可见范围并不一致——照文档写死视图名是行不通的。
 * 本类逐个试出「这台实例上到底能用哪个视图查 schema」，并列出真正可用的参数行，
 * 结论写回 dm-probe/README.md，不再靠猜测。
 *
 * <p>全部语句均为 SELECT，不触碰任何业务数据。
 */
public class DmDictProbe {

    private static final String[][] QUERIES = {
            {"当前用户", "SELECT USER AS u FROM DUAL"},
            {"会话库", "SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') AS cur FROM DUAL"},
            {"ALL_OBJECTS 里的 schema",
                    "SELECT DISTINCT OWNER FROM ALL_OBJECTS WHERE OWNER IS NOT NULL"},
            {"ALL_USERS", "SELECT USERNAME FROM ALL_USERS"},
            {"SYSOBJECTS 类型 SCH",
                    "SELECT NAME FROM SYS.SYSOBJECTS WHERE TYPE$ = 'SCH'"},
            {"V$DM_INI 参数名全集",
                    "SELECT PARA_NAME FROM V$DM_INI ORDER BY PARA_NAME"},
            {"V$INSTANCE", "SELECT * FROM V$INSTANCE"},
            {"数据库名与页大小",
                    "SELECT NAME, PAGE_SIZE, CHARSET, LENGTH_IN_CHAR, CASE_SENSITIVE FROM V$DATABASE"},
    };

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-dict-probe.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("product = " + c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion());
            out.println();

            for (String[] q : QUERIES) {
                out.println("=== " + q[0] + " ===");
                out.println("SQL  " + q[1]);
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(20);
                    try (ResultSet rs = st.executeQuery(q[1])) {
                        ResultSetMetaData m = rs.getMetaData();
                        int n = m.getColumnCount();
                        int rows = 0;
                        while (rs.next() && rows < 100) {
                            StringBuilder sb = new StringBuilder("  ");
                            for (int i = 1; i <= n; i++) {
                                String v = rs.getString(i);
                                if (v != null && v.length() > 60) {
                                    v = v.substring(0, 60) + "..";
                                }
                                sb.append(m.getColumnLabel(i)).append('=').append(v);
                                if (i < n) {
                                    sb.append(" | ");
                                }
                            }
                            out.println(sb);
                            rows++;
                        }
                        if (rows == 0) {
                            out.println("  (0 rows)");
                        }
                    }
                } catch (SQLException e) {
                    out.println("  ERR " + e.getErrorCode() + " :: " + one(e.getMessage()));
                }
                out.println();
            }
        }
        System.out.println("已写入 dm-dict-probe.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

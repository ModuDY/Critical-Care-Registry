import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：单项查询器。每条 SQL 独立连接，避免一条超时导致后续全部失效。
 *
 * <p>为什么拆成单条：{@link MySofaProbe} 一次跑全部查询，
 * 第三条（LIS 45 万住院号的大表扫描）超时后连接被服务端断开，
 * 之后 12 条查询全是 {@code Connection is closed}——一超时全盘皆输。
 * 本类每条查询重新建连接，慢的那条只影响它自己。
 *
 * <p>用法：{@code java ... MyProbeOne <输出文件> <标签> <SQL>}
 */
public class MyProbeOne {

    static final String S = "zing_icu_db_prod.";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String outFile = args.length > 0 ? args[0] : "probe-one.txt";
        String label = args.length > 1 ? args[1] : "query";
        String sql = args.length > 2 ? args[2] : "SELECT 1";

        try (PrintWriter out = new PrintWriter(new File(outFile), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("[" + label + "]");
            try (Statement st = c.createStatement()) {
                // 单条查询最多 20 秒，超时即放弃，不拖垮整轮勘查
                st.setQueryTimeout(20);
                try (ResultSet rs = st.executeQuery(sql)) {
                    ResultSetMetaData m = rs.getMetaData();
                    int n = m.getColumnCount(), rows = 0;
                    while (rs.next() && rows < 80) {
                        StringBuilder sb = new StringBuilder("  |");
                        for (int i = 1; i <= n; i++) {
                            String v = rs.getString(i);
                            if (v != null && v.length() > 50) {
                                v = v.substring(0, 50) + "..";
                            }
                            sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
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
        }
        System.out.println("done:" + label);
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}

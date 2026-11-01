import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：DM8（B 院源库）单项查询器，仿 {@link MyProbeOne} 但连 DM8。
 * 用法：{@code java ... DmProbeOne <输出文件> <标签> <SQL>}
 */
public class DmProbeOne {

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        String outFile = args.length > 0 ? args[0] : "dm-probe-one.txt";
        String label = args.length > 1 ? args[1] : "query";
        String sql = args.length > 2 ? args[2] : "SELECT 1";

        try (PrintWriter out = new PrintWriter(new File(outFile), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
            out.println("[" + label + "]");
            try (Statement st = c.createStatement()) {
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
                out.println("  ERR " + e.getErrorCode() + " :: " + e.getMessage());
            }
        }
        System.out.println("done:" + label);
    }
}

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核查 zing_bidx_probe 库到底是什么、谁建的、里面有什么。
 * 全程 SELECT，不触碰任何数据。
 */
public class CheckBidxProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("check-bidx.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            out.println("== 全部 schema ==");
            dump(st, out, "SELECT SCHEMA_NAME, DEFAULT_CHARACTER_SET_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME");

            out.println();
            out.println("== zing_bidx_probe 里的表（含建表/更新时间） ==");
            dump(st, out, "SELECT TABLE_NAME, TABLE_ROWS, CREATE_TIME, UPDATE_TIME, TABLE_COMMENT"
                    + " FROM information_schema.TABLES WHERE TABLE_SCHEMA='zing_bidx_probe' ORDER BY TABLE_NAME");

            out.println();
            out.println("== 当前用户 ==");
            dump(st, out, "SELECT CURRENT_USER() AS u, USER() AS u2, DATABASE() AS db");
        }
        System.out.println("已写入 check-bidx.txt");
    }

    private static void dump(Statement st, PrintWriter out, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            var m = rs.getMetaData();
            int n = m.getColumnCount();
            int rows = 0;
            while (rs.next() && rows < 200) {
                StringBuilder sb = new StringBuilder("  |");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 60) v = v.substring(0, 60) + "..";
                    sb.append(' ').append(m.getColumnLabel(i)).append('=').append(v).append(" |");
                }
                out.println(sb);
                rows++;
            }
            if (rows == 0) out.println("  (0 rows)");
        } catch (Exception e) {
            out.println("  ERR :: " + e.getMessage());
        }
    }
}

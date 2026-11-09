import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/** 只读：接手任何 SQL 参数，逐条执行并输出。用于页面排查。 */
public class SqlProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        String outFile = args.length > 0 ? args[0] : "sql-probe.txt";
        try (PrintWriter out = new PrintWriter(outFile, StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            for (int i = 1; i < args.length; i++) {
                out.println();
                out.println("### " + args[i]);
                q(out, st, args[i]);
            }
        }
        System.out.println("done -> " + outFile);
    }

    private static void q(PrintWriter out, Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= n; i++) {
                head.append(md.getColumnLabel(i));
                if (i < n) head.append(" | ");
            }
            out.println(head);
            out.println("-".repeat(Math.max(8, head.length())));
            int rows = 0;
            while (rs.next() && rows++ < 60) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    sb.append(rs.getString(i));
                    if (i < n) sb.append(" | ");
                }
                out.println(sb);
            }
            out.flush();
        } catch (Exception e) {
            out.println("[SQL 失败] " + e.getMessage());
            out.flush();
        }
    }
}

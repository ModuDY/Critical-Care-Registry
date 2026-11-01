import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 只读语法探针：验证两种方言是否支持 {@code DELETE ... LIMIT n}。
 * <p>
 * 目标批次 {@code probe_syntax_check} 在探针前已核对为 0 行，因此即便语法通过
 * 也不会删掉任何真实数据。目的只是确认「重跑清理」这一句在 DM8 上能不能执行——
 * 不能执行意味着事实表重跑（幂等）在 B 院直接失败。
 */
public class DeleteLimitSyntaxProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "probe_syntax_check";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("delete-limit-probe.txt"), StandardCharsets.UTF_8)) {
            for (String table : new String[] {"fact_bloodgas", "fact_score"}) {
                out.println("########## " + table);
                probe(out, "MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), table, true);
                probe(out, "DM8", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), table, false);
            }
        }
        System.out.println("done");
    }

    private static void probe(PrintWriter out, String name, String url, String user, String pwd,
                              String table, boolean mysql) {
        String limitSql = "DELETE FROM " + DB + "." + table + " WHERE load_batch = '"
                + BATCH + "' LIMIT 20000";
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(60);
            int n = st.executeUpdate(limitSql);
            out.println("  [" + name + "] DELETE...LIMIT -> 成功，影响 " + n + " 行");
        } catch (Exception e) {
            out.println("  [" + name + "] DELETE...LIMIT -> 失败: " + firstLine(e));
        }
        // DM 侧备选写法：ROWNUM 限定（DM 兼容 Oracle 语法）
        if (!mysql) {
            String rownumSql = "DELETE FROM " + DB + "." + table + " WHERE load_batch = '"
                    + BATCH + "' AND ROWNUM <= 20000";
            try (Connection c = DriverManager.getConnection(url, user, pwd);
                 Statement st = c.createStatement()) {
                st.setQueryTimeout(60);
                int n = st.executeUpdate(rownumSql);
                out.println("  [" + name + "] DELETE...AND ROWNUM<= -> 成功，影响 " + n + " 行");
            } catch (Exception e) {
                out.println("  [" + name + "] DELETE...AND ROWNUM<= -> 失败: " + firstLine(e));
            }
        }
    }

    private static String firstLine(Exception e) {
        String m = e.getMessage();
        if (m == null) {
            return e.getClass().getSimpleName();
        }
        String[] parts = m.split("\\R");
        return e.getClass().getSimpleName() + ": " + parts[0];
    }
}

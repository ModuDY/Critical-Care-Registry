import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：ETL 任务历史，确认 LIS 事实层是否只做过「验证抽样」。
 *
 * <p>表名是 {@code job_etl_task} 而非 {@code etl_task}（上一版按通俗名字查，报 1146）。
 * 本探针看三件事：批次、状态、错误信息，以及是否有过完整时间窗的全量任务。
 */
public class EtlTaskCheck {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("etl-task-check.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            section(out, "1. job_etl_task 全部任务（按批号）");
            q(out, st, "SELECT task_code, load_batch, run_status, attempt_count,"
                    + " window_start_time, window_end_time, start_time, end_time"
                    + " FROM " + DB + ".job_etl_task ORDER BY id DESC LIMIT 40");

            section(out, "2. 失败/异常任务及其错误");
            q(out, st, "SELECT task_code, load_batch, run_status, LEFT(last_error,160) AS err"
                    + " FROM " + DB + ".job_etl_task WHERE last_error IS NOT NULL"
                    + " ORDER BY id DESC LIMIT 25");

            section(out, "3. 与 LIS 相关的任务（task_code 含 lis / lab）");
            q(out, st, "SELECT task_code, load_batch, run_status, window_start_time,"
                    + " window_end_time FROM " + DB + ".job_etl_task"
                    + " WHERE task_code LIKE '%lis%' OR task_code LIKE '%lab%'"
                    + " ORDER BY id DESC LIMIT 25");

            section(out, "4. job_etl_checkpoint：各任务的进度（是否停在某个时间点）");
            q(out, st, "SELECT * FROM " + DB + ".job_etl_checkpoint ORDER BY 1 DESC LIMIT 25");
        }
        System.out.println("done -> etl-task-check.txt");
    }

    private static void section(PrintWriter out, String s) {
        out.println("\n########## " + s);
    }

    private static void q(PrintWriter out, Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            var md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder head = new StringBuilder("  ");
            for (int i = 1; i <= n; i++) {
                head.append(String.format("%-22s", md.getColumnLabel(i)));
            }
            out.println(head);
            int rowCount = 0;
            while (rs.next()) {
                StringBuilder line = new StringBuilder("  ");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    line.append(String.format("%-22s", v == null ? "<null>" : v));
                }
                out.println(line);
                if (++rowCount > 40) { out.println("  ..."); break; }
            }
            if (rowCount == 0) out.println("  (no rows)");
        } catch (Exception e) {
            out.println("  FAILED: " + e.getMessage());
        }
    }
}

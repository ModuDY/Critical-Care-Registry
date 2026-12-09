import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：core / derived / fact 任务的历史 —— 12-08 那批 4,197 人为什么没进 dim_stay。
 */
public class TaskHistoryProbe {

    public static void main(String[] args) throws Exception {
        String url = DmEnv.dmUrl();
        url = url.contains("schema=")
                ? url.replaceAll("schema=[^&]*", "schema=zing_ccr_db_prod")
                : url + (url.contains("?") ? "&" : "?") + "schema=zing_ccr_db_prod";
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);

            System.out.println("========== etl_core_dims 全部历史 ==========");
            dump(st, "SELECT load_batch, run_status,"
                    + " SUBSTR(COALESCE(last_error,'-'),1,120) err,"
                    + " create_time, update_time, lease_owner, lease_expire_time"
                    + " FROM zing_ccr_db_prod.job_etl_task"
                    + " WHERE task_code='etl_core_dims'"
                    + " ORDER BY create_time");

            System.out.println("\n========== 所有任务按 批次 x 状态 计数 ==========");
            dump(st, "SELECT load_batch, run_status, COUNT(*) n"
                    + " FROM zing_ccr_db_prod.job_etl_task"
                    + " GROUP BY load_batch, run_status ORDER BY load_batch, run_status");

            System.out.println("\n========== 20261208 批各任务状态（看谁没跑）==========");
            dump(st, "SELECT task_code, run_status, SUBSTR(COALESCE(last_error,'-'),1,60) err"
                    + " FROM zing_ccr_db_prod.job_etl_task"
                    + " WHERE load_batch='20261208' ORDER BY task_code");

            System.out.println("\n========== dim_* 的 create_time 聚集（看哪一次写入）==========");
            for (String t : new String[]{"dim_patient", "dim_encounter", "dim_stay",
                    "map_stay", "fact_diagnosis", "derived_sofa"}) {
                dump(st, "SELECT '" + t + "' tab, COUNT(*) n, MIN(create_time) min_ct,"
                        + " MAX(create_time) max_ct"
                        + " FROM zing_ccr_db_prod." + t);
            }
        }
    }

    private static void dump(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("  ");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    sb.append(v == null ? "-" : v).append(" | ");
                }
                System.out.println(sb);
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：stg_patient_info 的批次分布 —— 为什么 4,205 行只落出 8 条停留。
 *
 * <p>CoreDimLoader 只读 {@code WHERE load_batch = ?} 的那一批（见 readStg）。
 * 若这 4,205 行分散在多个批次里，而装载只挑了其中一批，那么 dim 层就只会
 * 有那一批的人 —— 表里「看着有很多行」，队列里只有几个人。
 */
public class StgBatchProbe {

    public static void main(String[] args) throws Exception {
        String url = DmEnv.dmUrl();
        url = url.contains("schema=")
                ? url.replaceAll("schema=[^&]*", "schema=zing_ccr_db_prod")
                : url + (url.contains("?") ? "&" : "?") + "schema=zing_ccr_db_prod";
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);

            System.out.println("========== stg_patient_info 按 load_batch 分布 ==========");
            dump(st, "SELECT load_batch, COUNT(*) rows_,"
                    + " COUNT(DISTINCT src_record_id) recs,"
                    + " MIN(create_time) first_, MAX(create_time) last_"
                    + " FROM zing_ccr_db_prod.stg_patient_info"
                    + " GROUP BY load_batch ORDER BY load_batch");

            System.out.println("\n========== stg_patient_info 各批次的入科时间范围 ==========");
            dump(st, "SELECT load_batch, MIN(in_depart_time) min_in, MAX(in_depart_time) max_in,"
                    + " SUM(CASE WHEN in_depart_time IS NULL THEN 1 ELSE 0 END) null_in"
                    + " FROM zing_ccr_db_prod.stg_patient_info"
                    + " GROUP BY load_batch ORDER BY load_batch");

            System.out.println("\n========== 各 STG 表的批次数（看谁只装了一批）==========");
            String[] tabs = {"stg_patient_info", "stg_advice_execute", "stg_advice_execute_drug",
                    "stg_diagnosis", "stg_measure_module_item_record",
                    "stg_observe_module_item_record", "stg_io_module_item_record",
                    "stg_patient_info_lis_item", "stg_tube_record",
                    "stg_crrt_module_item_record", "stg_ecmo_module_item_record",
                    "stg_doc_record_score"};
            for (String t : tabs) {
                dump(st, "SELECT '" + t + "' tab, load_batch, COUNT(*) n"
                        + " FROM zing_ccr_db_prod." + t
                        + " GROUP BY load_batch ORDER BY load_batch");
            }

            System.out.println("\n========== job_etl_watermark（各通道游标）==========");
            dump(st, "SELECT * FROM zing_ccr_db_prod.job_etl_watermark");

            System.out.println("\n========== job_etl_task 最近 40 条 ==========");
            dump(st, "SELECT task_code, run_status, load_batch,"
                    + " SUBSTR(last_error, 1, 90) err, update_time"
                    + " FROM zing_ccr_db_prod.job_etl_task"
                    + " ORDER BY update_time DESC");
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

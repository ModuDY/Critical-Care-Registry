import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：12-08 批那 4,197 行与现有 dim 层有无重叠 —— 决定补齐是否安全。
 */
public class BackfillSafetyProbe {

    public static void main(String[] args) throws Exception {
        String url = DmEnv.dmUrl();
        url = url.contains("schema=")
                ? url.replaceAll("schema=[^&]*", "schema=zing_ccr_db_prod")
                : url + (url.contains("?") ? "&" : "?") + "schema=zing_ccr_db_prod";
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            String db = "zing_ccr_db_prod";

            System.out.println("========== 1. 12-08 批 vs 现有 dim_stay 的 src_stay_id 交集 ==========");
            dump(st, "SELECT COUNT(*) stg_1208_records,"
                    + " SUM(CASE WHEN d.src_stay_id IS NOT NULL THEN 1 ELSE 0 END) overlap_with_dim,"
                    + " SUM(CASE WHEN d.src_stay_id IS NULL THEN 1 ELSE 0 END) brand_new"
                    + " FROM " + db + ".stg_patient_info s"
                    + " LEFT JOIN " + db + ".dim_stay d ON d.src_stay_id = s.src_record_id"
                    + " WHERE s.load_batch = '20261208'");

            System.out.println("\n========== 2. 现有 8 行的 src_stay_id 是否落在 12-09 批 ==========");
            dump(st, "SELECT d.id, d.src_stay_id, d.in_depart_time, s.load_batch"
                    + " FROM " + db + ".dim_stay d"
                    + " LEFT JOIN " + db + ".stg_patient_info s"
                    + "   ON s.src_record_id = d.src_stay_id"
                    + " ORDER BY d.id");

            System.out.println("\n========== 3. 12-08 批的人口学规模（预期落成多少患者/住院/停留）==========");
            dump(st, "SELECT COUNT(*) rows_,"
                    + " COUNT(DISTINCT in_hospital_no) hosp_no,"
                    + " COUNT(DISTINCT in_hospital_serial_no) serial_no,"
                    + " COUNT(DISTINCT in_hospital_his_no) his_no,"
                    + " COUNT(DISTINCT src_record_id) rec_id,"
                    + " COUNT(DISTINCT ward_code) wards,"
                    + " MIN(in_depart_time) min_in, MAX(in_depart_time) max_in"
                    + " FROM " + db + ".stg_patient_info WHERE load_batch='20261208'");

            System.out.println("\n========== 4. 12-08 批的关键字段缺失率（会不会整批被规划器丢掉）==========");
            dump(st, "SELECT"
                    + " SUM(CASE WHEN in_depart_time IS NULL THEN 1 ELSE 0 END) no_in_depart,"
                    + " SUM(CASE WHEN src_record_id IS NULL OR TRIM(src_record_id)='' THEN 1 ELSE 0 END) no_rec_id,"
                    + " SUM(CASE WHEN in_hospital_no IS NULL OR TRIM(in_hospital_no)='' THEN 1 ELSE 0 END) no_hosp_no,"
                    + " SUM(CASE WHEN gender IS NULL OR TRIM(gender)='' THEN 1 ELSE 0 END) no_gender,"
                    + " SUM(CASE WHEN birth_time IS NULL THEN 1 ELSE 0 END) no_birth"
                    + " FROM " + db + ".stg_patient_info WHERE load_batch='20261208'");

            System.out.println("\n========== 5. dim_stay / dim_patient / dim_encounter 是否有 load_batch 列 ==========");
            dump(st, "SELECT TABLE_NAME, COUNT(*) cols_,"
                    + " SUM(CASE WHEN COLUMN_NAME='load_batch' THEN 1 ELSE 0 END) has_load_batch"
                    + " FROM ALL_TAB_COLUMNS WHERE OWNER='ZING_CCR_DB_PROD'"
                    + "   AND TABLE_NAME IN ('dim_stay','dim_patient','dim_encounter','map_stay','fact_diagnosis')"
                    + " GROUP BY TABLE_NAME ORDER BY TABLE_NAME");
        }
    }

    private static void dump(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            StringBuilder head = new StringBuilder("  ");
            for (int i = 1; i <= n; i++) {
                head.append(rs.getMetaData().getColumnLabel(i)).append(" | ");
            }
            System.out.println(head);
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查看全量抽取的实时进度（当前各表的已入仓行数）。
 *
 * <p>大表抽取要跑几十分钟，中间需要确认它真的在推进、而不是卡在某一批。
 * 只发 {@code COUNT(*)}，两侧都查。
 */
public class LoadProgress {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String batch = args.length > 0 ? args[0] : "full-20261101";

        System.out.println("batch = " + batch);
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), batch);
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), batch);
    }

    private static void show(String side, String url, String user, String pwd, String batch) {
        String longUrl = url.replace("socketTimeout=15000", "socketTimeout=600000");
        String[] tables = {
                "stg_observe_module_item_record", "stg_io_module_item_record",
                "stg_measure_module_item_record", "stg_crrt_module_item_record",
                "stg_ecmo_module_item_record", "stg_abs_record_item",
                "stg_patient_info_lis_item", "stg_patient_info",
                "stg_advice_execute", "stg_tube_record", "stg_doc_record_score"
        };
        for (String t : tables) {
            try (Connection c = DriverManager.getConnection(longUrl, user, pwd);
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_ccr_db_prod."
                         + t + " WHERE load_batch LIKE '" + batch + "%'")) {
                long n = rs.next() ? rs.getLong(1) : -1;
                if (n > 0) {
                    System.out.println("  [" + side + "] " + t + " = " + n);
                }
            } catch (Exception e) {
                // 忽略：只关心有数据的表
            }
        }
    }
}

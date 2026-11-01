import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出 A 院 stg_* 各表的总行数与「非正式批次」行数。
 *
 * <p>用于判断探针残留清到什么程度了。只发 SELECT。
 */
public class StgResidueState {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record", "stg_abs_record_item",
            "stg_patient_info_lis_item", "stg_patient_info",
            "stg_advice_execute", "stg_tube_record", "stg_doc_record_score"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            System.out.println("table,total,probeResidue,batches");
            for (String t : TABLES) {
                long total = -1;
                long probe = -1;
                String batches = "";
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    total = rs.next() ? rs.getLong(1) : -1;
                } catch (Exception e) {
                    System.out.println(t + ",N/A");
                    continue;
                }
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t
                        + " WHERE load_batch LIKE 'e2e_%' OR load_batch LIKE 'slow_%'"
                        + " OR load_batch LIKE 'tx_%' OR load_batch LIKE 'bt_%'"
                        + " OR load_batch LIKE 'st_%' OR load_batch LIKE 'ex_%'"
                        + " OR load_batch LIKE 'probe_%' OR load_batch LIKE 'smoke_%'")) {
                    probe = rs.next() ? rs.getLong(1) : -1;
                }
                try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) c FROM " + DB + "." + t
                        + " GROUP BY load_batch ORDER BY c DESC LIMIT 4")) {
                    StringBuilder sb = new StringBuilder();
                    while (rs.next()) {
                        if (sb.length() > 0) {
                            sb.append(" | ");
                        }
                        sb.append(rs.getString(1)).append("=").append(rs.getLong(2));
                    }
                    batches = sb.toString();
                } catch (Exception ignored) {
                }
                System.out.println(t + "," + total + "," + probe + ",[" + batches + "]");
            }
        }
    }
}

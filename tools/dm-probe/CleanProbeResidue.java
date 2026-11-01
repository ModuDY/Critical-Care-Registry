import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 清理探针残留：把 stg_* 里所有非正式批（e2e_ / slow_ / tx_ / bt_ / st_ / ex_ 前缀）删掉。
 *
 * <p>只删测试前缀，不碰真实批次。两侧都清。
 */
public class CleanProbeResidue {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record", "stg_abs_record_item",
            "stg_patient_info_lis_item", "stg_patient_info",
            "stg_advice_execute", "stg_tube_record", "stg_doc_record_score"
    };

    private static final String[] PREFIXES = {
            "e2e_", "slow_", "tx_", "bt_", "st_", "ex_", "probe_", "smoke_"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("--- A 院 MariaDB ---");
        clean(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        System.out.println("--- B 院 达梦 ---");
        clean(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());

        System.out.println("--- 清理后各表行数 ---");
        count(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), "A");
        count(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), "B");
    }

    private static void clean(String url, String user, String pwd) {
        for (String t : TABLES) {
            StringBuilder where = new StringBuilder();
            for (String p : PREFIXES) {
                if (where.length() > 0) {
                    where.append(" OR ");
                }
                where.append("load_batch LIKE '").append(p).append("%'");
            }
            try (Connection c = DriverManager.getConnection(url, user, pwd);
                 Statement st = c.createStatement()) {
                int n = st.executeUpdate("DELETE FROM " + DB + "." + t
                        + " WHERE " + where);
                if (n > 0) {
                    System.out.println("  " + t + " 删除 " + n);
                }
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                System.out.println("  " + t + " 【失败】"
                        + (m.length() > 90 ? m.substring(0, 90) : m));
            }
        }
    }

    private static void count(String url, String user, String pwd, String tag) {
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            for (String t : TABLES) {
                try (var rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    long n = rs.next() ? rs.getLong(1) : -1;
                    if (n != 0) {
                        System.out.println("  [" + tag + "] " + t + " = " + n);
                    }
                } catch (Exception e) {
                    System.out.println("  [" + tag + "] " + t + " 查询失败");
                }
            }
            System.out.println("  [" + tag + "] 其余表均为 0");
        } catch (Exception e) {
            System.out.println("  [" + tag + "] 连接失败：" + e.getMessage());
        }
    }
}

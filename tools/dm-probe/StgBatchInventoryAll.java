import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 列出两侧 STG 的全部批次明细，供人判断哪些是「来源不明的部分批次」。
 *
 * <p><b>为什么需要这一步：</b>库里的 STG 数据来自多轮试跑，批次号形如
 * {@code 20261101} / {@code prod-20261101}，看上去像正式批次，但行数远小于源表
 * （例如 advice 只有 35 万，源表 107 万）。这类「半批数据」比空表更危险：
 * 下游事实层会以它为分母算出「对账平衡」，而实际少了一半患者。
 *
 * <p>只读，不做任何删除。
 */
public class StgBatchInventoryAll {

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
        Class.forName("dm.jdbc.driver.DmDriver");
        System.out.println("=== A 院 ===");
        run(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        System.out.println("=== B 院 ===");
        run(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void run(String url, String user, String pwd) {
        String longUrl = url.replace("socketTimeout=15000", "socketTimeout=600000");
        for (String t : TABLES) {
            try (Connection c = DriverManager.getConnection(longUrl, user, pwd);
                 Statement st = c.createStatement()) {
                StringBuilder sb = new StringBuilder();
                try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) c FROM "
                        + DB + "." + t + " GROUP BY load_batch ORDER BY c DESC")) {
                    while (rs.next()) {
                        if (sb.length() > 0) {
                            sb.append(" | ");
                        }
                        sb.append(rs.getString(1)).append("=").append(rs.getLong(2));
                    }
                }
                System.out.println("  " + pad(t) + (sb.length() == 0 ? "（空）" : sb));
            } catch (Exception e) {
                System.out.println("  " + pad(t) + "【失败】" + one(e));
            }
        }
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 34) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 70 ? s.substring(0, 70) : s;
    }
}

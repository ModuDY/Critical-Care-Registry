import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 清理两侧 stg_doc_record_score 与 stg_abs_record_item 的测试批次残留，并列出各批次。
 *
 * <p>这两张表是最近几轮 E2E 写的，清理曾因 socketTimeout 失败而留下数据。
 * 先打印批次明细（让人看清哪些是探针写的、哪些是正式批次），再只删测试前缀。
 */
public class CleanScoreResidue {

    private static final String DB = "zing_ccr_db_prod";
    private static final String[] TABLES = {
            "stg_doc_record_score", "stg_abs_record_item", "stg_patient_info"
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
                System.out.println("  -- " + t + " 批次明细 --");
                try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) c FROM "
                        + DB + "." + t + " GROUP BY load_batch ORDER BY c DESC")) {
                    while (rs.next()) {
                        System.out.println("     " + rs.getString(1) + " = " + rs.getLong(2));
                    }
                }
            } catch (Exception e) {
                System.out.println("     【查询失败】" + one(e));
            }

            try (Connection c = DriverManager.getConnection(longUrl, user, pwd);
                 Statement st = c.createStatement()) {
                st.setQueryTimeout(300);
                int n = st.executeUpdate("DELETE FROM " + DB + "." + t
                        + " WHERE load_batch LIKE 'e2e_%' OR load_batch LIKE 'slow_%'"
                        + " OR load_batch LIKE 'tx_%' OR load_batch LIKE 'bt_%'"
                        + " OR load_batch LIKE 'st_%' OR load_batch LIKE 'ex_%'"
                        + " OR load_batch LIKE 'etlpath_%' OR load_batch LIKE 'probe_%'"
                        + " OR load_batch LIKE 'smoke_%'");
                if (n > 0) {
                    System.out.println("     >>> 删除测试批 " + n + " 行");
                }
            } catch (Exception e) {
                System.out.println("     【删除失败】" + one(e));
            }
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        return s.replaceAll("\\s+", " ").trim();
    }
}

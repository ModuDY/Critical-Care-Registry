import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 清空两侧全部 STG 表（含正式批次），为全量重抽让路。
 *
 * <p><b>为什么连「正式批次」也删：</b>实测这些批次是早期试跑留下的半批数据——
 * A 院 observe 只有 120 万而源表 1,811 万（6.6%）、measure 145 万 / 981 万（14.8%）、
 * advice 35 万 / 106 万（33.0%）；doc_score 更是用「JOIN 不带上级有效性」的
 * 旧口径写入的（1,040,247 行，含了本该过滤的作废明细）。
 *
 * <p><b>半批数据比空表更危险：</b>下游事实层会以它为分母算出「对账平衡」，
 * 而实际少了一大半患者——等式两边同时变小，差额仍为 0，不留任何痕迹。
 * 所以宁可清空重抽，也不能留着「看起来有数据」。
 *
 * <p>分批删除 + 每批新连接 + 长 socketTimeout：单条 DELETE 删千万行会超过
 * 站点 15 秒的 socketTimeout，上一版就这样一行都没删掉。
 */
public class TruncateStg {

    private static final String DB = "zing_ccr_db_prod";
    private static final int CHUNK = 50000;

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
        wipe(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        System.out.println("=== B 院 ===");
        wipe(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void wipe(String url, String user, String pwd) {
        String longUrl = url.replace("socketTimeout=15000", "socketTimeout=600000");
        for (String t : TABLES) {
            long total = 0;
            while (true) {
                try (Connection c = DriverManager.getConnection(longUrl, user, pwd);
                     Statement st = c.createStatement()) {
                    st.setQueryTimeout(300);
                    int n = st.executeUpdate("DELETE FROM " + DB + "." + t + " LIMIT " + CHUNK);
                    total += n;
                    if (n < CHUNK) {
                        break;
                    }
                } catch (Exception e) {
                    System.out.println("  " + t + " 中断于 " + total + " 行：" + one(e));
                    break;
                }
            }
            long left = count(longUrl, user, pwd, t);
            System.out.println("  " + pad(t) + "删除 " + pad(String.valueOf(total))
                    + " 剩余 " + left);
        }
    }

    private static long count(String url, String user, String pwd, String table) {
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 30) {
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看 STG 表的索引，确认游标分页走的是不是索引。
 *
 * <p>观测装载实测每 2 万行要 50 秒以上（设计时实测是 8 秒）。
 * 两种可能：(a) 并发 LIS 抽取抢 IO；(b) 分页查询没走索引，越往后越慢（O(n²)）。
 * 后者是结构性问题，必须区分开。
 */
public class StgIndexProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void show(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        String[] tables = {"stg_observe_module_item_record", "stg_io_module_item_record",
                "stg_patient_info_lis_item"};
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String t : tables) {
                String sql = mysql
                        ? "SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)"
                        + " FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='" + DB
                        + "' AND TABLE_NAME='" + t + "' GROUP BY INDEX_NAME"
                        : "SELECT INDEX_NAME, LISTAGG(COLUMN_NAME, ',') WITHIN GROUP"
                        + " (ORDER BY COLUMN_POSITION) FROM ALL_IND_COLUMNS"
                        + " WHERE TABLE_OWNER='" + DB.toUpperCase() + "' AND TABLE_NAME='"
                        + t.toUpperCase() + "' GROUP BY INDEX_NAME";
                System.out.println("  -- " + t + " --");
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean any = false;
                    while (rs.next()) {
                        any = true;
                        System.out.println("     " + rs.getString(1) + " (" + rs.getString(2) + ")");
                    }
                    if (!any) {
                        System.out.println("     （无索引信息/表不存在）");
                    }
                } catch (Exception e) {
                    System.out.println("     ERR " + cut(e.getMessage()));
                }
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + cut(e.getMessage()));
        }
    }

    private static String cut(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}

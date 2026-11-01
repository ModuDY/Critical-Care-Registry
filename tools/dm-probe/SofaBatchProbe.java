import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 {@code derived_sofa} 的行数是否被重复批次叠加。
 *
 * <p><b>为什么要专门查：</b>实测该表从 6,623 涨到 13,246，正好是 6,623 的两倍。
 * 若两个批号各写了一遍，那么按 {@code stay_id} 取最新一行时结果是对的，
 * 但任何 {@code COUNT(*)} 或直接 JOIN 都会把同一个停留算两次——
 * 而页面上「SOFA 已算 13,246 例」与「ICU 停留 6,623 例」并列时，
 * 看不出这是重复，只会以为有两个队列。
 */
public class SofaBatchProbe {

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
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*),"
                    + " COUNT(DISTINCT stay_id) FROM " + DB + ".derived_sofa"
                    + " GROUP BY load_batch ORDER BY COUNT(*) DESC")) {
                while (rs.next()) {
                    System.out.printf("  批号 %-24s 行 %,8d  不同停留 %,8d%n",
                            rs.getString(1), rs.getLong(2), rs.getLong(3));
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT stay_id) FROM "
                    + DB + ".derived_sofa")) {
                System.out.println("  全表不同停留: " + (rs.next() ? rs.getLong(1) : -1));
            }
            // 缺项分布：判断数据源是否已生效
            try (ResultSet rs = st.executeQuery("SELECT missing_item_count, COUNT(*)"
                    + " FROM " + DB + ".derived_sofa GROUP BY missing_item_count"
                    + " ORDER BY missing_item_count")) {
                System.out.println("  缺项分布:");
                while (rs.next()) {
                    System.out.printf("     %d 项缺 → %,6d 个停留%n",
                            rs.getInt(1), rs.getLong(2));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

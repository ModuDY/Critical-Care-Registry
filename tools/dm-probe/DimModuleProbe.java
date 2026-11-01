import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：对比两侧 {@code dim_item} 的模块分布，找出字典缺口。
 *
 * <p><b>为什么必须先看这个再跑事实层：</b>事实层用 {@code dim_item} 做白名单，
 * 不在字典里的编码会被判成「非科研白名单」而<b>静默过滤</b>——
 * 对账仍能平衡（过滤数如实计入），但事实表会莫名少掉一大半数据，
 * 而且日志里只有一堆「非白名单 item_code」，看不出根本原因是字典没同步。
 */
public class DimModuleProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            System.out.println("  -- 按模块 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT source_module, COUNT(*) AS n, COUNT(DISTINCT item_code) AS codes"
                            + " FROM " + DB + ".dim_item WHERE del_flag = '0'"
                            + " GROUP BY source_module ORDER BY source_module")) {
                while (rs.next()) {
                    System.out.printf("     %-12s %6d 项（去重编码 %d）%n",
                            rs.getString(1), rs.getLong(2), rs.getLong(3));
                }
            }
            System.out.println("  -- 出入量按方向 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT io_type, COUNT(*) FROM " + DB + ".dim_item"
                            + " WHERE del_flag = '0' AND source_module = 'io'"
                            + " GROUP BY io_type")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     io_type=%-4s %6d 项%n",
                            String.valueOf(rs.getString(1)), rs.getLong(2));
                }
                if (!any) {
                    System.out.println("     （无 io 模块字典）");
                }
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + e.getMessage());
        }
    }
}

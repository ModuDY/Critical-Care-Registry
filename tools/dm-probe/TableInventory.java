import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出两侧库里实际存在的表，用于判断哪些 DDL 还没执行。
 *
 * <p>为什么需要它：脚本写了不等于库里有。本轮就踩到——
 * MySQL 侧 005 有 fact_input/fact_output，DM 侧没有；
 * 而两侧库里这两张表都不存在，说明脚本改了但从未执行。
 * 只看脚本会造成「以为建好了」的判断错误。
 */
public class TableInventory {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        System.out.println("=== A 院 MariaDB ===");
        list("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        System.out.println();
        System.out.println("=== B 院 达梦 ===");
        list("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void list(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        String sql = mysql
                ? "SELECT TABLE_NAME FROM information_schema.TABLES"
                  + " WHERE TABLE_SCHEMA='" + DB + "' ORDER BY TABLE_NAME"
                : "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + DB.toUpperCase()
                  + "' ORDER BY TABLE_NAME";
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            StringBuilder sb = new StringBuilder();
            int n = 0;
            while (rs.next()) {
                n++;
                sb.append(rs.getString(1).toLowerCase()).append(' ');
            }
            System.out.println("  [" + side + "] 共 " + n + " 张表：");
            System.out.println("  " + sb.toString().trim().replace(" ", "\n  "));
        } catch (Exception e) {
            System.out.println("  [" + side + "] 失败：" + e.getMessage());
        }
    }
}

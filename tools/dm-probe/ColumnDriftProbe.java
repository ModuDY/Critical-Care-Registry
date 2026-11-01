import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * 只读：对比两侧 {@code dim_item} 的实际列，找出「脚本已改、库未执行」的漂移。
 *
 * <p><b>为什么这类漂移必须显式检查：</b>DDL 脚本改了但库没跑，
 * 编译期完全看不出问题；症状要等到装载器执行时才出现，
 * 而那时报的往往是「无效的列名」，与「字典没同步」是两件完全不同的事。
 */
public class ColumnDriftProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        cols("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        cols("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void cols(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        String sql = mysql
                ? "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA='" + DB + "' AND TABLE_NAME='dim_item'"
                + " ORDER BY ORDINAL_POSITION"
                : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                + " WHERE OWNER='" + DB.toUpperCase() + "' AND TABLE_NAME='DIM_ITEM'"
                + " ORDER BY COLUMN_ID";
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            StringBuilder sb = new StringBuilder();
            while (rs.next()) {
                sb.append(rs.getString(1)).append('(').append(rs.getString(2)).append(") ");
            }
            System.out.println("  dim_item 列: " + sb);
            System.out.println("  含 io_type: "
                    + (sb.toString().toLowerCase().contains("io_type") ? "是" : "否 ❌"));
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

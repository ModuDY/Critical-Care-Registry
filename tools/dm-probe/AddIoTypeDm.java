import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 给 B 院（DM）补 {@code dim_item.io_type} 列。
 *
 * <p><b>为什么必须补：</b>MySQL 版 004 脚本已含该列，DM 版也有，
 * 但 B 院库是更早版本执行时建的（当时脚本还没这列）。
 * 缺列不会在编译期暴露，而是在 {@code FactInputLoader.readItems()} 报
 * 「无效的列名[io_type]」——与「字典没同步」是完全不同的问题，
 * 却会让人往字典方向排查很久。
 *
 * <p>DM 的 {@code ADD COLUMN} 不支持 {@code AFTER} 定位（与 MySQL 不同），
 * 但列顺序对功能没有影响，故不强行重排。
 */
public class AddIoTypeDm {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        String url = DmEnv.dmUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.execute("ALTER TABLE " + DB + ".dim_item ADD COLUMN io_type CHAR(1) DEFAULT NULL");
            System.out.println("已补 dim_item.io_type");
        } catch (Exception e) {
            System.out.println("补列结果: " + e.getMessage());
        }
        // 复核
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT io_type FROM " + DB + ".dim_item WHERE 1=0")) {
            System.out.println("复核：io_type 列可查 ✔");
        } catch (Exception e) {
            System.out.println("复核失败: " + e.getMessage());
        }
    }
}

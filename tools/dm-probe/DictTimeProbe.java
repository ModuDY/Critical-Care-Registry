import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对「字典加入」与「事实装载」的时间线，判断抽红素为何 0 行。
 *
 * <p>推断是：100010 在 fact_lab 装载时还不在 dim_item 里（字典补入动作发生在之后），
 * 于是那 36,822 行被当作「非白名单」过滤掉了。若成立，
 * 重跑 fact_lab 即可补回——这类问题的特征就是「代码对、数据缺、时间差」。
 */
public class DictTimeProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        String u = DmEnv.dmUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(u, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            System.out.println("-- dim_item(lab) 创建/更新时间 --");
            try (ResultSet rs = st.executeQuery("SELECT item_code, item_name, create_time,"
                    + " update_time FROM " + DB + ".dim_item WHERE source_module='lab'"
                    + " ORDER BY create_time")) {
                while (rs.next()) {
                    System.out.printf("  %-10s %-18s create=%-22s update=%s%n",
                            rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getString(4));
                }
            }

            System.out.println("-- fact_lab 按批号的装载时间 --");
            try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) AS n,"
                    + " MIN(store_time) AS lo, MAX(store_time) AS hi FROM " + DB + ".fact_lab"
                    + " GROUP BY load_batch")) {
                while (rs.next()) {
                    System.out.printf("  %-26s %,8d  %s ~ %s%n", rs.getString(1),
                            rs.getLong(2), rs.getString(3), rs.getString(4));
                }
            }

            System.out.println("-- fact_lab 里 100010 到底有没有 --");
            try (ResultSet rs = st.executeQuery("SELECT lis_item_code, COUNT(*) AS n FROM "
                    + DB + ".fact_lab GROUP BY lis_item_code ORDER BY lis_item_code")) {
                while (rs.next()) {
                    System.out.printf("  %-10s %,8d%n", rs.getString(1), rs.getLong(2));
                }
            }
        }
    }
}

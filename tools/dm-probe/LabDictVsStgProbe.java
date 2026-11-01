import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 {@code dim_item(source_module='lab')} 里有哪些编码，
 * 与 STG 里实际存在的检验编码逐个对照。
 *
 * <p><b>为什么要专门查这个：</b>B 院 {@code fact_lab} 里 100010（总胆红素）
 * 是 <b>0 行</b>，而 STG 里有 231,682 行、另外两个编码都正常入仓约 8%。
 * 同一套白名单过滤规则下，一个编码全空而另两个有数据，只可能是
 * 「这个编码不在 dim_item 里」——即字典缺项，不是白名单过滤。
 *
 * <p>字典缺项会让对账<b>看起来完全正常</b>（源 231,682 = 入仓 0 + 过滤 231,682），
 * 但 SOFA 肝项与 KDIGO 会永远缺一项，而人不会去看「过滤原因里少了一个编码」。
 */
public class LabDictVsStgProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("  -- dim_item(lab) 全部条目 --");
            try (ResultSet rs = st.executeQuery("SELECT item_code, item_name, del_flag,"
                    + " status FROM " + DB + ".dim_item WHERE source_module = 'lab'"
                    + " ORDER BY item_code")) {
                while (rs.next()) {
                    System.out.printf("     %-10s %-24s del=%s status=%s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
                }
            }

            System.out.println("  -- STG 有但 dim_item 里没有的编码 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT s.lis_item_code, COUNT(*) AS n FROM " + DB
                            + ".stg_patient_info_lis_item s"
                            + " LEFT JOIN " + DB + ".dim_item d"
                            + " ON d.source_module = 'lab' AND d.item_code = s.lis_item_code"
                            + " WHERE d.item_code IS NULL"
                            + " GROUP BY s.lis_item_code ORDER BY COUNT(*) DESC")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     %-10s %,10d 行 ← 会被判「非白名单」整片过滤%n",
                            rs.getString(1), rs.getLong(2));
                }
                if (!any) {
                    System.out.println("     （无，字典完整）");
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

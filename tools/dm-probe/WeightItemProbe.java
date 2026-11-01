import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：确认体重观测项在 {@code fact_observation} 里的真实编码。
 *
 * <p><b>为什么要查：</b>KDIGO 的尿量分期要按 ml/kg/h 折算，必须有体重。
 * 实测 2,739 个停留报 {@code weight_for_urine} 缺项，即
 * {@code dim_item.item_code = 'weight'} 一条都匹配不到——
 * 说明体重项的真实编码不是 {@code weight}，而是别的（可能是中文名或带前缀）。
 *
 * <p>体重项一定在观测字典里：方案 §13 明确「实际体重实测 6,561/6,622 有值」，
 * 那是从源 {@code patient_observe_module_item_record} 统计出来的。
 */
public class WeightItemProbe {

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
            st.setQueryTimeout(300);
            System.out.println("  -- dim_item(observe) 里名称含「体重」的项目 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT item_code, item_name, item_unit FROM " + DB + ".dim_item"
                            + " WHERE del_flag='0' AND (item_name LIKE '%体重%'"
                            + " OR item_code LIKE '%weight%')")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     code=%-16s name=%-14s unit=%s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3));
                }
                if (!any) {
                    System.out.println("     （无匹配）");
                }
            }
            System.out.println("  -- fact_observation 里这些编码的行数 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, COUNT(*) FROM " + DB
                            + ".fact_observation f JOIN " + DB + ".dim_item i ON i.id = f.item_id"
                            + " WHERE i.item_name LIKE '%体重%' OR i.item_code LIKE '%weight%'"
                            + " GROUP BY i.item_code, i.item_name ORDER BY COUNT(*) DESC")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     %-16s %-14s %,10d 行%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3));
                }
                if (!any) {
                    System.out.println("     （无数据）");
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

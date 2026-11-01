import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 LIS 三个取数编码是否都在 {@code dim_item(source_module='lab')} 里。
 *
 * <p><b>为什么必须查这个：</b>fact_lab 装载时如实报出
 * 「非 lab 字典白名单：502330（A 院 4,941 行）/ 100010（B 院 36,822 行）」。
 * 总胆红素是 SOFA 肝项与 KDIGO 的必需指标，若它整片被过滤，
 * 派生层的这两项就永远是缺项，而症状只是「缺项数多」——
 * 从报表上看像是「数据本来就少」，实际是字典没同步。
 */
public class LabDictProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        check("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true,
                new String[]{"502227", "502330", "502338"});
        check("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false,
                new String[]{"200050", "100010", "100210"});
    }

    private static void check(String side, String url, String user, String pwd,
                              boolean mysql, String[] codes) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            System.out.println("  -- dim_item(lab) 全部条目 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT item_code, item_name FROM " + DB + ".dim_item"
                            + " WHERE source_module = 'lab' AND del_flag = '0'"
                            + " ORDER BY item_code")) {
                while (rs.next()) {
                    System.out.printf("     %-10s %s%n", rs.getString(1), rs.getString(2));
                }
            }
            System.out.println("  -- 三个取数编码是否在字典里 --");
            for (String code : codes) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM " + DB + ".dim_item"
                                + " WHERE source_module = 'lab' AND item_code = '" + code + "'")) {
                    long n = rs.next() ? rs.getLong(1) : 0;
                    System.out.printf("     %s → %s%n", code, n > 0 ? "在 ✔" : "缺失 ❌");
                }
            }
            System.out.println("  -- 源库 config_lis_item 里这三个编码的名称 --");
            String sql = mysql
                    ? "SELECT lis_item_code, lis_item_name FROM zing_icu_db_prod.config_lis_item"
                    + " WHERE lis_item_code IN ('" + String.join("','", codes) + "')"
                    : "SELECT CODE, NAME FROM (SELECT ITEM_CODE AS CODE, ITEM_NAME AS NAME"
                    + " FROM zing_icu_db_prod.config_lis_item) WHERE CODE IN ('"
                    + String.join("','", codes) + "')";
            try (ResultSet rs = st.executeQuery(sql)) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     %-10s %s%n", rs.getString(1), rs.getString(2));
                }
                if (!any) {
                    System.out.println("     （源库无此编码，或表名/列名不同）");
                }
            } catch (Exception e) {
                System.out.println("     查询失败: " + cut(e.getMessage()));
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
        return m.length() > 140 ? m.substring(0, 140) : m;
    }
}

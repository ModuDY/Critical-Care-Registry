import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对源 {@code config_lis_item}（lab 字典的来源）是否含三个取数编码。
 *
 * <p><b>这是本次发现的关键缺口：</b>LIS 抽取按 {@code lis_item_code} 白名单取数，
 * 拿到了血小板/总胆红素/肌酐三项；但 {@code fact_lab} 装数时用的是
 * {@code dim_item(source_module='lab')} 做白名单，而该字典来自
 * {@code config_lis_item}——它<b>只有血小板一项</b>。
 *
 * <p>后果：总胆红素与肌酐虽然抽进了 STG，却会在 fact_lab 装载时被判
 * 「非 lab 字典白名单」整片过滤。对账仍然平衡（过滤数如实计入），
 * 但 SOFA 肝项与 KDIGO 分期永远缺项，而报表上只显示「缺项较多」。
 */
public class ConfigLisItemProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        check("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(),
                new String[]{"502227", "502330", "502338"});
        check("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(),
                new String[]{"200050", "100010", "100210"});
    }

    private static void check(String side, String url, String user, String pwd, String[] codes) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " config_lis_item ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM zing_icu_db_prod.config_lis_item")) {
                System.out.println("  字典总行数: " + (rs.next() ? rs.getLong(1) : -1));
            }
            System.out.println("  -- 三个取数编码在字典里的状态 --");
            for (String code : codes) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT item_name, del_flag FROM zing_icu_db_prod.config_lis_item"
                                + " WHERE item_code = '" + code + "'")) {
                    if (rs.next()) {
                        System.out.printf("     %-10s 在字典里，名称=%-24s del_flag=%s%n",
                                code, rs.getString(1), rs.getString(2));
                    } else {
                        System.out.printf("     %-10s ❌ 不在字典里%n", code);
                    }
                }
            }
            System.out.println("  -- 字典全部条目（按编码） --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT item_code, item_name, del_flag FROM zing_icu_db_prod.config_lis_item"
                            + " ORDER BY item_code")) {
                while (rs.next()) {
                    System.out.printf("     %-10s %-26s del=%s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + cut(e.getMessage()));
        }
    }

    private static String cut(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}

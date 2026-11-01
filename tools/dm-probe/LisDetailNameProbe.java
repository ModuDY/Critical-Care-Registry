import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：从源 LIS 明细表里按编码查真实名称，并在全表里搜「胆红素 / 肌酐」。
 *
 * <p><b>为什么绕到明细表：</b>{@code config_lis_item} 只有血小板一项，
 * 胆红素与肌酐不在配置字典里——但源明细表确实有它们的数据
 * （A 院 502330 已抽到 25.5 万行）。也就是说配置字典不完整，
 * 名称只能从明细表里取。
 *
 * <p>本探针给出两件事：
 * <ol>
 *   <li>已知编码 502330/502338（A）与 100010/100210（B）在明细表里的真实名称；</li>
 *   <li>明细表里含「胆红素」「肌酐」的全部编码及行数——用于确认该用哪个编码取数。</li>
 * </ol>
 */
public class LisDetailNameProbe {

    private static final String SRC = "zing_icu_db_prod.patient_info_lis_item";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        run("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true,
                new String[]{"502227", "502330", "502338"});
        run("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false,
                new String[]{"200050", "100010", "100210"});
    }

    private static void run(String side, String url, String user, String pwd,
                            boolean mysql, String[] codes) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("  -- 已知编码的真实名称 --");
            for (String code : codes) {
                String sql = "SELECT item_name, COUNT(*) FROM (SELECT item_name FROM " + SRC
                        + " WHERE lis_item_code = '" + code + "'"
                        + (mysql ? " LIMIT 20000" : " AND ROWNUM <= 20000")
                        + ") t GROUP BY item_name";
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean any = false;
                    while (rs.next()) {
                        any = true;
                        System.out.printf("     %-10s %-24s 样本 %,d 行%n",
                                code, rs.getString(1), rs.getLong(2));
                    }
                    if (!any) {
                        System.out.printf("     %-10s （明细表无此编码）%n", code);
                    }
                } catch (Exception e) {
                    System.out.printf("     %-10s 查询失败: %s%n", code, cut(e.getMessage()));
                }
            }

            System.out.println("  -- 明细表里名称含「胆红素」/「肌酐」的编码 --");
            for (String kw : new String[]{"胆红素", "肌酐"}) {
                String sql = "SELECT lis_item_code, item_name, COUNT(*) FROM (SELECT lis_item_code,"
                        + " item_name FROM " + SRC + " WHERE item_name LIKE '%" + kw + "%'"
                        + (mysql ? " LIMIT 200000" : " AND ROWNUM <= 200000")
                        + ") t GROUP BY lis_item_code, item_name ORDER BY COUNT(*) DESC";
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean any = false;
                    while (rs.next()) {
                        any = true;
                        System.out.printf("     「%s」 %-12s %-28s %,d 行%n",
                                kw, rs.getString(1), rs.getString(2), rs.getLong(3));
                    }
                    if (!any) {
                        System.out.printf("     「%s」（无匹配）%n", kw);
                    }
                } catch (Exception e) {
                    System.out.printf("     「%s」查询失败: %s%n", kw, cut(e.getMessage()));
                }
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

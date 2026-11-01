import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：从源 LIS 明细表按编码查真实名称，并在全表搜「胆红素 / 肌酐」。
 *
 * <p>列名先探测再查：各院/各版本列名不同，凭印象写会一路报「未知列」。
 */
public class LisDetailNameProbe2 {

    private static final String SRC = "zing_icu_db_prod.patient_info_lis_item";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        unknown("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        run("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true,
                new String[]{"502227", "502330", "502338"});
        unknown("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
        run("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false,
                new String[]{"200050", "100010", "100210"});
    }

    /** 先看真实列名，后续查询都用它 */
    private static String nameCol = "lis_item_name";

    private static void unknown(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + SRC + (mysql ? " LIMIT 0"
                     : " WHERE 1=0"))) {
            var md = rs.getMetaData();
            StringBuilder sb = new StringBuilder("  " + side + " 列: ");
            for (int i = 1; i <= md.getColumnCount(); i++) {
                sb.append(md.getColumnName(i)).append(' ');
            }
            System.out.println(sb);
        } catch (Exception e) {
            System.out.println("  " + side + " 取列失败: " + cut(e.getMessage()));
        }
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
                String sql = "SELECT " + nameCol + ", COUNT(*) FROM (SELECT " + nameCol
                        + " FROM " + SRC + " WHERE lis_item_code = '" + code + "'"
                        + (mysql ? " LIMIT 20000" : " AND ROWNUM <= 20000")
                        + ") t GROUP BY " + nameCol;
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean any = false;
                    while (rs.next()) {
                        any = true;
                        System.out.printf("     %-10s %-26s 样本 %,d 行%n",
                                code, rs.getString(1), rs.getLong(2));
                    }
                    if (!any) {
                        System.out.printf("     %-10s （明细表无此编码）%n", code);
                    }
                } catch (Exception e) {
                    System.out.printf("     %-10s 失败: %s%n", code, cut(e.getMessage()));
                }
            }

            System.out.println("  -- 名称含「胆红素」/「肌酐」的编码 --");
            for (String kw : new String[]{"胆红素", "肌酐"}) {
                String sql = "SELECT lis_item_code, " + nameCol + ", COUNT(*) FROM (SELECT"
                        + " lis_item_code, " + nameCol + " FROM " + SRC + " WHERE " + nameCol
                        + " LIKE '%" + kw + "%'"
                        + (mysql ? " LIMIT 300000" : " AND ROWNUM <= 300000")
                        + ") t GROUP BY lis_item_code, " + nameCol + " ORDER BY COUNT(*) DESC";
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean any = false;
                    while (rs.next()) {
                        any = true;
                        System.out.printf("     「%s」 %-12s %-26s %,d 行%n",
                                kw, rs.getString(1), rs.getString(2), rs.getLong(3));
                    }
                    if (!any) {
                        System.out.printf("     「%s」（无匹配）%n", kw);
                    }
                } catch (Exception e) {
                    System.out.printf("     「%s」失败: %s%n", kw, cut(e.getMessage()));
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

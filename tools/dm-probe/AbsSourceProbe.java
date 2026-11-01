import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查两院血气源表在取数窗口内的真实行数，判断「源=0」是真没数据还是查询条件错。
 *
 * <p>B 院补抽血气时得到 {@code 源=0 入仓=0}，对账「通过」。
 * 这种「0 = 0 通过」是最危险的一类绿灯：等式成立、没有报错、
 * 事实层却永久为空。必须先分清两种情况：
 * <ol>
 *   <li>该院血气登记时间不在取数窗口（2024-10 起）——那是配置问题，要放宽窗口；</li>
 *   <li>窗口内有数据但 scope 条件写错（列名/单位不同）——那是代码缺陷。</li>
 * </ol>
 */
public class AbsSourceProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        run("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        run("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void run(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            // 1) 明细表总行数
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM zing_icu_db_prod.patient_abs_record_item")) {
                System.out.println("  patient_abs_record_item 总行数: "
                        + (rs.next() ? rs.getLong(1) : -1));
            } catch (Exception e) {
                System.out.println("  明细表查询失败: " + cut(e.getMessage()));
            }
            // 2) 上级单的时间跨度
            String timeCol = "sample_time";
            try (ResultSet rs = st.executeQuery(
                    "SELECT MIN(" + timeCol + "), MAX(" + timeCol + "), COUNT(*) FROM"
                            + " zing_icu_db_prod.patient_abs_record")) {
                if (rs.next()) {
                    System.out.println("  patient_abs_record " + timeCol + " 范围: "
                            + rs.getString(1) + " ~ " + rs.getString(2)
                            + "  行数=" + rs.getLong(3));
                }
            } catch (Exception e) {
                System.out.println("  上级单 " + timeCol + " 查询失败: " + cut(e.getMessage()));
                // 换列名再试
                for (String alt : new String[]{"check_time", "report_time", "record_time",
                        "simple_time", "create_time"}) {
                    try (ResultSet rs = st.executeQuery(
                            "SELECT MIN(" + alt + "), MAX(" + alt + "), COUNT(*) FROM"
                                    + " zing_icu_db_prod.patient_abs_record")) {
                        if (rs.next()) {
                            System.out.println("  改用 " + alt + " 范围: " + rs.getString(1)
                                    + " ~ " + rs.getString(2) + "  行数=" + rs.getLong(3));
                            break;
                        }
                    } catch (Exception ignored) {
                        // 列名不对就继续试下一个
                    }
                }
            }
            // 3) 三项编码在该院血气源里的行数
            System.out.println("  -- 三项编码在血气源里的行数 --");
            String[] codes = mysql
                    ? new String[]{"502842", "11010272", "505845"}
                    : new String[]{"502842", "11010272", "505845"};
            for (String code : codes) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM zing_icu_db_prod.patient_abs_record_item"
                                + " WHERE item_code = '" + code + "'")) {
                    System.out.printf("     %-10s %,d 行%n", code, rs.next() ? rs.getLong(1) : -1);
                } catch (Exception e) {
                    System.out.printf("     %-10s 查询失败: %s%n", code, cut(e.getMessage()));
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
        return m.length() > 150 ? m.substring(0, 150) : m;
    }
}

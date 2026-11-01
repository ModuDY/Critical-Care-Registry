import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：按<b>中文名称</b>在两院 LIS 字典里找「总胆红素」与「肌酐」的真实编码。
 *
 * <p><b>为什么要按名称找：</b>取数白名单里写的 502330/502338（A 院）与
 * 100010/100210（B 院）来自早期实测，但字典同步后这两个编码并不在
 * {@code dim_item(lab)} 里，源字典里也查不到。可能是编码记错、
 * 或该院用的是别的编码/名称写法。按名称反查能直接给出正确答案，
 * 比继续猜编码可靠。
 *
 * <p>同时列出全部包含关键词的字典项，供人工确认。
 */
public class LisNameProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        find("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        find("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void find(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        String[] keywords = {"胆红素", "肌酐", "血小板", "乳酸", "氧分压"};
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String kw : keywords) {
                System.out.println("  -- 含「" + kw + "」的 LIS 字典项 --");
                String sql = "SELECT * FROM zing_icu_db_prod.config_lis_item"
                        + " WHERE 1=0";
                // 先看列名再拼查询，避免凭印象写列名
                try (ResultSet rs = st.executeQuery(mysql
                        ? "SELECT * FROM zing_icu_db_prod.config_lis_item LIMIT 0"
                        : "SELECT * FROM zing_icu_db_prod.config_lis_item WHERE 1=0")) {
                    var md = rs.getMetaData();
                    StringBuilder cols = new StringBuilder();
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        cols.append(md.getColumnName(i)).append(", ");
                    }
                    System.out.println("     列: " + cols);
                } catch (Exception e) {
                    System.out.println("     取列失败: " + cut(e.getMessage()));
                }
                break;  // 列名看一次就够
            }

            // 用 LIKE 在整表里找含关键词的行（按常见列名动态判断）
            System.out.println("  -- 按名称模糊匹配 --");
            for (String kw : keywords) {
                String sql = "SELECT * FROM zing_icu_db_prod.config_lis_item";
                try (ResultSet rs = st.executeQuery(sql)) {
                    var md = rs.getMetaData();
                    int codeCol = -1;
                    int nameCol = -1;
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        String n = md.getColumnName(i).toLowerCase();
                        if (codeCol < 0 && n.contains("code")) {
                            codeCol = i;
                        }
                        if (nameCol < 0 && n.contains("name")) {
                            nameCol = i;
                        }
                    }
                    if (codeCol < 0 || nameCol < 0) {
                        System.out.println("     （未识别出 编码/名称 列）");
                        return;
                    }
                    int hits = 0;
                    while (rs.next()) {
                        String name = rs.getString(nameCol);
                        if (name != null && name.contains(kw)) {
                            System.out.printf("     %-12s %s%n", rs.getString(codeCol), name);
                            if (++hits >= 8) {
                                break;
                            }
                        }
                    }
                    if (hits == 0) {
                        System.out.println("     （无匹配）");
                    }
                } catch (Exception e) {
                    System.out.println("     查询失败: " + cut(e.getMessage()));
                    break;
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

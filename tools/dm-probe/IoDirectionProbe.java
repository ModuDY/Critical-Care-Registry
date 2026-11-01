import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对尿素-related 关键项目在 {@code dim_item} 里的方向与事实分布。
 *
 * <p><b>为什么关心这个：</b>KDIGO 尿量标准要用「尿量」，而尿量在源侧是
 * {@code ii_nl}。它在入量装载里被报成「非入量白名单」（316,276 行），
 * 说明它的 {@code io_type} 不是 'i'。若它也不是 'o'，
 * 那尿量根本没进任何一张事实表 —— KDIGO 的尿量标准就永远算不出来。
 */
public class IoDirectionProbe {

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
            System.out.println("  -- 尿量相关项目在 dim_item 的方向 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT item_code, item_name, io_type, id FROM " + DB + ".dim_item"
                            + " WHERE source_module='io' AND (item_code='ii_nl'"
                            + " OR item_name LIKE '%尿%') ORDER BY item_code")) {
                while (rs.next()) {
                    System.out.printf("     %-14s %-20s io_type=%-4s id=%d%n",
                            rs.getString(1), rs.getString(2),
                            String.valueOf(rs.getString(3)), rs.getLong(4));
                }
            }
            System.out.println("  -- fact_output 里尿量的行数 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM " + DB + ".fact_output f JOIN " + DB + ".dim_item i"
                            + " ON i.id = f.item_id WHERE i.item_code = 'ii_nl'")) {
                System.out.println("     ii_nl 在 fact_output 里 = " + (rs.next() ? rs.getLong(1) : -1));
            } catch (Exception e) {
                System.out.println("     查询失败: " + cut(e.getMessage()));
            }
            // 肌酐在 fact_lab 的分布（KDIGO 主指标）
            System.out.println("  -- fact_lab 里肌酐的分布 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, COUNT(*), MIN(f.value_num), MAX(f.value_num)"
                            + " FROM " + DB + ".fact_lab f JOIN " + DB + ".dim_item i"
                            + " ON i.id = f.item_id WHERE i.item_name LIKE '%肌酐%'"
                            + " GROUP BY i.item_code, i.item_name")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     %-10s %-16s %,8d 行  %,10.2f ~ %,10.2f%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3),
                            rs.getDouble(4), rs.getDouble(5));
                }
                if (!any) {
                    System.out.println("     （无肌酐数据）");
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

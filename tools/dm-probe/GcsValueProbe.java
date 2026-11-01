import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 GCS 在 {@code fact_score} 里的实际形态，定位为何 APACHE II 取不到。
 *
 * <p><b>现象：</b>{@code derived_apache2.gcs_value} 全为 NULL（B 院 3,675 全部缺），
 * 而 {@code fact_score} 里确实有 {@code Z_ICU_GCS} 的记录。
 * 可能原因：score_code 大小写/前缀不符、score_value 为 NULL、
 * 或时点不在 24 小时窗口内（本实现按 stay_id 归并，不看时点，故排除第三种）。
 */
public class GcsValueProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void show(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            System.out.println("  -- fact_score 里所有 score_code 及行数 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT score_code, COUNT(*) AS n FROM " + DB + ".fact_score"
                            + " GROUP BY score_code ORDER BY COUNT(*) DESC LIMIT 15")) {
                while (rs.next()) {
                    System.out.printf("     %-24s %,8d%n", rs.getString(1), rs.getLong(2));
                }
            }
            System.out.println("  -- GCS 记录的取值样例 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT score_text, score_value, parse_status, COUNT(*) AS n"
                            + " FROM " + DB + ".fact_score WHERE score_code = 'Z_ICU_GCS'"
                            + " GROUP BY score_text, score_value, parse_status"
                            + " ORDER BY COUNT(*) DESC LIMIT 10")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     text=%-12s value=%-10s status=%-16s %,8d%n",
                            String.valueOf(rs.getString(1)), String.valueOf(rs.getObject(2)),
                            String.valueOf(rs.getString(3)), rs.getLong(4));
                }
                if (!any) {
                    System.out.println("     （无 Z_ICU_GCS 记录）");
                }
            }
            System.out.println("  -- GCS 记录覆盖多少个 stay --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(DISTINCT stay_id) FROM " + DB + ".fact_score"
                            + " WHERE score_code = 'Z_ICU_GCS'")) {
                System.out.println("     " + (rs.next() ? rs.getLong(1) : -1));
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

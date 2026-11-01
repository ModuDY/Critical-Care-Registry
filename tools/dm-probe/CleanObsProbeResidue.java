import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 清理 {@code fact_observation} 里的探针残留批次。
 *
 * <p><b>为什么要清：</b>实测发现 {@code probe-cadence@r1..r6} 六批各 2 万行共 12 万行
 * 混在正式数据里。这些是写入节奏探针留下的，不属于任何真实停留，
 * 会让「观测总行数」虚高、也会污染 APACHE II 的体征取值。
 *
 * <p>只删明确以 {@code probe-} 开头的批号，不碰 {@code full-} / 生产批次。
 */
public class CleanObsProbeResidue {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        clean("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        clean("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void clean(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) AS n FROM "
                    + DB + ".fact_observation WHERE load_batch LIKE 'probe-%'"
                    + " GROUP BY load_batch ORDER BY load_batch")) {
                while (rs.next()) {
                    System.out.printf("   残留 %-24s %,d 行%n",
                            rs.getString(1), rs.getLong(2));
                }
            }
            int n = st.executeUpdate("DELETE FROM " + DB
                    + ".fact_observation WHERE load_batch LIKE 'probe-%'");
            System.out.println("  已删除 " + n + " 行");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM " + DB + ".fact_observation")) {
                rs.next();
                System.out.println("  清理后 fact_observation = " + rs.getLong(1));
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

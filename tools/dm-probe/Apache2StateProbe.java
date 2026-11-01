import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看 APACHE II 每一项的实际填充率，定位「为什么缺项这么多」。
 *
 * <p><b>只看缺项总数是不够的。</b>「缺 8 项」既可能是「5 项本来没数据源」，
 * 也可能是「有数据源的项因为编码不匹配而全空」——后者是可修的缺陷。
 * 必须逐列看非空数，才能分清「客观缺数据」与「取数写错了」。
 */
public class Apache2StateProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " derived_apache2 ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            // 逐列统计非空数
            String[] cols = {"temp_value", "map_value", "hr_value", "rr_value", "pao2_value",
                    "ph_value", "sodium_value", "potassium_value", "creatinine_value",
                    "hematocrit_value", "wbc_value", "gcs_value", "age_score",
                    "chronic_score", "total_score"};
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS n");
            for (String col : cols) {
                sql.append(", SUM(CASE WHEN ").append(col)
                        .append(" IS NOT NULL THEN 1 ELSE 0 END) AS ").append(col);
            }
            sql.append(" FROM ").append(DB).append(".derived_apache2");
            try (ResultSet rs = st.executeQuery(sql.toString())) {
                if (rs.next()) {
                    long n = rs.getLong("n");
                    System.out.println("  总行数 " + n);
                    for (String col : cols) {
                        long filled = rs.getLong(col);
                        System.out.printf("     %-20s 有值 %,7d（%5.1f%%）%n",
                                col, filled, n == 0 ? 0 : filled * 100.0 / n);
                    }
                }
            }
            System.out.println("  -- 总分分布 --");
            try (ResultSet rs = st.executeQuery("SELECT total_score, COUNT(*) FROM "
                    + DB + ".derived_apache2 GROUP BY total_score ORDER BY total_score")) {
                while (rs.next()) {
                    System.out.printf("     total=%s → %,6d%n",
                            String.valueOf(rs.getObject(1)), rs.getLong(2));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

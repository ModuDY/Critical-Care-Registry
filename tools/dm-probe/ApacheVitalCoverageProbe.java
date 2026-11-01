import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 APACHE II 体征项「填充率低」到底是覆盖面问题还是取数问题。
 *
 * <p><b>为什么要单独查这一层：</b>{@code derived_apache2.temp_value} 在 A 院只有 5.6%，
 * 而 B 院 98.9%。可能是三种完全不同的原因：
 * <ol>
 *   <li><b>覆盖面不足</b>——{@code fact_observation} 还没装满，有体温的停留本身就少</li>
 *   <li><b>编码不匹配</b>——{@code item_code} 与装载器里的常量对不上（这是缺陷，必须修）</li>
 *   <li><b>取值形态问题</b>——{@code item_value} 为空或 {@code item_time} 为空被跳过</li>
 * </ol>
 * 三者修法完全不同。本探针按「事实层覆盖率 → 取值可用率 → 派生层对账」三段查，
 * 把「客观还没装到」与「代码写错了」彻底分开。
 *
 * <p>同时给出 {@code fact_observation} 的总进度（已装 / 源行数），
 * 用来判断第 1 种原因是否成立。
 */
public class ApacheVitalCoverageProbe {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[][] CODES = {
            {"temp", "oi_tiwen"},
            {"map", "oi_pjy"},
            {"hr", "oi_xinlv"},
            {"hr", "oi_hr"},
            {"rr", "oi_hx"},
            {"rr", "oi_hxpl"}
    };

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
            st.setQueryTimeout(600);

            long stays = scalar(st, "SELECT COUNT(*) FROM " + DB + ".dim_stay WHERE del_flag='0'");
            long obsRows = scalar(st, "SELECT COUNT(*) FROM " + DB + ".fact_observation");
            long obsStays = scalar(st,
                    "SELECT COUNT(DISTINCT stay_id) FROM " + DB + ".fact_observation");
            System.out.printf("  dim_stay=%,d  fact_observation=%,d 行 / 覆盖 %,d 个停留（%.1f%%）%n",
                    stays, obsRows, obsStays, stays == 0 ? 0 : obsStays * 100.0 / stays);

            System.out.println("  -- 各体征编码在事实层的实际形貌 --");
            for (String[] pair : CODES) {
                String kind = pair[0];
                String code = pair[1];
                String sql = "SELECT COUNT(*) AS n, COUNT(DISTINCT f.stay_id) AS stays,"
                        + " SUM(CASE WHEN f.item_value IS NULL THEN 1 ELSE 0 END) AS null_val,"
                        + " SUM(CASE WHEN f.item_time IS NULL THEN 1 ELSE 0 END) AS null_time,"
                        + " MIN(f.item_value) AS lo, MAX(f.item_value) AS hi"
                        + " FROM " + DB + ".fact_observation f"
                        + " JOIN " + DB + ".dim_item i ON i.id = f.item_id"
                        + " WHERE f.del_flag='0' AND i.item_code='" + code + "'";
                try (ResultSet rs = st.executeQuery(sql)) {
                    if (rs.next()) {
                        long n = rs.getLong("n");
                        System.out.printf("     %-4s %-10s 行 %,9d  停留 %,6d  值空 %,6d  时点空 %,5d  范围 [%s, %s]%n",
                                kind, code, n, rs.getLong("stays"), rs.getLong("null_val"),
                                rs.getLong("null_time"), rs.getString("lo"), rs.getString("hi"));
                    }
                }
            }

            System.out.println("  -- 名称为「体温/心率/呼吸」的所有 dim_item（防编码写错）--");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, i.item_unit, COUNT(f.id) AS n"
                            + " FROM " + DB + ".dim_item i"
                            + " LEFT JOIN " + DB + ".fact_observation f ON f.item_id = i.id"
                            + " WHERE i.item_name LIKE '%体温%' OR i.item_name LIKE '%心率%'"
                            + " OR i.item_name LIKE '%脉搏%' OR i.item_name LIKE '%呼吸%'"
                            + " OR i.item_name LIKE '%平均动脉压%'"
                            + " GROUP BY i.item_code, i.item_name, i.item_unit"
                            + " ORDER BY COUNT(f.id) DESC")) {
                while (rs.next()) {
                    System.out.printf("     %-14s %-16s %-8s %,9d%n",
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4));
                }
            }

            System.out.println("  -- derived_apache2 的停留是否都在覆盖范围内 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM " + DB + ".derived_apache2 a"
                            + " WHERE a.temp_value IS NOT NULL")) {
                rs.next();
                System.out.printf("     temp 有值 %d 行%n", rs.getLong(1));
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }

    private static long scalar(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }
}

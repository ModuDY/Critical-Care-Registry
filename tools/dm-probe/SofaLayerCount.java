import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/** 只读：missing_item_count 的精确分层（最终引用数字）。 */
public class SofaLayerCount {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("sofa-layer-count.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            section(out, "1. missing_item_count 分层（分母 6,623）");
            q(out, st, "SELECT missing_item_count AS miss, COUNT(*) AS stays,"
                    + " ROUND(COUNT(*)*100.0/6623, 2) AS pct,"
                    + " ROUND(SUM(sofa_total)/COUNT(*), 2) AS avg_total"
                    + " FROM " + DB + ".derived_sofa GROUP BY missing_item_count"
                    + " ORDER BY missing_item_count");

            section(out, "2. 缺项<=1 的 145 例：详细项构成");
            q(out, st, "SELECT missing_item_codes,"
                    + " SUM(resp_score IS NOT NULL) AS resp, SUM(coag_score IS NOT NULL) AS coag,"
                    + " SUM(liver_score IS NOT NULL) AS liver, SUM(cardio_score IS NOT NULL) AS cardio,"
                    + " SUM(cns_score IS NOT NULL) AS cns, SUM(renal_score IS NOT NULL) AS renal,"
                    + " COUNT(*) AS cnt FROM " + DB + ".derived_sofa"
                    + " WHERE missing_item_count<=1 GROUP BY missing_item_codes");

            section(out, "3. 三项时间窗交集：cardio 有值 ∩ liver 有值");
            q(out, st, "SELECT SUM(CASE WHEN cardio_score IS NOT NULL AND liver_score IS NOT NULL"
                    + " AND coag_score IS NOT NULL THEN 1 ELSE 0 END) AS all_three,"
                    + " SUM(CASE WHEN cardio_score IS NOT NULL AND liver_score IS NOT NULL THEN 1 ELSE 0 END) AS cardio_liver,"
                    + " COUNT(*) AS total FROM " + DB + ".derived_sofa");

            section(out, "4. 若无 coag 这一项的缺失，五项的完整度分布（假设 coag 也算齐）");
            q(out, st, "SELECT SUM(CASE WHEN resp_score IS NOT NULL AND liver_score IS NOT NULL"
                    + " AND cardio_score IS NOT NULL AND cns_score IS NOT NULL"
                    + " AND renal_score IS NOT NULL THEN 1 ELSE 0 END) AS five_ok,"
                    + " SUM(CASE WHEN resp_score IS NOT NULL AND cns_score IS NOT NULL"
                    + " AND renal_score IS NOT NULL THEN 1 ELSE 0 END) AS three_core,"
                    + " COUNT(*) AS total FROM " + DB + ".derived_sofa");
        }
        System.out.println("done -> sofa-layer-count.txt");
    }

    private static void section(PrintWriter out, String s) {
        out.println("\n########## " + s);
    }

    private static void q(PrintWriter out, Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            var md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder head = new StringBuilder("  ");
            for (int i = 1; i <= n; i++) {
                head.append(String.format("%-20s", md.getColumnLabel(i)));
            }
            out.println(head);
            int rowCount = 0;
            while (rs.next()) {
                StringBuilder line = new StringBuilder("  ");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    line.append(String.format("%-20s", v == null ? "<null>" : v));
                }
                out.println(line);
                if (++rowCount > 60) { out.println("  ..."); break; }
            }
        } catch (Exception e) {
            out.println("  FAILED: " + e.getMessage());
        }
    }
}

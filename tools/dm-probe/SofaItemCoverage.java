import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/** 只读：SOFA 各子项在全库非空率核查（判定 >=5/6 口径的真实含义）。 */
public class SofaItemCoverage {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("sofa-item-coverage.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            section(out, "1. 全库 6623 例：六个子项非空计数");
            q(out, st, "SELECT COUNT(*) AS rows_,"
                    + " SUM(resp_score IS NOT NULL) AS resp,"
                    + " SUM(coag_score IS NOT NULL) AS coag,"
                    + " SUM(liver_score IS NOT NULL) AS liver,"
                    + " SUM(cardio_score IS NOT NULL) AS cardio,"
                    + " SUM(cns_score IS NOT NULL) AS cns,"
                    + " SUM(renal_score IS NOT NULL) AS renal"
                    + " FROM " + DB + ".derived_sofa");

            section(out, "2. missing_item_codes 实际取值与分布（缺项组合真相）");
            q(out, st, "SELECT missing_item_codes, missing_item_count, COUNT(*) AS n"
                    + " FROM " + DB + ".derived_sofa GROUP BY missing_item_codes, missing_item_count"
                    + " ORDER BY n DESC LIMIT 20");

            section(out, "3. 完整例(n=145) 的 missing_item_codes（缺的到底是哪一项）");
            q(out, st, "SELECT missing_item_codes, missing_item_count, COUNT(*) AS n"
                    + " FROM " + DB + ".derived_sofa WHERE missing_item_count <= 1"
                    + " GROUP BY missing_item_codes, missing_item_count ORDER BY n DESC");

            section(out, "4. coag 缺失的原始数据面貌（coag_data 列）");
            q(out, st, "SELECT COUNT(*) AS n,"
                    + " SUM(coag_data IS NULL) AS data_null,"
                    + " SUM(coag_data IS NOT NULL AND coag_score IS NULL) AS data_but_score_null"
                    + " FROM " + DB + ".derived_sofa WHERE missing_item_count <= 1");
        }
        System.out.println("done -> sofa-item-coverage.txt");
    }

    private static void section(PrintWriter out, String title) {
        out.println();
        out.println("===== " + title + " =====");
        out.flush();
    }

    private static void q(PrintWriter out, Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            var md = rs.getMetaData();
            int cols = md.getColumnCount();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= cols; i++) {
                if (i > 1) head.append(" | ");
                head.append(md.getColumnLabel(i));
            }
            out.println(head);
            while (rs.next()) {
                StringBuilder line = new StringBuilder();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) line.append(" | ");
                    line.append(rs.getString(i));
                }
                out.println(line);
            }
        }
    }
}

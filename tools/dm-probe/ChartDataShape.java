import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：T5.3 图表数据形状勘查。
 *
 * <p>画图之前必须先知道数据长什么样。三种图（趋势/甘特/评分对比）中，
 * 甘特与评分对比是否成立取决于三个事实：停留时长分布是否足够展开、
 * 评分表的完整度是否足以支撑组间比较、同一停留是否真的是一行。
 * 这三条只要有一条不成立，画出来的图就是装饰而不是信息。
 */
public class ChartDataShape {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("chart-data-shape.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            section(out, "1. 停留时长分布（甘特图能否展开）");
            q(out, st, "SELECT COUNT(*) AS n,"
                    + " ROUND(MIN(los_hours),2) AS min_h, ROUND(MAX(los_hours),2) AS max_h,"
                    + " ROUND(AVG(los_hours),2) AS avg_h,"
                    + " SUM(los_hours IS NULL) AS los_null,"
                    + " SUM(out_depart_time IS NULL) AS out_null,"
                    + " SUM(los_hours <= 0) AS los_nonpos"
                    + " FROM " + DB + ".dim_stay WHERE del_flag='0'");

            section(out, "2. 停留时长分档（甘特图坐标轴量程）");
            q(out, st, "SELECT CASE"
                    + " WHEN los_hours IS NULL THEN 'NULL'"
                    + " WHEN los_hours < 24 THEN '<1d'"
                    + " WHEN los_hours < 24*3 THEN '1-3d'"
                    + " WHEN los_hours < 24*7 THEN '3-7d'"
                    + " WHEN los_hours < 24*14 THEN '7-14d'"
                    + " WHEN los_hours < 24*30 THEN '14-30d'"
                    + " ELSE '>=30d' END AS bucket,"
                    + " COUNT(*) AS n FROM " + DB + ".dim_stay WHERE del_flag='0'"
                    + " GROUP BY bucket ORDER BY n DESC");

            section(out, "3. 入科时间跨度（甘特图横轴范围）");
            q(out, st, "SELECT MIN(in_depart_time) AS first_in, MAX(in_depart_time) AS last_in,"
                    + " COUNT(*) AS n FROM " + DB + ".dim_stay"
                    + " WHERE del_flag='0' AND in_depart_time IS NOT NULL");

            section(out, "4. 同一患者多次停留（甘特图按患者排行的可行性）");
            q(out, st, "SELECT stays_cnt, COUNT(*) AS patients FROM ("
                    + " SELECT patient_id, COUNT(*) AS stays_cnt FROM " + DB + ".dim_stay"
                    + " WHERE del_flag='0' GROUP BY patient_id) t"
                    + " GROUP BY stays_cnt ORDER BY stays_cnt");

            section(out, "5. 评分表：每停留几行（甘特/评分配对是否扇出）");
            q(out, st, "SELECT 'derived_sofa' AS tbl, COUNT(*) AS rows_,"
                    + " COUNT(DISTINCT stay_id) AS stays FROM " + DB + ".derived_sofa"
                    + " UNION ALL SELECT 'derived_apache2', COUNT(*), COUNT(DISTINCT stay_id)"
                    + " FROM " + DB + ".derived_apache2"
                    + " UNION ALL SELECT 'derived_kdigo', COUNT(*), COUNT(DISTINCT stay_id)"
                    + " FROM " + DB + ".derived_kdigo");

            section(out, "6. SOFA 完整度分层（组间比较的分母）");
            q(out, st, "SELECT missing_item_count AS miss, COUNT(DISTINCT stay_id) AS stays,"
                    + " ROUND(AVG(sofa_total),2) AS avg_total"
                    + " FROM " + DB + ".derived_sofa GROUP BY missing_item_count"
                    + " ORDER BY missing_item_count");

            section(out, "7. 结局取值域（评分配对的分组轴）");
            q(out, st, "SELECT outcome, COUNT(*) AS n FROM " + DB + ".dim_stay"
                    + " WHERE del_flag='0' GROUP BY outcome ORDER BY n DESC");

            section(out, "8. 性别 + 结局交叉（评分对比的典型分组）");
            q(out, st, "SELECT p.gender, s.outcome, COUNT(*) AS n"
                    + " FROM " + DB + ".dim_stay s JOIN " + DB + ".dim_patient p"
                    + " ON p.id = s.patient_id WHERE s.del_flag='0'"
                    + " GROUP BY p.gender, s.outcome ORDER BY n DESC");
        }
        System.out.println("done -> chart-data-shape.txt");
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

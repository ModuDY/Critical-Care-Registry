import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证 ChartService 里三条 SQL 的真实可执行性。
 *
 * <p>单测查不出列名拼错与方言不兼容，这类错误只在真库上暴露
 * （见 SqlColumnMatchesDdlTest 的注释：1074 个单测没拦住 value_num 事故）。
 * 故把 ChartService 实际要发的 SQL 原样抄来跑一遍。
 */
public class ChartSqlVerify {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("chart-sql-verify.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            // ---- 与 ChartService.bucketCase() 逐字一致 ----
            String bucketExpr = "CASE"
                    + " WHEN los_hours < " + 24 + " THEN '<1d'"
                    + " WHEN los_hours < " + 24 * 3 + " THEN '1-3d'"
                    + " WHEN los_hours < " + 24 * 7 + " THEN '3-7d'"
                    + " WHEN los_hours < " + 24 * 14 + " THEN '7-14d'"
                    + " WHEN los_hours < " + 24 * 30 + " THEN '14-30d'"
                    + " WHEN los_hours < " + 24 * 90 + " THEN '30-90d'"
                    + " ELSE '>90d' END";

            section(out, "1. losDistribution 分档 SQL");
            q(out, st, "SELECT " + bucketExpr + " AS bucket, COUNT(*) AS n"
                    + " FROM " + DB + ".dim_stay"
                    + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL"
                    + " AND los_hours > 0"
                    + " GROUP BY " + bucketExpr);

            section(out, "2. losDistribution 三个分母");
            q(out, st, "SELECT"
                    + " (SELECT COUNT(*) FROM " + DB + ".dim_stay"
                    + "  WHERE del_flag='0' AND in_depart_time IS NOT NULL) AS total,"
                    + " (SELECT COUNT(*) FROM " + DB + ".dim_stay"
                    + "  WHERE del_flag='0' AND in_depart_time IS NOT NULL"
                    + "  AND los_hours IS NULL) AS missing,"
                    + " (SELECT COUNT(*) FROM " + DB + ".dim_stay"
                    + "  WHERE del_flag='0' AND in_depart_time IS NOT NULL"
                    + "  AND los_hours <= 0) AS non_positive");

            section(out, "3. outcomeMix SQL");
            q(out, st, "SELECT COALESCE(outcome, '') AS outcome, COUNT(*) AS n"
                    + " FROM " + DB + ".dim_stay"
                    + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL"
                    + " GROUP BY outcome ORDER BY n DESC");

            section(out, "4. scoreCompare 主查询（六项均值 + 各自分母）");
            StringBuilder sel = new StringBuilder("SELECT COUNT(*) AS n");
            for (String[] it : new String[][]{
                    {"resp_score"}, {"coag_score"}, {"liver_score"},
                    {"cardio_score"}, {"cns_score"}, {"renal_score"}}) {
                sel.append(", AVG(").append(it[0]).append(") AS ").append(it[0]);
                sel.append(", COUNT(").append(it[0]).append(") AS ").append(it[0]).append("_cnt");
            }
            sel.append(" FROM ").append(DB).append(".derived_sofa")
                    .append(" WHERE missing_item_count <= 1");
            q(out, st, sel.toString());

            section(out, "5. scoreCompare 完整度分层");
            q(out, st, "SELECT missing_item_count AS miss, COUNT(*) AS n,"
                    + " MIN(missing_item_codes) AS codes"
                    + " FROM " + DB + ".derived_sofa"
                    + " GROUP BY missing_item_count ORDER BY missing_item_count");

            section(out, "6. 结局 × 病区（未来若要做分组图的可行性）");
            q(out, st, "SELECT COALESCE(ward_name,'(NULL)') AS ward,"
                    + " SUM(CASE WHEN outcome='death' THEN 1 ELSE 0 END) AS deaths,"
                    + " COUNT(*) AS n FROM " + DB + ".dim_stay"
                    + " WHERE del_flag='0' GROUP BY ward_name ORDER BY n DESC LIMIT 10");
        }
        System.out.println("done -> chart-sql-verify.txt");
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

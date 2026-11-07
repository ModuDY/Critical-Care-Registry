import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/** 只读：治疗区间（泳道图）的数据可用性勘查。 */
public class TreatmentIntervalShape {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("treatment-interval-shape.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            section(out, "1. 各事实表规模（泳道图数据量级）");
            q(out, st, "SELECT 'fact_observation' t, COUNT(*) n FROM " + DB + ".fact_observation"
                    + " UNION ALL SELECT 'fact_lab', COUNT(*) FROM " + DB + ".fact_lab"
                    + " UNION ALL SELECT 'fact_bloodgas', COUNT(*) FROM " + DB + ".fact_bloodgas"
                    + " UNION ALL SELECT 'fact_input', COUNT(*) FROM " + DB + ".fact_input"
                    + " UNION ALL SELECT 'fact_output', COUNT(*) FROM " + DB + ".fact_output"
                    + " UNION ALL SELECT 'fact_medication', COUNT(*) FROM " + DB + ".fact_medication");

            section(out, "2. 用药：覆盖多少停留、多少药物名（治疗区间候选）");
            q(out, st, "SELECT COUNT(*) AS rows_, COUNT(DISTINCT stay_id) AS stays,"
                    + " COUNT(DISTINCT drug_name) AS drugs,"
                    + " MIN(execute_time) AS first_t, MAX(execute_time) AS last_t"
                    + " FROM " + DB + ".fact_medication WHERE del_flag='0'");

            section(out, "3. 用药 Top20 药物（泳道图泳道选择）");
            q(out, st, "SELECT drug_name, COUNT(*) AS n, COUNT(DISTINCT stay_id) AS stays"
                    + " FROM " + DB + ".fact_medication WHERE del_flag='0'"
                    + " AND drug_name IS NOT NULL GROUP BY drug_name ORDER BY n DESC LIMIT 20");

            section(out, "4. 用药时间点：同一停留同药的最早/最晚（区间推算可行性）");
            q(out, st, "SELECT COUNT(*) AS pairs, ROUND(AVG(span_h),2) AS avg_span_h,"
                    + " ROUND(MAX(span_h),1) AS max_span_h, SUM(span_h <= 0) AS zero_span"
                    + " FROM (SELECT stay_id, drug_name,"
                    + " TIMESTAMPDIFF(MINUTE, MIN(execute_time), MAX(execute_time))/60 AS span_h"
                    + " FROM " + DB + ".fact_medication WHERE del_flag='0' AND drug_name IS NOT NULL"
                    + " GROUP BY stay_id, drug_name) t");

            section(out, "5. 血气血气指标覆盖（生命体征时序候选）");
            q(out, st, "SELECT COUNT(*) AS rows_, COUNT(DISTINCT stay_id) AS stays"
                    + " FROM " + DB + ".fact_bloodgas WHERE del_flag='0'");

            section(out, "6. 肾替代/机械通气相关 item 是否存在（CRRT/通气区间）");
            q(out, st, "SELECT i.item_name, COUNT(*) AS n, COUNT(DISTINCT o.stay_id) AS stays"
                    + " FROM " + DB + ".fact_observation o JOIN " + DB + ".dim_item i"
                    + " ON i.id = o.item_id WHERE o.del_flag='0'"
                    + " AND (i.item_name LIKE '%CRRT%' OR i.item_name LIKE '%透析%'"
                    + " OR i.item_name LIKE '%通气%' OR i.item_name LIKE '%呼吸机%')"
                    + " GROUP BY i.item_name ORDER BY n DESC LIMIT 20");
        }
        System.out.println("done -> treatment-interval-shape.txt");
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

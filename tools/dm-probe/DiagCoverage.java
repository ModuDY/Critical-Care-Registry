import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读勘查：诊断能覆盖多少 ICU 停留，以及「主要诊断」在停留内是否唯一。
 *
 * <p>这两个数决定诊断能不能用：
 * <ul>
 *   <li>覆盖率低 → 按诊断筛队列会把大部分停留判成「无诊断」，
 *       而那不是「没有该诊断」，是「没有数据」——两者不能混。</li>
 *   <li>主要诊断不唯一 → Table 1 无法按诊断分组（一个停留只能进一组）。</li>
 * </ul>
 */
public class DiagCoverage {

    private static final String CCR = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            say("=== 1. 队列停留里有多少能挂上诊断");
            // dim_stay.src_stay_id 就是源 patient_info.id（见 009 建表注释：
            // patient_info 一次 ICU 停留一行）
            sample(st, "SELECT COUNT(*) AS stays,"
                    + " SUM(CASE WHEN d.pid IS NOT NULL THEN 1 ELSE 0 END) AS with_diag"
                    + " FROM " + CCR + ".dim_stay s"
                    + " LEFT JOIN (SELECT DISTINCT patient_id pid FROM " + SRC
                    + "            .patient_info_diagnosis WHERE del_flag=0) d"
                    + "   ON d.pid = s.src_stay_id"
                    + " WHERE s.del_flag='0'");

            say("\n=== 2. 其中有多少带「主要诊断」");
            sample(st, "SELECT COUNT(*) AS stays,"
                    + " SUM(CASE WHEN d.pid IS NOT NULL THEN 1 ELSE 0 END) AS with_main"
                    + " FROM " + CCR + ".dim_stay s"
                    + " LEFT JOIN (SELECT DISTINCT patient_id pid FROM " + SRC
                    + "            .patient_info_diagnosis"
                    + "            WHERE del_flag=0 AND diag_type_name='主要诊断') d"
                    + "   ON d.pid = s.src_stay_id"
                    + " WHERE s.del_flag='0'");

            say("\n=== 3. 每个停留有几条「主要诊断」（>1 就不能当分组键）");
            sample(st, "SELECT cnt, COUNT(*) AS stays FROM ("
                    + "  SELECT s.id, COUNT(*) cnt FROM " + CCR + ".dim_stay s"
                    + "  JOIN " + SRC + ".patient_info_diagnosis d"
                    + "    ON d.patient_id = s.src_stay_id"
                    + "   AND d.del_flag=0 AND d.diag_type_name='主要诊断'"
                    + "  WHERE s.del_flag='0' GROUP BY s.id) t"
                    + " GROUP BY cnt ORDER BY cnt");

            say("\n=== 4. 主要诊断名称 TOP15（看是否适合做分组）");
            sample(st, "SELECT d.diag_name, COUNT(*) n FROM " + CCR + ".dim_stay s"
                    + " JOIN " + SRC + ".patient_info_diagnosis d"
                    + "   ON d.patient_id = s.src_stay_id"
                    + "  AND d.del_flag=0 AND d.diag_type_name='主要诊断'"
                    + " WHERE s.del_flag='0'"
                    + " GROUP BY d.diag_name ORDER BY n DESC LIMIT 15");

            say("\n=== 5. 诊断时间是否落在停留窗内（决定能不能当「本次住院诊断」）");
            sample(st, "SELECT COUNT(*) AS diag_rows,"
                    + " SUM(CASE WHEN d.diag_time >= s.in_depart_time"
                    + "           AND (s.out_depart_time IS NULL"
                    + "                OR d.diag_time <= s.out_depart_time)"
                    + "     THEN 1 ELSE 0 END) AS in_window"
                    + " FROM " + CCR + ".dim_stay s"
                    + " JOIN " + SRC + ".patient_info_diagnosis d"
                    + "   ON d.patient_id = s.src_stay_id AND d.del_flag=0"
                    + " WHERE s.del_flag='0'");

            // 加了时间窗之后才谈得上「本次住院的主要诊断」。
            // 上面 75.5% 落在窗外，说明源表把患者历次诊断都挂在一个 id 上，
            // 不按窗过滤会得到一个包含门诊和既往住院的大杂烩。
            say("\n=== 6. 加时间窗后，「主要诊断」在每个停留内是否唯一");
            sample(st, "SELECT cnt, COUNT(*) AS stays FROM ("
                    + "  SELECT s.id, COUNT(*) cnt FROM " + CCR + ".dim_stay s"
                    + "  JOIN " + SRC + ".patient_info_diagnosis d"
                    + "    ON d.patient_id = s.src_stay_id"
                    + "   AND d.del_flag=0 AND d.diag_type_name='主要诊断'"
                    + "   AND d.diag_time >= s.in_depart_time"
                    + "   AND (s.out_depart_time IS NULL OR d.diag_time <= s.out_depart_time)"
                    + "  WHERE s.del_flag='0' GROUP BY s.id) t"
                    + " GROUP BY cnt ORDER BY cnt LIMIT 20");

            say("\n=== 7. 加时间窗后的覆盖率");
            sample(st, "SELECT COUNT(*) AS stays,"
                    + " SUM(CASE WHEN d.pid IS NOT NULL THEN 1 ELSE 0 END) AS with_diag_in_window"
                    + " FROM " + CCR + ".dim_stay s"
                    + " LEFT JOIN (SELECT DISTINCT patient_id pid FROM " + SRC
                    + "            .patient_info_diagnosis WHERE del_flag=0) d"
                    + "   ON d.pid = s.src_stay_id"
                    + " WHERE s.del_flag='0' AND EXISTS ("
                    + "   SELECT 1 FROM " + SRC + ".patient_info_diagnosis x"
                    + "   WHERE x.patient_id = s.src_stay_id AND x.del_flag=0"
                    + "     AND x.diag_time >= s.in_depart_time"
                    + "     AND (s.out_depart_time IS NULL"
                    + "          OR x.diag_time <= s.out_depart_time))");
        }
    }

    private static void sample(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 44) {
                        v = v.substring(0, 44) + "…";
                    }
                    sb.append(v).append("  ");
                }
                say(sb.toString());
            }
        } catch (Exception e) {
            say("    查询失败：" + e.getMessage());
        }
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}

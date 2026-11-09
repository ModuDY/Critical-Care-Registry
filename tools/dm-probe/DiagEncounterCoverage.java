import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读勘查：按「住院」关联诊断之后，实际能覆盖多少 ICU 停留。
 *
 * <p><b>为什么必须重新算一遍：</b>此前实测「按停留时间窗过滤」只剩 619 个停留（9.3%），
 * 于是决定改成按住院关联。但那个 9.3% 是「时间窗」口径的数字，
 * 换成 encounter 口径后到底回到多少，必须实测而不是推算——
 * 推算会漏掉两件事：(a) 有些 diag.patient_id 在 dim_stay 里根本不存在；
 * (b) 同一患者多次住院时 encounter 是否被正确分开。
 *
 * <p><b>关联链：</b>patient_info_diagnosis.patient_id -> dim_stay.src_stay_id
 * -> dim_stay.encounter_id。不走 in_hospital_no：A 院那列是病案号，跨住院不变。
 *
 * <p>输出走 stderr 并逐行 flush。原因见项目里踩过的坑：Hikari/驱动初始化后
 * logback 会接管 stdout，与 System.out 缓冲交错会吞掉尾部几行——而那几行往往是结论。
 */
public class DiagEncounterCoverage {

    private static final String CCR = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=300000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);

                say("=== A. 源表规模与关键列填充率");
                sample(st, "SELECT COUNT(*) AS total,"
                        + " SUM(CASE WHEN patient_id IS NULL OR patient_id='' THEN 1 ELSE 0 END) AS no_pid,"
                        + " SUM(CASE WHEN in_hospital_no IS NULL OR in_hospital_no='' THEN 1 ELSE 0 END) AS no_ihn,"
                        + " COUNT(DISTINCT patient_id) AS distinct_pid"
                        + " FROM " + SRC + ".patient_info_diagnosis WHERE del_flag = 0");

                say("\n=== B. 诊断行能不能挂到 dim_stay（patient_id -> src_stay_id）");
                sample(st, "SELECT COUNT(*) AS diag_rows,"
                        + " SUM(CASE WHEN s.id IS NULL THEN 1 ELSE 0 END) AS orphan_rows"
                        + " FROM " + SRC + ".patient_info_diagnosis d"
                        + " LEFT JOIN " + CCR + ".dim_stay s ON s.src_stay_id = d.patient_id"
                        + " WHERE d.del_flag = 0");

                say("\n=== C. 停留覆盖率：按 encounter 关联 vs 按时间窗关联");
                sample(st, "SELECT"
                        // 一共多少可用停留
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay WHERE del_flag='0') AS stays,"
                        // 按 encounter 关联：该停留所属住院有主要诊断
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay s"
                        + "   WHERE s.del_flag='0' AND s.encounter_id IN ("
                        + "     SELECT s2.encounter_id FROM " + CCR + ".dim_stay s2"
                        + "     JOIN " + SRC + ".patient_info_diagnosis d"
                        + "       ON d.patient_id = s2.src_stay_id AND d.del_flag = 0"
                        + "      AND d.diag_type_name = '主要诊断')) AS by_encounter,"
                        // 对照：按停留时间窗（旧口径）
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay s"
                        + "   WHERE s.del_flag='0' AND EXISTS ("
                        + "     SELECT 1 FROM " + SRC + ".patient_info_diagnosis d"
                        + "     WHERE d.patient_id = s.src_stay_id AND d.del_flag = 0"
                        + "       AND d.diag_type_name = '主要诊断'"
                        + "       AND (s.out_depart_time IS NULL OR d.diag_time <= s.out_depart_time)"
                        + "       AND d.diag_time >= s.in_depart_time)) AS by_window");

                say("\n=== D. 每次住院有几条「主要诊断」（决定 is_primary_final 是否必需）");
                sample(st, "SELECT cnt AS primary_cnt_per_encounter, COUNT(*) AS encounters FROM ("
                        + "  SELECT s2.encounter_id, COUNT(*) cnt"
                        + "  FROM " + CCR + ".dim_stay s2"
                        + "  JOIN " + SRC + ".patient_info_diagnosis d"
                        + "    ON d.patient_id = s2.src_stay_id AND d.del_flag = 0"
                        + "   AND d.diag_type_name = '主要诊断'"
                        + "  GROUP BY s2.encounter_id) t GROUP BY cnt ORDER BY cnt");

                say("\n=== E. 一次住院有多次 ICU 停留的比例（诊断会被多条停留共用）");
                sample(st, "SELECT stay_cnt, COUNT(*) AS encounters FROM ("
                        + "  SELECT encounter_id, COUNT(*) stay_cnt FROM " + CCR + ".dim_stay"
                        + "  WHERE del_flag='0' GROUP BY encounter_id) t"
                        + " GROUP BY stay_cnt ORDER BY stay_cnt");

                say("\n=== F. 主要诊断名称 TOP15（看是否适合做分组）");
                sample(st, "SELECT d.diag_name, COUNT(DISTINCT s2.encounter_id) AS encounters"
                        + " FROM " + CCR + ".dim_stay s2"
                        + " JOIN " + SRC + ".patient_info_diagnosis d"
                        + "   ON d.patient_id = s2.src_stay_id AND d.del_flag = 0"
                        + "  AND d.diag_type_name = '主要诊断'"
                        + " GROUP BY d.diag_name ORDER BY encounters DESC LIMIT 15");

                say("\n=== G. 主要诊断的 diag_time 有多少为空（影响挑选顺序的确定性）");
                sample(st, "SELECT COUNT(*) AS primary_rows,"
                        + " SUM(CASE WHEN diag_time IS NULL THEN 1 ELSE 0 END) AS no_time"
                        + " FROM " + SRC + ".patient_info_diagnosis"
                        + " WHERE del_flag = 0 AND diag_type_name = '主要诊断'");
            }
        } catch (Throwable t) {
            say("探针失败: " + t);
            t.printStackTrace();
        }
    }

    private static void sample(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= n; i++) {
                if (i > 1) {
                    head.append(" | ");
                }
                head.append(md.getColumnLabel(i));
            }
            say("  " + head);
            int rows = 0;
            while (rs.next() && rows < 40) {
                StringBuilder line = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        line.append(" | ");
                    }
                    line.append(rs.getString(i));
                }
                say("  " + line);
                rows++;
            }
            if (rows == 0) {
                say("  （无行）");
            }
        } catch (Throwable t) {
            say("  查询失败: " + t);
        }
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}

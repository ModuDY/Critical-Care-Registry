import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读勘查：把诊断挂到住院时，加不加「住院时间窗」的差别有多大。
 *
 * <p><b>为什么必须测这一步：</b>上一支探针（DiagEncounterCoverage）只按
 * patient_id -> encounter_id 关联，不加时间条件，得到 1,945 个停留（29.4%）。
 * 但同一支探针的 D 段暴露了一个致命细节：**一次住院的「主要诊断」最多有 78 条**。
 * 78 条主要诊断在临床上不存在——那是这个病人历次住院的主要诊断，
 * 全堆在同一个 patient_info.id 下面（源表按停留 id 存，实际内容是住院级甚至患者级的档案）。
 *
 * <p>所以「不加时间过滤」虽然覆盖率好看，内容却是错的：会把上一次住院的
 * 「股骨粗隆间骨折」当成这次因「脓毒症」入院的病人的主要诊断。
 * 那比空着更糟——空着医生知道没数据，填错了他会写进论文。
 *
 * <p>本探针测四件事：
 * <ol>
 *   <li>dim_encounter 的 admit_time / discharge_time 填充率（时间窗本身可用吗）；</li>
 *   <li>加了住院时间窗后还剩多少停留有主要诊断；</li>
 *   <li>加了时间窗后，每次住院的主要诊断还剩几条（应收敛到接近 1）；</li>
 *   <li>松一点的窗（出院后 +7 天，容出院诊断与迟录）能多回来多少。</li>
 * </ol>
 */
public class DiagEncounterWindow {

    private static final String CCR = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=300000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(900);

                say("=== 1. dim_encounter 的住院时间窗可用性");
                sample(st, "SELECT COUNT(*) AS encounters,"
                        + " SUM(CASE WHEN admit_time IS NULL THEN 1 ELSE 0 END) AS no_admit,"
                        + " SUM(CASE WHEN discharge_time IS NULL THEN 1 ELSE 0 END) AS no_discharge"
                        + " FROM " + CCR + ".dim_encounter WHERE del_flag = '0'");

                say("\n=== 2. 住院时间窗的跨度（有 discharge 的那批）");
                sample(st, "SELECT MIN(DATEDIFF(discharge_time, admit_time)) AS min_days,"
                        + " MAX(DATEDIFF(discharge_time, admit_time)) AS max_days,"
                        + " ROUND(AVG(DATEDIFF(discharge_time, admit_time)), 1) AS avg_days"
                        + " FROM " + CCR + ".dim_encounter"
                        + " WHERE del_flag = '0' AND admit_time IS NOT NULL"
                        + "   AND discharge_time IS NOT NULL");

                say("\n=== 3. 口径对照：停留数（分母恒为 6,623）");
                sample(st, "SELECT"
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay WHERE del_flag='0') AS stays,"
                        // 口径 A：只按 encounter 关联，不加时间（内容会混入历次住院）
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay s"
                        + "   WHERE s.del_flag='0' AND s.encounter_id IN ("
                        + "     SELECT s2.encounter_id FROM " + CCR + ".dim_stay s2"
                        + "     JOIN " + SRC + ".patient_info_diagnosis d"
                        + "       ON d.patient_id = s2.src_stay_id AND d.del_flag=0"
                        + "      AND d.diag_type_name='主要诊断')) AS no_window,"
                        // 口径 B：住院窗 [admit, discharge]；discharge 为空则只卡下界
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay s"
                        + "   JOIN " + CCR + ".dim_encounter e ON e.id = s.encounter_id"
                        + "   WHERE s.del_flag='0' AND EXISTS ("
                        + "     SELECT 1 FROM " + SRC + ".patient_info_diagnosis d"
                        + "     JOIN " + CCR + ".dim_stay s2 ON s2.src_stay_id = d.patient_id"
                        + "     WHERE s2.encounter_id = s.encounter_id AND d.del_flag=0"
                        + "       AND d.diag_type_name='主要诊断'"
                        + "       AND (e.admit_time IS NULL OR d.diag_time >= e.admit_time)"
                        + "       AND (e.discharge_time IS NULL"
                        + "            OR d.diag_time <= DATE_ADD(e.discharge_time, INTERVAL 1 DAY))))"
                        + "   AS win_strict,"
                        // 口径 C：松窗，出院后 +7 天
                        + " (SELECT COUNT(*) FROM " + CCR + ".dim_stay s"
                        + "   JOIN " + CCR + ".dim_encounter e ON e.id = s.encounter_id"
                        + "   WHERE s.del_flag='0' AND EXISTS ("
                        + "     SELECT 1 FROM " + SRC + ".patient_info_diagnosis d"
                        + "     JOIN " + CCR + ".dim_stay s2 ON s2.src_stay_id = d.patient_id"
                        + "     WHERE s2.encounter_id = s.encounter_id AND d.del_flag=0"
                        + "       AND d.diag_type_name='主要诊断'"
                        + "       AND (e.admit_time IS NULL OR d.diag_time >= e.admit_time)"
                        + "       AND (e.discharge_time IS NULL"
                        + "            OR d.diag_time <= DATE_ADD(e.discharge_time, INTERVAL 7 DAY))))"
                        + "   AS win_loose");

                say("\n=== 4. 加严格住院窗后，每次住院还剩几条「主要诊断」");
                sample(st, "SELECT cnt AS primary_cnt_per_encounter, COUNT(*) AS encounters FROM ("
                        + "  SELECT s.encounter_id, COUNT(DISTINCT d.src_key) cnt FROM ("
                        + "    SELECT s2.encounter_id, d2.id AS src_key, d2.diag_time"
                        + "    FROM " + CCR + ".dim_stay s2"
                        + "    JOIN " + SRC + ".patient_info_diagnosis d2"
                        + "      ON d2.patient_id = s2.src_stay_id AND d2.del_flag=0"
                        + "     AND d2.diag_type_name='主要诊断'"
                        + "    GROUP BY s2.encounter_id, d2.id, d2.diag_time) d"
                        + "  JOIN " + CCR + ".dim_stay s ON s.encounter_id = d.encounter_id"
                        + "  JOIN " + CCR + ".dim_encounter e ON e.id = s.encounter_id"
                        + "  WHERE s.del_flag='0'"
                        + "    AND (e.admit_time IS NULL OR d.diag_time >= e.admit_time)"
                        + "    AND (e.discharge_time IS NULL"
                        + "         OR d.diag_time <= DATE_ADD(e.discharge_time, INTERVAL 1 DAY))"
                        + "  GROUP BY s.encounter_id) t GROUP BY cnt ORDER BY cnt")

                        ;
                say("  （上面若无行说明第 4 段 SQL 结构有误，以第 3 段为准）");

                say("\n=== 5. 主要诊断 diag_time 相对住院窗的分布（严格窗下丢在哪一段）");
                sample(st, "SELECT"
                        + " SUM(CASE WHEN d.diag_time < e.admit_time THEN 1 ELSE 0 END) AS before_admit,"
                        + " SUM(CASE WHEN e.discharge_time IS NOT NULL"
                        + "           AND d.diag_time > DATE_ADD(e.discharge_time, INTERVAL 1 DAY)"
                        + "          THEN 1 ELSE 0 END) AS after_discharge,"
                        + " SUM(CASE WHEN (e.admit_time IS NULL OR d.diag_time >= e.admit_time)"
                        + "           AND (e.discharge_time IS NULL"
                        + "                OR d.diag_time <= DATE_ADD(e.discharge_time, INTERVAL 1 DAY))"
                        + "          THEN 1 ELSE 0 END) AS in_window,"
                        + " COUNT(*) AS total_pairs"
                        + " FROM " + CCR + ".dim_stay s2"
                        + " JOIN " + SRC + ".patient_info_diagnosis d"
                        + "   ON d.patient_id = s2.src_stay_id AND d.del_flag=0"
                        + "  AND d.diag_type_name='主要诊断'"
                        + " JOIN " + CCR + ".dim_encounter e ON e.id = s2.encounter_id"
                        + " WHERE s2.del_flag='0'");

                say("\n=== 6. 严格窗下的主要诊断 TOP15（与不加窗的 TOP 对照，看内容是否变干净）");
                sample(st, "SELECT d.diag_name, COUNT(*) AS n"
                        + " FROM " + CCR + ".dim_stay s2"
                        + " JOIN " + SRC + ".patient_info_diagnosis d"
                        + "   ON d.patient_id = s2.src_stay_id AND d.del_flag=0"
                        + "  AND d.diag_type_name='主要诊断'"
                        + " JOIN " + CCR + ".dim_encounter e ON e.id = s2.encounter_id"
                        + " WHERE s2.del_flag='0'"
                        + "   AND (e.admit_time IS NULL OR d.diag_time >= e.admit_time)"
                        + "   AND (e.discharge_time IS NULL"
                        + "        OR d.diag_time <= DATE_ADD(e.discharge_time, INTERVAL 1 DAY))"
                        + " GROUP BY d.diag_name ORDER BY n DESC LIMIT 15");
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
            while (rs.next() && rows < 45) {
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

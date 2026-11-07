import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：确认「三项 LIS 的时间窗互不重叠」这一结论，并排除替代解释。
 *
 * <p>已看到的关键事实（必须逐条坐实，不能只看一个 GROUP BY 就下判断）：
 * <ul>
 *   <li>血小板：2024-10 ~ 2025-09 全为 0，2025-10 起才有；</li>
 *   <li>总胆红素：2025-06 起为 0，之前有；</li>
 *   <li>肌酐：2024-10 起连续，无断档。</li>
 * </ul>
 * 若成立，则「SOFA 缺项≤1 的 145 例全部缺 coag」就不是巧合，
 * 而是<b>唯一可能的组合</b>——这两个检验项在时间上从不重叠，
 * 任何月份都无法让六项同时齐全。
 *
 * <p>同时要排除三种「看起来像、其实不是」的解释：
 * <ol>
 *   <li>名称匹配错了编码（查 {@code dim_item} 里同名的全部条目）；</li>
 *   <li>数据在库里但被 {@code del_flag='1' } 标删（去掉过滤重算）；</li>
 *   <li>只是停留窗口没对上（按月看停留数与有值数，而不是看行数）。</li>
 * </ol>
 */
public class SofaWindowProof {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("sofa-window-proof.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);

            section(out, "1. dim_item 中名称含血小板/胆红素/肌酐的全部条目（排除匹配错编码）");
            q(out, st, "SELECT id, item_code, item_name, item_unit FROM " + DB + ".dim_item"
                    + " WHERE item_name LIKE '%血小板%' OR item_name LIKE '%胆红素%'"
                    + " OR item_name LIKE '%肌酐%' ORDER BY item_name, id");

            section(out, "2. fact_lab 这三项的 item_id 分布（确认走的是哪一个）");
            q(out, st, "SELECT i.id AS item_id, i.item_code, i.item_name, COUNT(*) AS cnt,"
                    + " MIN(f.check_time) AS t_min, MAX(f.check_time) AS t_max"
                    + " FROM " + DB + ".fact_lab f JOIN " + DB + ".dim_item i ON i.id=f.item_id"
                    + " WHERE f.del_flag='0' AND (i.item_name LIKE '%血小板%'"
                    + " OR i.item_name LIKE '%胆红素%' OR i.item_name LIKE '%肌酐%')"
                    + " GROUP BY i.id, i.item_code, i.item_name ORDER BY i.item_name");

            section(out, "3. 去掉 del_flag 过滤：三项是否存在被标删的行（排除替代解释 2）");
            q(out, st, "SELECT i.item_name, f.del_flag, COUNT(*) AS cnt FROM " + DB + ".fact_lab f"
                    + " JOIN " + DB + ".dim_item i ON i.id=f.item_id"
                    + " WHERE (i.item_name LIKE '%血小板%' OR i.item_name LIKE '%胆红素%'"
                    + " OR i.item_name LIKE '%肌酐%') GROUP BY i.item_name, f.del_flag"
                    + " ORDER BY i.item_name, f.del_flag");

            section(out, "4. 按月：停留数 vs 该月有血小板的停留数 vs 有胆红素的停留数 vs 有肌酐的");
            q(out, st, "SELECT DATE_FORMAT(s.in_depart_time,'%Y-%m') AS ym,"
                    + " COUNT(*) AS stays,"
                    + " SUM(CASE WHEN d.coag_score IS NOT NULL THEN 1 ELSE 0 END) AS coag_ok,"
                    + " SUM(CASE WHEN d.liver_score IS NOT NULL THEN 1 ELSE 0 END) AS liver_ok,"
                    + " SUM(CASE WHEN d.renal_score IS NOT NULL THEN 1 ELSE 0 END) AS renal_ok,"
                    + " SUM(CASE WHEN d.resp_score IS NOT NULL THEN 1 ELSE 0 END) AS resp_ok,"
                    + " SUM(CASE WHEN d.cns_score IS NOT NULL THEN 1 ELSE 0 END) AS cns_ok,"
                    + " SUM(CASE WHEN d.cardio_score IS NOT NULL THEN 1 ELSE 0 END) AS cardio_ok"
                    + " FROM " + DB + ".derived_sofa d JOIN " + DB + ".dim_stay s ON s.id=d.stay_id"
                    + " GROUP BY DATE_FORMAT(s.in_depart_time,'%Y-%m') ORDER BY ym");

            section(out, "5. 有没有任何一个月份，六项全部有值（理论上应为 0 行）");
            q(out, st, "SELECT DATE_FORMAT(s.in_depart_time,'%Y-%m') AS ym, COUNT(*) AS stays,"
                    + " SUM(CASE WHEN d.resp_score IS NOT NULL AND d.coag_score IS NOT NULL"
                    + " AND d.liver_score IS NOT NULL AND d.cardio_score IS NOT NULL"
                    + " AND d.cns_score IS NOT NULL AND d.renal_score IS NOT NULL"
                    + " THEN 1 ELSE 0 END) AS all_six"
                    + " FROM " + DB + ".derived_sofa d JOIN " + DB + ".dim_stay s ON s.id=d.stay_id"
                    + " GROUP BY DATE_FORMAT(s.in_depart_time,'%Y-%m')"
                    + " HAVING all_six > 0 ORDER BY ym");

            section(out, "6. 血小板与胆红素的时间窗是否真的不重叠（按月，全库口径）");
            q(out, st, "SELECT DATE_FORMAT(f.check_time,'%Y-%m') AS ym,"
                    + " SUM(CASE WHEN i.item_name LIKE '%血小板%' THEN 1 ELSE 0 END) AS plt_rows,"
                    + " SUM(CASE WHEN i.item_name LIKE '%胆红素%' THEN 1 ELSE 0 END) AS tbil_rows,"
                    + " SUM(CASE WHEN i.item_name LIKE '%肌酐%' THEN 1 ELSE 0 END) AS cr_rows"
                    + " FROM " + DB + ".fact_lab f JOIN " + DB + ".dim_item i ON i.id=f.item_id"
                    + " WHERE f.del_flag='0' GROUP BY DATE_FORMAT(f.check_time,'%Y-%m') ORDER BY ym");

            section(out, "7. fact_lab 装载批次线索：item 维度看首次/末次出现");
            q(out, st, "SELECT i.item_name, COUNT(*) AS cnt, MIN(f.check_time) AS first_seen,"
                    + " MAX(f.check_time) AS last_seen, COUNT(DISTINCT f.patient_id) AS pids"
                    + " FROM " + DB + ".fact_lab f JOIN " + DB + ".dim_item i ON i.id=f.item_id"
                    + " WHERE f.del_flag='0' GROUP BY i.item_name ORDER BY first_seen");

            section(out, "8. 血气与 GCS 的覆盖断层（resp/cns 是否也受装载窗口影响）");
            q(out, st, "SELECT DATE_FORMAT(s.in_depart_time,'%Y-%m') AS ym,"
                    + " COUNT(*) AS stays,"
                    + " SUM(CASE WHEN d.resp_score IS NOT NULL THEN 1 ELSE 0 END) AS resp_ok,"
                    + " SUM(CASE WHEN d.cns_score IS NOT NULL THEN 1 ELSE 0 END) AS cns_ok"
                    + " FROM " + DB + ".derived_sofa d JOIN " + DB + ".dim_stay s ON s.id=d.stay_id"
                    + " WHERE YEAR(s.in_depart_time) >= 2024"
                    + " GROUP BY DATE_FORMAT(s.in_depart_time,'%Y-%m') ORDER BY ym");
        }
        System.out.println("done -> sofa-window-proof.txt");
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
                head.append(String.format("%-22s", md.getColumnLabel(i)));
            }
            out.println(head);
            int rowCount = 0;
            while (rs.next()) {
                StringBuilder line = new StringBuilder("  ");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    line.append(String.format("%-22s", v == null ? "<null>" : v));
                }
                out.println(line);
                if (++rowCount > 120) {
                    out.println("  ... (truncated)");
                    break;
                }
            }
            if (rowCount == 0) {
                out.println("  (no rows)");
            }
        } catch (Exception e) {
            out.println("  FAILED: " + e.getMessage());
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：拆解血气这轮报出的「30 行未归因」。
 *
 * <p><b>背景：</b>全量抽取时 abs 报
 * {@code source=1537153 loaded=1535408 filtered=1714 quarantined=1}，
 * 等式差 30 行。前几轮同一张表都平衡，说明这是<b>活库新写入的数据</b>造成的，
 * 不是逻辑缺陷——但必须查清是哪一类，否则下次仍会出现。
 *
 * <p>可能的三类：
 * <ol>
 *   <li>抽取期间源表新增了明细，但其上级单<b>刚好处在</b>「作废规则与孤儿规则
 *       都不命中」的状态（例如上级单先被插入、后又被作废）；</li>
 *   <li>上级单的 {@code del_flag} 在抽取过程中从 0 变成非 0，
 *       导致 JOIN 时匹配不上、而两条规则判定时又已不成立；</li>
 *   <li>真实存在第三类丢失原因，需要新增规则。</li>
 * </ol>
 * 三者的处置完全不同，不能靠猜。本探针按「当前快照」把不匹配的明细逐类数出来。
 *
 * <p>只发 SELECT。
 */
public class AbsGapBreakdown {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            st.setQueryTimeout(600);

            System.out.println("== 当前快照 ==");
            p(st, "明细总行数           ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item");
            p(st, "明细未删             ", "SELECT COUNT(*) FROM " + SRC
                    + ".patient_abs_record_item WHERE del_flag = 0");
            p(st, "上级单总数           ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record");
            p(st, "上级单未删           ", "SELECT COUNT(*) FROM " + SRC
                    + ".patient_abs_record WHERE del_flag = 0");
            p(st, "上级未删 distinct 单号", "SELECT COUNT(DISTINCT record_no) FROM " + SRC
                    + ".patient_abs_record WHERE del_flag = 0");

            System.out.println();
            System.out.println("== JOIN 可入仓（当前口径）==");
            p(st, "JOIN 命中             ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item s"
                    + " JOIN (SELECT record_no FROM " + SRC + ".patient_abs_record"
                    + "       WHERE del_flag = 0 GROUP BY record_no) p"
                    + "   ON p.record_no = s.record_id WHERE s.del_flag = 0");

            System.out.println();
            System.out.println("== 两条规则各命中多少 ==");
            p(st, "规则A 上级已作废      ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item s"
                    + " WHERE s.del_flag = 0"
                    + "   AND EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record d"
                    + "               WHERE d.record_no = s.record_id AND d.del_flag <> 0)"
                    + "   AND NOT EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record a"
                    + "                   WHERE a.record_no = s.record_id AND a.del_flag = 0)");
            p(st, "规则B 上级不存在      ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item s"
                    + " WHERE s.del_flag = 0"
                    + "   AND NOT EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record x"
                    + "                   WHERE x.record_no = s.record_id)");

            System.out.println();
            System.out.println("== 是否还有第三类：上级未删但 record_no 为 NULL ==");
            p(st, "上级未删且单号为 NULL ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record"
                    + " WHERE del_flag = 0 AND record_no IS NULL");
            p(st, "被这类单号拖掉的明细  ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item s"
                    + " WHERE s.del_flag = 0"
                    + "   AND NOT EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record p"
                    + "                   WHERE p.record_no = s.record_id AND p.del_flag = 0"
                    + "                     AND p.record_no IS NOT NULL)"
                    + "   AND NOT EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record d"
                    + "                   WHERE d.record_no = s.record_id AND d.del_flag <> 0)"
                    + "   AND EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record n"
                    + "               WHERE n.record_no = s.record_id)");

            System.out.println();
            System.out.println("== 明细 record_id 为 NULL / 空串 ==");
            p(st, "record_id IS NULL     ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item"
                    + " WHERE del_flag = 0 AND record_id IS NULL");
            p(st, "record_id = ''        ", "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item"
                    + " WHERE del_flag = 0 AND record_id = ''");
        }
    }

    private static void p(Statement st, String label, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            System.out.println("  " + label + " = " + (rs.next() ? rs.getLong(1) : -1));
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            System.out.println("  " + label + " 【失败】"
                    + (m.length() > 60 ? m.substring(0, 60) : m));
        }
    }
}

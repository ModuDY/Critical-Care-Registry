import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：验证 {@code record_id} 是否等于上级表的 {@code record_no}（业务单号）。
 *
 * <p>前一探针发现：明细 {@code record_id} 形如 {@code 2024101300170495}（16 位），
 * 而上报表 {@code id} 是 19 位雪花 ID，两者不同域，故 JOIN id 必然 0 行。
 * 上报表还有个 {@code record_no}，按命名惯例它才是业务单号。
 * 本类验证这条关联是否成立——这是 stg_abs_record_item 能否补出 patient_id 的唯一出路。
 */
public class AbsRecordNoProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-record-no-probe.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("=== 上级表 record_no 样本 ===");
            sample(c, out, "SELECT record_no FROM " + SRC
                    + ".patient_abs_record WHERE record_no IS NOT NULL LIMIT 5");

            out.println("=== 关联验证：明细.record_id = 上级.record_no ===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                  + "JOIN " + SRC + ".patient_abs_record h ON i.record_id = h.record_no",
                    "关联成功的明细行数");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item",
                    "明细总行数");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                  + "LEFT JOIN " + SRC + ".patient_abs_record h ON i.record_id = h.record_no "
                  + "WHERE h.id IS NULL",
                    "关联不上的明细行数");

            out.println("=== 关联后能补出 patient_id 的行数 ===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                  + "JOIN " + SRC + ".patient_abs_record h ON i.record_id = h.record_no "
                  + "WHERE h.patient_id IS NOT NULL",
                    "有 patient_id 的明细行数");

            out.println("=== 关联后 report_time 可用性（血气时点应取它）===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                  + "JOIN " + SRC + ".patient_abs_record h ON i.record_id = h.record_no "
                  + "WHERE h.report_time IS NOT NULL",
                    "有 report_time 的明细行数");
        }
        System.out.println("已写入 abs-record-no-probe.txt");
    }

    private static void sample(Connection c, PrintWriter out, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(20);
            try (ResultSet rs = st.executeQuery(sql)) {
                StringBuilder sb = new StringBuilder("  ");
                while (rs.next()) {
                    sb.append(rs.getString(1)).append("  ");
                }
                out.println(sb.toString().trim());
            }
        } catch (SQLException e) {
            out.println("  失败 -> " + one(e.getMessage()));
        }
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + label + " = " + rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            out.println("  " + label + " 失败 -> " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

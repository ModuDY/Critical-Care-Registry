import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：查清 {@code patient_abs_record.record_no} 是否存在重复。
 *
 * <p>异常现象：按 {@code 明细.record_id = 上级.record_no} 关联得到 1,540,456 行，
 * 而明细本身只有 1,535,821 行——<b>关联后行数变多</b>只能是一个原因：
 * 上级表的 {@code record_no} 有重复，一行明细被匹配到多条上级单。
 *
 * <p>若带着这个重复去做抽取，同一份血气明细会被复制成多行，
 * 统计时血气指标计数直接翻倍。必须先量化重复程度再决定抽取写法。
 */
public class AbsRecordNoDupProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-record-no-dup.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record",
                    "上级表总行数（含已删除）");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record WHERE del_flag=0",
                    "上级表 del_flag=0 行数");
            scalar(c, out, "SELECT COUNT(DISTINCT record_no) FROM " + SRC + ".patient_abs_record",
                    "record_no 去重数");
            scalar(c, out,
                    "SELECT COUNT(DISTINCT record_no) FROM " + SRC + ".patient_abs_record WHERE del_flag=0",
                    "del_flag=0 时 record_no 去重数");

            out.println("=== 重复的 record_no 样本（出现次数 > 1）===");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);
                try (ResultSet rs = st.executeQuery(
                        "SELECT record_no, COUNT(*) AS n FROM " + SRC + ".patient_abs_record "
                      + "GROUP BY record_no HAVING COUNT(*) > 1 ORDER BY n DESC LIMIT 10")) {
                    while (rs.next()) {
                        out.println("  " + rs.getString(1) + " 出现 " + rs.getInt(2) + " 次");
                    }
                }
            } catch (SQLException e) {
                out.println("  失败 -> " + one(e.getMessage()));
            }

            out.println("=== 若只取 del_flag=0 且每单只取一条，能补出 patient_id 的比例 ===");
            // 用窗口函数思路：每个 record_no 取最大 id 的一条
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record h "
                  + "WHERE h.del_flag = 0 "
                  + "  AND h.id = (SELECT MAX(h2.id) FROM " + SRC + ".patient_abs_record h2 "
                  + "              WHERE h2.record_no = h.record_no AND h2.del_flag = 0)",
                    "去重后上级单数");

            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                  + "JOIN " + SRC + ".patient_abs_record h "
                  + "  ON i.record_id = h.record_no AND h.del_flag = 0 "
                  + "WHERE h.id = (SELECT MAX(h2.id) FROM " + SRC + ".patient_abs_record h2 "
                  + "              WHERE h2.record_no = h.record_no AND h2.del_flag = 0)",
                    "去重关联后明细行数（应 <= 明细总数）");
        }
        System.out.println("已写入 abs-record-no-dup.txt");
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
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

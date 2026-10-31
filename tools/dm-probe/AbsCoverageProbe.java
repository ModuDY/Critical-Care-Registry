import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 量化血气明细与上级单的关联覆盖率。
 *
 * <p>现象：JOIN 版抽取 20,000 行里只有 5,785 行拿到 sample_time（29%）。
 * 若这是全表真实情况，意味着 71% 的血气明细没有采样时间，
 * 血气类研究（P/F 比值、氧合指数）基本无法开展。
 *
 * <p>三种可能，必须分清：
 * <ol>
 *   <li>上级表 {@code record_no} 覆盖不全（数据本身缺失）；</li>
 *   <li>明细 {@code record_id} 指向别处（关联键选错）；</li>
 *   <li>上级表被 {@code del_flag=0} 过滤掉了（我加的过滤太严）。</li>
 * </ol>
 */
public class AbsCoverageProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-coverage.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("=== 基数 ===");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item",
                    "明细总行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item WHERE del_flag=0",
                    "明细 del_flag=0");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record",
                    "上级总行数");
            scalar(c, out, "SELECT COUNT(DISTINCT record_no) FROM " + SRC + ".patient_abs_record",
                    "上级 record_no 去重（含已删）");
            scalar(c, out, "SELECT COUNT(DISTINCT record_no) FROM " + SRC
                    + ".patient_abs_record WHERE del_flag=0",
                    "上级 record_no 去重（del_flag=0）");

            out.println();
            out.println("=== 覆盖率：明细 record_id 能否在上报表找到 ===");
            scalar(c, out,
                    "SELECT COUNT(DISTINCT i.record_id) FROM " + SRC + ".patient_abs_record_item i"
                  + " WHERE EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record p"
                  + "               WHERE p.record_no = i.record_id)",
                    "能匹配的明细 record_id 去重数（不过滤上级 del_flag）");
            scalar(c, out,
                    "SELECT COUNT(DISTINCT i.record_id) FROM " + SRC + ".patient_abs_record_item i"
                  + " WHERE EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record p"
                  + "               WHERE p.record_no = i.record_id AND p.del_flag = 0)",
                    "能匹配的明细 record_id 去重数（上级 del_flag=0）");
            scalar(c, out,
                    "SELECT COUNT(DISTINCT record_id) FROM " + SRC + ".patient_abs_record_item",
                    "明细 record_id 去重总数");

            out.println();
            out.println("=== 行覆盖率（按行数不是按单号）===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i"
                  + " JOIN " + SRC + ".patient_abs_record p ON p.record_no = i.record_id",
                    "能 JOIN 上的明细行数（不过滤）");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i"
                  + " JOIN " + SRC + ".patient_abs_record p"
                  + "   ON p.record_no = i.record_id AND p.del_flag = 0",
                    "能 JOIN 上的明细行数（上级 del_flag=0）");

            out.println();
            out.println("=== simple_time 的可空性 ===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record WHERE simple_time IS NULL",
                    "上级 simple_time 为 NULL 的行数");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record WHERE simple_time IS NOT NULL",
                    "上级 simple_time 非 NULL 的行数");

            out.println();
            out.println("=== 明细 record_id 样本（前 5 个无法匹配的）===");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);
                try (ResultSet rs = st.executeQuery(
                        "SELECT i.record_id FROM " + SRC + ".patient_abs_record_item i"
                      + " WHERE NOT EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record p"
                      + "                   WHERE p.record_no = i.record_id) LIMIT 5")) {
                    while (rs.next()) {
                        out.println("  " + rs.getString(1));
                    }
                }
            }
        }
        System.out.println("已写入 abs-coverage.txt");
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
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

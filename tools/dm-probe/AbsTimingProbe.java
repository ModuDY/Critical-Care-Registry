import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 定位 abs 抽取失败的具体环节：是 INSERT 慢，还是统计查询慢。
 *
 * <p>abs 是唯一仍失败的表（153 万明细 JOIN 16.6 万上级单）。候选瓶颈：
 * <ol>
 *   <li>{@code countSourceTotal} / {@code countWithFilter}：各一次全表 COUNT；</li>
 *   <li>{@code tallyUnmatched}：两条 EXISTS 子查询，各扫一遍 153 万；</li>
 *   <li>{@code insertInChunks}：16 轮，每轮都要重做
 *       {@code (SELECT record_no, MAX(simple_time) FROM 上级表 GROUP BY record_no)}。</li>
 * </ol>
 *
 * <p>分别计时，才知道该优化哪一处。只发 SELECT。
 */
public class AbsTimingProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String DETAIL = SRC + ".patient_abs_record_item s";
    private static final String PARENT = SRC + ".patient_abs_record";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-timing.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("--- 各项耗时（秒）---");
            time(out, c, "COUNT(*) 明细全表",
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item");

            time(out, c, "COUNT(*) del_flag=0",
                    "SELECT COUNT(*) FROM " + DETAIL + " WHERE s.del_flag = 0");

            time(out, c, "取本批最大 id（子查询版）",
                    "SELECT MAX(chunk_id) FROM (SELECT s.id AS chunk_id FROM " + DETAIL
                            + " WHERE s.del_flag = 0 ORDER BY s.id LIMIT 100000) t");

            time(out, c, "上级单 GROUP BY 去重（单次）",
                    "SELECT COUNT(*) FROM (SELECT record_no, MAX(simple_time) AS simple_time"
                            + " FROM " + PARENT + " WHERE del_flag = 0"
                            + " GROUP BY record_no) p");

            time(out, c, "归因规则1（作废单 EXISTS）",
                    "SELECT COUNT(*) FROM " + DETAIL + " WHERE (s.del_flag = 0) AND ("
                            + " EXISTS (SELECT 1 FROM " + PARENT + " d"
                            + " WHERE d.record_no = s.record_id AND d.del_flag <> 0)"
                            + " AND NOT EXISTS (SELECT 1 FROM " + PARENT + " a"
                            + " WHERE a.record_no = s.record_id AND a.del_flag = 0))");

            time(out, c, "归因规则2（孤儿 NOT EXISTS）",
                    "SELECT COUNT(*) FROM " + DETAIL + " WHERE (s.del_flag = 0) AND ("
                            + " NOT EXISTS (SELECT 1 FROM " + PARENT + " x"
                            + " WHERE x.record_no = s.record_id))");
        }
        System.out.println("已写入 abs-timing.txt");
    }

    private static void time(PrintWriter out, Connection c, String label, String sql) {
        long t0 = System.currentTimeMillis();
        long n = -1;
        String err = null;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(900);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    n = rs.getLong(1);
                }
            }
        } catch (Exception e) {
            err = one(e.getMessage());
        }
        long ms = System.currentTimeMillis() - t0;
        out.println("  " + String.format("%-34s", label)
                + String.format("%8.2f s", ms / 1000.0)
                + (err == null ? "  结果=" + n : "  失败: " + err));
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

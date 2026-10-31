import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 验证 JOIN 版血气抽取的性能与正确性（对比标量子查询版）。
 *
 * <p>前一次实测：标量子查询版 200 行耗时 8.1 秒、1000 行超时，
 * 原因是 {@code patient_abs_record.record_no} 无索引导致 DEPENDENT SUBQUERY 全表扫。
 * 本类验证改成「先按 record_no 聚合再 JOIN」后：
 * <ol>
 *   <li>速度是否可用；</li>
 *   <li>行数是否与明细数一致（不因 record_no 重复而放大）；</li>
 *   <li>sample_time 是否真的填上了（不是全 NULL）。</li>
 * </ol>
 */
public class AbsJoinPerfProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "joinprobe_" + System.currentTimeMillis() / 1000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-join-perf.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            String cols = "src_record_id, src_abs_record_id, sample_time, record_no, depart_code,"
                    + " item_code, item_name, item_value, item_unit, src_del_flag, src_del_time,"
                    + " load_batch";
            String select = "CAST(s.id AS VARCHAR(96)), CAST(s.record_id AS VARCHAR(96)),"
                    + " p.simple_time, p.record_no, CAST(s.depart_code AS VARCHAR(96)),"
                    + " CAST(s.item_code AS VARCHAR(96)), CAST(s.item_name AS VARCHAR(150)),"
                    + " CAST(s.item_value AS VARCHAR(1500)), CAST(s.item_unit AS VARCHAR(96)),"
                    + " CAST(s.del_flag AS VARCHAR(1)), s.del_time, '" + BATCH + "'";
            String from = SRC + ".patient_abs_record_item s"
                    + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time"
                    + "       FROM " + SRC + ".patient_abs_record"
                    + "       WHERE del_flag = 0 GROUP BY record_no) p"
                    + " ON p.record_no = s.record_id";
            String where = " WHERE (s.del_flag = 0)";

            for (int limit : new int[]{200, 2000, 20000}) {
                String sql = "INSERT INTO " + DB + ".stg_abs_record_item (" + cols + ")"
                        + " SELECT " + select + " FROM " + from + where
                        + " ORDER BY s.id LIMIT " + limit;
                out.println("=== 抽取上限 " + limit + " 行 ===");
                long t0 = System.currentTimeMillis();
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(180);
                    int n = st.executeUpdate(sql);
                    long ms = System.currentTimeMillis() - t0;
                    out.println("  写入 " + n + " 行，耗时 " + ms + " ms");

                    try (ResultSet rs = st.executeQuery(
                            "SELECT COUNT(*), COUNT(sample_time), COUNT(record_no)"
                          + " FROM " + DB + ".stg_abs_record_item WHERE load_batch='" + BATCH + "'")) {
                        if (rs.next()) {
                            out.println("  表内本批 " + rs.getLong(1) + " 行，"
                                    + "sample_time 非空 " + rs.getLong(2) + "，"
                                    + "record_no 非空 " + rs.getLong(3));
                        }
                    }
                    int d = st.executeUpdate("DELETE FROM " + DB + ".stg_abs_record_item"
                            + " WHERE load_batch='" + BATCH + "'");
                    out.println("  清理 " + d + " 行");
                } catch (SQLException e) {
                    out.println("  失败 " + e.getErrorCode() + " " + one(e.getMessage())
                            + "，耗时 " + (System.currentTimeMillis() - t0) + " ms");
                }
                out.println();
            }
        }
        System.out.println("已写入 abs-join-perf.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

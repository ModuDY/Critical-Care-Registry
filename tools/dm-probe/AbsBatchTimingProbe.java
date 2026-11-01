import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 真机逐批计时：用与 {@code StgExtractor} 完全相同的 INSERT + 游标推进，
 * 一批一批打点，看单批耗时是否随游标推进而上升。
 *
 * <p><b>为什么要逐批看：</b>{@code SlowJoinE2E} 里 abs 只插完 1 批（5 万行）就
 * 在 161 秒被服务端断开，而 doc_score 同样带 JOIN 却 63 秒整表通过。
 * 若单批耗时恒定，161 秒足够 8–10 批，说明问题不是「慢」而是某一批卡死；
 * 若逐批递增，说明游标越深代价越大。这两种结论对应完全不同的修法，
 * 不能靠猜。
 *
 * <p>为免长时间占用，最多跑 8 批，每批独立连接（与生产代码一致）。
 * 写临时批，跑完清理。
 */
public class AbsBatchTimingProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "bt_" + System.currentTimeMillis() / 1000;
    private static final int MAX_BATCH = 8;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("abs-batch-timing.txt"), StandardCharsets.UTF_8)) {

            String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
            out.println("load_batch = " + BATCH);
            out.println("socketTimeout=600000；每批独立连接；最多 " + MAX_BATCH + " 批");
            out.println();

            String from = SRC + ".patient_abs_record_item s"
                    + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                    + "             MAX(patient_id) AS patient_id,"
                    + "             COUNT(DISTINCT patient_id) AS patient_count"
                    + "       FROM " + SRC + ".patient_abs_record"
                    + "       WHERE del_flag = 0 GROUP BY record_no) p"
                    + "   ON p.record_no = s.record_id";
            // 注意：不含 insertExclusion（已改为 JOIN 表不生成），
            // 与 StgExtractor 现在的行为一致
            String where = "(s.del_flag = 0)";
            String cols = "(src_record_id, src_patient_id, abs_patient_count,"
                    + " src_abs_record_id, sample_time, record_no, depart_code,"
                    + " item_code, item_name, item_value, item_unit,"
                    + " src_del_flag, src_del_time, load_batch)";
            String select = "SELECT CAST(s.id AS VARCHAR(96)),"
                    + " CAST(p.patient_id AS VARCHAR(96)), p.patient_count,"
                    + " CAST(s.record_id AS VARCHAR(96)), p.simple_time, p.record_no,"
                    + " CAST(s.depart_code AS VARCHAR(96)), CAST(s.item_code AS VARCHAR(96)),"
                    + " CAST(s.item_name AS VARCHAR(150)), CAST(s.item_value AS VARCHAR(1500)),"
                    + " CAST(s.item_unit AS VARCHAR(96)), CAST(s.del_flag AS VARCHAR(1)),"
                    + " s.del_time, '" + BATCH + "'";

            String lastId = null;
            long grand = 0;
            for (int b = 1; b <= MAX_BATCH; b++) {
                String w = where + (lastId == null ? "" : " AND s.id > '" + lastId + "'");
                String insert = "INSERT INTO " + DB + ".stg_abs_record_item " + cols
                        + " " + select + " FROM " + from + " WHERE (" + w + ")"
                        + " ORDER BY s.id LIMIT 50000";
                String cursor = "SELECT MAX(chunk_id) FROM ("
                        + "SELECT s.id AS chunk_id FROM " + from
                        + " WHERE (" + w + ") ORDER BY s.id LIMIT 50000) t";

                long t0 = System.currentTimeMillis();
                int n;
                String next;
                try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
                    try (Statement st = c.createStatement()) {
                        st.setQueryTimeout(300);
                        n = st.executeUpdate(insert);
                    }
                    long ti = System.currentTimeMillis() - t0;
                    long t1 = System.currentTimeMillis();
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery(cursor)) {
                        next = rs.next() ? rs.getString(1) : null;
                    }
                    long tc = System.currentTimeMillis() - t1;
                    grand += n;
                    out.println("  第 " + b + " 批  插入 " + n + " 行，INSERT " + ti
                            + " ms，游标 " + tc + " ms，合计 " + (ti + tc) + " ms"
                            + "，游标值 " + next);
                } catch (Exception e) {
                    out.println("  第 " + b + " 批【失败】"
                            + (System.currentTimeMillis() - t0) + " ms  " + one(e));
                    break;
                }
                if (n < 50000 || next == null) {
                    out.println("  已到末批（n=" + n + "）");
                    break;
                }
                lastId = next;
            }
            out.println();
            out.println("  累计写入 " + grand + " 行");

            // 清理
            try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
                 Statement st = c.createStatement()) {
                int d = st.executeUpdate("DELETE FROM " + DB + ".stg_abs_record_item"
                        + " WHERE load_batch = '" + BATCH + "'");
                out.println("  清理 " + d + " 行");
            } catch (Exception e) {
                out.println("  【清理失败】需手工删 load_batch='" + BATCH + "': " + one(e));
            }
        }
        System.out.println("已写入 abs-batch-timing.txt");
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }
}

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 终局实验：完全复刻 {@link com.ccr.etl.stg.StgExtractor} 为血气生成的 INSERT，
 * 只改 socketTimeout，确认根因就是「单批耗时越过 socketTimeout」。
 *
 * <p><b>为什么还要再做一次：</b>上一版 {@link SocketTimeoutProof} 只用 JOIN 不带的
 * 简版 INSERT，13.8 秒在 15 秒内侥幸通过，把我引向「连接生命周期」这个错误结论。
 * 真实的 INSERT 还多两处开销：
 * <ol>
 *   <li>{@code insertExclusion()} 会把 quarantined 规则的判定条件作为
 *       {@code NOT (...)} 拼进 WHERE——血气的孤儿规则是 {@code NOT EXISTS}，
 *       单跑 4.7 秒；</li>
 *   <li>每批插完还要跑一次游标查询取本批最大 id。</li>
 * </ol>
 * 13.5（JOIN）+ 4.7（排除条件）≈ 18 秒 > 15 秒，这才是它必断的原因。
 * 组A「侥幸通过」恰恰说明边界就在 15 秒附近，任何抖动都会让它时成时败。
 */
public class ExactInsertProof {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "ex_" + System.currentTimeMillis() / 1000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("exact-insert-proof.txt"), StandardCharsets.UTF_8)) {

            out.println("load_batch = " + BATCH);
            out.println("复刻 StgExtractor 为 abs 生成的 INSERT（含隔离排除条件）");
            out.println();

            out.println("=== 组A：socketTimeout=15000（站点原配置）===");
            run(out, DmEnv.myUrl());

            out.println();
            out.println("=== 组B：socketTimeout=600000（只改这一项）===");
            run(out, DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000"));
        }
        System.out.println("已写入 exact-insert-proof.txt");
    }

    private static void run(PrintWriter out, String url) {
        // 与 StgExtractor.insertInChunks 生成的形态逐字一致：
        //   filter = (s.del_flag = 0) AND NOT (孤儿规则)
        String exclusion = "NOT (NOT EXISTS (SELECT 1 FROM " + SRC + ".patient_abs_record x"
                + "         WHERE x.record_no = s.record_id))";
        String sql = "INSERT INTO " + DB + ".stg_abs_record_item"
                + " (src_record_id, src_patient_id, abs_patient_count,"
                + "  src_abs_record_id, sample_time, record_no, depart_code,"
                + "  item_code, item_name, item_value, item_unit,"
                + "  src_del_flag, src_del_time, load_batch)"
                + " SELECT CAST(s.id AS VARCHAR(96)), CAST(p.patient_id AS VARCHAR(96)),"
                + "  p.patient_count, CAST(s.record_id AS VARCHAR(96)),"
                + "  p.simple_time, p.record_no, CAST(s.depart_code AS VARCHAR(96)),"
                + "  CAST(s.item_code AS VARCHAR(96)), CAST(s.item_name AS VARCHAR(150)),"
                + "  CAST(s.item_value AS VARCHAR(1500)), CAST(s.item_unit AS VARCHAR(96)),"
                + "  CAST(s.del_flag AS VARCHAR(1)), s.del_time, '" + BATCH + "'"
                + " FROM " + SRC + ".patient_abs_record_item s"
                + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                + "             MAX(patient_id) AS patient_id,"
                + "             COUNT(DISTINCT patient_id) AS patient_count"
                + "       FROM " + SRC + ".patient_abs_record"
                + "       WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE ((s.del_flag = 0) AND " + exclusion + ")"
                + " ORDER BY s.id LIMIT 50000";

        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            int n = st.executeUpdate(sql);
            out.println("  成功：写入 " + n + " 行，" + (System.currentTimeMillis() - t0) + " ms");
        } catch (Exception e) {
            out.println("  失败：" + (System.currentTimeMillis() - t0) + " ms  " + one(e));
        }
        cleanup(out, url);
    }

    private static void cleanup(PrintWriter out, String url) {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            int n = st.executeUpdate("DELETE FROM " + DB + ".stg_abs_record_item"
                    + " WHERE load_batch = '" + BATCH + "'");
            out.println("  清理 " + n + " 行");
        } catch (Exception e) {
            out.println("  【清理失败】需手工删 load_batch='" + BATCH + "': " + one(e));
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 决定性实验：同一批 INSERT ... SELECT，只改 socketTimeout，看能否成功。
 *
 * <p><b>要推翻或坐实一个结论。</b>上一轮我把 A 院大表失败归因为
 * 「单连接总生命周期有约 15 秒限制，非配置项」，据此改成「每批新连接」。
 * 改完 crrt 80 万过了，abs 153 万仍然失败。
 *
 * <p>本轮逐步计时显示每条 COUNT 只要 1–11 秒，全都远低于 15 秒；
 * 而站点配置里的 JDBC URL 是
 * {@code ...?connectTimeout=8000&socketTimeout=15000}。
 * {@code socketTimeout} 的定义是「服务端多久没有发出任何字节就断开」——
 * 而 {@code INSERT ... SELECT} 在写完全部行之前<b>一个字节都不返回</b>。
 * 于是任何超过 15 秒的插入都会被驱动单方面切断，报 {@code Socket timeout}，
 * 且和 {@code wait_timeout} / {@code net_write_timeout} / {@code max_statement_time}
 * 全都无关——这解释了我之前查遍服务端配置却「怎么都对不上」的原因。
 *
 * <p>本探针用同一个 INSERT 跑两组：短 socketTimeout 与长 socketTimeout。
 * 若短的失败、长的成功，根因就确定了，且修复方式也随之确定
 * （不是改代码逻辑，而是让连接的 socketTimeout 大于单批耗时）。
 *
 * <p>写完即删，不留数据。
 */
public class SocketTimeoutProof {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "st_" + System.currentTimeMillis() / 1000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("socket-timeout-proof.txt"), StandardCharsets.UTF_8)) {

            out.println("load_batch = " + BATCH);
            out.println();

            // abs 的 JOIN 形态：与 StgMappings.abs() 一致
            String select = "SELECT CAST(s.id AS VARCHAR(96)),"
                    + " CAST(p.patient_id AS VARCHAR(96)), p.patient_count,"
                    + " CAST(s.record_id AS VARCHAR(96)), p.simple_time, p.record_no,"
                    + " CAST(s.depart_code AS VARCHAR(96)), CAST(s.item_code AS VARCHAR(96)),"
                    + " CAST(s.item_name AS VARCHAR(150)), CAST(s.item_value AS VARCHAR(1500)),"
                    + " CAST(s.item_unit AS VARCHAR(96)), CAST(s.del_flag AS VARCHAR(1)),"
                    + " s.del_time, '" + BATCH + "'";
            String from = " FROM " + SRC + ".patient_abs_record_item s"
                    + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                    + "             MAX(patient_id) AS patient_id,"
                    + "             COUNT(DISTINCT patient_id) AS patient_count"
                    + "       FROM " + SRC + ".patient_abs_record"
                    + "       WHERE del_flag = 0 GROUP BY record_no) p"
                    + "   ON p.record_no = s.record_id"
                    + " WHERE (s.del_flag = 0)";
            String cols = "(src_record_id, src_patient_id, abs_patient_count,"
                    + " src_abs_record_id, sample_time, record_no, depart_code,"
                    + " item_code, item_name, item_value, item_unit,"
                    + " src_del_flag, src_del_time, load_batch)";
            String insert = "INSERT INTO " + DB + ".stg_abs_record_item " + cols
                    + " " + select + from + " ORDER BY s.id LIMIT 50000";

            // 站点原始配置（socketTimeout=15000）
            out.println("=== 组A：站点原始 socketTimeout=15000（每批 5 万行）===");
            run(out, baseUrl(), insert, "组A");

            // 只把 socketTimeout 放大到 10 分钟，其余参数完全不变
            out.println();
            out.println("=== 组B：socketTimeout=600000，其余参数不变 ===");
            run(out, baseUrl().replace("socketTimeout=15000", "socketTimeout=600000"),
                    insert, "组B");

            // 组B 若成功，再验证「同一连接连跑多批」是否也能过——
            // 这直接推翻「必须每批新连接」的结论
            out.println();
            out.println("=== 组C：同一连接连跑 4 批（socketTimeout=600000）===");
            runMulti(out, baseUrl().replace("socketTimeout=15000", "socketTimeout=600000"));
        }
        System.out.println("已写入 socket-timeout-proof.txt");
    }

    private static String baseUrl() {
        return DmEnv.myUrl();
    }

    private static void run(PrintWriter out, String url, String sql, String tag) {
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            int n = st.executeUpdate(sql);
            out.println("  成功：写入 " + n + " 行，" + (System.currentTimeMillis() - t0) + " ms");
        } catch (Exception e) {
            out.println("  失败：" + (System.currentTimeMillis() - t0) + " ms  " + one(e));
        }
        cleanup(out, url, tag);
    }

    private static void runMulti(PrintWriter out, String url) {
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            for (int i = 1; i <= 4; i++) {
                String sql = "INSERT INTO " + DB + ".stg_abs_record_item"
                        + " (src_record_id, src_patient_id, abs_patient_count,"
                        + "  src_abs_record_id, sample_time, record_no, depart_code,"
                        + "  item_code, item_name, item_value, item_unit,"
                        + "  src_del_flag, src_del_time, load_batch)"
                        + " SELECT CAST(s.id AS VARCHAR(96)), CAST(p.patient_id AS VARCHAR(96)),"
                        + "  p.patient_count, CAST(s.record_id AS VARCHAR(96)),"
                        + "  p.simple_time, p.record_no, CAST(s.depart_code AS VARCHAR(96)),"
                        + "  CONCAT('mx', CAST(s.item_code AS VARCHAR(96))),"
                        + "  CAST(s.item_name AS VARCHAR(150)), CAST(s.item_value AS VARCHAR(1500)),"
                        + "  CAST(s.item_unit AS VARCHAR(96)), CAST(s.del_flag AS VARCHAR(1)),"
                        + "  s.del_time, '" + BATCH + "_" + i + "'"
                        + " FROM " + SRC + ".patient_abs_record_item s"
                        + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                        + "             MAX(patient_id) AS patient_id,"
                        + "             COUNT(DISTINCT patient_id) AS patient_count"
                        + "       FROM " + SRC + ".patient_abs_record"
                        + "       WHERE del_flag = 0 GROUP BY record_no) p"
                        + "   ON p.record_no = s.record_id"
                        + " WHERE (s.del_flag = 0)"
                        + " ORDER BY s.id LIMIT 50000 OFFSET " + ((i - 1) * 50000);
                long b0 = System.currentTimeMillis();
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(600);
                    int n = st.executeUpdate(sql);
                    out.println("  第 " + i + " 批：写入 " + n + " 行，"
                            + (System.currentTimeMillis() - b0) + " ms"
                            + "（连接已存活 " + (System.currentTimeMillis() - t0) + " ms）");
                }
            }
            out.println("  同一连接连跑 4 批全部成功");
        } catch (Exception e) {
            out.println("  失败：" + (System.currentTimeMillis() - t0) + " ms  " + one(e));
        }
        cleanup(out, url, "");
    }

    private static void cleanup(PrintWriter out, String url, String tag) {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            int n = st.executeUpdate("DELETE FROM " + DB + ".stg_abs_record_item"
                    + " WHERE load_batch LIKE '" + BATCH + "%'");
            out.println("  清理 " + n + " 行" + (tag.isEmpty() ? "" : "（" + tag + "）"));
        } catch (Exception e) {
            out.println("  【清理失败】需手工删 load_batch LIKE '" + BATCH + "%': " + one(e));
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}

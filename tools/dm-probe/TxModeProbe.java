import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 复现 {@code StgExtractor.insertInChunks} 的批处理形态，逐项变量对照。
 *
 * <p><b>要解释的矛盾：</b>{@code AbsBatchTimingProbe} 用默认 autocommit 跑 8 批、
 * 每批 8.6 秒全部成功（共 40 万行）；而 {@code StgExtractor} 跑同一张表，
 * 161 秒却只落库 1 批。两者用的 SQL 完全相同，差别只有连接的开法：
 * <pre>
 *   探针       ：自动提交，每批新连接
 *   StgExtractor：setAutoCommit(false) + commit()，每批新连接
 * </pre>
 * 若把前者改成后者就复现「只成 1 批」，那根因就是显式事务本身
 * （MariaDB 在 autocommit=0 下 INSERT ... SELECT 的 undo/锁行为不同）。
 * 若不复现，问题就在别处，不能用这个解释去改代码。
 *
 * <p>三组对照，各跑 3 批，便于快速看出分叉点。写完清理。
 */
public class TxModeProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "tx_" + System.currentTimeMillis() / 1000;
    private static final int BATCHES = 3;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("tx-mode.txt"), StandardCharsets.UTF_8)) {

            String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
            out.println("load_batch = " + BATCH + "，每组 " + BATCHES + " 批 × 5 万行");
            out.println();

            out.println("=== 组A：autocommit=1，每批新连接（照 AbsBatchTimingProbe）===");
            cleanup(out, url);
            run(out, url, false);

            out.println();
            out.println("=== 组B：autocommit=0 + commit，每批新连接（照 StgExtractor）===");
            cleanup(out, url);
            run(out, url, true);

            out.println();
            out.println("=== 组C：autocommit=0 + commit，同一连接连跑（排除建连影响）===");
            cleanup(out, url);
            runSameConn(out, url);

            cleanup(out, url);
        }
        System.out.println("已写入 tx-mode.txt");
    }

    private static void run(PrintWriter out, String url, boolean tx) {
        String lastId = null;
        for (int b = 1; b <= BATCHES; b++) {
            long t0 = System.currentTimeMillis();
            try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
                if (tx) {
                    c.setAutoCommit(false);
                }
                int n;
                String next;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(300);
                    n = st.executeUpdate(insertSql(lastId, b));
                }
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(cursorSql(lastId))) {
                    next = rs.next() ? rs.getString(1) : null;
                }
                if (tx) {
                    c.commit();
                }
                out.println("  第 " + b + " 批  " + n + " 行，" + (System.currentTimeMillis() - t0)
                        + " ms，游标 " + next);
                if (n < 50000 || next == null) {
                    break;
                }
                lastId = next;
            } catch (Exception e) {
                out.println("  第 " + b + " 批【失败】" + (System.currentTimeMillis() - t0)
                        + " ms  " + one(e));
                return;
            }
        }
    }

    private static void runSameConn(PrintWriter out, String url) {
        String lastId = null;
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setAutoCommit(false);
            for (int b = 1; b <= BATCHES; b++) {
                long b0 = System.currentTimeMillis();
                int n;
                String next;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(300);
                    n = st.executeUpdate(insertSql(lastId, b));
                }
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(cursorSql(lastId))) {
                    next = rs.next() ? rs.getString(1) : null;
                }
                c.commit();
                out.println("  第 " + b + " 批  " + n + " 行，"
                        + (System.currentTimeMillis() - b0) + " ms（连接已存活 "
                        + (System.currentTimeMillis() - t0) + " ms），游标 " + next);
                if (n < 50000 || next == null) {
                    break;
                }
                lastId = next;
            }
        } catch (Exception e) {
            out.println("  【失败】" + (System.currentTimeMillis() - t0) + " ms  " + one(e));
        }
    }

    private static String insertSql(String lastId, int b) {
        String w = "(s.del_flag = 0)"
                + (lastId == null ? "" : " AND s.id > '" + lastId + "'");
        return "INSERT INTO " + DB + ".stg_abs_record_item"
                + " (src_record_id, src_patient_id, abs_patient_count,"
                + "  src_abs_record_id, sample_time, record_no, depart_code,"
                + "  item_code, item_name, item_value, item_unit,"
                + "  src_del_flag, src_del_time, load_batch)"
                + " SELECT CAST(s.id AS VARCHAR(96)), CAST(p.patient_id AS VARCHAR(96)),"
                + "  p.patient_count, CAST(s.record_id AS VARCHAR(96)), p.simple_time, p.record_no,"
                + "  CAST(s.depart_code AS VARCHAR(96)), CAST(s.item_code AS VARCHAR(96)),"
                + "  CAST(s.item_name AS VARCHAR(150)), CAST(s.item_value AS VARCHAR(1500)),"
                + "  CAST(s.item_unit AS VARCHAR(96)), CAST(s.del_flag AS VARCHAR(1)),"
                + "  s.del_time, '" + BATCH + "'"
                + " FROM " + SRC + ".patient_abs_record_item s"
                + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                + "             MAX(patient_id) AS patient_id,"
                + "             COUNT(DISTINCT patient_id) AS patient_count"
                + "       FROM " + SRC + ".patient_abs_record"
                + "       WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE (" + w + ") ORDER BY s.id LIMIT 50000";
    }

    private static String cursorSql(String lastId) {
        String w = "(s.del_flag = 0)"
                + (lastId == null ? "" : " AND s.id > '" + lastId + "'");
        return "SELECT MAX(chunk_id) FROM ("
                + "SELECT s.id AS chunk_id FROM " + SRC + ".patient_abs_record_item s"
                + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                + "             MAX(patient_id) AS patient_id,"
                + "             COUNT(DISTINCT patient_id) AS patient_count"
                + "       FROM " + SRC + ".patient_abs_record"
                + "       WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE (" + w + ") ORDER BY s.id LIMIT 50000) t";
    }

    private static void cleanup(PrintWriter out, String url) {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            int n = st.executeUpdate("DELETE FROM " + DB + ".stg_abs_record_item"
                    + " WHERE load_batch = '" + BATCH + "'");
            out.println();
            out.println("  清理 " + n + " 行");
        } catch (Exception e) {
            out.println("  【清理失败】需手工删 load_batch='" + BATCH + "': " + one(e));
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }
}

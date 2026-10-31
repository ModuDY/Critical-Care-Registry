import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 实测：单批 50 万行的真实耗时与是否成功，验证「调大批次」能否解决问题。
 *
 * <p><b>背景数据：</b>1 万行 14.68s（681 行/秒）、5 万行 15.01s（3331 行/秒）。
 * 5 万只比 1 万多 0.3 秒，说明存在约 14 秒的<b>固定开销</b>——
 * 每次 INSERT 都要重做 {@code (SELECT ... GROUP BY record_no)} 那个聚合。
 *
 * <p>因此批次越大摊销越好。153 万行：
 * <ul>
 *   <li>10 万一批 = 16 批，固定开销 16×14 ≈ 224 秒；</li>
 *   <li>50 万一批 = 4 批，固定开销 4×14 ≈ 56 秒。</li>
 * </ul>
 * 差值 168 秒，足以决定是否撞上 {@code net_write_timeout}。
 *
 * <p>本探针直接测 50 万一批能否在合理时间内完成，不猜测。
 */
public class AbsLargeChunkProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "chunk_probe";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-large-chunk.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            c.setAutoCommit(true);
            String target = DB + ".stg_abs_record_item";
            String detail = SRC + ".patient_abs_record_item s";
            String parent = SRC + ".patient_abs_record";

            clean(c, target);

            String cols = "src_record_id, src_abs_record_id, sample_time, record_no,"
                    + " depart_code, item_code, item_name, item_value, item_unit,"
                    + " src_del_flag, src_del_time, load_batch";
            String selectExpr = "CAST(s.id AS VARCHAR(96)), CAST(s.record_id AS VARCHAR(96)),"
                    + " p.simple_time, p.record_no, CAST(s.depart_code AS VARCHAR(96)),"
                    + " CAST(s.item_code AS VARCHAR(96)), CAST(s.item_name AS VARCHAR(150)),"
                    + " CAST(s.item_value AS VARCHAR(1500)), CAST(s.item_unit AS VARCHAR(96)),"
                    + " CAST(s.del_flag AS VARCHAR(1)), s.del_time, '" + BATCH + "'";
            String from = detail
                    + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time FROM " + parent
                    + "       WHERE del_flag = 0 GROUP BY record_no) p"
                    + "   ON p.record_no = s.record_id";

            // 连续跑 4 批 × 40 万，模拟全量，观察是否中途断开
            int chunk = 400_000;
            long grand = 0;
            String lastId = null;
            long tAll = System.currentTimeMillis();

            for (int i = 1; i <= 5; i++) {
                StringBuilder where = new StringBuilder("s.del_flag = 0");
                if (lastId != null) {
                    where.append(" AND s.id > '").append(lastId).append("'");
                }
                String sql = "INSERT INTO " + target + " (" + cols + ")"
                        + " SELECT " + selectExpr + " FROM " + from
                        + " WHERE " + where + " ORDER BY s.id LIMIT " + chunk;

                long t0 = System.currentTimeMillis();
                int n;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(1800);
                    n = st.executeUpdate(sql);
                } catch (Exception e) {
                    out.println("  第 " + i + " 批【失败】" + one(e.getMessage()));
                    break;
                }
                long ms = System.currentTimeMillis() - t0;
                grand += n;

                // 取本批最大 id 作游标
                String cursorSql = "SELECT MAX(id) FROM (SELECT s.id AS id FROM " + detail
                        + " JOIN (SELECT record_no FROM " + parent
                        + "       WHERE del_flag = 0 GROUP BY record_no) p"
                        + "   ON p.record_no = s.record_id"
                        + " WHERE " + where + " ORDER BY s.id LIMIT " + chunk + ") t";
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(cursorSql)) {
                    lastId = rs.next() ? rs.getString(1) : null;
                }

                out.println("  第 " + i + " 批：" + n + " 行，" + String.format("%.1f s", ms / 1000.0)
                        + "，累计 " + grand + "，游标=" + lastId);
                if (n < chunk) {
                    out.println("  （不足一批，已到末尾）");
                    break;
                }
            }

            long totalMs = System.currentTimeMillis() - tAll;
            out.println("--- 合计 " + grand + " 行，" + String.format("%.1f s", totalMs / 1000.0)
                    + "，平均 " + String.format("%.0f", grand / (totalMs / 1000.0)) + " 行/秒 ---");

            long inTable = count(c, "SELECT COUNT(*) FROM " + target
                    + " WHERE load_batch = '" + BATCH + "'");
            out.println("  目标表实际行数 = " + inTable + "（应等于 " + grand + "）");

            clean(c, target);
            out.println("--- 已清理 ---");
        }
        System.out.println("已写入 abs-large-chunk.txt");
    }

    private static void clean(Connection c, String target) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            while (true) {
                int n = st.executeUpdate("DELETE FROM " + target
                        + " WHERE load_batch = '" + BATCH + "' LIMIT 100000");
                if (n < 100000) {
                    break;
                }
            }
        } catch (Exception e) {
            System.out.println("  清理失败: " + one(e.getMessage()));
        }
    }

    private static long count(Connection c, String sql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            st.setQueryTimeout(600);
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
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

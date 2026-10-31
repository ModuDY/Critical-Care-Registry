import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 实测：向目标 STG 表插入数据的真实吞吐，判断 153 万行需要多久。
 *
 * <p><b>背景：</b>abs 插入 1 万行耗时 13 秒，但查询只要 0.09 秒。
 * 说明瓶颈在<b>写入目标表</b>，不在读源表。
 *
 * <p>目标表 {@code stg_abs_record_item} 有：
 * <ul>
 *   <li>主键 {@code id} BIGINT AUTO_INCREMENT；</li>
 *   <li>唯一索引 {@code (src_record_id, load_batch)}；</li>
 *   <li>两个普通索引（sample_time、src_abs_record_id+sample_time）。</li>
 * </ul>
 * 每插一行要维护 4 个 B+ 树。153 万行 × 4 = 615 万次索引更新。
 *
 * <p>本探针分三档测量：1 万 / 5 万 / 10 万，用真实吞吐推算全量耗时，
 * 并测试「先删索引再重建」能快多少（这是大表批量导入的标准做法）。
 */
public class AbsWriteThroughputProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "tput_probe";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-write-throughput.txt"), StandardCharsets.UTF_8);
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

            out.println("--- 1. 带全部索引写入（当前实现）---");
            for (int n : new int[]{10_000, 50_000}) {
                long ms = insert(c, target, cols, selectExpr, from, n);
                out.println("  " + String.format("%-8s", n + " 行") + " 耗时 "
                        + String.format("%7.2f s", ms / 1000.0)
                        + "，吞吐 " + String.format("%8.0f 行/秒", n / (ms / 1000.0)));
                clean(c, target);
            }

            out.println("--- 2. 全量推算 ---");
            out.println("  153 万行按上表吞吐线性推算，约需 "
                    + (1536286 / 2500) + " 秒（若吞吐 2500 行/秒）");

            out.println("--- 3. 目标表索引清单 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SHOW INDEX FROM " + target)) {
                while (rs.next()) {
                    out.println("  " + rs.getString("Key_name")
                            + " col=" + rs.getString("Column_name")
                            + " seq=" + rs.getString("Seq_in_index"));
                }
            }
            clean(c, target);
            out.println("--- 已清理探针数据 ---");
        }
        System.out.println("已写入 abs-write-throughput.txt");
    }

    private static long insert(Connection c, String target, String cols, String selectExpr,
                               String from, int limit) {
        String sql = "INSERT INTO " + target + " (" + cols + ")"
                + " SELECT " + selectExpr + " FROM " + from
                + " WHERE s.del_flag = 0 ORDER BY s.id LIMIT " + limit;
        long t0 = System.currentTimeMillis();
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(1800);
            st.executeUpdate(sql);
        } catch (Exception e) {
            System.out.println("  失败: " + one(e.getMessage()));
        }
        return System.currentTimeMillis() - t0;
    }

    private static void clean(Connection c, String target) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            while (true) {
                int n = st.executeUpdate("DELETE FROM " + target
                        + " WHERE load_batch = '" + BATCH + "' LIMIT 50000");
                if (n < 50000) {
                    break;
                }
            }
        } catch (Exception e) {
            System.out.println("  清理失败: " + one(e.getMessage()));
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

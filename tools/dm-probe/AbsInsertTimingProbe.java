import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读+可控写入：实测 abs 单批 INSERT ... SELECT 的耗时，定位真正瓶颈。
 *
 * <p>上一步已排除统计查询（全部 5 秒内）。剩下唯一可能是 INSERT 本身。
 * 这里按与 {@code StgExtractor} 完全相同的 SQL 形态插入一小批，计时后立即回滚，
 * 不留下数据。
 *
 * <p>分两种写法对比：
 * <ol>
 *   <li><b>相关子查询形态</b>（含 GROUP BY 子查询 JOIN）；</li>
 *   <li><b>先物化上级表再 JOIN</b>：把 16 万行的去重结果落临时表，之后的每批都 JOIN 小表。</li>
 * </ol>
 * 若第 2 种显著快于第 1 种，说明瓶颈在「每批重算聚合」，应改为物化一次。
 */
public class AbsInsertTimingProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "timing_probe";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-insert-timing.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            c.setAutoCommit(false);

            String target = DB + ".stg_abs_record_item";
            String detail = SRC + ".patient_abs_record_item s";
            String parent = SRC + ".patient_abs_record";

            // 清理可能残留
            try (Statement st = c.createStatement()) {
                st.executeUpdate("DELETE FROM " + target + " WHERE load_batch = '" + BATCH + "'");
            }
            c.commit();

            String cols = "src_record_id, src_abs_record_id, sample_time, record_no,"
                    + " depart_code, item_code, item_name, item_value, item_unit,"
                    + " src_del_flag, src_del_time, load_batch";

            String selectExpr = "CAST(s.id AS VARCHAR(96)), CAST(s.record_id AS VARCHAR(96)),"
                    + " p.simple_time, p.record_no, CAST(s.depart_code AS VARCHAR(96)),"
                    + " CAST(s.item_code AS VARCHAR(96)), CAST(s.item_name AS VARCHAR(150)),"
                    + " CAST(s.item_value AS VARCHAR(1500)), CAST(s.item_unit AS VARCHAR(96)),"
                    + " CAST(s.del_flag AS VARCHAR(1)), s.del_time, '" + BATCH + "'";

            out.println("--- A 写法：含 GROUP BY 子查询（与当前实现一致）---");
            String joinA = detail
                    + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time FROM " + parent
                    + "       WHERE del_flag = 0 GROUP BY record_no) p"
                    + "   ON p.record_no = s.record_id";
            timeInsert(out, c, target, cols, selectExpr, joinA, 10000);

            out.println("--- B 写法：先物化上级表，再 JOIN 小表 ---");
            try (Statement st = c.createStatement()) {
                // 连接串不含库名，临时表必须显式指定 schema（否则 1046 No database selected）
                String tmp = DB + ".tmp_abs_parent";
                st.execute("DROP TEMPORARY TABLE IF EXISTS " + tmp);
                long t0 = System.currentTimeMillis();
                st.execute("CREATE TEMPORARY TABLE " + tmp + " AS"
                        + " SELECT record_no, MAX(simple_time) AS simple_time"
                        + " FROM " + parent + " WHERE del_flag = 0 GROUP BY record_no");
                long t1 = System.currentTimeMillis();
                out.println("  物化耗时 = " + String.format("%.2f s", (t1 - t0) / 1000.0));

                long cnt;
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tmp)) {
                    cnt = rs.next() ? rs.getLong(1) : -1;
                }
                out.println("  物化行数 = " + cnt);
                st.execute("CREATE INDEX idx_tmp_parent_no ON " + tmp + " (record_no)");
            }
            String joinB = detail + " JOIN " + DB + ".tmp_abs_parent p ON p.record_no = s.record_id";
            timeInsert(out, c, target, cols, selectExpr, joinB, 10000);

            // 清理临时表与探针数据
            try (Statement st = c.createStatement()) {
                st.executeUpdate("DELETE FROM " + target + " WHERE load_batch = '" + BATCH + "'");
                st.execute("DROP TEMPORARY TABLE IF EXISTS " + DB + ".tmp_abs_parent");
            }
            c.commit();
            out.println("--- 已清理探针数据 ---");
        }
        System.out.println("已写入 abs-insert-timing.txt");
    }

    private static void timeInsert(PrintWriter out, Connection c, String target, String cols,
                                   String selectExpr, String fromClause, int limit) {
        String sql = "INSERT INTO " + target + " (" + cols + ")"
                + " SELECT " + selectExpr + " FROM " + fromClause
                + " WHERE s.del_flag = 0 ORDER BY s.id LIMIT " + limit;
        long t0 = System.currentTimeMillis();
        int n = -1;
        String err = null;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(900);
            n = st.executeUpdate(sql);
            c.commit();
        } catch (Exception e) {
            err = one(e.getMessage());
            try {
                c.rollback();
            } catch (Exception ignored) {
                // 回滚失败不影响结论
            }
        }
        long ms = System.currentTimeMillis() - t0;
        out.println("  插入 " + limit + " 行耗时 = " + String.format("%.2f s", ms / 1000.0)
                + (err == null ? "  实际插入=" + n : "  失败: " + err));
        // 每轮结束清掉，避免两种写法互相影响
        try (Statement st = c.createStatement()) {
            st.executeUpdate("DELETE FROM " + target + " WHERE load_batch = '" + BATCH + "'");
            c.commit();
        } catch (Exception ignored) {
            // 清不掉由最后的清理兜底
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

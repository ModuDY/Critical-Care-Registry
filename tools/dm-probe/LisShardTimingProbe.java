import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 诊断 A 院 LIS 分片抽取为何在 91 秒时被服务端断开。
 *
 * <p><b>已知：</b>全量抽取落库 30 万行后报 {@code Connection is closed}
 * （不是 {@code Socket timeout}——后者是客户端超时，前者是服务端主动关闭）。
 * LIS 每片应有约 140 万行、批量已降到 5,000。
 *
 * <p><b>要分清两种可能：</b>
 * <ol>
 *   <li><b>单批超时</b>：某批 5,000 行耗时远大于 3.3 秒（索引退化/回表变慢），
 *       被 socketTimeout 切断。验证：逐批计时，看是否突然变大。</li>
 *   <li><b>服务端资源限制</b>：如 max_execution_time 生效、临时表写满、
 *       或服务端 kill 了这条会话。验证：查 Aborted_clients，
 *       并按 check_time 分段独立跑几批，看是否固定在同一时间点断。</li>
 * </ol>
 *
 * <p>本探针按 check_time 游标逐批跑，每批记录耗时；只读源表、不写目标表。
 */
public class LisShardTimingProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final int CHUNK = 5_000;
    private static final int MAX_BATCH = 40;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("lis-shard-timing.txt"), StandardCharsets.UTF_8)) {

            String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
            out.println("socketTimeout=600000（放大，先确认是不是单批超时）");
            out.println("每批 " + CHUNK + " 行，最多 " + MAX_BATCH + " 批");
            out.println();

            for (String code : new String[]{"502227", "502330", "502338"}) {
                out.println("=== code " + code + " ===");
                shard(out, url, code);
                out.println();
            }
        }
        System.out.println("已写入 lis-shard-timing.txt");
    }

    private static void shard(PrintWriter out, String url, String code) {
        // 只取 COUNT + 分页计时，不搬列（搬列才是慢的来源，这里先看骨架代价）
        String where = "lis_item_code = '" + code + "' AND check_time >= '2024-10-01'";
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            long t0 = System.currentTimeMillis();
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + SRC
                    + ".patient_info_lis_item WHERE " + where)) {
                long n = rs.next() ? rs.getLong(1) : -1;
                out.println("  本片总行数 " + n + "，COUNT 耗时 "
                        + (System.currentTimeMillis() - t0) + " ms");
            }
        } catch (Exception e) {
            out.println("  COUNT 失败：" + one(e));
            return;
        }

        String last = null;
        long grand = 0;
        for (int b = 1; b <= MAX_BATCH; b++) {
            String w = where + (last == null ? "" : " AND check_time > '" + last + "'");
            String sql = "SELECT COUNT(*) FROM ("
                    + " SELECT check_time FROM " + SRC + ".patient_info_lis_item"
                    + " WHERE " + w + " ORDER BY check_time LIMIT " + CHUNK + ") t";
            String maxSql = "SELECT MAX(check_time) FROM ("
                    + " SELECT check_time FROM " + SRC + ".patient_info_lis_item"
                    + " WHERE " + w + " ORDER BY check_time LIMIT " + CHUNK + ") t";
            long t0 = System.currentTimeMillis();
            try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
                long n;
                String next;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(600);
                    try (ResultSet rs = st.executeQuery(sql)) {
                        n = rs.next() ? rs.getLong(1) : 0;
                    }
                }
                long tCount = System.currentTimeMillis() - t0;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(600);
                    try (ResultSet rs = st.executeQuery(maxSql)) {
                        next = rs.next() ? rs.getString(1) : null;
                    }
                }
                grand += n;
                out.println("  第 " + b + " 批 " + n + " 行，COUNT "
                        + tCount + " ms，累计 " + grand + "，游标 " + next);
                if (n < CHUNK || next == null) {
                    out.println("  末批");
                    break;
                }
                last = next;
            } catch (Exception e) {
                out.println("  第 " + b + " 批【失败】"
                        + (System.currentTimeMillis() - t0) + " ms  " + one(e));
                return;
            }
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }
}

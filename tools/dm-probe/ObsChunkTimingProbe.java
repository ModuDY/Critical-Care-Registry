import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;

/**
 * 只读计时：观测装载的「读一批」到底有多快，不同游标位置是否一样慢。
 *
 * <p>现象：fact_observation 从 15:47 的 59.3 万到 16:10 的 69.3 万，
 * 约 4.3 千行/分钟；而设计实测是 14.2 万行/分钟。差 30 倍，
 * 必须区分是<b>环境慢</b>（源库同时在跑院方业务、LIS 抽取抢 IO）
 * 还是<b>结构慢</b>（分页越往后越慢，O(n²)）。
 *
 * <p>两者处理方式完全不同：前者只能等窗口，后者必须改分页策略。
 */
public class ObsChunkTimingProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "full-20261101";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setAutoCommit(true);
            String sql = "SELECT id, src_record_id, src_patient_id, item_code, item_value,"
                    + " item_json_value, item_unit, item_time, is_auto"
                    + " FROM " + DB + ".stg_observe_module_item_record"
                    + " WHERE load_batch = ? AND id > ? ORDER BY id LIMIT 20000";

            for (long cursor : new long[]{0L, 700_000L, 5_000_000L}) {
                long t0 = System.currentTimeMillis();
                int n = 0;
                long bytes = 0;
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, BATCH);
                    ps.setLong(2, cursor);
                    ps.setFetchSize(20_000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            n++;
                            bytes += len(rs.getString(2)) + len(rs.getString(4))
                                    + len(rs.getString(5)) + len(rs.getString(6))
                                    + len(rs.getString(7)) + 40;
                        }
                    }
                }
                long ms = System.currentTimeMillis() - t0;
                System.out.println("cursor=" + cursor + "  行数=" + n + "  耗时=" + ms
                        + " ms  → " + (n * 1000L / Math.max(1, ms)) + " 行/秒"
                        + "  负载≈" + (bytes / 1024) + " KB");
            }

            // 顺带看：走的哪个索引、扫了多少行
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("EXPLAIN SELECT id FROM " + DB
                         + ".stg_observe_module_item_record WHERE load_batch = '" + BATCH
                         + "' AND id > 5000000 ORDER BY id LIMIT 20000")) {
                while (rs.next()) {
                    System.out.println("计划: type=" + rs.getObject("type")
                            + " key=" + rs.getObject("key")
                            + " rows=" + rs.getObject("rows"));
                }
            }
        }
    }

    private static int len(String s) {
        return s == null ? 0 : s.length();
    }
}

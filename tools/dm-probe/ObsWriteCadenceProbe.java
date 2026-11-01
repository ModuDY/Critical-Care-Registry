import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 模拟真实装载的节奏再测一次吞吐：<b>每批新开连接 + 显式事务提交</b>。
 *
 * <p><b>为什么前面那次数不算数：</b>前一次探针全程复用一条连接、自动提交，
 * 测得 1 万行/秒。而真实装载 {@code FactObservationLoader} 是每批都
 * {@code getConnection()} → 写 → {@code commit()} → 归还。
 * 若这个差异就是数量级来源，那结论是「连接获取/提交开销被批次放大」，
 * 优化方向是复用连接或加大批次；若不是，问题在服务器侧，
 * 再怎么调客户端参数都无效。
 */
public class ObsWriteCadenceProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "probe-cadence";
    private static final int CHUNK = 20_000;
    private static final int ROUNDS = 6;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");

        List<Row> source = readSource(url, CHUNK * ROUNDS);
        System.out.println("源样本 " + source.size() + " 行");

        cleanup(url);

        int idx = 0;
        long total = 0;
        long totalMs = 0;
        for (int round = 1; round <= ROUNDS; round++) {
            List<Row> batchRows = source.subList(idx, Math.min(idx + CHUNK, source.size()));
            idx += CHUNK;
            if (batchRows.isEmpty()) {
                break;
            }
            String tag = BATCH + "@r" + round;

            long t0 = System.currentTimeMillis();
            try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
                c.setAutoCommit(false);
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO " + DB + ".fact_observation (stay_id, patient_id,"
                                + " encounter_id, item_id, item_time, store_time, item_value,"
                                + " item_json_value, item_unit, source_type, del_flag,"
                                + " src_record_id, load_batch)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    for (Row r : batchRows) {
                        bind(ps, r, tag);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                c.commit();
            }
            long ms = System.currentTimeMillis() - t0;
            total += batchRows.size();
            totalMs += ms;
            System.out.println("第 " + round + " 批（新连接+提交）：写入 " + batchRows.size()
                    + " 行，" + ms + " ms → " + (batchRows.size() * 1000L / Math.max(1, ms))
                    + " 行/秒");
        }
        System.out.println();
        System.out.println("合计 " + total + " 行 / " + totalMs + " ms = "
                + (total * 1000L / Math.max(1, totalMs)) + " 行/秒");

        cleanup(url);
    }

    private static void cleanup(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM " + DB + ".fact_observation WHERE load_batch LIKE 'probe-cadence%'")) {
            int n = ps.executeUpdate();
            if (n > 0) {
                System.out.println("清理 " + n + " 行");
            }
        }
    }

    private static void bind(PreparedStatement ps, Row r, String batch) throws Exception {
        ps.setLong(1, r.stayId);
        ps.setLong(2, r.patientId);
        ps.setLong(3, r.encounterId);
        ps.setLong(4, r.itemId);
        ps.setTimestamp(5, Timestamp.from(r.itemTime));
        ps.setTimestamp(6, Timestamp.from(Instant.now()));
        if (r.value == null) {
            ps.setNull(7, Types.DECIMAL);
        } else {
            ps.setBigDecimal(7, new java.math.BigDecimal(r.value));
        }
        ps.setString(8, r.value);
        ps.setString(9, null);
        ps.setString(10, r.sourceType);
        ps.setString(11, "0");
        ps.setString(12, r.srcRecordId + "#" + batch.hashCode());
        ps.setString(13, batch);
    }

    private static List<Row> readSource(String url, int limit) throws Exception {
        List<Row> rows = new ArrayList<>();
        String sql = "SELECT stay_id, patient_id, encounter_id, item_id, item_time,"
                + " item_value, source_type, src_record_id"
                + " FROM " + DB + ".fact_observation LIMIT " + limit;
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("item_time");
                rows.add(new Row(rs.getLong("stay_id"), rs.getLong("patient_id"),
                        rs.getLong("encounter_id"), rs.getLong("item_id"),
                        t == null ? Instant.now() : t.toInstant(),
                        rs.getString("item_value"), rs.getString("source_type"),
                        rs.getString("src_record_id")));
            }
        }
        return rows;
    }

    private record Row(long stayId, long patientId, long encounterId, long itemId,
                       Instant itemTime, String value, String sourceType, String srcRecordId) {
    }
}

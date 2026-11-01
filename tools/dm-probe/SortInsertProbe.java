import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 验证「按主键排序后再插」能否把随机 IO 变成顺序 IO。
 *
 * <p><b>假设：</b>事实表主键以 {@code stay_id} 开头，而 STG 按 {@code id} 顺序读出的行
 * 在 stay 维度上是随机的。A 院 {@code innodb_buffer_pool_size} 只有 128MB，
 * 而 fact_observation 数据+索引已 922MB —— 每插一行都要读一个不在内存里的页。
 * {@code innodb_io_capacity=200}，即每秒约 200 次随机读，与实测 350 行/秒吻合。
 *
 * <p><b>若成立：</b>把每批 2 万行按 (stay_id, item_id, item_time) 排序后再插，
 * 相邻行会命中同一批主键页，随机读次数从 2 万降到「本批涉及的不同 stay 数」量级。
 *
 * <p>用临时批号，跑完自清。
 */
public class SortInsertProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final int N = 20_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");

        List<Row> rows = readSource(url);
        System.out.println("样本 " + rows.size() + " 行，涉及 "
                + rows.stream().map(r -> r.stayId).distinct().count() + " 个 stay");

        cleanup(url);
        write(url, rows, "probe-sort@raw");
        List<Row> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparingLong((Row r) -> r.stayId)
                .thenComparingLong(r -> r.itemId)
                .thenComparing(r -> r.itemTime));
        write(url, sorted, "probe-sort@sorted");
        cleanup(url);
    }

    private static void write(String url, List<Row> rows, String batch) throws Exception {
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO " + DB + ".fact_observation (stay_id, patient_id,"
                            + " encounter_id, item_id, item_time, store_time, item_value,"
                            + " item_json_value, item_unit, source_type, del_flag,"
                            + " src_record_id, load_batch)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                for (Row r : rows) {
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
                    ps.setString(12, r.srcRecordId);
                    ps.setString(13, batch);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            c.commit();
        }
        long ms = System.currentTimeMillis() - t0;
        System.out.println(batch + "：" + rows.size() + " 行，" + ms + " ms → "
                + (rows.size() * 1000L / Math.max(1, ms)) + " 行/秒");
    }

    private static void cleanup(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM " + DB + ".fact_observation WHERE load_batch LIKE 'probe-sort%'")) {
            int n = ps.executeUpdate();
            if (n > 0) {
                System.out.println("清理 " + n + " 行");
            }
        }
    }

    private static List<Row> readSource(String url) throws Exception {
        List<Row> rows = new ArrayList<>();
        String sql = "SELECT stay_id, patient_id, encounter_id, item_id, item_time,"
                + " item_value, source_type, src_record_id"
                + " FROM " + DB + ".fact_observation LIMIT " + N;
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

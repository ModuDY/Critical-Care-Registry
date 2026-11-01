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
 * 实测 {@code fact_observation} 的写入吞吐，并对照不同批量。
 *
 * <p><b>为什么必须实测而不是照抄设计值：</b>设计注释里写的是 2 万行 8 秒
 * （约 2,400 行/秒），而当前装载实测只有约 100–170 行/秒，差一个数量级。
 * 若不查清，剩余 1,700 万行按当前速率要跑几十小时，而「调大批量」这类
 * 常规优化也可能完全无效——可能瓶颈根本不在写入语句本身。
 *
 * <p>用临时批号 {@code probe-write-timing}，跑完自清，不污染正式批次。
 */
public class ObsWriteTimingProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String BATCH = "probe-write-timing";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");

        // 先准备 4 万行源数据（带真实 stay/item 键，主键才不撞）
        List<Row> source = readSource(url, 40_000);
        System.out.println("源样本 " + source.size() + " 行");

        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            deleteBatch(c);
            for (int chunk : new int[]{5_000, 20_000, 50_000}) {
                // 每档单独一个批号段，避免互相撞主键
                String tag = BATCH + "@" + chunk;
                long t0 = System.currentTimeMillis();
                int written = 0;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO " + DB + ".fact_observation (stay_id, patient_id,"
                                + " encounter_id, item_id, item_time, store_time, item_value,"
                                + " item_json_value, item_unit, source_type, del_flag,"
                                + " src_record_id, load_batch)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    for (Row r : source) {
                        bind(ps, r, tag);
                        ps.addBatch();
                        written++;
                        if (written % chunk == 0) {
                            ps.executeBatch();
                        }
                    }
                    ps.executeBatch();
                }
                long ms = System.currentTimeMillis() - t0;
                System.out.println("批量 " + chunk + "：写入 " + written + " 行，"
                        + ms + " ms → " + (written * 1000L / Math.max(1, ms)) + " 行/秒");

                try (Statement st = c.createStatement()) {
                    st.executeUpdate("DELETE FROM " + DB + ".fact_observation"
                            + " WHERE load_batch = '" + tag + "'");
                }
            }
            deleteBatch(c);
        }
    }

    private static void deleteBatch(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM " + DB + ".fact_observation WHERE load_batch LIKE 'probe-write-timing%'")) {
            int n = ps.executeUpdate();
            if (n > 0) {
                System.out.println("清理残留 " + n + " 行");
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
        // 从已有事实里取真实键，保证主键合法；取不到就空跑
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

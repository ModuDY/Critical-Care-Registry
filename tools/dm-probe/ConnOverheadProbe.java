import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 定性区分「连接获取开销」与「写入本身开销」。
 *
 * <p><b>要回答的问题：</b>{@code FactObservationLoader} 每批都新取两条连接
 * （一条读、一条写），18,124,000 行 ÷ 20,000 ≈ 906 批，即 1,812 次连接获取。
 * 若每次获取耗 1–2 秒，光连接就占 30–60 分钟，且表现为「整体慢」，
 * 极易被误判成数据库 IO 不足而去做无效优化。
 *
 * <p>做法：同一批 2 万行，<b>复用连接</b> 与 <b>每批新建连接</b> 各写一次，
 * 两者之差就是连接开销。用 HikariCP（与生产一致），不是裸 DriverManager——
 * 裸连接每次都做完整 TCP 握手，不能代表池化后的真实成本。
 */
public class ConnOverheadProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final int CHUNK = 20_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        DataSourceProperties p = new DataSourceProperties();
        p.getResearch().setUrl(DmEnv.myUrl());
        p.getResearch().setUsername(DmEnv.myUser());
        p.getResearch().setPassword(DmEnv.myPwd());
        DataSourceRegistry reg = new DataSourceRegistry(p);
        // 必须用 ETL 池：research 池的 socketTimeout 是 15 秒，
        // 而单批 2 万行在负载下已超过 15 秒（本探针第一次就撞了这个）
        DataSource ds = reg.getEtl();

        try {
            List<Row> rows = readSource(ds, CHUNK);
            System.out.println("样本 " + rows.size() + " 行");

            // A. 复用一条连接，逐批提交
            long t0 = System.currentTimeMillis();
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                insert(c, rows, "probe-conn@reuse");
                c.commit();
            }
            long reuseMs = System.currentTimeMillis() - t0;
            System.out.println("A 复用连接：" + reuseMs + " ms → "
                    + (rows.size() * 1000L / Math.max(1, reuseMs)) + " 行/秒");

            // B. 每批新取连接（模拟真实装载）
            long t1 = System.currentTimeMillis();
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                insert(c, rows, "probe-conn@fresh");
                c.commit();
            }
            long freshMs = System.currentTimeMillis() - t1;
            System.out.println("B 新取连接：" + freshMs + " ms → "
                    + (rows.size() * 1000L / Math.max(1, freshMs)) + " 行/秒");

            // C. 单测连接获取成本（10 次）
            long t2 = System.currentTimeMillis();
            for (int i = 0; i < 10; i++) {
                try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                    st.execute("SELECT 1");
                }
            }
            long connMs = System.currentTimeMillis() - t2;
            System.out.println("C 取连接+SELECT 1 ×10：" + connMs + " ms → 平均 "
                    + (connMs / 10.0) + " ms/次");

            cleanup(ds);
        } finally {
            reg.close();
        }
    }

    private static void insert(Connection c, List<Row> rows, String batch) throws Exception {
        String sql = "INSERT INTO " + DB + ".fact_observation (stay_id, patient_id,"
                + " encounter_id, item_id, item_time, store_time, item_value, item_json_value,"
                + " item_unit, source_type, del_flag, src_record_id, load_batch)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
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
    }

    private static void cleanup(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM " + DB + ".fact_observation WHERE load_batch LIKE 'probe-conn%'")) {
            int n = ps.executeUpdate();
            if (n > 0) {
                System.out.println("清理 " + n + " 行");
            }
        }
    }

    private static List<Row> readSource(DataSource ds, int limit) throws Exception {
        List<Row> rows = new ArrayList<>();
        String sql = "SELECT stay_id, patient_id, encounter_id, item_id, item_time,"
                + " item_value, source_type, src_record_id"
                + " FROM " + DB + ".fact_observation LIMIT " + limit;
        try (Connection c = ds.getConnection();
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

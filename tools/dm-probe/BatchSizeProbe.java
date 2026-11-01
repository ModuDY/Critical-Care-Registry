import java.sql.*;

/**
 * 测批量大小对灌库吞吐的影响，定位为什么实测只有 2.5 万行/分钟。
 *
 * <p>理论值：单批 5,000 行插入约 2 秒、读取约 1 秒，串行 3 秒/批
 * → 1812 万行需 3.6 小时。实测却是 12 小时，差 3.4 倍。
 * 因此必须实测「读+写」完整一轮的真实耗时，而不是分段估算。
 */
public final class BatchSizeProbe {
    private static final String TMP = "zing_batch_size_probe";

    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            st.execute("DROP DATABASE IF EXISTS " + TMP);
            st.execute("CREATE DATABASE " + TMP);

            // 与生产完全一致的表结构（含刚加的 load_batch 索引）
            String base = "stay_id BIGINT NOT NULL, patient_id BIGINT NOT NULL,"
                    + " encounter_id BIGINT NOT NULL, item_id BIGINT NOT NULL,"
                    + " item_time TIMESTAMP NOT NULL, store_time TIMESTAMP NULL,"
                    + " item_value DECIMAL(12,4), item_json_value VARCHAR(255),"
                    + " item_unit VARCHAR(32), source_type VARCHAR(16) NOT NULL,"
                    + " del_flag CHAR(1) DEFAULT '0', src_record_id VARCHAR(32) NOT NULL,"
                    + " load_batch VARCHAR(32) NOT NULL";
            st.execute("CREATE TABLE " + TMP + ".t (" + base
                    + ", PRIMARY KEY (stay_id,item_id,item_time,source_type,"
                    + "src_record_id,load_batch)"
                    + ", KEY idx_lb (load_batch), KEY i1 (item_id,item_time),"
                    + " KEY i2 (stay_id,item_time), KEY i3 (encounter_id)) ENGINE=InnoDB"
                    + " PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) ("
                    + " PARTITION p1 VALUES LESS THAN (1735689600),"
                    + " PARTITION p2 VALUES LESS THAN (1767225600),"
                    + " PARTITION p3 VALUES LESS THAN (1798761600),"
                    + " PARTITION pmax VALUES LESS THAN (MAXVALUE))");

            // 取 4 万行真实数据做样本
            int cap = 40000;
            long[] ids = new long[cap];
            Timestamp[] times = new Timestamp[cap];
            int n = 0;
            try (ResultSet rs = st.executeQuery(
                    "SELECT id, item_time FROM zing_ccr_db_prod.stg_observe_module_item_record"
                    + " WHERE load_batch='full-20261101' ORDER BY id LIMIT " + cap)) {
                while (rs.next() && n < cap) {
                    ids[n] = rs.getLong(1);
                    times[n] = rs.getTimestamp(2);
                    n++;
                }
            }
            out.append("样本 ").append(n).append(" 行\n\n");

            // 对比：5,000 与 20,000 批量，各灌 4 万行
            for (int chunk : new int[]{5000, 20000}) {
                st.execute("TRUNCATE " + TMP + ".t");
                long t0 = System.currentTimeMillis();
                int done = 0;
                while (done + chunk <= n) {
                    insert(c, TMP + ".t", ids, times, done, chunk);
                    done += chunk;
                }
                long ms = System.currentTimeMillis() - t0;
                double perMin = done * 60000.0 / ms;
                out.append(String.format("批量 %,6d: %d 行 %6d ms → %,.0f 行/分钟%n",
                        chunk, done, ms, perMin));
                out.append(String.format("            1812 万行预计 %.1f 小时%n",
                        18123679.0 / perMin / 60));
            }

            st.execute("DROP DATABASE IF EXISTS " + TMP);
        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        }
        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("batch-size.txt"), out.toString());
        System.out.println(out);
    }

    private static void insert(Connection c, String table, long[] srcIds,
                               Timestamp[] times, int from, int count) throws SQLException {
        String sql = "INSERT INTO " + table + " (stay_id,patient_id,encounter_id,item_id,"
                + "item_time,store_time,item_value,item_json_value,item_unit,source_type,"
                + "del_flag,src_record_id,load_batch) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int k = 0; k < count; k++) {
                int i = from + k;
                ps.setLong(1, 1000 + i);
                ps.setLong(2, 2000 + i);
                ps.setLong(3, 3000 + i);
                ps.setLong(4, 50000 + (i % 100));
                ps.setTimestamp(5, times[i] == null
                        ? new Timestamp(1700000000000L + i * 3600000L) : times[i]);
                ps.setTimestamp(6, null);
                ps.setBigDecimal(7, new java.math.BigDecimal("37.5"));
                ps.setString(8, null);
                ps.setString(9, "C");
                ps.setString(10, "observe");
                ps.setString(11, "0");
                ps.setString(12, String.format("%032d", srcIds[i]));
                ps.setString(13, "full-20261101");
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        }
    }
}

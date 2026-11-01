import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.*;

/**
 * 用连接池复现装载器真实速度，纠正上一个探针的偏差。
 *
 * <p>上一个 ConnCostProbe 用 DriverManager 直连，测出 473 ms/次建连。
 * 但生产用的是 Hikari 池，装载器的每批 getConnection() 是从池里取，
 * 不会有这个成本。所以 2.5 万行/分钟的原因必须重新定位。
 *
 * <p>本探针完全复现装载器的节奏：每批从池取连接、读 5,000 行、
 * 另取连接、插入、提交，测真实吞吐。
 */
public final class PooledSpeedProbe {
    private static final String TMP = "zing_pooled_probe";

    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000"));
        hc.setUsername(DmEnv.myUser());
        hc.setPassword(DmEnv.myPwd());
        hc.setMaximumPoolSize(8);
        HikariDataSource ds = new HikariDataSource(hc);

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + TMP);
            st.execute("CREATE DATABASE " + TMP);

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
                    + " KEY i2 (stay_id,item_time), KEY i3 (encounter_id)) ENGINE=InnoDB");

            // 模拟装载器：每批从池取连接读、另取连接写
            int chunk = 5000;
            int batches = 10;
            long t0 = System.currentTimeMillis();
            long totalRows = 0;
            long cursor = 0;
            long tRead = 0;
            long tWrite = 0;

            for (int b = 0; b < batches; b++) {
                // 读
                long r0 = System.currentTimeMillis();
                long[] ids = new long[chunk];
                Timestamp[] times = new Timestamp[chunk];
                int n = 0;
                long newCursor = cursor;
                try (Connection rc = ds.getConnection();
                     PreparedStatement ps = rc.prepareStatement(
                             "SELECT id, item_time FROM zing_ccr_db_prod"
                             + ".stg_observe_module_item_record"
                             + " WHERE load_batch='full-20261101' AND id > ?"
                             + " ORDER BY id LIMIT " + chunk)) {
                    ps.setLong(1, cursor);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            ids[n] = rs.getLong(1);
                            times[n] = rs.getTimestamp(2);
                            newCursor = ids[n];
                            n++;
                        }
                    }
                }
                cursor = newCursor;
                tRead += System.currentTimeMillis() - r0;
                if (n == 0) {
                    break;
                }

                // 写
                long w0 = System.currentTimeMillis();
                write(ds, TMP + ".t", ids, times, n);
                tWrite += System.currentTimeMillis() - w0;
                totalRows += n;
            }

            long ms = System.currentTimeMillis() - t0;
            double perMin = totalRows * 60000.0 / ms;
            out.append("池化复现（每批从池取 2 次连接）\n");
            out.append("  总 ").append(totalRows).append(" 行 / ").append(ms).append(" ms\n");
            out.append("  读取累计 ").append(tRead).append(" ms（")
               .append(Math.round(100.0 * tRead / ms)).append("%）\n");
            out.append("  写入累计 ").append(tWrite).append(" ms（")
               .append(Math.round(100.0 * tWrite / ms)).append("%）\n");
            out.append("  吞吐 ").append(String.format("%,.0f", perMin)).append(" 行/分钟\n");
            out.append("  1812 万行预计 ")
               .append(String.format("%.1f", 18123679.0 / perMin / 60)).append(" 小时\n");

            ((Statement) st).execute("DROP DATABASE IF EXISTS " + TMP);
        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        } finally {
            ds.close();
        }

        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("pooled-speed.txt"), out.toString());
        System.out.println(out);
    }

    private static void write(HikariDataSource ds, String table, long[] ids,
                              Timestamp[] times, int n) throws SQLException {
        String sql = "INSERT INTO " + table + " (stay_id,patient_id,encounter_id,item_id,"
                + "item_time,store_time,item_value,item_json_value,item_unit,source_type,"
                + "del_flag,src_record_id,load_batch) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            c.setAutoCommit(false);
            for (int i = 0; i < n; i++) {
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
                ps.setString(12, String.format("%032d", ids[i]));
                ps.setString(13, "full-20261101");
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        }
    }
}

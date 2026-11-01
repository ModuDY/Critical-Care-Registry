import java.sql.*;

/**
 * 验证 load_batch 索引对清理速度的影响。
 *
 * <p>根因：load_batch 是主键的<b>最后一列</b>，`WHERE load_batch = ?`
 * 用不上主键前缀，只能全扫描。实测 6.5 万行扫 1,976 ms，
 * 对 1,812 万行的落点会慢到不可用（中断重跑时白等几十分钟）。
 *
 * <p>在临时表上对比「有索引 / 无索引」的删除与插入代价，再决定是否加到生产。
 */
public final class BatchIndexProbe {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";
    private static final String TMP = "zing_bidx_probe";

    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();
        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            st.execute("DROP DATABASE IF EXISTS " + TMP);
            st.execute("CREATE DATABASE " + TMP);

            String base = "stay_id BIGINT NOT NULL, patient_id BIGINT NOT NULL,"
                    + " encounter_id BIGINT NOT NULL, item_id BIGINT NOT NULL,"
                    + " item_time TIMESTAMP NOT NULL, store_time TIMESTAMP NULL,"
                    + " item_value DECIMAL(12,4), item_json_value VARCHAR(255),"
                    + " item_unit VARCHAR(32), source_type VARCHAR(16) NOT NULL,"
                    + " del_flag CHAR(1) DEFAULT '0', src_record_id VARCHAR(32) NOT NULL,"
                    + " load_batch VARCHAR(32) NOT NULL";
            String pk = ", PRIMARY KEY (stay_id,item_id,item_time,source_type,"
                    + "src_record_id,load_batch), KEY i1 (item_id,item_time),"
                    + " KEY i2 (stay_id,item_time), KEY i3 (encounter_id)";

            st.execute("CREATE TABLE " + TMP + ".no_idx (" + base + pk + ") ENGINE=InnoDB");
            st.execute("CREATE TABLE " + TMP + ".has_idx (" + base + pk
                    + ", KEY idx_load_batch (load_batch)) ENGINE=InnoDB");

            // 各灌 30 万行（两批：待删的 + 保留的）
            long[] ids = new long[300000];
            Timestamp[] times = new Timestamp[300000];
            int n = 0;
            try (ResultSet rs = st.executeQuery(
                    "SELECT id, item_time FROM zing_ccr_db_prod.stg_observe_module_item_record"
                    + " WHERE load_batch='full-20261101' ORDER BY id LIMIT 300000")) {
                while (rs.next() && n < 300000) {
                    ids[n] = rs.getLong(1);
                    times[n] = rs.getTimestamp(2);
                    n++;
                }
            }
            out.append("样本 ").append(n).append(" 行\n\n");

            for (String tbl : new String[]{"no_idx", "has_idx"}) {
                // 灌两批各一半，便于测按批号删
                long t0 = System.currentTimeMillis();
                fill(c, TMP + "." + tbl, ids, times, n);
                out.append(tbl).append(" 插入 ").append(n).append(" 行: ")
                   .append(System.currentTimeMillis() - t0).append(" ms\n");

                t0 = System.currentTimeMillis();
                try (PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM " + TMP + "." + tbl + " WHERE load_batch = ? LIMIT 20000")) {
                    ps.setString(1, "del-batch");
                    ps.executeUpdate();
                }
                out.append(tbl).append(" 删 2 万行: ")
                   .append(System.currentTimeMillis() - t0).append(" ms\n\n");
            }

            st.execute("DROP DATABASE IF EXISTS " + TMP);
        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        }
        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("batch-index.txt"), out.toString());
        System.out.println(out);
    }

    private static void fill(Connection c, String table, long[] srcIds,
                             Timestamp[] times, int n) throws SQLException {
        String sql = "INSERT INTO " + table + " (stay_id,patient_id,encounter_id,item_id,"
                + "item_time,store_time,item_value,item_json_value,item_unit,source_type,"
                + "del_flag,src_record_id,load_batch) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < n; i++) {
                ps.setLong(1, 1000 + i);
                ps.setLong(2, 2000 + i);
                ps.setLong(3, 3000 + i);
                ps.setLong(4, 50000 + (i % 100));
                ps.setTimestamp(5, times[i] == null
                        ? new Timestamp(1700000000000L + i * 60000L) : times[i]);
                ps.setTimestamp(6, null);
                ps.setBigDecimal(7, new java.math.BigDecimal("37.5"));
                ps.setString(8, null);
                ps.setString(9, "C");
                ps.setString(10, "observe");
                ps.setString(11, "0");
                ps.setString(12, String.format("%032d", srcIds[i]));
                // 前 2 万行打待删批号，其余是保留批号
                ps.setString(13, i < 20000 ? "del-batch" : "keep-batch");
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        }
    }
}

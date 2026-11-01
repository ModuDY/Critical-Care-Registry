import java.sql.*;

/**
 * 分区 vs 自增主键的取舍实测。
 *
 * <p>MariaDB 要求分区列必须在每个唯一键里，所以：
 *   A) 分区 + 复合主键（含 item_time）  —— 当前结构
 *   B) 不分区 + 自增主键 + 唯一索引     —— 写入快但失去分区
 *
 * <p>还要测第三种：分区 + 复合主键包含 item_time 的自增列
 *   C) 分区 + (row_id, item_time) 主键  —— 折中：主键仍随 item_time 递增
 */
public final class PartitionTradeoff {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";
    private static final String TMP = "zing_part_probe";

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
            String part = " PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) ("
                    + " PARTITION p1 VALUES LESS THAN (1735689600),"
                    + " PARTITION p2 VALUES LESS THAN (1767225600),"
                    + " PARTITION p3 VALUES LESS THAN (1798761600),"
                    + " PARTITION pmax VALUES LESS THAN (MAXVALUE))";

            // A: 分区 + 复合主键（当前结构，含随机 src_record_id）
            try {
                st.execute("CREATE TABLE " + TMP + ".t_a (" + base
                        + ", PRIMARY KEY (item_time, stay_id, item_id, source_type,"
                        + " src_record_id, load_batch)"
                        + ", KEY i1 (item_id,item_time), KEY i2 (stay_id,item_time),"
                        + " KEY i3 (encounter_id)) ENGINE=InnoDB" + part);
                out.append("[建立] t_a 分区+复合主键\n");
            } catch (SQLException e) {
                out.append("[失败] t_a: ").append(e.getMessage()).append("\n");
            }

            // B: 不分区 + 自增主键 + 唯一索引
            try {
                st.execute("CREATE TABLE " + TMP + ".t_b (row_id BIGINT NOT NULL AUTO_INCREMENT,"
                        + base + ", PRIMARY KEY (row_id)"
                        + ", UNIQUE KEY uq (stay_id,item_id,item_time,source_type,"
                        + "src_record_id,load_batch)"
                        + ", KEY i1 (item_id,item_time), KEY i2 (stay_id,item_time),"
                        + " KEY i3 (encounter_id)) ENGINE=InnoDB");
                out.append("[建立] t_b 不分区+自增主键\n");
            } catch (SQLException e) {
                out.append("[失败] t_b: ").append(e.getMessage()).append("\n");
            }

            // C: 分区 + (item_time, row_id) 主键 —— 主键首列是分区列，同时顺序化
            try {
                st.execute("CREATE TABLE " + TMP + ".t_c (row_id BIGINT NOT NULL AUTO_INCREMENT,"
                        + base + ", PRIMARY KEY (item_time, row_id)"
                        + ", UNIQUE KEY uq (stay_id,item_id,item_time,source_type,"
                        + "src_record_id,load_batch)"
                        + ", KEY i1 (item_id,item_time), KEY i2 (stay_id,item_time),"
                        + " KEY i3 (encounter_id)) ENGINE=InnoDB"
                        + " PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) ("
                        + " PARTITION p1 VALUES LESS THAN (1735689600),"
                        + " PARTITION p2 VALUES LESS THAN (1767225600),"
                        + " PARTITION p3 VALUES LESS THAN (1798761600),"
                        + " PARTITION pmax VALUES LESS THAN (MAXVALUE))");
                out.append("[建立] t_c 分区+(item_time,row_id)主键\n");
            } catch (SQLException e) {
                out.append("[失败] t_c: ").append(e.getMessage()).append("\n");
            }

            // 取样本
            long[] ids = new long[5000];
            Timestamp[] times = new Timestamp[5000];
            int n = 0;
            try (ResultSet rs = st.executeQuery(
                    "SELECT id, item_time FROM zing_ccr_db_prod.stg_observe_module_item_record"
                    + " WHERE load_batch='full-20261101' ORDER BY id LIMIT 5000")) {
                while (rs.next() && n < 5000) {
                    ids[n] = rs.getLong(1);
                    times[n] = rs.getTimestamp(2);
                    n++;
                }
            }
            out.append("\n样本 ").append(n).append(" 行（用真实 item_time）\n\n");

            for (String tbl : new String[]{"t_a", "t_b", "t_c"}) {
                try {
                    st.execute("TRUNCATE " + TMP + "." + tbl);
                    long t0 = System.currentTimeMillis();
                    insert(c, TMP + "." + tbl, ids, times, n);
                    out.append(tbl).append(": ").append(System.currentTimeMillis() - t0)
                       .append(" ms / ").append(n).append(" 行\n");
                } catch (SQLException e) {
                    out.append(tbl).append(" 写入失败: ").append(e.getMessage()).append("\n");
                }
            }

            st.execute("DROP DATABASE IF EXISTS " + TMP);
        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        }
        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("partition-tradeoff.txt"), out.toString());
        System.out.println(out);
    }

    private static void insert(Connection c, String table, long[] srcIds,
                               Timestamp[] times, int n) throws SQLException {
        String sql = "INSERT INTO " + table + " (stay_id,patient_id,encounter_id,item_id,"
                + "item_time,store_time,item_value,item_json_value,item_unit,source_type,"
                + "del_flag,src_record_id,load_batch)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";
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
                ps.setString(13, "full-20261101");
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        }
    }
}

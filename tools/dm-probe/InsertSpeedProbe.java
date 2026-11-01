import java.sql.*;

/**
 * 对比 fact_observation 的写入速度，定位 1812 万行装载的真实瓶颈。
 *
 * <p>测三种结构在同样 5,000 行批量下的耗时：
 *   A) 当前 6 列复合主键（含随机 src_record_id）
 *   B) 单调自增主键（把随机键降为普通索引）
 *   C) 无二级索引、仅自增主键
 * 用来判断瓶颈是主键随机写，还是二级索引维护。
 */
public final class InsertSpeedProbe {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";
    private static final String TMP = "zing_speed_probe";

    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();
        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            st.execute("DROP DATABASE IF EXISTS " + TMP);
            st.execute("CREATE DATABASE " + TMP);

            // 三种结构
            String base = "stay_id BIGINT NOT NULL, patient_id BIGINT NOT NULL,"
                    + " encounter_id BIGINT NOT NULL, item_id BIGINT NOT NULL,"
                    + " item_time TIMESTAMP NOT NULL, store_time TIMESTAMP NULL,"
                    + " item_value DECIMAL(12,4), item_json_value VARCHAR(255),"
                    + " item_unit VARCHAR(32), source_type VARCHAR(16) NOT NULL,"
                    + " del_flag CHAR(1) DEFAULT '0', src_record_id VARCHAR(32) NOT NULL,"
                    + " load_batch VARCHAR(32) NOT NULL";

            st.execute("CREATE TABLE " + TMP + ".t_a (" + base
                    + ", PRIMARY KEY (stay_id,item_id,item_time,source_type,src_record_id,load_batch)"
                    + ", KEY i1 (item_id,item_time), KEY i2 (stay_id,item_time), KEY i3 (encounter_id)"
                    + ") ENGINE=InnoDB");
            st.execute("CREATE TABLE " + TMP + ".t_b (id BIGINT NOT NULL AUTO_INCREMENT," + base
                    + ", PRIMARY KEY (id), KEY i1 (item_id,item_time), KEY i2 (stay_id,item_time),"
                    + " KEY i3 (encounter_id),"
                    + " UNIQUE KEY uk (stay_id,item_id,item_time,source_type,src_record_id,load_batch)"
                    + ") ENGINE=InnoDB");
            st.execute("CREATE TABLE " + TMP + ".t_c (id BIGINT NOT NULL AUTO_INCREMENT," + base
                    + ", PRIMARY KEY (id)) ENGINE=InnoDB");

            // 从 STG 取同一份 5,000 行做样本
            long[] ids = new long[5000];
            int n = 0;
            try (ResultSet rs = st.executeQuery(
                    "SELECT id FROM zing_ccr_db_prod.stg_observe_module_item_record"
                    + " WHERE load_batch='full-20261101' ORDER BY id LIMIT 50000")) {
                while (rs.next() && n < 5000) {
                    ids[n++] = rs.getLong(1);
                }
            }
            out.append("样本 ").append(n).append(" 行\n\n");

            for (String tbl : new String[]{"t_a", "t_b", "t_c"}) {
                st.execute("TRUNCATE " + TMP + "." + tbl);
                long t0 = System.currentTimeMillis();
                insert(c, TMP + "." + tbl, ids, n, tbl.equals("t_a"));
                out.append(tbl).append(": ").append(System.currentTimeMillis() - t0)
                   .append(" ms / ").append(n).append(" 行\n");
            }

            st.execute("DROP DATABASE IF EXISTS " + TMP);
        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        }
        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("insert-speed.txt"), out.toString());
        System.out.println(out);
    }

    private static void insert(Connection c, String table, long[] srcIds, int n, boolean hasRandomPk)
            throws SQLException {
        String cols = hasRandomPk
                ? "stay_id,patient_id,encounter_id,item_id,item_time,store_time,item_value,"
                  + "item_json_value,item_unit,source_type,del_flag,src_record_id,load_batch"
                : "stay_id,patient_id,encounter_id,item_id,item_time,store_time,item_value,"
                  + "item_json_value,item_unit,source_type,del_flag,src_record_id,load_batch";
        String sql = "INSERT INTO " + table + " (" + cols + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < n; i++) {
                ps.setLong(1, 1000 + i);
                ps.setLong(2, 2000 + i);
                ps.setLong(3, 3000 + i);
                ps.setLong(4, 50000 + (i % 100));
                ps.setTimestamp(5, new Timestamp(1700000000000L + i * 60000L));
                ps.setTimestamp(6, null);
                ps.setBigDecimal(7, new java.math.BigDecimal("37.5"));
                ps.setString(8, null);
                ps.setString(9, "C");
                ps.setString(10, "observe");
                ps.setString(11, "0");
                // 关键：随机字符串，模拟真实 src_record_id
                ps.setString(12, String.format("%032d", srcIds[i]));
                ps.setString(13, "full-20261101");
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        }
    }
}

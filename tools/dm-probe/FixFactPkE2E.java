import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 把真机上 fact_bloodgas / fact_score 的主键补上 load_batch。
 *
 * <p><b>为什么必须重建表而不是 ALTER：</b>两张表都是分区表（按 item_time/score_time
 * 做 RANGE 分区）。MySQL/MariaDB 不允许对分区表直接改主键——主键必须包含分区键，
 * 加列会破坏这个约束。因此走「建新表 → 迁数据 → 换名」，且新表沿用原分区定义。
 */
public class FixFactPkE2E {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("fix-fact-pk.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            // 两张表当前数据量：rating 有 4.9 万旧批，血气已清空
            out.println("########## 重建前");
            count(c, out, "fact_bloodgas");
            count(c, out, "fact_score");

            // 血气：已空，直接重建最省事
            rebuild(c, out, "fact_bloodgas",
                    "CREATE TABLE zing_ccr_db_prod.fact_bloodgas_new ("
                    + " stay_id BIGINT NOT NULL, patient_id BIGINT NOT NULL,"
                    + " encounter_id BIGINT NOT NULL, item_id BIGINT NOT NULL,"
                    + " item_time TIMESTAMP NOT NULL, store_time TIMESTAMP NULL,"
                    + " item_value DECIMAL(12,4), item_json_value VARCHAR(255),"
                    + " item_unit VARCHAR(32), source_type VARCHAR(16) NOT NULL,"
                    + " del_flag CHAR(1) DEFAULT '0', src_record_id VARCHAR(32) NOT NULL,"
                    + " load_batch VARCHAR(32) NOT NULL,"
                    + " PRIMARY KEY (stay_id, item_id, item_time, source_type,"
                    + "             src_record_id, load_batch),"
                    + " KEY idx_fact_bg_stay_time (stay_id, item_time),"
                    + " KEY idx_fact_bg_item_time (item_id, item_time)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
                    + " COMMENT='血气事实（PaO2/FiO2/Lac，时点为采样时间）'"
                    + " PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) ("
                    + "   PARTITION p_2024h2 VALUES LESS THAN (1735689600),"
                    + "   PARTITION p_2025   VALUES LESS THAN (1767225600),"
                    + "   PARTITION p_2026   VALUES LESS THAN (1798761600),"
                    + "   PARTITION p_max    VALUES LESS THAN (MAXVALUE))",
                    true);

            rebuild(c, out, "fact_score",
                    "CREATE TABLE zing_ccr_db_prod.fact_score_new ("
                    + " stay_id BIGINT NOT NULL, patient_id BIGINT NOT NULL,"
                    + " encounter_id BIGINT NOT NULL, score_time TIMESTAMP NOT NULL,"
                    + " store_time TIMESTAMP NULL, score_code VARCHAR(64) NOT NULL,"
                    + " score_value DECIMAL(12,4), score_text VARCHAR(500),"
                    + " score_json VARCHAR(1500), parse_status VARCHAR(32),"
                    + " source_type VARCHAR(16) NOT NULL, del_flag CHAR(1) DEFAULT '0',"
                    + " src_record_id VARCHAR(32) NOT NULL, load_batch VARCHAR(32) NOT NULL,"
                    + " PRIMARY KEY (stay_id, score_code, score_time, src_record_id, load_batch),"
                    + " KEY idx_fact_score_stay (stay_id, score_time),"
                    + " KEY idx_fact_score_code (score_code, score_time)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
                    + " COMMENT='评分事实（六种评分按 score_code 区分）'"
                    + " PARTITION BY RANGE (UNIX_TIMESTAMP(score_time)) ("
                    + "   PARTITION p_2024h2 VALUES LESS THAN (1735689600),"
                    + "   PARTITION p_2025   VALUES LESS THAN (1767225600),"
                    + "   PARTITION p_2026   VALUES LESS THAN (1798761600),"
                    + "   PARTITION p_max    VALUES LESS THAN (MAXVALUE))",
                    false);

            out.println();
            out.println("########## 重建后");
            count(c, out, "fact_bloodgas");
            count(c, out, "fact_score");
            pk(c, out, "fact_bloodgas");
            pk(c, out, "fact_score");
        }
        System.out.println("done");
    }

    /**
     * 建新表 → 迁数据 → 换名。
     *
     * @param dropOld 是否直接丢弃旧数据（血气的旧批是失效探针残留，可丢）
     */
    private static void rebuild(Connection c, PrintWriter out, String table,
                                String createSql, boolean dropOld) throws Exception {
        String tmp = "zing_ccr_db_prod." + table + "_new";
        try (Statement st = c.createStatement()) {
            st.executeUpdate("DROP TABLE IF EXISTS " + tmp);
            st.executeUpdate(createSql);
            out.println("  建 " + tmp);

            if (dropOld) {
                st.executeUpdate("DELETE FROM zing_ccr_db_prod." + table);
                out.println("  清空 " + table + "（旧数据为失效探针残留）");
            } else {
                // 保留数据：逐列搬运，批号列已在旧表里
                long n = st.executeUpdate("INSERT INTO " + tmp
                        + " SELECT stay_id, patient_id, encounter_id, score_time, store_time,"
                        + " score_code, score_value, score_text, score_json, parse_status,"
                        + " source_type, del_flag, src_record_id, load_batch"
                        + " FROM zing_ccr_db_prod." + table);
                out.println("  迁移 " + table + " → " + tmp + "：" + n + " 行");
            }

            st.executeUpdate("DROP TABLE zing_ccr_db_prod." + table);
            st.executeUpdate("RENAME TABLE " + tmp + " TO zing_ccr_db_prod." + table);
            out.println("  换名完成：" + table);
        }
    }

    private static void count(Connection c, PrintWriter out, String table) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM zing_ccr_db_prod." + table)) {
            if (rs.next()) {
                out.println("  " + table + " = " + rs.getLong(1) + " 行");
            }
        }
    }

    private static void pk(Connection c, PrintWriter out, String table) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COLUMN_NAME FROM information_schema.STATISTICS"
                     + " WHERE TABLE_SCHEMA='zing_ccr_db_prod' AND TABLE_NAME='" + table
                     + "' AND INDEX_NAME='PRIMARY' ORDER BY SEQ_IN_INDEX")) {
            StringBuilder sb = new StringBuilder("  " + table + " PK = (");
            while (rs.next()) {
                if (sb.charAt(sb.length() - 1) != '(') {
                    sb.append(", ");
                }
                sb.append(rs.getString(1));
            }
            out.println(sb.append(")"));
        }
    }
}

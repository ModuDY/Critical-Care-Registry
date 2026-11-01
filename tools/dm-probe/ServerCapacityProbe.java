import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看 A 院 MariaDB 的关键容量参数与 InnoDB 运行状态。
 *
 * <p><b>为什么必须看这个：</b>实测事实表写入吞吐在几分钟内从 2,900 行/秒
 * 跌到 350 行/秒，之后又回升到 2,342 行/秒。这种「随数据量增长而崩塌、
 * 又能自行恢复」的形状，典型原因是<b>索引工作集超出 buffer pool</b>：
 * 每插入一行要在主键与多个二级索引里各找一个页，页不在内存就得读盘。
 * 若是这个原因，客户端怎么调批量都无效——只能减少索引、按主键顺序写，
 * 或者接受「这是院方实例的现实，装载需要数小时」。
 */
public class ServerCapacityProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            System.out.println("=== 容量参数 ===");
            try (ResultSet rs = st.executeQuery(
                    "SHOW VARIABLES WHERE Variable_name IN"
                            + " ('innodb_buffer_pool_size','innodb_log_file_size',"
                            + "'innodb_flush_log_at_trx_commit','innodb_flush_method',"
                            + "'max_statement_time','base_dir','datadir','version',"
                            + "'innodb_io_capacity','innodb_doublewrite','sync_binlog',"
                            + "'log_bin','tmp_table_size','max_allowed_packet')")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + " = " + rs.getString(2));
                }
            }

            System.out.println();
            System.out.println("=== InnoDB 状态（只取与写入相关的行）===");
            try (ResultSet rs = st.executeQuery("SHOW GLOBAL STATUS WHERE Variable_name IN"
                    + " ('Innodb_buffer_pool_reads','Innodb_buffer_pool_read_requests',"
                    + "'Innodb_data_reads','Innodb_data_writes','Innodb_os_log_written',"
                    + "'Innodb_row_lock_waits','Innodb_row_lock_time_avg',"
                    + "'Threads_running','Threads_connected','Slow_queries')")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + " = " + rs.getString(2));
                }
            }

            System.out.println();
            System.out.println("=== 目标库各表数据/索引占用（MB）===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT TABLE_NAME, TABLE_ROWS,"
                            + " ROUND(DATA_LENGTH/1048576) AS data_mb,"
                            + " ROUND(INDEX_LENGTH/1048576) AS idx_mb"
                            + " FROM information_schema.TABLES"
                            + " WHERE TABLE_SCHEMA='zing_ccr_db_prod'"
                            + " AND TABLE_NAME IN ('fact_observation','fact_score',"
                            + "'stg_observe_module_item_record','dim_stay')"
                            + " ORDER BY DATA_LENGTH DESC")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + "  行≈" + rs.getLong(2)
                            + "  数据 " + rs.getLong(3) + " MB  索引 " + rs.getLong(4) + " MB");
                }
            }

            System.out.println();
            System.out.println("=== 当前活动（是否有别人的大查询在抢 IO）===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT TIME, COMMAND, STATE, LEFT(INFO,120)"
                            + " FROM information_schema.PROCESSLIST"
                            + " WHERE TIME > 5 AND INFO IS NOT NULL"
                            + " AND INFO NOT LIKE '%PROCESSLIST%'"
                            + " ORDER BY TIME DESC LIMIT 10")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.println("  " + rs.getInt(1) + "s [" + rs.getString(3) + "] "
                            + rs.getString(4));
                }
                if (!any) {
                    System.out.println("  （无超过 5 秒的其它语句）");
                }
            }
        }
    }
}

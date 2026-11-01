import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 A 院 MariaDB 上与「连接被关闭」相关的服务端变量。
 *
 * <p><b>要分辨两件事：</b>驱动自己的 {@code socketTimeout}（客户端参数），
 * 与服务端的会话/资源限制（服务端变量）。前者改 URL 即可，后者要 DBA 配合。
 * 真机上同时出现过 {@code Socket timeout}（客户端）与
 * {@code Connection is closed}（服务端主动断），两者根因不同，不能混着猜。
 */
public class ServerLimitProbe {

    private static final String[] VARS = {
            "max_execution_time", "max_statement_time", "wait_timeout",
            "interactive_timeout", "net_read_timeout", "net_write_timeout",
            "max_allowed_packet", "connect_timeout", "tmp_table_size",
            "max_heap_table_size", "join_buffer_size", "sort_buffer_size",
            "version", "version_comment", "max_connections",
            "innodb_buffer_pool_size", "thread_cache_size"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("server-limit.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            out.println("########## A 院 MariaDB 服务端变量 ##########");
            for (String v : VARS) {
                out.println("  " + pad(v) + query(st, "SHOW VARIABLES LIKE '" + v + "'"));
            }

            out.println();
            out.println("########## 会话当前值（有些是会话级，全局值可能不同）##########");
            for (String v : new String[]{"max_statement_time", "wait_timeout",
                    "net_write_timeout", "net_read_timeout"}) {
                out.println("  " + pad(v) + query(st, "SELECT @@" + v));
            }

            out.println();
            out.println("########## patient_abs_record 的规模与索引 ##########");
            out.println("  行数        " + query(st,
                    "SELECT COUNT(*) FROM zing_icu_db_prod.patient_abs_record"));
            out.println("  del_flag=0  " + query(st,
                    "SELECT COUNT(*) FROM zing_icu_db_prod.patient_abs_record WHERE del_flag = 0"));
            out.println("  distinct record_no  " + query(st,
                    "SELECT COUNT(DISTINCT record_no) FROM zing_icu_db_prod.patient_abs_record"
                            + " WHERE del_flag = 0"));
            try (ResultSet rs = st.executeQuery(
                    "SHOW INDEX FROM zing_icu_db_prod.patient_abs_record")) {
                while (rs.next()) {
                    out.println("  索引 " + rs.getString("Key_name")
                            + " 列=" + rs.getString("Column_name")
                            + " 唯一=" + (rs.getInt("Non_unique") == 0));
                }
            }
        }
        System.out.println("已写入 server-limit.txt");
    }

    private static String query(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getString(2);
            }
            return "(无结果)";
        } catch (Exception e) {
            return "【失败】" + e.getMessage();
        }
    }

    private static String pad(String s) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < 26) {
            sb.append(' ');
        }
        return sb.toString();
    }
}

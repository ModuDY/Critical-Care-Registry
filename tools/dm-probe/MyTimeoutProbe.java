import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 A 院 MariaDB 的超时相关参数，定位「连接被关闭」的根因。
 *
 * <p><b>现象：</b>对 abs（153 万）与 advice/tube（百万级）执行 {@code INSERT ... SELECT}
 * 时，客户端收到 {@code Connection is closed}。而 B 院 DM 的同规模表全部成功。
 *
 * <p>需要区分两种「断开」：
 * <ul>
 *   <li><b>服务端主动 kill</b>：{@code wait_timeout} / {@code max_execution_time}
 *       到点，或 {@code max_allowed_packet} 不够；</li>
 *   <li><b>客户端/网络超时</b>：socket 读超时。</li>
 * </ul>
 * 两者的修法完全不同：前者要调服务端会话参数，后者调驱动参数。
 *
 * <p>只发 SELECT / SHOW，不改任何配置。
 */
public class MyTimeoutProbe {

    private static final String[] VARS = {
            "wait_timeout", "interactive_timeout", "net_read_timeout", "net_write_timeout",
            "max_execution_time", "max_statement_time", "max_allowed_packet",
            "innodb_lock_wait_timeout", "lock_wait_timeout", "long_query_time"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("my-timeout.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("--- 1. 相关会话/全局变量 ---");
            for (String v : VARS) {
                String val = var(c, v);
                out.println("  " + String.format("%-28s", v) + " = " + val);
            }

            out.println("--- 2. 服务端版本与只读状态 ---");
            out.println("  version = " + scalar(c, "SELECT VERSION()"));
            out.println("  @@read_only = " + scalar(c, "SELECT @@read_only"));

            out.println("--- 3. 目标库引擎（MyISAM 不支持事务，会改变大事务行为）---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT TABLE_NAME, ENGINE, TABLE_ROWS, DATA_LENGTH"
                                 + " FROM information_schema.TABLES"
                                 + " WHERE TABLE_SCHEMA='zing_ccr_db_prod'"
                                 + "   AND TABLE_NAME IN ('stg_abs_record_item',"
                                 + " 'stg_advice_execute','stg_tube_record','stg_crrt_module_item_record')"
                                 + " ORDER BY TABLE_NAME")) {
                while (rs.next()) {
                    out.println("  " + String.format("%-32s", rs.getString(1))
                            + " engine=" + rs.getString(2)
                            + " rows≈" + rs.getString(3)
                            + " data=" + (rs.getLong(4) / 1024 / 1024) + "MB");
                }
            }

            out.println("--- 4. 当前连接是否被服务端标记超时 ---");
            out.println("  CONNECTION_ID() = " + scalar(c, "SELECT CONNECTION_ID()"));
            out.println("  已用时间(s) ≈ " + scalar(c,
                    "SELECT TIME_TO_SEC(TIMEDIFF(NOW(), NOW()))"));
        }
        System.out.println("已写入 my-timeout.txt");
    }

    private static String var(Connection c, String name) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SHOW VARIABLES LIKE '" + name + "'")) {
            return rs.next() ? rs.getString(2) : "(不存在)";
        } catch (Exception e) {
            return "(查询失败: " + one(e.getMessage()) + ")";
        }
    }

    private static String scalar(Connection c, String sql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "null";
        } catch (Exception e) {
            return "(失败: " + one(e.getMessage()) + ")";
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }
}

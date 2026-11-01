import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出所有与「连接/语句多久被切断」相关的服务端变量。
 *
 * <p><b>为什么专门查这个：</b>A 院观测装载在 <b>1840 秒（30 分 40 秒）</b> 失败，
 * 报 {@code Connection is closed}。可能的原因有好几个，报错文本本身区分不出来：
 * <ul>
 *   <li>服务端 {@code wait_timeout} / {@code interactive_timeout} —— 空闲到点断开</li>
 *   <li>{@code net_write_timeout} / {@code net_read_timeout} —— 网络读写到点断开</li>
 *   <li>客户端 Hikari {@code maxLifetime}（默认 30 分钟）—— 池主动回收</li>
 * </ul>
 * 三者的修法完全不同，所以必须先把服务端的实际取值摆出来，而不是凭猜测调参。
 *
 * <p>输出同时给出各变量的秒数与「是否接近 1840 秒」，便于一眼看出嫌疑项。
 */
public class TimeoutVarsProbe {

    private static final String[] VARS = {
            "wait_timeout", "interactive_timeout",
            "net_read_timeout", "net_write_timeout",
            "connect_timeout", "max_statement_time",
            "max_allowed_packet", "innodb_lock_wait_timeout"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void show(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            if (!mysql) {
                System.out.println("  （达梦无同名变量，跳过）");
                return;
            }
            for (String v : VARS) {
                try (ResultSet rs = st.executeQuery("SHOW VARIABLES LIKE '" + v + "'")) {
                    if (rs.next()) {
                        String val = rs.getString(2);
                        System.out.printf("  %-26s = %-12s %s%n", v, val, hint(val));
                    } else {
                        System.out.printf("  %-26s = （不存在）%n", v);
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }

    /** 与 1840 秒比对，标出可疑项 */
    private static String hint(String val) {
        try {
            long n = Long.parseLong(val.trim());
            if (n >= 1500 && n <= 2000) {
                return "  ← 与失败时刻 1840 s 吻合，高度可疑";
            }
            if (n > 0 && n < 600) {
                return "  ← 偏小，长批量可能被切断";
            }
        } catch (NumberFormatException ignored) {
            // 非数值（如 0 表示不限）不比对
        }
        return "";
    }
}

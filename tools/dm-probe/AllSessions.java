import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出研究库全部会话，用于判断「装载进程是否还活着、在做什么」。
 *
 * <p>不筛语句：连接池空闲会话也需要看到（sleep 状态说明进程只剩连接、没有任务）。
 */
public class AllSessions {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        String sql = "SELECT ID, HOST, DB, COMMAND, TIME, STATE, LEFT(INFO, 110) AS Q"
                + " FROM information_schema.PROCESSLIST ORDER BY TIME DESC";
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            System.out.println("ID | HOST | DB | CMD | 秒 | STATE | SQL");
            while (rs.next()) {
                System.out.println(rs.getLong(1) + " | " + rs.getString(2) + " | "
                        + rs.getString(3) + " | " + rs.getString(4) + " | "
                        + rs.getLong(5) + "s | " + rs.getString(6) + " | "
                        + String.valueOf(rs.getString(7)).replaceAll("[\\r\\n]+", " "));
            }
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出 A 院研究库上正在跑的写语句及其客户端，用于判断「谁在写同一张表」。
 *
 * <p>本轮出现 fact_input 死锁，而两侧事实表都没有任何锁竞争逻辑——
 * 唯一解释是<b>两个装载进程同时写同一批同一张表</b>。
 * 本探针只读 PROCESSLIST，不做任何修改，用来确认这个判断而不是靠猜。
 */
public class WhoIsWriting {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        String sql = "SELECT ID, HOST, TIME, STATE, LEFT(INFO, 120) AS Q "
                + "FROM information_schema.PROCESSLIST "
                + "WHERE INFO IS NOT NULL AND COMMAND = 'Query' "
                + "AND INFO NOT LIKE '%PROCESSLIST%' "
                + "AND (INFO LIKE 'INSERT%' OR INFO LIKE 'DELETE%' OR INFO LIKE 'UPDATE%'"
                + "     OR INFO LIKE 'SELECT COUNT(*)%') "
                + "ORDER BY TIME DESC";
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            System.out.println("ID | HOST | 秒 | STATE | SQL");
            while (rs.next()) {
                System.out.println(rs.getLong(1) + " | " + rs.getString(2) + " | "
                        + rs.getLong(3) + " | " + rs.getString(4) + " | "
                        + String.valueOf(rs.getString(5)).replaceAll("[\\r\\n]+", " "));
            }
        }
    }
}

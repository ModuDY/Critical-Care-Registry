import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：取 InnoDB 最近一次死锁的完整信息。
 *
 * <p><b>为什么要看这个而不是靠猜：</b>{@code fact_input} 装载时报
 * {@code Deadlock found when trying to get lock}。可能的原因完全相反：
 * <ol>
 *   <li>装载器自己并发写同一批（我们的 bug）；</li>
 *   <li>与院方会话的间隙锁冲突（环境问题，改查询或加重试即可）。</li>
 * </ol>
 * {@code LATEST DETECTED DEADLOCK} 会直接给出两侧事务各自在等哪一行，
 * 一句话就能定性，比读代码猜得快。
 */
public class DeadlockProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SHOW ENGINE INNODB STATUS")) {
                if (rs.next()) {
                    String status = rs.getString("Status");
                    int i = status.indexOf("LATEST DETECTED DEADLOCK");
                    if (i < 0) {
                        System.out.println("（服务端未记录死锁；可能是锁等待超时而非死锁）");
                        return;
                    }
                    // 死锁段通常几百行，取前 120 行足够看清两个事务在争什么
                    String seg = status.substring(i, Math.min(status.length(), i + 6000));
                    String[] lines = seg.split("\n");
                    for (int k = 0; k < Math.min(lines.length, 120); k++) {
                        System.out.println(lines[k]);
                    }
                }
            }
        }
    }
}

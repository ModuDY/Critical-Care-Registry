import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看两侧检查点表的当前内容。
 *
 * <p><b>为什么值得单独看：</b>检查点的存在与否直接决定「重跑是续跑还是从头」。
 * 一条不该存在的检查点会让本该全量重跑的批次<b>跳过数据</b>——
 * 对账仍会通过（分母也按同一个错位游标算），但少了一整段患者。
 */
public class CheckpointProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery("SELECT task_code, load_batch, watermark,"
                    + " loaded_count, update_time FROM " + DB + ".job_etl_checkpoint"
                    + " ORDER BY update_time DESC")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("  %-26s %-20s cursor=%-12s loaded=%,d  %s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getString(5));
                }
                if (!any) {
                    System.out.println("  （无检查点：所有通道下次都是全新装载）");
                }
            } catch (Exception e) {
                System.out.println("  查询失败: " + e.getMessage());
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM " + DB + ".fact_observation")) {
                rs.next();
                System.out.printf("  fact_observation = %,d%n", rs.getLong(1));
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + e.getMessage());
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查看两侧「事实层 / 派生层 / 维表」实际行数，判断链路走到了哪一步。
 *
 * <p>用于回答「现在这套系统能拿来看什么」——STG 有数据不代表事实层有数据，
 * 事实层有数据也不代表派生层能算出完整评分。三层要分别看。
 */
public class LayerStateProbe {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            // CORE 维表
            "dim_patient", "dim_encounter", "dim_stay", "dim_item",
            // 事实层
            "fact_observation", "fact_lab", "fact_bloodgas", "fact_score",
            "fact_io", "fact_output", "fact_input", "fact_medication",
            // 派生层
            "derived_sofa", "derived_apache2", "derived_kdigo",
            // 任务队列
            "job_etl_task"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        System.out.println("side,table,rows");
        check("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        check("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void check(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String t : TABLES) {
                st.setQueryTimeout(120);
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    System.out.println(side + "," + t + "," + (rs.next() ? rs.getLong(1) : -1));
                } catch (Exception e) {
                    String m = e.getMessage() == null ? "" : e.getMessage();
                    System.out.println(side + "," + t + ",ERR("
                            + m.replaceAll("[\\s,]", " ").substring(0, Math.min(40, m.length())) + ")");
                }
            }
        } catch (Exception e) {
            System.out.println(side + ",【连接失败】," + e.getMessage());
        }
    }
}

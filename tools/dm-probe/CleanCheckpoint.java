import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 清除残留检查点（装载已完成但 clear 未提交遗留下来的）。
 *
 * <p><b>为什么必须清：</b>残留检查点会让下次同批重跑<b>静默跳过前面全部数据</b>。
 * 对账仍会通过（分母也按同一游标算）、页面数字也正常，只是少了一整段患者。
 * 这类缺陷比「跑失败」严重得多，因为后者会报错、前者不会。
 *
 * <p>用法：{@code java CleanCheckpoint <A|B> [task_code]}。
 * 不传 task_code 则清空该侧全部检查点。
 */
public class CleanCheckpoint {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String taskCode = args.length > 1 ? args[1] : null;
        boolean mysql = "A".equals(side);
        String url = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");

        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            String where = taskCode == null ? "" : " WHERE task_code = '" + taskCode + "'";
            int n = st.executeUpdate("DELETE FROM " + DB + ".job_etl_checkpoint" + where);
            System.out.println("  已清除检查点 " + n + " 条"
                    + (taskCode == null ? "（全部）" : "（task_code=" + taskCode + "）"));
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

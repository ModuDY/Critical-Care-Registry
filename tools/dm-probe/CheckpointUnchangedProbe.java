import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读、限行：验证「样本模式不写检查点」这条安全约束真的生效。
 *
 * <p><b>为什么必须验证：</b>样本模式只处理 1 块（2 万行），若它写了检查点，
 * 检查点会被推进到这一块的末端；下次全量重跑就会以为「已经跑到这里」，
 * 把中间的 1,800 多万行<b>静默跳过</b>——而对账依然通过（分母按同一游标算）。
 * 这类缺陷不报错，只能靠主动核对检查点来判断。
 */
public class CheckpointUnchangedProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String u = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=120000");
        System.out.println("A 院检查点当前值（样本跑完后应仍是中止时的位置）");
        try (Connection c = DriverManager.getConnection(u, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(30);
            try (ResultSet rs = st.executeQuery("SELECT task_code, load_batch, watermark,"
                    + " loaded_count, update_time FROM " + DB + ".job_etl_checkpoint LIMIT 20")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("  %-24s %-18s cursor=%-10s loaded=%,d  %s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getString(5));
                }
                if (!any) {
                    System.out.println("  （无检查点）");
                }
            }
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 给已部署的 dim_item 加 io_type 列（方案 A 的迁移）。
 *
 * <p>004 初始脚本已含本列；本探针只服务「已经在跑、缺这列」的库。
 * 先做存在性检查，已存在则跳过，重复执行是幂等的，不会报「列已存在」。
 * A 院 MariaDB / B 院 DM8 两侧都跑，保持结构一致。
 */
public class AlterDimItemIoType {

    private static final String TGT_DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        // dim_item 是全局维表，只在研究库（A 院 MariaDB zing_ccr_db_prod）有一份；
        // B 院数据最终也入这同一研究库，DM8 是 B 院源库、无 dim_item，无需 ALTER。
        run("研究库 A 院 MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
    }

    private static void run(String label, String url, String user, String pwd,
                            boolean mysql) throws Exception {
        System.out.println("########## " + label);
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            if (hasColumn(st, mysql)) {
                System.out.println("  io_type 已存在，跳过");
                return;
            }
            st.execute("ALTER TABLE " + TGT_DB + ".dim_item ADD COLUMN io_type CHAR(1) DEFAULT NULL");
            System.out.println("  已加列 io_type CHAR(1) DEFAULT NULL");
            System.out.println("  复查存在性 = " + hasColumn(st, mysql));
        }
    }

    private static boolean hasColumn(Statement st, boolean mysql) throws Exception {
        String sql = mysql
                ? "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='"
                  + "zing_ccr_db_prod' AND TABLE_NAME='dim_item' AND COLUMN_NAME='io_type'"
                : "SELECT COUNT(*) FROM ALL_TAB_COLUMNS WHERE OWNER='ZING_CCR_DB_PROD'"
                  + " AND TABLE_NAME='DIM_ITEM' AND COLUMN_NAME='IO_TYPE'";
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getLong(1) > 0;
        }
    }
}

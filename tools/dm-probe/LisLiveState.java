import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：直接看 LIS 表按批次的行数，以及 MariaDB 里当前正在跑的语句。
 *
 * <p>LIS 第一片跑了 20 分钟仍未见入仓，需要区分两种情况：
 * <ol>
 *   <li>仍在 {@code countSourceScoped}（scope 内 COUNT）——那说明 COUNT 本身慢；</li>
 *   <li>已在插但目标表行数查不出来——那是 LoadProgress 自己的 COUNT 慢。</li>
 * </ol>
 * 查 {@code information_schema.PROCESSLIST} 能直接看到当前在跑什么语句。
 */
public class LisLiveState {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            System.out.println("=== 当前正在执行的语句（除本会话）===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT ID, TIME, STATE, LEFT(INFO, 260) FROM information_schema.PROCESSLIST"
                            + " WHERE INFO IS NOT NULL AND INFO NOT LIKE '%PROCESSLIST%'"
                            + " ORDER BY TIME DESC LIMIT 8")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.println("  id=" + rs.getString(1) + " " + rs.getString(2) + "s ["
                            + rs.getString(3) + "]");
                    System.out.println("     " + rs.getString(4));
                }
                if (!any) {
                    System.out.println("  （无其它活动语句）");
                }
            }

            System.out.println();
            System.out.println("=== LIS 表按批次行数（只查该批次，走索引）===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT load_batch, COUNT(*) FROM " + DB + ".stg_patient_info_lis_item"
                            + " WHERE load_batch LIKE 'lis-verify%' GROUP BY load_batch")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.println("  " + rs.getString(1) + " = " + rs.getLong(2));
                }
                if (!any) {
                    System.out.println("  （尚无该批次数据）");
                }
            }
        }
    }
}

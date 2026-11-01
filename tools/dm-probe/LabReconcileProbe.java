import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 fact_lab 的「源 1,604,069 vs 入仓 60,508」这 45,000 行差额。
 *
 * <p><b>现象：</b>对账报「入仓数比源有效数多 45,000」。
 * 但入仓 60,508 明显小于源 1,604,069，提示语「入仓比源多」与数字矛盾——
 * 说明 {@code Reconciliation} 的比较方向或字段含义被用错了，
 * 或者「过滤」那 1,588,561 里包含了不该算进等式的部分。
 *
 * <p>本探针把 STG 各分片行数、源侧已删除行、以及 fact_lab 实际行数逐项列出，
 * 让等式能手动对上。
 */
public class LabReconcileProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("=== STG 各分片行数（含已删）===");
            long total = 0;
            long alive = 0;
            try (ResultSet rs = st.executeQuery(
                    "SELECT load_batch, COUNT(*),"
                            + " SUM(CASE WHEN src_del_flag='0' THEN 1 ELSE 0 END)"
                            + " FROM " + DB + ".stg_patient_info_lis_item"
                            + " WHERE load_batch LIKE 'lis-verify-20261101%'"
                            + " GROUP BY load_batch")) {
                while (rs.next()) {
                    long t = rs.getLong(2);
                    long a = rs.getLong(3);
                    total += t;
                    alive += a;
                    System.out.printf("  %-30s 总 %,9d  未删 %,9d%n",
                            rs.getString(1), t, a);
                }
            }
            System.out.printf("  合计：总 %,d  未删 %,d%n", total, alive);

            System.out.println();
            System.out.println("=== fact_lab 实际行数（按批号）===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT load_batch, COUNT(*) FROM " + DB + ".fact_lab"
                            + " GROUP BY load_batch")) {
                while (rs.next()) {
                    System.out.printf("  %-24s %,d 行%n", rs.getString(1), rs.getLong(2));
                }
            }
            System.out.println();
            System.out.println("=== fact_lab 按编码 ===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT lis_item_code, COUNT(*) FROM " + DB + ".fact_lab"
                            + " GROUP BY lis_item_code ORDER BY COUNT(*) DESC")) {
                while (rs.next()) {
                    System.out.printf("  %-10s %,8d 行%n", rs.getString(1), rs.getLong(2));
                }
            }
        }
    }
}

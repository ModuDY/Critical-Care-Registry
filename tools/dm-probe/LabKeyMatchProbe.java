import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证 LIS 与 {@code dim_encounter} 该用哪个键关联。
 *
 * <p><b>背景：</b>fact_lab 装载后 165.9 万行里有 160 万被判「非 ICU 住院白名单」，
 * 只有 5.3 万入仓（3.2%）。这个比例太低了，不像「ICU 只占全院一小部分」，
 * 更像关联键选错。
 *
 * <p><b>看到的证据：</b>
 * <pre>
 *   dim_encounter.in_hospital_serial_no = 000921214d7711efaaf0bfbf4f4b3f44  （UUID）
 *   LIS.in_hospital_serial_no           = 20240930010530                    （纯数字）
 *   dim_encounter.in_hospital_no        = 300268404                         （9 位数字）
 *   LIS.in_hospital_no                  = 300029752                         （9 位数字）
 * </pre>
 * 前两个形态不同，后两个形态一致。本探针把两种 join 的命中率都算出来，
 * 用数据而不是推测来决定用哪个键。
 */
public class LabKeyMatchProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String LIS = DB + ".stg_patient_info_lis_item";
    private static final String ENC = DB + ".dim_encounter";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(900);

            // 限定到肌酐之外的已有两片，避免全表扫太久
            String scope = " WHERE l.load_batch LIKE 'lis-verify-20261101%'";

            System.out.println("=== 关联键 A：in_hospital_serial_no（当前实现） ===");
            count(st, "SELECT COUNT(*), SUM(CASE WHEN e.id IS NULL THEN 0 ELSE 1 END)"
                    + " FROM " + LIS + " l LEFT JOIN " + ENC + " e"
                    + " ON e.in_hospital_serial_no = l.in_hospital_serial_no"
                    + " AND e.del_flag = '0'" + scope);

            System.out.println();
            System.out.println("=== 关联键 B：in_hospital_no ===");
            count(st, "SELECT COUNT(*), SUM(CASE WHEN e.id IS NULL THEN 0 ELSE 1 END)"
                    + " FROM " + LIS + " l LEFT JOIN " + ENC + " e"
                    + " ON e.in_hospital_no = l.in_hospital_no"
                    + " AND e.del_flag = '0'" + scope);

            System.out.println();
            System.out.println("=== 两键的形态对比（各取 5 条） ===");
            System.out.println("  dim_encounter:");
            sample(st, "SELECT in_hospital_no, in_hospital_serial_no FROM " + ENC
                    + " WHERE del_flag='0' LIMIT 5");
            System.out.println("  LIS:");
            sample(st, "SELECT in_hospital_no, in_hospital_serial_no FROM " + LIS + scope
                    + " LIMIT 5");

            System.out.println();
            System.out.println("=== 若按 in_hospital_no 关联，入仓量估算（仅白名单三项） ===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT l.lis_item_code, COUNT(*) AS total,"
                            + " SUM(CASE WHEN e.id IS NULL THEN 0 ELSE 1 END) AS matched"
                            + " FROM " + LIS + " l LEFT JOIN " + ENC + " e"
                            + " ON e.in_hospital_no = l.in_hospital_no AND e.del_flag = '0'"
                            + scope + " GROUP BY l.lis_item_code")) {
                while (rs.next()) {
                    System.out.printf("  %s: 总 %,d  命中住院 %,d%n",
                            rs.getString(1), rs.getLong(2), rs.getLong(3));
                }
            }
        }
    }

    private static void count(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                long total = rs.getLong(1);
                long matched = rs.getLong(2);
                System.out.printf("  LIS 行数 %,d，命中住院 %,d（%.1f%%）%n",
                        total, matched, total == 0 ? 0 : matched * 100.0 / total);
            }
        }
    }

    private static void sample(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                System.out.println("    in_hospital_no=" + rs.getString(1)
                        + "  serial_no=" + rs.getString(2));
            }
        }
    }
}

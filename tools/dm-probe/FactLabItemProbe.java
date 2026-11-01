import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看 {@code fact_lab} 里到底有哪些项目、各多少行。
 *
 * <p><b>为什么要查：</b>字典补丁已把 502330/502338 补进 dim_item，fact_lab 也报
 * 「非白名单过滤 0 行」，但对账后入仓只有 34,460 行，且 KDIGO 仍报 6,623 个停留
 * 全部缺肌酐。可能原因：
 * <ol>
 *   <li>肌酐确实入仓了，但 {@code item_name} 里不含「肌酐」二字（KDIGO 按名称匹配）；</li>
 *   <li>肌酐片抽到的数据不在 ICU 白名单里（那 94.4 万行被过滤的就是它）。</li>
 * </ol>
 * 两者处理方式完全不同，必须用数据分辨。
 */
public class FactLabItemProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            System.out.println("=== fact_lab 里各项目行数 ===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, COUNT(*) FROM " + DB + ".fact_lab f"
                            + " JOIN " + DB + ".dim_item i ON i.id = f.item_id"
                            + " GROUP BY i.item_code, i.item_name ORDER BY COUNT(*) DESC")) {
                while (rs.next()) {
                    System.out.printf("  %-10s %-14s %,8d 行%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3));
                }
            }
            System.out.println();
            System.out.println("=== dim_item(lab) 全部条目（确认补丁已写入）===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT item_code, item_name FROM " + DB + ".dim_item"
                            + " WHERE source_module='lab' AND del_flag='0' ORDER BY item_code")) {
                while (rs.next()) {
                    System.out.printf("  %-10s %s%n", rs.getString(1), rs.getString(2));
                }
            }
            System.out.println();
            System.out.println("=== STG 里肌酐(502338) 属于多少个 ICU 住院 ===");
            // 用 LIS STG 的 in_hospital_serial_no 与 map_encounter 比对
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) AS total,"
                            + " SUM(CASE WHEN m.patient_id IS NULL THEN 0 ELSE 1 END) AS in_icu"
                            + " FROM " + DB + ".stg_patient_info_lis_item l"
                            + " LEFT JOIN (SELECT DISTINCT in_hospital_serial_no, patient_id"
                            + "   FROM " + DB + ".map_encounter"
                            + "   WHERE match_status='matched' AND del_flag='0') m"
                            + " ON m.in_hospital_serial_no = l.in_hospital_serial_no"
                            + " WHERE l.lis_item_code = '502338'"
                            + " AND l.src_del_flag = '0'")) {
                if (rs.next()) {
                    System.out.println("  502338 总行数=" + rs.getLong(1)
                            + "  命中 ICU 白名单=" + rs.getLong(2));
                }
            }
        }
    }
}

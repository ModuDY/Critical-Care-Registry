import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查清 fact_lab 为何过滤掉 160 万行（96%）「非 ICU 住院白名单」。
 *
 * <p>LIS STG 有 165.9 万行，却只有 5.3 万进 fact_lab。两种可能：
 * <ol>
 *   <li>真的只有 5.3 万行属于 ICU 患者（LIS 是全院的，ICU 只占一部分）；</li>
 *   <li>关联键对不上（LIS 用 in_hospital_serial_no，dim_encounter 用别的键），
 *       于是几乎所有行都被判成「非白名单」——那是 bug，且症状看起来像数据本来就没有。</li>
 * </ol>
 * 必须区分：前者可接受，后者会让 KDIGO 永远算不出来。
 */
public class LabJoinProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String LIS_BATCH = "lis-verify-20261101";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("=== LIS STG 批号分布 ===");
            try (ResultSet rs = st.executeQuery("SELECT load_batch, COUNT(*) FROM " + DB
                    + ".stg_patient_info_lis_item GROUP BY load_batch")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + " = " + rs.getLong(2));
                }
            }

            System.out.println();
            System.out.println("=== LIS 中保留 3 项的编码分布 ===");
            try (ResultSet rs = st.executeQuery("SELECT lis_item_code, COUNT(*) FROM " + DB
                    + ".stg_patient_info_lis_item WHERE load_batch LIKE '" + LIS_BATCH + "%'"
                    + " GROUP BY lis_item_code ORDER BY COUNT(*) DESC")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + " = " + rs.getLong(2));
                }
            }

            System.out.println();
            System.out.println("=== dim_encounter 的键 ===");
            try (ResultSet rs = st.executeQuery("SELECT id, src_encounter_id, patient_id"
                    + " FROM " + DB + ".dim_encounter WHERE del_flag = '0' LIMIT 3")) {
                while (rs.next()) {
                    System.out.println("  id=" + rs.getLong(1) + " src=" + rs.getString(2)
                            + " patient=" + rs.getLong(3));
                }
            }

            System.out.println();
            System.out.println("=== LIS 的 in_hospital_serial_no 样例 ===");
            try (ResultSet rs = st.executeQuery("SELECT in_hospital_serial_no, COUNT(*) FROM "
                    + DB + ".stg_patient_info_lis_item WHERE load_batch LIKE '" + LIS_BATCH + "%'"
                    + " GROUP BY in_hospital_serial_no ORDER BY COUNT(*) DESC LIMIT 5")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + " = " + rs.getLong(2));
                }
            }

            System.out.println();
            System.out.println("=== 交集：LIS 的住院号 命中 dim_encounter 的比例 ===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) AS lis_rows,"
                            + " SUM(CASE WHEN e.id IS NULL THEN 0 ELSE 1 END) AS matched"
                            + " FROM " + DB + ".stg_patient_info_lis_item l"
                            + " LEFT JOIN " + DB + ".dim_encounter e"
                            + "   ON e.src_encounter_id = l.in_hospital_serial_no"
                            + "  AND e.del_flag = '0'"
                            + " WHERE l.load_batch LIKE '" + LIS_BATCH + "%'")) {
                if (rs.next()) {
                    System.out.println("  LIS 行数=" + rs.getLong(1)
                            + "  命中住院=" + rs.getLong(2));
                }
            }
        }
    }
}

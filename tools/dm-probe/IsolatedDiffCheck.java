import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对「被隔离的停留，其所属患者/住院是否也一起没进维表」。
 *
 * <p><b>为什么必须查：</b>B 院源有 3,682 条有效停留、3,027 个患者、3,026 次住院，
 * 而加载后 dim_patient=3,023、dim_encounter=3,024，都少了一点。
 * 少本身可能是对的（被隔离停留独占的患者/住院本就不该入表），
 * 也可能是错的（键拼错导致整片丢失）。两者的表象完全相同：
 * 都是「维表行数比源少几行」。
 *
 * <p>判据：对每一个差额，都必须能指名道姓地对应到具体的被隔离停留。
 * 差额 = 0 才对得上，对不上就说明还有别的丢失路径。
 */
public class IsolatedDiffCheck {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("isolated-diff-check.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("=== map_stay 中被隔离的停留 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT src_stay_id, match_status, match_detail"
                         + " FROM " + DB + ".map_stay WHERE match_status <> 'matched'"
                         + " ORDER BY src_stay_id")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1) + " [" + rs.getString(2) + "] "
                            + rs.getString(3));
                }
            }

            out.println();
            out.println("=== 被隔离停留对应的源患者/住院（应恰好构成差额）===");
            // 用 map_stay 的 src_stay_id 回查 STG，看这些停留的 his_no / serial_no
            String sql = "SELECT m.src_stay_id, s.in_hospital_his_no, s.in_hospital_serial_no,"
                    + " s.in_hospital_no, m.match_status"
                    + " FROM " + DB + ".map_stay m JOIN " + DB + ".stg_patient_info s"
                    + "   ON s.src_record_id = m.src_stay_id"
                    + " WHERE m.match_status <> 'matched'"
                    + "   AND s.load_batch = '20261031' ORDER BY m.src_stay_id";
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1)
                            + " | his=" + rs.getString(2)
                            + " | serial=" + rs.getString(3)
                            + " | hosp=" + rs.getString(4)
                            + " | " + rs.getString(5));
                }
            }

            out.println();
            out.println("=== 这些患者/住院是否有别的停留已入维表 ===");
            // 若某被隔离患者还有其它 MATCHED 停留，则它仍应出现在 dim_patient 里
            String sql2 = "SELECT s.in_hospital_his_no,"
                    + "   SUM(CASE WHEN m.match_status = 'matched' THEN 1 ELSE 0 END) AS ok_stays,"
                    + "   COUNT(*) AS all_stays"
                    + " FROM " + DB + ".stg_patient_info s"
                    + " LEFT JOIN " + DB + ".map_stay m ON m.src_stay_id = s.src_record_id"
                    + " WHERE s.load_batch = '20261031'"
                    + "   AND s.in_hospital_his_no IN ("
                    + "     SELECT s2.in_hospital_his_no FROM " + DB + ".map_stay m2"
                    + "     JOIN " + DB + ".stg_patient_info s2 ON s2.src_record_id = m2.src_stay_id"
                    + "     WHERE m2.match_status <> 'matched' AND s2.load_batch = '20261031')"
                    + " GROUP BY s.in_hospital_his_no ORDER BY s.in_hospital_his_no";
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql2)) {
                while (rs.next()) {
                    out.println("  his=" + rs.getString(1)
                            + " 已入维表停留=" + rs.getLong(2)
                            + " 总停留=" + rs.getLong(3)
                            + (rs.getLong(2) > 0 ? "  ← 该患者应在 dim_patient 中" : "  ← 纯隔离患者"));
                }
            }

            out.println();
            out.println("=== 最终对账 ===");
            count(out, c, "dim_patient", "SELECT COUNT(*) FROM " + DB + ".dim_patient");
            count(out, c, "dim_encounter", "SELECT COUNT(*) FROM " + DB + ".dim_encounter");
            count(out, c, "dim_stay", "SELECT COUNT(*) FROM " + DB + ".dim_stay");
            count(out, c, "map_stay matched",
                    "SELECT COUNT(*) FROM " + DB + ".map_stay WHERE match_status = 'matched'");
            count(out, c, "map_stay 隔离",
                    "SELECT COUNT(*) FROM " + DB + ".map_stay WHERE match_status <> 'matched'");
        }
        System.out.println("已写入 isolated-diff-check.txt");
    }

    private static void count(PrintWriter out, Connection c, String label, String sql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            out.println("  " + String.format("%-22s", label) + " = " + (rs.next() ? rs.getLong(1) : -1));
        } catch (Exception e) {
            out.println("  " + label + " -> " + e.getMessage());
        }
    }
}

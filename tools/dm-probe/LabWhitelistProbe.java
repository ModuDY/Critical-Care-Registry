import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查清 fact_lab 过滤 160 万行「非 ICU 住院白名单」是否合理。
 *
 * <p><b>要判断的事：</b>LIS 是<b>全院</b>检验，ICU 患者只占其中一部分，
 * 96% 被过滤可能完全正常。但也不能排除关联键接错导致几乎全被过滤——
 * 两种情况的处理完全不同（一个不用管，一个会让 KDIGO 永远算不出）。
 *
 * <p><b>判据：</b>看 LIS 里出现过的住院号有多少个，其中多少个在
 * {@code map_encounter}（ICU 白名单）里。若是「若干万个住院号里只有几百个在 ICU」，
 * 过滤就是对的；若是「ICU 住院号一个都匹配不上」，就是键接错了。
 */
public class LabWhitelistProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(900);

            System.out.println("=== map_encounter 概况 ===");
            show(st, "SELECT COUNT(*) AS rows_all,"
                    + " SUM(CASE WHEN match_status='matched' AND del_flag='0' THEN 1 ELSE 0 END)"
                    + " AS matched FROM " + DB + ".map_encounter");
            System.out.println("  样例：");
            try (ResultSet rs = st.executeQuery("SELECT in_hospital_serial_no, patient_id,"
                    + " match_status FROM " + DB + ".map_encounter LIMIT 5")) {
                while (rs.next()) {
                    System.out.println("    serial=" + rs.getString(1)
                            + " patient=" + rs.getLong(2) + " status=" + rs.getString(3));
                }
            }

            System.out.println();
            System.out.println("=== LIS 里的不同住院号数量 vs 命中白名单的 ===");
            // LIS 有 165 万行，先按住院号聚合（去重后只有几万个），再比对
            String sql = "SELECT COUNT(*) AS hosp_total,"
                    + " SUM(CASE WHEN m.patient_id IS NULL THEN 0 ELSE 1 END) AS hosp_in_icu"
                    + " FROM (SELECT DISTINCT in_hospital_serial_no FROM " + DB
                    + ".stg_patient_info_lis_item"
                    + " WHERE load_batch LIKE 'lis-verify-20261101%') l"
                    + " LEFT JOIN (SELECT DISTINCT in_hospital_serial_no, patient_id"
                    + "   FROM " + DB + ".map_encounter"
                    + "   WHERE match_status='matched' AND del_flag='0') m"
                    + " ON m.in_hospital_serial_no = l.in_hospital_serial_no";
            show(st, sql);

            System.out.println();
            System.out.println("=== 命中白名单的行数（才是理论入仓上限） ===");
            String sql2 = "SELECT COUNT(*) FROM " + DB + ".stg_patient_info_lis_item l"
                    + " WHERE l.load_batch LIKE 'lis-verify-20261101%'"
                    + " AND EXISTS (SELECT 1 FROM " + DB + ".map_encounter m"
                    + "   WHERE m.in_hospital_serial_no = l.in_hospital_serial_no"
                    + "   AND m.match_status='matched' AND m.del_flag='0')";
            show(st, sql2);
        }
    }

    private static void show(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            var md = rs.getMetaData();
            if (rs.next()) {
                StringBuilder sb = new StringBuilder("  ");
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    sb.append(md.getColumnLabel(i)).append('=')
                            .append(rs.getObject(i)).append("  ");
                }
                System.out.println(sb);
            } else {
                System.out.println("  （无结果）");
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：追踪肌酐（502338）在「STG → fact_lab」这条链路上的去向。
 *
 * <p><b>已确认的事实：</b>
 * <ul>
 *   <li>STG 里 502338 有 41 万行，其中 15,602 行属于 ICU 白名单；</li>
 *   <li>{@code dim_item} 里有 502338 这一条（字典补丁已生效）；</li>
 *   <li>fact_lab 装载报「非 ICU 住院白名单过滤 944,609 行」，
 *       但<b>没有</b>报「非 lab 字典白名单」——说明字典这一关已经过了；</li>
 *   <li>装载完成后 fact_lab 里只有 502227 与 502330，<b>没有 502338</b>。</li>
 * </ul>
 * 三者合起来说明：肌酐那 15,602 行在「住院归属」这一步被过滤了。
 * 本探针直接比对 STG 与 map_encounter 的键，找出为什么。
 */
public class CreatinineTraceProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("=== fact_lab 里 502338 是否有数据 ===");
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + ".fact_lab"
                    + " WHERE lis_item_code = '502338'")) {
                System.out.println("  fact_lab 中 502338 = " + (rs.next() ? rs.getLong(1) : -1));
            }

            System.out.println();
            System.out.println("=== STG 里 502338 的批次与行数 ===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT load_batch, COUNT(*), COUNT(DISTINCT in_hospital_serial_no)"
                            + " FROM " + DB + ".stg_patient_info_lis_item"
                            + " WHERE lis_item_code = '502338' GROUP BY load_batch")) {
                while (rs.next()) {
                    System.out.printf("  批号 %-24s %,8d 行  不同住院号 %,6d%n",
                            rs.getString(1), rs.getLong(2), rs.getLong(3));
                }
            }

            System.out.println();
            System.out.println("=== 502338 的住院号样例 vs map_encounter ===");
            try (ResultSet rs = st.executeQuery(
                    "SELECT l.in_hospital_serial_no,"
                            + " (SELECT COUNT(*) FROM " + DB + ".map_encounter m"
                            + "  WHERE m.in_hospital_serial_no = l.in_hospital_serial_no"
                            + "  AND m.match_status='matched' AND m.del_flag='0') AS hit"
                            + " FROM " + DB + ".stg_patient_info_lis_item l"
                            + " WHERE l.lis_item_code = '502338' GROUP BY l.in_hospital_serial_no"
                            + " LIMIT 8")) {
                while (rs.next()) {
                    System.out.printf("  住院号=%-24s 命中白名单=%d%n",
                            rs.getString(1), rs.getLong(2));
                }
            }

            System.out.println();
            System.out.println("=== 三个编码各自命中 ICU 白名单的行数（同期对比）===");
            for (String code : new String[]{"502227", "502330", "502338"}) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) AS total,"
                                + " SUM(CASE WHEN m.in_hospital_serial_no IS NULL THEN 0 ELSE 1 END)"
                                + " AS hit"
                                + " FROM " + DB + ".stg_patient_info_lis_item l"
                                + " LEFT JOIN (SELECT DISTINCT in_hospital_serial_no"
                                + "   FROM " + DB + ".map_encounter"
                                + "   WHERE match_status='matched' AND del_flag='0') m"
                                + " ON m.in_hospital_serial_no = l.in_hospital_serial_no"
                                + " WHERE l.lis_item_code = '" + code + "'"
                                + " AND l.src_del_flag = '0'")) {
                    if (rs.next()) {
                        long total = rs.getLong(1);
                        long hit = rs.getLong(2);
                        System.out.printf("  %s：总 %,8d  命中 %,6d（%.1f%%）%n",
                                code, total, hit, total == 0 ? 0 : hit * 100.0 / total);
                    }
                }
            }
        }
    }
}

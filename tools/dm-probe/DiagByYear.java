import java.sql.*;
/** 只读：诊断覆盖是否与年份相关——若只有近年有，说明是源系统上线时间问题，不是数据缺陷。 */
public class DiagByYear {
    public static void main(String[] a) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(DmEnv.myUrl().replace("socketTimeout=15000","socketTimeout=300000"), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            String sql = "SELECT YEAR(s.in_depart_time) y, COUNT(*) stays,"
                + " SUM(CASE WHEN EXISTS (SELECT 1 FROM zing_icu_db_prod.patient_info_diagnosis d"
                + "   WHERE d.patient_id = s.src_stay_id AND d.del_flag = 0) THEN 1 ELSE 0 END) with_diag,"
                + " SUM(CASE WHEN EXISTS (SELECT 1 FROM zing_icu_db_prod.patient_info_diagnosis d"
                + "   WHERE d.patient_id = s.src_stay_id AND d.del_flag = 0"
                + "     AND d.diag_type_name='主要诊断' AND d.diag_time >= s.in_depart_time"
                + "     AND (s.out_depart_time IS NULL OR d.diag_time <= s.out_depart_time))"
                + "   THEN 1 ELSE 0 END) with_main"
                + " FROM zing_ccr_db_prod.dim_stay s WHERE s.del_flag='0'"
                + " GROUP BY y ORDER BY y";
            System.err.println("年份   停留数   有诊断   有窗口内主要诊断");
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    System.err.printf("%-5s %-8d %-8d %d%n",
                        rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4));
                }
            }
            System.err.flush();
        }
    }
}

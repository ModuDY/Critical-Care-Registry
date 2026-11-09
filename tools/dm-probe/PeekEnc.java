import java.sql.*;
public class PeekEnc {
    public static void main(String[] a) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            String[][] qs = {
                {"dim_encounter 住院号样本", "SELECT id, in_hospital_no, in_hospital_serial_no FROM zing_ccr_db_prod.dim_encounter LIMIT 4"},
                {"dim_patient 患者标识样本", "SELECT id, patient_hash FROM zing_ccr_db_prod.dim_patient LIMIT 3"},
                {"dim_encounter 行数", "SELECT COUNT(*) FROM zing_ccr_db_prod.dim_encounter WHERE del_flag='0'"},
            };
            for (String[] q : qs) {
                System.err.println("=== " + q[0]);
                try (ResultSet rs = st.executeQuery(q[1])) {
                    int n = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        StringBuilder sb = new StringBuilder("  ");
                        for (int i = 1; i <= n; i++) sb.append(rs.getString(i)).append("  ");
                        System.err.println(sb);
                    }
                }
                System.err.flush();
            }
        }
    }
}

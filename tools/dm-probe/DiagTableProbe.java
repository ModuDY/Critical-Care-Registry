import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读勘查：A 院 {@code patient_info_diagnosis} 能不能落到 ICU 停留上。
 *
 * <p>能不能用，取决于两个问题：<b>拿什么关联</b>（键是什么），
 * 以及<b>有没有「主要诊断」这个语义</b>（否则 Table 1 只能放一堆并列诊断）。
 */
public class DiagTableProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);

            say("=== 1. patient_info_diagnosis 列结构");
            try (ResultSet rs = st.executeQuery(
                    "SELECT column_name, data_type, character_maximum_length, column_comment"
                            + " FROM information_schema.columns"
                            + " WHERE table_schema='" + SRC + "'"
                            + "   AND table_name='patient_info_diagnosis'"
                            + " ORDER BY ordinal_position")) {
                while (rs.next()) {
                    String cm = rs.getString(4);
                    say(String.format("    %-24s %-12s %-6s %s",
                            rs.getString(1), rs.getString(2),
                            rs.getString(3) == null ? "" : rs.getString(3),
                            cm == null ? "" : cm));
                }
            }

            say("\n=== 2. 样本行（5 条）");
            sample(st, "SELECT * FROM " + SRC + ".patient_info_diagnosis LIMIT 5");

            say("\n=== 3. 诊断类别与级别分布（决定能不能挑出「主要诊断」）");
            sample(st, "SELECT diag_type_name, COUNT(*) n FROM " + SRC
                    + ".patient_info_diagnosis WHERE del_flag=0"
                    + " GROUP BY diag_type_name ORDER BY n DESC LIMIT 12");
            say("  -- diag_level：01=主要诊断 / 02=次要诊断");
            sample(st, "SELECT diag_level, COUNT(*) n FROM " + SRC
                    + ".patient_info_diagnosis WHERE del_flag=0"
                    + " GROUP BY diag_level ORDER BY n DESC");

            say("\n=== 4. 关联键可行性");
            sample(st, "SELECT COUNT(*) AS diag_rows,"
                    + " COUNT(DISTINCT patient_id) AS distinct_patient"
                    + " FROM " + SRC + ".patient_info_diagnosis WHERE del_flag=0");
            say("  -- patient_info 的列名（上一版猜 patient_id，猜错了）");
            sample(st, "SELECT column_name FROM information_schema.columns"
                    + " WHERE table_schema='" + SRC + "' AND table_name='patient_info'"
                    + "   AND column_name IN ('id','patient_id','in_hospital_no','patient_info_id')");
            sample(st, "SELECT COUNT(*) AS matched FROM " + SRC + ".patient_info_diagnosis d"
                    + " JOIN " + SRC + ".patient_info p ON p.id = d.patient_id"
                    + " WHERE d.del_flag=0");
            sample(st, "SELECT COUNT(*) AS matched FROM " + SRC + ".patient_info_diagnosis d"
                    + " JOIN " + SRC + ".patient_info p ON p.in_hospital_no = d.in_hospital_no"
                    + " WHERE d.del_flag=0");

            say("\n=== 5. 每停留的诊断条数分布（前 12 档）");
            sample(st, "SELECT cnt, COUNT(*) AS stays FROM ("
                    + "  SELECT patient_id, COUNT(*) cnt FROM " + SRC
                    + ".patient_info_diagnosis WHERE del_flag=0 GROUP BY patient_id) t"
                    + " GROUP BY cnt ORDER BY cnt LIMIT 12");
        }
    }

    private static void sample(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= n; i++) {
                    String v = rs.getString(i);
                    if (v != null && v.length() > 40) {
                        v = v.substring(0, 40) + "…";
                    }
                    sb.append(v).append("  ");
                }
                say(sb.toString());
            }
        } catch (Exception e) {
            say("    查询失败：" + e.getMessage());
        }
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}

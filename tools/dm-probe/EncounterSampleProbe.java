import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看 A 院三个键的真实样例，判定它们各自的粒度。
 *
 * <p>上一轮 {@link EncounterGranularityProbe} 用 {@code LIMIT} 子查询取样，
 * MariaDB 报 1235（不支持 {@code LIMIT & IN/ALL/ANY/SOME subquery}），
 * A 院样例没拿到。B 院样例已很清晰：
 * {@code in_hospital_no = his_no + 3 位序号}（1000624493003/004/005…），
 * 即 <b>B 院 in_hospital_no 是 ICU 停留号</b>，比 serial_no 更细。
 *
 * <p>A 院的去重数关系是反的（serial 6,483 > (his,no) 6,280），
 * 必须看原始行才能判断 in_hospital_no 与 serial_no 各是什么，
 * 不能靠"通常住院号是这样"的常识推。
 */
public class EncounterSampleProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("encounter-sample.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("--- A 院：in_hospital_no 与 serial_no 的关系样例 ---");

            out.println("1) 同一个 in_hospital_no 下 serial_no 多于一个（共 158 组，取前 5 组）:");
            sample(out, c, "SELECT in_hospital_his_no, in_hospital_no, in_hospital_serial_no,"
                    + " in_hospital_time, in_depart_time, out_depart_time, out_vest_type"
                    + " FROM " + SRC + ".patient_info p WHERE p.del_flag = 0"
                    + " AND p.in_hospital_no IN ("
                    + "   SELECT x.in_hospital_no FROM ("
                    + "     SELECT in_hospital_no FROM " + SRC + ".patient_info"
                    + "     WHERE del_flag = 0 GROUP BY in_hospital_no"
                    + "     HAVING COUNT(DISTINCT in_hospital_serial_no) > 1"
                    + "     ORDER BY COUNT(DISTINCT in_hospital_serial_no) DESC"
                    + "     LIMIT 5) x)"
                    + " ORDER BY p.in_hospital_no, p.in_depart_time");

            out.println();
            out.println("2) 同一个 serial_no 出现在多个患者下（若有）:");
            sample(out, c, "SELECT in_hospital_his_no, in_hospital_no, in_hospital_serial_no,"
                    + " in_depart_time, out_depart_time"
                    + " FROM " + SRC + ".patient_info p WHERE p.del_flag = 0"
                    + " AND p.in_hospital_serial_no IN ("
                    + "   SELECT y.in_hospital_serial_no FROM ("
                    + "     SELECT in_hospital_serial_no FROM " + SRC + ".patient_info"
                    + "     WHERE del_flag = 0 GROUP BY in_hospital_serial_no"
                    + "     HAVING COUNT(DISTINCT in_hospital_his_no) > 1 LIMIT 3) y)"
                    + " ORDER BY p.in_hospital_serial_no");

            out.println();
            out.println("3) 一个多次入 ICU 的患者（his_no 出现次数最多者）:");
            String topHis = topHisNo(c);
            if (topHis != null) {
                out.println("   his_no = " + topHis);
                sample(out, c, "SELECT in_hospital_his_no, in_hospital_no, in_hospital_serial_no,"
                        + " in_hospital_time, in_depart_time, out_depart_time, out_vest_type"
                        + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                        + " AND in_hospital_his_no = '" + topHis + "'"
                        + " ORDER BY in_depart_time");
            }

            out.println();
            out.println("4) in_hospital_no 被多患者共用时，它长什么样（取 300128296）:");
            sample(out, c, "SELECT in_hospital_his_no, in_hospital_no, in_hospital_serial_no,"
                    + " in_depart_time, out_depart_time"
                    + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                    + " AND in_hospital_no = '300128296' ORDER BY in_depart_time");
        }
        System.out.println("已写入 encounter-sample.txt");
    }

    private static String topHisNo(Connection c) {
        String sql = "SELECT in_hospital_his_no, COUNT(*) AS n FROM " + SRC + ".patient_info"
                + " WHERE del_flag = 0 GROUP BY in_hospital_his_no ORDER BY n DESC LIMIT 1";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void sample(PrintWriter out, Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            st.setMaxRows(30);
            try (ResultSet rs = st.executeQuery(sql)) {
                int cols = rs.getMetaData().getColumnCount();
                boolean any = false;
                while (rs.next()) {
                    StringBuilder sb = new StringBuilder("    ");
                    for (int i = 1; i <= cols; i++) {
                        sb.append(rs.getString(i)).append(" | ");
                    }
                    out.println(sb);
                    any = true;
                }
                if (!any) {
                    out.println("    （无）");
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

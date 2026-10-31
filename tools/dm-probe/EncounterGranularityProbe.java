import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：确认「住院」到底是哪个键。
 *
 * <p><b>为什么必须先查：</b>现在有两处对「一次住院」的定义不一致——
 * <ul>
 *   <li>{@code CrosswalkResolver} 用 {@code in_hospital_serial_no} 作住院键
 *       （{@code StayMapping.encounterKey}）；</li>
 *   <li>{@code dim_encounter} 的 DDL 唯一键是 {@code (patient_id, in_hospital_no)}。</li>
 * </ul>
 * 两者如果不是同粒度，{@code dim_stay.encounter_id} 就会指向错误的住院：
 * 最坏的情况是两次不同住院被合并成一个、或一次住院被拆成两个，
 * 而 dim_stay 的行数与源一致、对账也平衡，**看不出任何异常**。
 *
 * <p>上一轮实测 A 院 distinct his_no=6,279、in_hospital_no=6,027、serial_no=6,483，
 * 三个数互不相等，说明它们不是同粒度的三个名字。必须逐个验证包含关系。
 */
public class EncounterGranularityProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("encounter-granularity.txt"), StandardCharsets.UTF_8)) {

            out.println("########## A 院 MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                probe(out, c);
            }
            out.println();
            out.println("########## B 院 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                probe(out, c);
            }
        }
        System.out.println("已写入 encounter-granularity.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        String base = " FROM " + SRC + ".patient_info WHERE del_flag = 0";

        out.println("--- 三个键的去重数 ---");
        count1(out, c, "distinct in_hospital_his_no（患者级）",
                "SELECT COUNT(DISTINCT in_hospital_his_no)" + base);
        count1(out, c, "distinct in_hospital_no",
                "SELECT COUNT(DISTINCT in_hospital_no)" + base);
        count1(out, c, "distinct in_hospital_serial_no",
                "SELECT COUNT(DISTINCT in_hospital_serial_no)" + base);
        count1(out, c, "distinct (his_no, in_hospital_no)",
                "SELECT COUNT(*) FROM (SELECT in_hospital_his_no, in_hospital_no" + base
                        + " GROUP BY in_hospital_his_no, in_hospital_no) t");
        count1(out, c, "distinct (his_no, serial_no)",
                "SELECT COUNT(*) FROM (SELECT in_hospital_his_no, in_hospital_serial_no" + base
                        + " GROUP BY in_hospital_his_no, in_hospital_serial_no) t");
        count1(out, c, "distinct (his_no, in_hospital_no, serial_no)",
                "SELECT COUNT(*) FROM (SELECT in_hospital_his_no, in_hospital_no,"
                        + " in_hospital_serial_no" + base
                        + " GROUP BY in_hospital_his_no, in_hospital_no, in_hospital_serial_no) t");

        out.println("--- (his_no, in_hospital_no) 是否一对多到 serial_no ---");
        count1(out, c, "同一 (his_no, in_hospital_no) 下 serial_no 多于一个的组合数",
                "SELECT COUNT(*) FROM (SELECT in_hospital_his_no, in_hospital_no" + base
                        + " GROUP BY in_hospital_his_no, in_hospital_no"
                        + " HAVING COUNT(DISTINCT in_hospital_serial_no) > 1) t");
        out.println("  样例（最多 8 条）:");
        sample(out, c, "SELECT in_hospital_his_no, in_hospital_no,"
                + " COUNT(DISTINCT in_hospital_serial_no) AS sers, COUNT(*) AS rows_" + base
                + " GROUP BY in_hospital_his_no, in_hospital_no"
                + " HAVING COUNT(DISTINCT in_hospital_serial_no) > 1 ORDER BY sers DESC");

        out.println("--- (his_no, serial_no) 是否一对多到 in_hospital_no ---");
        count1(out, c, "同一 (his_no, serial_no) 下 in_hospital_no 多于一个的组合数",
                "SELECT COUNT(*) FROM (SELECT in_hospital_his_no, in_hospital_serial_no" + base
                        + " GROUP BY in_hospital_his_no, in_hospital_serial_no"
                        + " HAVING COUNT(DISTINCT in_hospital_no) > 1) t");
        out.println("  样例（最多 8 条）:");
        sample(out, c, "SELECT in_hospital_his_no, in_hospital_serial_no,"
                + " COUNT(DISTINCT in_hospital_no) AS nos, COUNT(*) AS rows_" + base
                + " GROUP BY in_hospital_his_no, in_hospital_serial_no"
                + " HAVING COUNT(DISTINCT in_hospital_no) > 1 ORDER BY nos DESC");

        out.println("--- 实际样例：一个多次入 ICU 的患者 ---");
        sample(out, c, "SELECT in_hospital_his_no, in_hospital_no, in_hospital_serial_no,"
                + " in_hospital_time, in_depart_time, out_depart_time, out_vest_type" + base
                + " AND in_hospital_his_no IN ("
                + "   SELECT in_hospital_his_no" + base
                + "   GROUP BY in_hospital_his_no HAVING COUNT(*) > 1"
                + "   ORDER BY COUNT(*) DESC LIMIT 1)"
                + " ORDER BY in_depart_time");
    }

    private static void count1(PrintWriter out, Connection c, String label, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(sql)) {
                out.println("  " + label + " = " + (rs.next() ? rs.getLong(1) : -1));
            }
        } catch (Exception e) {
            out.println("  " + label + " -> 失败: " + one(e.getMessage()));
        }
    }

    private static void sample(PrintWriter out, Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            st.setMaxRows(10);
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

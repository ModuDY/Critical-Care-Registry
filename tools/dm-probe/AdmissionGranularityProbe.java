import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：用 in_hospital_time（入院时间）判定「一次住院」到底是什么粒度。
 *
 * <p><b>判据：</b>若同一患者的多条停留共享<b>同一个
 * in_hospital_time</b>，说明它们属于同一次住院（ICU 内转科或转出后再转入），
 * 只是停留不同；若 in_hospital_time 各不相同，则每条停留对应一次独立住院。
 *
 * <p>这条要决定 dim_encounter 的唯一键：现在的 DDL 写的是
 * {@code (patient_id, in_hospital_no)}，但实测 A 院 in_hospital_no 是
 * 病案号（6,027，跨 2022–2026）、serial_no 才是每行一个（6,483）。
 * 若照 DDL 建，A 院同一患者跨年的多次住院会被合并成一次。
 *
 * <p>只发 SELECT。
 */
public class AdmissionGranularityProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("admission-granularity.txt"), StandardCharsets.UTF_8)) {

            out.println("########## A 院 MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                probe(out, c, true);
            }
            out.println();
            out.println("########## B 院 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                probe(out, c, false);
            }
        }
        System.out.println("已写入 admission-granularity.txt");
    }

    private static void probe(PrintWriter out, Connection c, boolean mysql) {
        String base = " FROM " + SRC + ".patient_info WHERE del_flag = 0";

        out.println("--- 1. in_hospital_time 的去重数（= 独立住院次数）---");
        count1(out, c, "distinct in_hospital_time", "SELECT COUNT(DISTINCT in_hospital_time)" + base);
        count1(out, c, "distinct (in_hospital_no, in_hospital_time)",
                "SELECT COUNT(*) FROM (SELECT in_hospital_no, in_hospital_time" + base
                        + " GROUP BY in_hospital_no, in_hospital_time) t");
        count1(out, c, "distinct (in_hospital_serial_no, in_hospital_time)",
                "SELECT COUNT(*) FROM (SELECT in_hospital_serial_no, in_hospital_time" + base
                        + " GROUP BY in_hospital_serial_no, in_hospital_time) t");
        count1(out, c, "distinct (in_hospital_his_no, in_hospital_time)",
                "SELECT COUNT(*) FROM (SELECT in_hospital_his_no, in_hospital_time" + base
                        + " GROUP BY in_hospital_his_no, in_hospital_time) t");

        out.println("--- 2. 同一 in_hospital_time 下挂几条停留（>1 说明是住院内多次停留）---");
        String dist = "SELECT rows_per_adm, COUNT(*) AS n FROM ("
                + " SELECT in_hospital_time, COUNT(*) AS rows_per_adm" + base
                + " GROUP BY in_hospital_time) t GROUP BY rows_per_adm ORDER BY rows_per_adm";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(dist)) {
                while (rs.next()) {
                    out.println("    每次住院 " + rs.getLong(1) + " 条停留 -> " + rs.getLong(2) + " 次");
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }

        out.println("--- 3. 一个患者的完整轨迹（in_hospital_time 是否随停留变化）---");
        String topHis = topKey(c, "in_hospital_his_no");
        if (topHis == null) {
            topHis = topKey(c, "in_hospital_no");
        }
        if (topHis != null) {
            out.println("    以 in_hospital_his_no=" + topHis + " 为例:");
            sample(out, c, "SELECT id, in_hospital_no, in_hospital_serial_no,"
                    + " in_hospital_time, in_depart_time, out_depart_time, out_vest_type,"
                    + " die_time" + base + " AND in_hospital_his_no = '" + topHis + "'"
                    + " ORDER BY in_depart_time", 20);
        }

        out.println("--- 4. 同一 serial_no 是否跨 in_hospital_time ---");
        count1(out, c, "同一 serial_no 下 in_hospital_time 多于一个的组数",
                "SELECT COUNT(*) FROM (SELECT in_hospital_serial_no" + base
                        + " GROUP BY in_hospital_serial_no"
                        + " HAVING COUNT(DISTINCT in_hospital_time) > 1) t");
        count1(out, c, "同一 in_hospital_no 下 in_hospital_time 多于一个的组数",
                "SELECT COUNT(*) FROM (SELECT in_hospital_no" + base
                        + " GROUP BY in_hospital_no"
                        + " HAVING COUNT(DISTINCT in_hospital_time) > 1) t");
    }

    private static String topKey(Connection c, String key) {
        String sql = "SELECT " + key + ", COUNT(*) AS n FROM " + SRC + ".patient_info"
                + " WHERE del_flag = 0 GROUP BY " + key + " ORDER BY n DESC";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            st.setMaxRows(1);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception e) {
            return null;
        }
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

    private static void sample(PrintWriter out, Connection c, String sql, int maxRows) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            st.setMaxRows(maxRows);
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

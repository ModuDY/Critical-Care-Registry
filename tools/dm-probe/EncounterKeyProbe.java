import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：核查 dim_encounter 唯一键 (patient_id, in_hospital_no) 是否成立，
 * 以及 out_vest_type 的未映射取值。
 *
 * <p><b>为什么必须先查这两件：</b>
 * <ul>
 *   <li>上一轮实测 A 院 distinct in_hospital_no=6,027 却小于 distinct his_no=6,279，
 *       意味着<b>同一个住院号出现在多个患者下</b>。若真如此，
 *       {@code uq_dim_encounter_no (patient_id, in_hospital_no)} 仍成立（患者不同），
 *       但「住院号即住院」这个前提不成立——一个住院号可能是复用号。
 *       这直接决定 dim_encounter 能不能用 in_hospital_no 建，还是必须退化到 serial_no。</li>
 *   <li>A 院 {@code out_vest_type} 实测出现取值 {@code 6}（21 行），
 *       而 {@code StayOutcome} 只映射 1–5。它现在落 UNKNOWN，
 *       但 UNKNOWN 会让 is_finalized=0，这 21 个停留既不算死亡也不算存活——
 *       若 6 的语义是「转院」或「其他」，就需要显式确认而不是当成未知。</li>
 * </ul>
 * <p>两条都只发 SELECT。
 */
public class EncounterKeyProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("encounter-key-probe.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 encounter-key-probe.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        // 1. 同一住院号是否跨患者复用
        out.println("--- 1. in_hospital_no 是否跨患者复用 ---");
        String crossPatient = "SELECT COUNT(*) AS no_count, SUM(p) AS patient_sum FROM ("
                + " SELECT in_hospital_no, COUNT(DISTINCT in_hospital_his_no) AS p"
                + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                + " GROUP BY in_hospital_no HAVING COUNT(DISTINCT in_hospital_his_no) > 1) t";
        query1(out, c, crossPatient,
                "住院号被多个患者共用的个数", "涉及患者人次数");

        out.println("  样例（最多 10 个）：");
        String sample = "SELECT in_hospital_no, COUNT(DISTINCT in_hospital_his_no) AS p,"
                + " COUNT(*) AS rows_ FROM " + SRC + ".patient_info WHERE del_flag = 0"
                + " GROUP BY in_hospital_no HAVING COUNT(DISTINCT in_hospital_his_no) > 1"
                + " ORDER BY p DESC";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            st.setMaxRows(10);
            try (ResultSet rs = st.executeQuery(sample)) {
                while (rs.next()) {
                    out.println("    in_hospital_no=" + rs.getString(1)
                            + " 患者数=" + rs.getLong(2) + " 行数=" + rs.getLong(3));
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }

        // 2. (his_no, in_hospital_no) 是否真能唯一确定一次住院
        out.println("--- 2. (his_no, in_hospital_no) 组合的重复情况 ---");
        String combo = "SELECT COUNT(*) AS groups_, SUM(n) AS rows_ FROM ("
                + " SELECT in_hospital_his_no, in_hospital_no, COUNT(*) AS n"
                + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                + " GROUP BY in_hospital_his_no, in_hospital_no HAVING COUNT(*) > 1) t";
        query1(out, c, combo, "重复组合数", "涉及停留行数");

        // 3. out_vest_type 未映射取值 6 的样例
        out.println("--- 3. out_vest_type=6 的语义线索（备注列） ---");
        String v6 = "SELECT out_vest_remark, COUNT(*) AS n FROM " + SRC + ".patient_info"
                + " WHERE del_flag = 0 AND out_vest_type = '6'"
                + " GROUP BY out_vest_remark ORDER BY n DESC";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            st.setMaxRows(15);
            try (ResultSet rs = st.executeQuery(v6)) {
                boolean any = false;
                while (rs.next()) {
                    out.println("    out_vest_remark=[" + rs.getString(1) + "] -> " + rs.getLong(2));
                    any = true;
                }
                if (!any) {
                    out.println("    无 6 值（该院可能不存在此取值）");
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }

        // 4. 全部 out_vest_type 取值 + 备注样例，供确认语义
        out.println("--- 4. 各 out_vest_type 取值的备注样例 ---");
        String remarks = "SELECT out_vest_type, out_vest_remark, COUNT(*) AS n FROM " + SRC
                + ".patient_info WHERE del_flag = 0 GROUP BY out_vest_type, out_vest_remark"
                + " ORDER BY out_vest_type, n DESC";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            st.setMaxRows(40);
            try (ResultSet rs = st.executeQuery(remarks)) {
                while (rs.next()) {
                    out.println("    [" + rs.getString(1) + "] ["
                            + rs.getString(2) + "] -> " + rs.getLong(3));
                }
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }
    }

    private static void query1(PrintWriter out, Connection c, String sql,
                               String labelA, String labelB) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + labelA + " = " + rs.getLong(1)
                            + "，" + labelB + " = " + rs.getLong(2));
                }
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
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

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读复核：三列的填充率，决定 CORE 层「缺值怎么办」的口径。
 *
 * <p>这三列直接决定三个维表能不能建全：
 * <ul>
 *   <li>{@code in_hospital_his_no} → dim_patient 的患者键，缺失则该停留无患者；</li>
 *   <li>{@code birth_year}（源 birthday）→ dim_patient 的出生年，缺 10 行；</li>
 *   <li>{@code out_hospital_time} → dim_encounter 的出院时间。</li>
 * </ul>
 * 先看清缺多少，再决定是「缺就排除并计入隔离数」还是「允许 NULL 保留」。
 * 反过来先写代码、再发现 30% 为空，就只能事后猜哪种口径更合理。
 */
public class CoreKeyCoverageProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("core-key-coverage.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 core-key-coverage.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        String sql = "SELECT COUNT(*) AS total,"
                + " COUNT(in_hospital_his_no) AS his_no,"
                + " COUNT(DISTINCT in_hospital_his_no) AS uniq_his,"
                + " COUNT(DISTINCT in_hospital_no) AS uniq_hosp,"
                + " COUNT(DISTINCT in_hospital_serial_no) AS uniq_serial,"
                + " COUNT(birthday) AS birth,"
                + " COUNT(out_hospital_time) AS out_hosp,"
                + " COUNT(in_hospital_time) AS in_hosp,"
                + " COUNT(gender) AS gender"
                + " FROM " + SRC + ".patient_info WHERE del_flag = 0";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (!rs.next()) {
                    out.println("  查询无结果");
                    return;
                }
                long total = rs.getLong("total");
                out.println("  有效停留(del_flag=0) = " + total);
                row(out, "in_hospital_his_no 非空", rs.getLong("his_no"), total);
                out.println("  distinct his_no      = " + rs.getLong("uniq_his"));
                out.println("  distinct in_hospital_no      = " + rs.getLong("uniq_hosp"));
                out.println("  distinct in_hospital_serial_no = " + rs.getLong("uniq_serial"));
                row(out, "birthday 非空", rs.getLong("birth"), total);
                row(out, "out_hospital_time 非空", rs.getLong("out_hosp"), total);
                row(out, "in_hospital_time 非空", rs.getLong("in_hosp"), total);
                row(out, "gender 非空", rs.getLong("gender"), total);
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
        }

        out.println("  --- 患者级口径下「一次住院」是否唯一 ---");
        // 同一患者 + 同一住院号是否出现多次：若出现，说明 patient_info 的
        // in_hospital_no 不是住院级唯一键，dim_encounter 的唯一约束会撞。
        String dup = "SELECT COUNT(*) AS groups_, SUM(n) AS rows_ FROM ("
                + " SELECT in_hospital_his_no, in_hospital_no, COUNT(*) AS n"
                + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                + " GROUP BY in_hospital_his_no, in_hospital_no HAVING COUNT(*) > 1) t";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            try (ResultSet rs = st.executeQuery(dup)) {
                if (rs.next()) {
                    out.println("  (his_no, in_hospital_no) 重复组数 = " + rs.getLong(1)
                            + "，涉及行数 = " + rs.getLong(2)
                            + "  → 这些是同一住院的多次 ICU 停留（正常，按 §1.1 注 4）");
                }
            }
        } catch (Exception e) {
            out.println("  重复检查失败: " + one(e.getMessage()));
        }

        out.println("  --- out_vest_type 取值分布（dim_stay.outcome 的映射依据） ---");
        String vest = "SELECT out_vest_type, COUNT(*) AS n FROM " + SRC + ".patient_info"
                + " WHERE del_flag = 0 GROUP BY out_vest_type ORDER BY out_vest_type";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            try (ResultSet rs = st.executeQuery(vest)) {
                while (rs.next()) {
                    out.println("    [" + rs.getString(1) + "] -> " + rs.getLong(2));
                }
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
        }
    }

    private static void row(PrintWriter out, String name, long v, long total) {
        double p = total == 0 ? 0 : 100.0 * v / total;
        out.println(String.format("  %-30s %-8d %.1f%%  空 %d", name, v, p, total - v));
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

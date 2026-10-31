import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：判定各院「患者键」到底是哪一列。
 *
 * <p><b>为什么必须判：</b>dim_patient 的唯一键 patient_hash 决定样本量。
 * 列选错不会报错，只会让同一患者被拆成多人（样本量虚高）或把多人并成一人
 * （样本量虚低），两种错误都无法从 dim_patient 自身看出来。
 *
 * <p><b>三个判据：</b>
 * <ol>
 *   <li><b>稳定性</b>：患者键在同一患者的多条停留里必须保持不变。
 *       用 in_hospital_time（入院时间）排序后能否跨越多年判断。</li>
 *   <li><b>是否包含另一列</b>：若 A 列形如「B 列 + 序号」，则 A 比 B 细，
 *       B 才是较粗的层级。</li>
 *   <li><b>生日冲突的性质</b>：若冲突值多为 01-01（占位日期），
 *       说明是录入问题而非不同的人。</li>
 * </ol>
 */
public class PatientKeyDecisionProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("patient-key-decision.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 patient-key-decision.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        String base = " FROM " + SRC + ".patient_info WHERE del_flag = 0";

        out.println("--- 1. in_hospital_no 是否包含 his_no（形如 his_no + 序号）---");
        count1(out, c, "两列相等的行数", "SELECT COUNT(*)" + base
                + " AND in_hospital_no = in_hospital_his_no");
        count1(out, c, "in_hospital_no 以 his_no 开头的行数", "SELECT COUNT(*)" + base
                + " AND in_hospital_no LIKE CONCAT(in_hospital_his_no, '%')");
        count1(out, c, "总行数", "SELECT COUNT(*)" + base);

        out.println("--- 2. 生日冲突里「01-01 占位」占多少 ---");
        // 若冲突多来自 01-01，说明是录入占位而非不同的人
        String placeholder = "SELECT COUNT(*) FROM (SELECT in_hospital_no" + base
                + " AND birthday IS NOT NULL GROUP BY in_hospital_no"
                + " HAVING COUNT(DISTINCT birthday) > 1"
                + "    AND SUM(CASE WHEN MONTH(birthday) = 1 AND DAY(birthday) = 1"
                + " THEN 1 ELSE 0 END) > 0) t";
        count1(out, c, "in_hospital_no 生日冲突中「含 01-01 占位」的组数", placeholder);

        String placeholder2 = "SELECT COUNT(*) FROM (SELECT in_hospital_his_no" + base
                + " AND birthday IS NOT NULL GROUP BY in_hospital_his_no"
                + " HAVING COUNT(DISTINCT birthday) > 1"
                + "    AND SUM(CASE WHEN MONTH(birthday) = 1 AND DAY(birthday) = 1"
                + " THEN 1 ELSE 0 END) > 0) t";
        count1(out, c, "his_no 生日冲突中「含 01-01 占位」的组数", placeholder2);

        out.println("--- 3. his_no 冲突样例（看是不是把同一人拆开了）---");
        sample(out, c, "SELECT in_hospital_no, in_hospital_his_no, birthday, gender,"
                + " in_hospital_time, in_depart_time, out_depart_time" + base
                + " AND in_hospital_his_no IN ("
                + "   SELECT z.k FROM (SELECT in_hospital_his_no AS k" + base
                + "     GROUP BY in_hospital_his_no"
                + "     HAVING COUNT(DISTINCT birthday) > 1"
                + "        AND SUM(CASE WHEN MONTH(birthday) = 1 AND DAY(birthday) = 1"
                + " THEN 1 ELSE 0 END) = 0 LIMIT 3) z)"
                + " ORDER BY in_hospital_his_no, in_depart_time", 25);

        out.println("--- 4. in_hospital_no 冲突样例（同上，非占位型）---");
        sample(out, c, "SELECT in_hospital_no, in_hospital_his_no, birthday, gender,"
                + " in_hospital_time, in_depart_time, out_depart_time" + base
                + " AND in_hospital_no IN ("
                + "   SELECT z.k FROM (SELECT in_hospital_no AS k" + base
                + "     AND birthday IS NOT NULL GROUP BY in_hospital_no"
                + "     HAVING COUNT(DISTINCT birthday) > 1"
                + "        AND SUM(CASE WHEN MONTH(birthday) = 1 AND DAY(birthday) = 1"
                + " THEN 1 ELSE 0 END) = 0 LIMIT 3) z)"
                + " ORDER BY in_hospital_no, in_depart_time", 25);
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

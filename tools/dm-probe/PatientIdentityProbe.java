import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：用「生日 + 性别」的一致性，判定哪个列才是患者的稳定标识。
 *
 * <p><b>为什么必须查这个，不能照方案文档写：</b>方案 §1.4 说
 * {@code in_hospital_his_no} 是患者级键。但 A 院抽样看到的是反例：
 * {@code in_hospital_no = 300128296}（同一个病案号）下挂着 10 个不同的
 * {@code his_no}，跨 2022–2026 年连续就诊；而其中 2024-09 之后那几次的
 * {@code his_no} 变成了 1882967 / 1913167 / 1945188…（像流水号）。
 *
 * <p>若照文档用 {@code his_no} 建 {@code dim_patient}，
 * 同一个人的 10 次入院会被算成 10 个不同患者，样本量直接翻倍。
 * 反过来，若 A 院真正稳定的是 {@code in_hospital_no}，而 B 院稳定的是
 * {@code his_no}（B 院实测 his_no=3,027 / in_hospital_no=3,255，
 * 且 in_hospital_no = his_no + 3 位序号），那么两侧口径还必须分叉。
 *
 * <p><b>判据用「生日 + 性别」而不是人名的理由：</b>姓名可能有同音字、
 * 空格、大小写差异，而生日 + 性别在同一个人身上是稳定的；
 * 反过来，两个不同的人同一天出生同性别概率低。哪个键的分组内
 * 「生日或性别冲突」最少，哪个就是患者标识。
 *
 * <p>只发 SELECT。姓名不查出、不落盘（隐私红线，§4.7）。
 */
public class PatientIdentityProbe {

    private static final String SRC = "zing_icu_db_prod";

    /**
     * 每个候选键：分组数、组内生日不唯一的组数、组内性别不唯一的组数，
     * 以及组内生日冲突涉及的组中人数（衡量影响面）。
     */
    private static final String[] CANDIDATES = {
            "in_hospital_his_no", "in_hospital_no", "in_hospital_serial_no"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("patient-identity.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 patient-identity.txt");
    }

    private static void probe(PrintWriter out, Connection c) {
        out.println("--- 候选患者键的分组一致性（冲突越少越可能是患者标识）---");
        out.println(String.format("  %-24s %10s %14s %14s", "候选键", "分组数", "生日冲突组", "性别冲突组"));

        for (String key : CANDIDATES) {
            String sql = "SELECT COUNT(*) AS groups_,"
                    + " SUM(CASE WHEN b > 1 THEN 1 ELSE 0 END) AS birth_conflict,"
                    + " SUM(CASE WHEN g > 1 THEN 1 ELSE 0 END) AS gender_conflict"
                    + " FROM (SELECT " + key + ", COUNT(DISTINCT birthday) AS b,"
                    + " COUNT(DISTINCT gender) AS g"
                    + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                    + " AND " + key + " IS NOT NULL GROUP BY " + key + ") t";
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(240);
                try (ResultSet rs = st.executeQuery(sql)) {
                    if (rs.next()) {
                        out.println(String.format("  %-24s %10d %14d %14d", key,
                                rs.getLong(1), rs.getLong(2), rs.getLong(3)));
                    }
                }
            } catch (Exception e) {
                out.println("  " + key + " -> 失败: " + one(e.getMessage()));
            }
        }

        out.println();
        out.println("--- 交叉验证：同一 in_hospital_no 下有多少个 his_no ---");
        String cross = "SELECT"
                + " SUM(CASE WHEN h > 1 THEN 1 ELSE 0 END) AS no_with_multi_his,"
                + " SUM(h) AS his_sum, COUNT(*) AS no_count"
                + " FROM (SELECT in_hospital_no, COUNT(DISTINCT in_hospital_his_no) AS h"
                + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                + " GROUP BY in_hospital_no) t";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(cross)) {
                if (rs.next()) {
                    out.println("  in_hospital_no 组数 = " + rs.getLong("no_count")
                            + "，其中挂多个 his_no 的 =" + rs.getLong("no_with_multi_his")
                            + "，his_no 合计 = " + rs.getLong("his_sum"));
                }
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
        }

        out.println();
        out.println("--- 交叉验证：同一 his_no 下有多少个 in_hospital_no ---");
        String cross2 = "SELECT"
                + " SUM(CASE WHEN n > 1 THEN 1 ELSE 0 END) AS his_with_multi_no,"
                + " COUNT(*) AS his_count"
                + " FROM (SELECT in_hospital_his_no, COUNT(DISTINCT in_hospital_no) AS n"
                + " FROM " + SRC + ".patient_info WHERE del_flag = 0"
                + " GROUP BY in_hospital_his_no) t";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(240);
            try (ResultSet rs = st.executeQuery(cross2)) {
                if (rs.next()) {
                    out.println("  his_no 组数 = " + rs.getLong("his_count")
                            + "，其中挂多个 in_hospital_no 的 = " + rs.getLong("his_with_multi_no"));
                }
            }
        } catch (Exception e) {
            out.println("  失败: " + one(e.getMessage()));
        }

        out.println();
        out.println("--- 生日冲突的具体样例（按 in_hospital_no 分组，取冲突最多的 3 组）---");
        String bad = "SELECT in_hospital_no, in_hospital_his_no, birthday, gender,"
                + " in_depart_time, out_depart_time"
                + " FROM " + SRC + ".patient_info p WHERE p.del_flag = 0"
                + " AND p.in_hospital_no IN ("
                + "   SELECT z.in_hospital_no FROM ("
                + "     SELECT in_hospital_no FROM " + SRC + ".patient_info"
                + "     WHERE del_flag = 0 GROUP BY in_hospital_no"
                + "     HAVING COUNT(DISTINCT birthday) > 1"
                + "     ORDER BY COUNT(DISTINCT in_hospital_his_no) DESC LIMIT 3) z)"
                + " ORDER BY p.in_hospital_no, p.in_depart_time";
        sample(out, c, bad, 25);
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

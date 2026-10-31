import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：量化哪些「出生日期」落在 TIMESTAMP 可表示范围之外。
 *
 * <p><b>为什么必须查：</b>MariaDB 的 {@code TIMESTAMP} 范围是
 * 1970-01-01 00:00:01 ~ 2038-01-19，而 {@code stg_patient_info.birth_time}
 * 声明成了 TIMESTAMP。实测插入 {@code 1950-04-02} 直接报
 * {@code 1292 Incorrect datetime value}——<b>ICU 里 1970 年前出生的患者占绝大多数</b>，
 * 这不是边缘情况，而是会让抽取整批失败的主路径缺陷。
 *
 * <p>本类给出越界行数，用于决定改列类型的必要性与影响面。
 */
public class BirthTimeRangeProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("birth-time-range.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_info", "总行数");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_info WHERE birthday IS NULL",
                    "birthday 为 NULL");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_info "
                  + "WHERE birthday < '1970-01-01 00:00:01'",
                    "< 1970（TIMESTAMP 下界外）");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_info WHERE birthday > '2038-01-19'",
                    "> 2038（TIMESTAMP 上界外）");
            scalar(c, out,
                    "SELECT MIN(birthday) FROM " + SRC + ".patient_info",
                    "最早生日（日期数）");
            out.println("  最早生日 = " + str(c,
                    "SELECT MIN(birthday) FROM " + SRC + ".patient_info"));
            out.println("  最晚生日 = " + str(c,
                    "SELECT MAX(birthday) FROM " + SRC + ".patient_info"));

            out.println();
            out.println("=== STG 里 birth_time 的当前列类型 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS "
                       + "WHERE TABLE_SCHEMA='zing_ccr_db_prod' AND TABLE_NAME='stg_patient_info' "
                       + "AND COLUMN_NAME IN ('birth_time','in_hospital_time','in_depart_time',"
                       + "'out_depart_time','die_time')")) {
                while (rs.next()) {
                    out.println("  " + String.format("%-20s", rs.getString(1)) + rs.getString(2));
                }
            }
        }
        System.out.println("已写入 birth-time-range.txt");
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + label + " = " + rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            out.println("  " + label + " 失败 -> " + one(e.getMessage()));
        }
    }

    private static String str(Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getString(1) : "null";
            }
        } catch (SQLException e) {
            return "失败:" + one(e.getMessage());
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

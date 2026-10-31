import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：查清 {@code patient_abs_record_item.record_id} 到底指向哪里。
 *
 * <p>前一探针实测：153 万行明细与 {@code patient_abs_record.id} 关联成功 0 行。
 * 这说明 record_id 不是指向那张表（或者上级表根本没数据）。
 * 在决定 STG 怎么落之前必须先搞清这一点——否则要么填假 patient_id，
 * 要么永久丢掉血气数据，两者都不可接受。
 */
public class AbsRecordIdProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-record-id-probe.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("=== 1. 明细表 record_id 样本 ===");
            sample(c, out, "SELECT record_id FROM " + SRC
                    + ".patient_abs_record_item WHERE record_id IS NOT NULL LIMIT 5");

            out.println("=== 2. 明细表 record_id 去重数 / 总数 ===");
            scalar(c, out, "SELECT COUNT(DISTINCT record_id) FROM " + SRC
                    + ".patient_abs_record_item", "去重 record_id");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC
                    + ".patient_abs_record_item", "明细总行数");

            out.println("=== 3. 上级表 patient_abs_record 行数与 id 样本 ===");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record", "上级表行数");
            sample(c, out, "SELECT id FROM " + SRC + ".patient_abs_record LIMIT 5");

            out.println("=== 4. 含 abs 的候选上级表 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT TABLE_NAME FROM information_schema.TABLES "
                       + "WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME LIKE '%abs%'")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1));
                }
            }

            out.println("=== 5. record_id 能否匹配各候选表的 id ===");
            for (String t : new String[]{"patient_abs_record", "patient_abs", "config_abs_item",
                    "patient_abs_record_module"}) {
                if (!exists(c, t)) {
                    out.println("  " + t + " -> 表不存在");
                    continue;
                }
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(30);
                    try (ResultSet rs = st.executeQuery(
                            "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                          + "JOIN " + SRC + "." + t + " h ON i.record_id = h.id")) {
                        if (rs.next()) {
                            out.println("  " + t + " -> 匹配 " + rs.getLong(1) + " 行");
                        }
                    }
                } catch (SQLException e) {
                    out.println("  " + t + " -> 查询失败 " + one(e.getMessage()));
                }
            }

            out.println("=== 6. 上级表若存在，其列清单 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS "
                       + "WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='patient_abs_record' "
                       + "ORDER BY ORDINAL_POSITION")) {
                while (rs.next()) {
                    out.println("  " + String.format("%-28s", rs.getString(1)) + rs.getString(2));
                }
            }
        }
        System.out.println("已写入 abs-record-id-probe.txt");
    }

    private static boolean exists(Connection c, String t) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='"
                   + SRC + "' AND TABLE_NAME='" + t + "'")) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    private static void sample(Connection c, PrintWriter out, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(20);
            try (ResultSet rs = st.executeQuery(sql)) {
                StringBuilder sb = new StringBuilder("  ");
                while (rs.next()) {
                    sb.append(rs.getString(1)).append("  ");
                }
                out.println(sb.toString().trim());
            }
        } catch (SQLException e) {
            out.println("  失败 -> " + one(e.getMessage()));
        }
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(60);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + label + " = " + rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            out.println("  " + label + " 失败 -> " + one(e.getMessage()));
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

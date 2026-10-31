import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：确认 patient_abs_record（血气单主表）能否补出 patient_id。
 *
 * <p>{@code stg_abs_record_item.src_patient_id} 是 NOT NULL，而明细表
 * {@code patient_abs_record_item} 本身没有 patient_id 列。
 * 唯一出路是通过 {@code record_id} 关联上级单 {@code patient_abs_record}。
 * 本类验证这条链路成立，并量化关联失败的行数——若关联不上，
 * 那些行就无法满足 NOT NULL，必须在对账里作为「明确隔离」计数，
 * 而不是静默丢弃或填假值。
 */
public class AbsJoinProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-join-probe.txt"), StandardCharsets.UTF_8)) {

            for (String[] side : new String[][]{{"MariaDB", "my"}, {"达梦", "dm"}}) {
                out.println("########## " + side[0] + " ##########");
                try (Connection c = "my".equals(side[1])
                        ? DriverManager.getConnection(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())
                        : DriverManager.getConnection(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

                    out.println("  明细表列:");
                    dump(c, out, "patient_abs_record_item",
                            "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                          + "WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='patient_abs_record_item' "
                          + "ORDER BY ORDINAL_POSITION", true);

                    out.println("  上级表 patient_abs_record 是否存在 patient_id:");
                    dump(c, out, "patient_abs_record",
                            "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                          + "WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='patient_abs_record' "
                          + "AND COLUMN_NAME IN ('id','patient_id','item_time','record_time','check_time')",
                            true);

                    out.println("  关联成功率（明细 JOIN 上级）:");
                    scalar(c, out,
                            "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                          + "JOIN " + SRC + ".patient_abs_record h ON i.record_id = h.id",
                            "能关联上的明细行数");
                    scalar(c, out,
                            "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item",
                            "明细总行数");
                    scalar(c, out,
                            "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                          + "LEFT JOIN " + SRC + ".patient_abs_record h ON i.record_id = h.id "
                          + "WHERE h.id IS NULL",
                            "关联不上的明细行数（需作为隔离计数）");
                } catch (SQLException e) {
                    out.println("  连接或查询失败 -> " + one(e.getMessage()));
                }
                out.println();
            }
        }
        System.out.println("已写入 abs-join-probe.txt");
    }

    private static void dump(Connection c, PrintWriter out, String label, String sql,
                             boolean mysql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(20);
            try (ResultSet rs = st.executeQuery(sql)) {
                StringBuilder sb = new StringBuilder("    ");
                while (rs.next()) {
                    sb.append(rs.getString(1)).append(' ');
                }
                out.println(sb.toString().trim());
            }
        } catch (SQLException e) {
            out.println("    " + label + " 查询失败 -> " + one(e.getMessage()));
        }
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(60);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("    " + label + " = " + rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            out.println("    " + label + " 失败 -> " + one(e.getMessage()));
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

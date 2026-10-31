import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：核查达梦侧血气「明细 -> 上级」的关联链路。
 *
 * <p>A 院的探针在达梦上对 stg_abs_record_item 插入 0 行，而 MariaDB 侧是超时（不是 0 行）。
 * 0 行有两种可能：① 关联子查询条件不成立导致所有行被过滤；
 * ② 源侧 del_flag=0 的行本身就没有。
 * 必须先分清，否则会误判成「血气数据为 0」。
 */
public class DmAbsChainProbe {

    private static final String SRC = "ZING_ICU_DB_PROD";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-abs-chain.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item", "明细总行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item WHERE del_flag = 0",
                    "明细 del_flag=0 行数");

            out.println("=== 明细 record_id 样本 ===");
            sample(c, out, "SELECT record_id FROM " + SRC + ".patient_abs_record_item"
                    + " WHERE del_flag = 0 AND ROWNUM <= 3");

            out.println("=== 上级 patient_abs_record 是否存在 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + SRC
                       + "' AND TABLE_NAME='patient_abs_record'")) {
                rs.next();
                out.println("  表存在 = " + (rs.getInt(1) > 0));
            }

            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record", "上级表行数");
            scalar(c, out, "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record WHERE del_flag = 0",
                    "上级 del_flag=0 行数");

            out.println("=== 上级 record_no 样本 ===");
            sample(c, out, "SELECT record_no FROM " + SRC + ".patient_abs_record"
                    + " WHERE del_flag = 0 AND ROWNUM <= 3");

            out.println("=== 关联验证（record_id = record_no）===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item i "
                  + "WHERE i.del_flag = 0 AND (SELECT MAX(p.simple_time) FROM "
                  + SRC + ".patient_abs_record p "
                  + "       WHERE p.record_no = i.record_id AND p.del_flag = 0) IS NOT NULL",
                    "能回填 sample_time 的行数");

            out.println("=== 不带过滤的 200 行插入会得到多少行 ===");
            scalar(c, out,
                    "SELECT COUNT(*) FROM " + SRC + ".patient_abs_record_item WHERE ROWNUM <= 200",
                    "前 200 行");
        }
        System.out.println("已写入 dm-abs-chain.txt");
    }

    private static void scalar(Connection c, PrintWriter out, String sql, String label) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    out.println("  " + label + " = " + rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            out.println("  " + label + " 失败 -> " + one(e.getMessage()));
        }
    }

    private static void sample(Connection c, PrintWriter out, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(30);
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

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}

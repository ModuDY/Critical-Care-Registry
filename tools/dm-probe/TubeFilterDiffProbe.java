import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 tube_record 的「入仓比源多 4 行」是怎么来的。
 *
 * <p><b>现象：</b>A 院 tube 源总 864,415、del_flag=0 的 853,433，
 * 而实际入仓 853,437——比「应该入仓的」多 4 行。
 *
 * <p><b>推测：</b>INSERT 的 WHERE 用的是 {@code del_flag = 0}，
 * 但源列 del_flag 是 CHAR，可能存在 {@code '0 '}（带空格）、{@code '00'}、
 * 或数值 0 被隐式转换等情形，导致 COUNT 与 INSERT 的匹配集不同。
 * 另一种可能：del_flag 是 varchar，比较时发生隐式类型转换
 * （{@code '0abc' = 0} 在 MySQL 里为真）。
 *
 * <p>只发 SELECT。这是「同一条件、两种写法得出不同行数」的典型排查。
 */
public class TubeFilterDiffProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String T = "patient_tube_record";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("tube-filter-diff.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("--- 1. del_flag 的取值分布与形态 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT del_flag, COUNT(*) AS n,"
                         + " MIN(LENGTH(del_flag)) AS minlen, MAX(LENGTH(del_flag)) AS maxlen"
                         + " FROM " + SRC + "." + T + " GROUP BY del_flag ORDER BY n DESC")) {
                while (rs.next()) {
                    String v = rs.getString(1);
                    out.println("  del_flag=[" + v + "] len=" + rs.getInt(3) + "~" + rs.getInt(4)
                            + " 行数=" + rs.getLong(2));
                }
            }

            out.println("--- 2. 不同写法下的行数 ---");
            count(out, c, "COUNT(*) 全表", "SELECT COUNT(*) FROM " + SRC + "." + T);
            count(out, c, "WHERE del_flag = 0", "SELECT COUNT(*) FROM " + SRC + "." + T
                    + " WHERE del_flag = 0");
            count(out, c, "WHERE del_flag = '0'", "SELECT COUNT(*) FROM " + SRC + "." + T
                    + " WHERE del_flag = '0'");
            count(out, c, "WHERE TRIM(del_flag) = '0'", "SELECT COUNT(*) FROM " + SRC + "." + T
                    + " WHERE TRIM(del_flag) = '0'");
            count(out, c, "WHERE del_flag <> 0", "SELECT COUNT(*) FROM " + SRC + "." + T
                    + " WHERE del_flag <> 0");

            out.println("--- 3. 列定义（类型决定比较语义）---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COLUMN_NAME, COLUMN_TYPE, DATA_TYPE FROM information_schema.COLUMNS"
                                 + " WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='" + T
                                 + "' AND COLUMN_NAME IN ('del_flag','id')")) {
                while (rs.next()) {
                    out.println("  " + rs.getString(1) + " : " + rs.getString(2)
                            + " (dataType=" + rs.getString(3) + ")");
                }
            }

            out.println("--- 4. 源 id 是否唯一（重复会导致 INSERT 多行）---");
            count(out, c, "COUNT(*)", "SELECT COUNT(*) FROM " + SRC + "." + T);
            count(out, c, "COUNT(DISTINCT id)", "SELECT COUNT(DISTINCT id) FROM " + SRC + "." + T);
            count(out, c, "重复 id 的组数", "SELECT COUNT(*) FROM (SELECT id FROM " + SRC + "."
                    + T + " GROUP BY id HAVING COUNT(*) > 1) t");

            out.println("--- 5. 同一 id 的多行样例（最多 10 条）---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, patient_id, record_time, del_flag,"
                         + " patient_tube_id FROM " + SRC + "." + T + " WHERE id IN ("
                         + "   SELECT z.id FROM (SELECT id FROM " + SRC + "." + T
                         + "     WHERE del_flag = 0 GROUP BY id HAVING COUNT(*) > 1 LIMIT 3) z)"
                         + " ORDER BY id")) {
                int i = 0;
                while (rs.next() && i++ < 10) {
                    out.println("    id=" + rs.getString(1) + " patient=" + rs.getString(2)
                            + " time=" + rs.getString(3) + " del=" + rs.getString(4)
                            + " tube=" + rs.getString(5));
                }
            } catch (Exception e) {
                out.println("    失败: " + one(e.getMessage()));
            }
        }
        System.out.println("已写入 tube-filter-diff.txt");
    }

    private static void count(PrintWriter out, Connection c, String label, String sql) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery(sql)) {
                out.println("  " + String.format("%-30s", label) + " = "
                        + (rs.next() ? rs.getLong(1) : -1));
            }
        } catch (Exception e) {
            out.println("  " + label + " -> 失败: " + one(e.getMessage()));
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

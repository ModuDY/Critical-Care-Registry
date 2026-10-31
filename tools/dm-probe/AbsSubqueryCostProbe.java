import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：测量血气明细抽取语句里「标量子查询」的代价。
 *
 * <p>现象：{@code stg_abs_record_item} 的插入在 MariaDB 上超时，
 * 并把后续两张表一起拖垮（连接被服务端断开）。
 * 疑点是那一对 {@code (SELECT MAX(...) FROM patient_abs_record WHERE record_no = record_id)}
 * 标量子查询——若 {@code patient_abs_record.record_no} 上没有索引，
 * 每行明细都要全表扫 16 万行，1,535,821 行 × 16 万 = 无法接受的量级。
 *
 * <p>本类测量：① record_no 上有没有索引；② 单行子查询耗时；③ 200 行批量耗时。
 */
public class AbsSubqueryCostProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("abs-subquery-cost.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("=== patient_abs_record 的索引 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SHOW INDEX FROM " + SRC + ".patient_abs_record")) {
                while (rs.next()) {
                    out.println("  索引 " + rs.getString("Key_name")
                            + "，列序号 " + rs.getInt("Seq_in_index")
                            + " = " + rs.getString("Column_name")
                            + "，唯一=" + ("0".equals(rs.getString("Non_unique")) ? "是" : "否"));
                }
            }

            out.println();
            out.println("=== 执行计划：明细关联上级 ===");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "EXPLAIN SELECT i.id, (SELECT MAX(p.simple_time) FROM "
                       + SRC + ".patient_abs_record p WHERE p.record_no = i.record_id) "
                       + "FROM " + SRC + ".patient_abs_record_item i LIMIT 200")) {
                ResultSetMetaData m = rs.getMetaData();
                while (rs.next()) {
                    StringBuilder sb = new StringBuilder("  ");
                    for (int i = 1; i <= m.getColumnCount(); i++) {
                        sb.append(m.getColumnLabel(i)).append('=')
                          .append(rs.getString(i)).append("  ");
                    }
                    out.println(sb.toString());
                }
            } catch (SQLException e) {
                out.println("  EXPLAIN 失败 -> " + one(e.getMessage()));
            }

            out.println();
            out.println("=== 200 行带子查询的耗时 ===");
            long t0 = System.currentTimeMillis();
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(180);
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM (SELECT i.id, "
                      + " (SELECT MAX(p.simple_time) FROM " + SRC + ".patient_abs_record p "
                      + "   WHERE p.record_no = i.record_id AND p.del_flag = 0) AS st "
                      + " FROM " + SRC + ".patient_abs_record_item i LIMIT 200) t")) {
                    rs.next();
                    out.println("  得到 " + rs.getLong(1) + " 行，耗时 "
                            + (System.currentTimeMillis() - t0) + " ms");
                }
            } catch (SQLException e) {
                out.println("  失败 -> " + one(e.getMessage())
                        + "，耗时 " + (System.currentTimeMillis() - t0) + " ms");
            }

            out.println();
            out.println("=== 1000 行带子查询的耗时（估算全量可行性）===");
            t0 = System.currentTimeMillis();
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(180);
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM (SELECT i.id, "
                      + " (SELECT MAX(p.simple_time) FROM " + SRC + ".patient_abs_record p "
                      + "   WHERE p.record_no = i.record_id AND p.del_flag = 0) AS st "
                      + " FROM " + SRC + ".patient_abs_record_item i LIMIT 1000) t")) {
                    rs.next();
                    out.println("  得到 " + rs.getLong(1) + " 行，耗时 "
                            + (System.currentTimeMillis() - t0) + " ms");
                }
            } catch (SQLException e) {
                out.println("  失败 -> " + one(e.getMessage())
                        + "，耗时 " + (System.currentTimeMillis() - t0) + " ms");
            }
        }
        System.out.println("已写入 abs-subquery-cost.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}

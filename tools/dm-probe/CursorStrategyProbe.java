import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 实测：`ORDER BY id LIMIT n` 与 `WHERE id > 游标` 两种分页写法的耗时差异。
 *
 * <p><b>为什么要测：</b>源表主键 {@code id} 是 {@code varchar(32)}（不是自增整数），
 * 实测 {@code ORDER BY s.id LIMIT 10000} 插入 1 万行要 13 秒——因为每次都要
 * 对 153 万行做字符串排序。
 *
 * <p>而 {@code WHERE id > '游标'} 能直接走 PRIMARY 索引做范围扫描，
 * 不需要排序。若后者显著更快，分批策略就应从「排序取前 N」改为「游标范围扫描」。
 *
 * <p>同时验证一个隐患：字符串比较下，游标推进是否仍能覆盖全表。
 * 做法是用两种写法各取第一段，比较起点与行数是否一致。
 */
public class CursorStrategyProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String DETAIL = SRC + ".patient_abs_record_item";
    private static final int N = 20000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("cursor-strategy.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("--- A. ORDER BY id LIMIT（当前实现）---");
            time(out, c, "排序取前 " + N,
                    "SELECT COUNT(*) FROM (SELECT id FROM " + DETAIL
                            + " WHERE del_flag = 0 ORDER BY id LIMIT " + N + ") t");

            out.println("--- B. WHERE id > 游标 范围扫描（建议实现）---");
            String first = null;
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT MIN(id) FROM " + DETAIL)) {
                first = rs.next() ? rs.getString(1) : null;
            }
            out.println("  最小 id = " + first);

            // 用最小 id 作为下界，取 N 行（等价于第一批）
            final String lower = first;
            time(out, c, "范围扫描取 " + N,
                    "SELECT COUNT(*) FROM (SELECT id FROM " + DETAIL
                            + " WHERE del_flag = 0 AND id >= '" + lower + "'"
                            + " ORDER BY id LIMIT " + N + ") t");

            out.println("--- C. 两种写法的第一批是否同一段数据 ---");
            String maxA = scalar(c, "SELECT MAX(id) FROM (SELECT id FROM " + DETAIL
                    + " WHERE del_flag = 0 ORDER BY id LIMIT " + N + ") t");
            String maxB = scalar(c, "SELECT MAX(id) FROM (SELECT id FROM " + DETAIL
                    + " WHERE del_flag = 0 AND id >= '" + lower + "' ORDER BY id LIMIT " + N + ") t");
            out.println("  A 第一批最大 id = " + maxA);
            out.println("  B 第一批最大 id = " + maxB);
            out.println("  一致 = " + (maxA != null && maxA.equals(maxB)));

            out.println("--- D. 字符串比较能否覆盖全表（抽样 100 个游标推进）---");
            // 模拟游标推进：每次取当前游标之后的 N 行，连续 100 次，看 max 是否单调递增
            String cur = lower;
            int steps = 0;
            int covered = 0;
            for (int i = 0; i < 100; i++) {
                String next = scalar(c, "SELECT MAX(id) FROM (SELECT id FROM " + DETAIL
                        + " WHERE del_flag = 0 AND id > '" + cur + "'"
                        + " ORDER BY id LIMIT " + N + ") t");
                if (next == null || next.equals(cur)) {
                    break;
                }
                cur = next;
                steps++;
                covered += N;
            }
            out.println("  推进 " + steps + " 步，覆盖约 " + covered + " 行，最终游标 = " + cur);
            String total = scalar(c, "SELECT COUNT(*) FROM " + DETAIL + " WHERE del_flag = 0");
            out.println("  源有效行数 = " + total);
        }
        System.out.println("已写入 cursor-strategy.txt");
    }

    private static void time(PrintWriter out, Connection c, String label, String sql) {
        long t0 = System.currentTimeMillis();
        long n = -1;
        String err = null;
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(900);
            try (ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    n = rs.getLong(1);
                }
            }
        } catch (Exception e) {
            err = one(e.getMessage());
        }
        out.println("  " + String.format("%-28s", label)
                + String.format("%7.2f s", (System.currentTimeMillis() - t0) / 1000.0)
                + (err == null ? "  行数=" + n : "  失败: " + err));
    }

    private static String scalar(Connection c, String sql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            st.setQueryTimeout(900);
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            return null;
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

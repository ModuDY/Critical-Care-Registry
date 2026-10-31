import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：确认源表在抽取期间是否仍在增长（决定对账口径必须怎样设计）。
 *
 * <p><b>为什么查这个：</b>{@code stg_tube_record} 出现「入仓比源有效数多 4 行」，
 * 而过滤条件与 id 唯一性都已排除（del_flag 只有 0/1，id 全唯一）。
 * 唯一剩下的解释是：{@code countSourceTotal} 与 {@code INSERT} 之间源表变了。
 *
 * <p>同一个 COUNT 连查两次，间隔几秒。若两次结果不同，说明源库是活的——
 * 那么任何「先 COUNT 再 INSERT 再比对」的对账都会有时间差，
 * 必须按「快照」或「容差 = 期间增量」来处理，否则会周期性误报。
 *
 * <p>只发 SELECT。
 */
public class SourceLivenessProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String[] TABLES = {
            "patient_tube_record", "patient_advice_execute",
            "patient_abs_record_item", "patient_info"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("source-liveness.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("同一 COUNT 连查 3 次，每次间隔 3 秒");
            out.println();

            for (String t : TABLES) {
                out.print("  " + String.format("%-28s", t));
                for (int i = 0; i < 3; i++) {
                    out.print(" " + count(c, SRC + "." + t));
                    if (i < 2) {
                        Thread.sleep(3000);
                    }
                }
                out.println();
            }

            out.println();
            out.println("--- 最近写入时间（判断是否持续在写）---");
            for (String t : TABLES) {
                String col = timeColumn(c, t);
                if (col == null) {
                    out.println("  " + t + " ：找不到时间列");
                    continue;
                }
                String sql = "SELECT MAX(" + col + ") FROM " + SRC + "." + t;
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(300);
                    try (ResultSet rs = st.executeQuery(sql)) {
                        out.println("  " + String.format("%-28s", t) + " MAX(" + col + ") = "
                                + (rs.next() ? rs.getString(1) : "null"));
                    }
                } catch (Exception e) {
                    out.println("  " + t + " -> " + one(e.getMessage()));
                }
            }
        }
        System.out.println("已写入 source-liveness.txt");
    }

    /** 找表里最像「写入时间」的列 */
    private static String timeColumn(Connection c, String table) {
        String[] prefer = {"create_time", "update_time", "record_time", "check_time"};
        for (String p : prefer) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + SRC
                                 + "' AND TABLE_NAME='" + table + "' AND COLUMN_NAME='" + p + "'")) {
                if (rs.next()) {
                    return p;
                }
            } catch (Exception ignored) {
                // 查不到就试下一个
            }
        }
        return null;
    }

    private static long count(Connection c, String table) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (Exception e) {
            return -1;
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

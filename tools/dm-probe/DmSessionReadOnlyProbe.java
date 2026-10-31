import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 实测 DM 能否用 <code>SET SESSION TRANSACTION READ ONLY</code> 建立会话级只读。
 *
 * <p><b>为什么要问这个：</b>MariaDB 驱动实测 {@code Connection.setReadOnly(true)}
 * 并不拦截写入（UPDATE 照常发到服务器），只有 {@code SET SESSION TRANSACTION READ ONLY}
 * 才真正生效。若 DM 也支持同一语句，两层数据源就能用同一套实现，
 * 不必按方言分叉；若不支持，则必须按 URL 区分。
 *
 * <p>写测试全部带 {@code WHERE 1=0} 并 ROLLBACK，不改任何行。
 */
public class DmSessionReadOnlyProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("dm-session-readonly.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("=== DM：SET SESSION TRANSACTION READ ONLY ===");

            try (Statement st = c.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ ONLY");
                out.println("  语句本身 -> 执行成功");
            } catch (SQLException e) {
                out.println("  语句本身 -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage()));
                out.println("  结论：DM 不支持该语法，需按方言分叉");
                return;
            }

            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate(
                        "UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("  随后的 UPDATE -> 执行成功，影响 " + n
                        + " 行  << 会话级只读未拦截写入");
            } catch (SQLException e) {
                out.println("  随后的 UPDATE -> 被拒绝 " + e.getErrorCode() + " "
                        + one(e.getMessage()) + "  << 会话级只读生效");
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 无实际操作
                }
                c.setAutoCommit(true);
            }

            // 复原，避免连接被后续使用时会话仍处于只读
            try (Statement st = c.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ WRITE");
                out.println("  已复原为 READ WRITE");
            } catch (SQLException e) {
                out.println("  复原失败（连接即将关闭，影响有限）-> " + one(e.getMessage()));
            }
        }
        System.out.println("已写入 dm-session-readonly.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}

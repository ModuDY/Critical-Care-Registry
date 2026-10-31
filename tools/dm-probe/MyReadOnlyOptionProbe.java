import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 验证 MariaDB 驱动的 {@code readOnlyPropagatesToServer} 能否让
 * {@code Connection.setReadOnly(true)} 真正下发到服务器。
 *
 * <p><b>背景：</b>{@link ReadOnlyProbe} 实测 MariaDB 上 {@code setReadOnly(true)} 不拦截写入
 * （UPDATE 照常执行），而 DM 上有效。若开启该驱动参数后 MariaDB 也能拦截，
 * 就无需在业务代码里手写方言分支——HikariCP 的 {@code setReadOnly(true)} 一处配置即可覆盖两侧，
 * 这是最不容易漏的形态：它作用在每个物理连接上，不依赖任何一条业务 SQL 写对。
 *
 * <p>写测试带 {@code WHERE 1=0} 并 ROLLBACK。
 */
public class MyReadOnlyOptionProbe {

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("my-readonly-option.txt"), StandardCharsets.UTF_8)) {

            out.println("=== 基线：不加参数 ===");
            run(out, DmEnv.myUrl(), "无参数");

            out.println();
            out.println("=== 加 readOnlyPropagatesToServer=true ===");
            String base = DmEnv.myUrl();
            String url = base + (base.contains("?") ? "&" : "?") + "readOnlyPropagatesToServer=true";
            run(out, url, "readOnlyPropagatesToServer=true");
        }
        System.out.println("已写入 my-readonly-option.txt");
    }

    private static void run(PrintWriter out, String url, String label) throws Exception {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            c.setReadOnly(true);
            out.println("  [" + label + "] isReadOnly() = " + c.isReadOnly());

            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate("UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("    UPDATE -> 执行成功，影响 " + n + " 行  << 未拦截");
            } catch (SQLException e) {
                out.println("    UPDATE -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage())
                        + "  << 已拦截");
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 无实际操作
                }
                c.setAutoCommit(true);
            }

            // SELECT 必须仍然可用，否则只读会把读也挡掉
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_icu_db_prod.patient_info")) {
                rs.next();
                out.println("    SELECT -> " + rs.getInt(1) + " 行（只读下读必须可用）");
            } catch (SQLException e) {
                out.println("    SELECT -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage())
                        + "  << 只读把读也挡掉了，不可接受");
            }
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

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 验证 {@code SET SESSION TRANSACTION READ ONLY} 在 <b>autocommit=true</b> 下是否也拦截写入。
 *
 * <p><b>为什么必须验：</b>HikariCP 默认 {@code autoCommit=true}，每条语句自成一个事务。
 * 若会话级只读仅对「显式 BEGIN 的事务」生效，那么自动提交下的 UPDATE 仍会执行，
 * 用它做连接池初始化语句就等于没做。只有确认 autocommit 下也被拒，方案才成立。
 *
 * <p>写测试带 {@code WHERE 1=0}，即使通过也不改数据。
 */
public class MyAutoCommitReadOnlyProbe {

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("my-autocommit-readonly.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("autoCommit 默认值 = " + c.getAutoCommit());
            c.setAutoCommit(true);

            out.println("下发 SET SESSION TRANSACTION READ ONLY");
            try (Statement st = c.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ ONLY");
            }
            out.println("  @@tx_read_only = " + scalar(c, "SELECT @@tx_read_only"));

            out.println("autocommit=true 下尝试 UPDATE ... WHERE 1=0");
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate("UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("  -> 执行成功，影响 " + n + " 行  << autocommit 下未拦截，方案不可用");
            } catch (SQLException e) {
                out.println("  -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage())
                        + "  << autocommit 下同样拦截，方案可用");
            }

            out.println("autocommit=true 下尝试 INSERT（语法错误即可验证是否先被只读拦下）");
            try (Statement st = c.createStatement()) {
                st.executeUpdate("INSERT INTO zing_icu_db_prod.patient_info (id) VALUES (NULL)");
                out.println("  -> 执行成功  << 只读未生效，已回滚");
            } catch (SQLException e) {
                out.println("  -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage()));
            }

            out.println("SELECT 仍可用？");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_icu_db_prod.patient_info")) {
                rs.next();
                out.println("  -> " + rs.getInt(1) + " 行");
            } catch (SQLException e) {
                out.println("  -> 被拒绝 " + one(e.getMessage()) + "  << 读被误挡");
            }

            // 复原会话，避免影响后续复用
            try (Statement st = c.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ WRITE");
            }
            out.println("已复原 READ WRITE");
        }
        System.out.println("已写入 my-autocommit-readonly.txt");
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "null";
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

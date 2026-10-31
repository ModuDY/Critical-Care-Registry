import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/** 排查 MariaDB 上 setReadOnly 是否真的改变了服务器会话状态。 */
public class MyTxReadOnlyProbe {

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("my-tx-readonly.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            out.println("初始 @@tx_read_only     = " + scalar(c, "SELECT @@tx_read_only"));
            out.println("初始 @@in_transaction   = " + scalar(c, "SELECT @@in_transaction"));

            c.setReadOnly(true);
            out.println("setReadOnly(true) 后 @@tx_read_only = " + scalar(c, "SELECT @@tx_read_only")
                    + "   （1 才是服务器端只读）");
            out.println("setReadOnly(true) 后 isReadOnly()   = " + c.isReadOnly());

            // 手动下发会话级只读，看是否生效
            try (Statement st = c.createStatement()) {
                st.execute("SET SESSION TRANSACTION READ ONLY");
            }
            out.println("手动 SET SESSION 后 @@tx_read_only = " + scalar(c, "SELECT @@tx_read_only"));

            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate("UPDATE zing_icu_db_prod.patient_info SET id = id WHERE 1=0");
                out.println("此时 UPDATE -> 执行成功，影响 " + n + " 行  << 仍未拦截");
            } catch (SQLException e) {
                out.println("此时 UPDATE -> 被拒绝 " + e.getErrorCode() + " " + one(e.getMessage())
                        + "  << 拦截成功");
            } finally {
                try {
                    c.rollback();
                } catch (SQLException ignore) {
                    // 无实际操作
                }
                c.setAutoCommit(true);
            }
        }
        System.out.println("已写入 my-tx-readonly.txt");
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

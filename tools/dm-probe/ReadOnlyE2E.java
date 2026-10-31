import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 端到端验证 {@code SourceReadOnlyGuard} 的实际效果——用真实库、真实驱动。
 *
 * <p>单测只能验证「按 URL 选对了语句」，无法证明那条语句在真实驱动上真的拦得住写入。
 * 本次部署决定用超级账号（DM 的 SYSDBA / MariaDB 的 root），数据库层面没有约束，
 * 所以这个端到端验证是唯一能证明「不可写」的证据。
 *
 * <p>验证方式与生产代码一致：
 * <ol>
 *   <li>MariaDB：建连后下发 {@code SET SESSION TRANSACTION READ ONLY}；</li>
 *   <li>DM：{@code setReadOnly(true)}；</li>
 *   <li>用服务端状态查询确认只读标志为真；</li>
 *   <li>尝试 UPDATE（WHERE 1=0，零行变更）确认被拒。</li>
 * </ol>
 */
public class ReadOnlyE2E {

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("readonly-e2e.txt"), StandardCharsets.UTF_8)) {

            out.println("=== DM：setReadOnly(true) + V$SESSIONS.RDONLY ===");
            Class.forName("dm.jdbc.driver.DmDriver");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                c.setReadOnly(true);
                out.println("  服务端 RDONLY = " + scalar(c,
                        "SELECT RDONLY FROM V$SESSIONS WHERE SESS_ID = SESSID()"));
                expectBlocked(out, c, "zing_icu_db_prod.patient_info");
            }

            out.println();
            out.println("=== MariaDB：SET SESSION TRANSACTION READ ONLY + @@tx_read_only ===");
            Class.forName("org.mariadb.jdbc.Driver");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                c.setReadOnly(true);
                out.println("  仅 setReadOnly 后 @@tx_read_only = " + scalar(c, "SELECT @@tx_read_only")
                        + "   << 0 说明客户端标志没下发（这是实测发现的关键差异）");
                try (Statement st = c.createStatement()) {
                    st.execute("SET SESSION TRANSACTION READ ONLY");
                }
                out.println("  下发会话级只读后 @@tx_read_only = " + scalar(c, "SELECT @@tx_read_only"));
                expectBlocked(out, c, "zing_icu_db_prod.patient_info");

                // 读必须仍然可用，否则只读会把抽取也挡掉
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM zing_icu_db_prod.patient_info")) {
                    rs.next();
                    out.println("  SELECT 仍可用 -> " + rs.getInt(1) + " 行");
                }
                try (Statement st = c.createStatement()) {
                    st.execute("SET SESSION TRANSACTION READ WRITE");
                }
            }
        }
        System.out.println("已写入 readonly-e2e.txt");
    }

    private static void expectBlocked(PrintWriter out, Connection c, String table) {
        try (Statement st = c.createStatement()) {
            int n = st.executeUpdate("UPDATE " + table + " SET id = id WHERE 1=0");
            out.println("  UPDATE -> 执行成功，影响 " + n + " 行  << 只读失效");
        } catch (SQLException e) {
            out.println("  UPDATE -> 被拒绝 " + e.getErrorCode() + "  << 只读生效");
        }
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "null";
        }
    }
}

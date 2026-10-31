import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 验证 DM8 在 {@code CASE_SENSITIVE=0} 下对<strong>裸写小写</strong> schema 名的实际存储形态。
 *
 * <p><b>为什么必须实测：</b>仓库文档有两处相反的说法——
 * 一处称「DM 对未加引号标识符自动转大写存储」（Oracle 语义），
 * 另一处称本实例 {@code CASE_SENSITIVE=0}。这两者在建库后果上完全不同：
 * 若真折叠成大写，建库脚本必须与建表、运行期写法严格一致才不会分裂成两个对象。
 * 靠文档推测风险太高，本类直接建一个临时 schema 看实际名字，然后删掉。
 *
 * <p><b>安全边界：</b>只操作名为 {@code icu_probe_tmp} 的临时对象，
 * 不触碰 zing_icu_db_prod / zing_doctor_db_prod（这两个库只读），
 * 也不触碰任何 icu_* 目标 schema。执行结束后确认临时对象已删除。
 */
public class DmNameProbe {

    private static final String NAME = "icu_probe_tmp";

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-name-probe.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("product = " + c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion());
            out.println("CASE_SENSITIVE = " + scalar(c, "SELECT SF_GET_CASE_SENSITIVE_FLAG() FROM DUAL"));
            out.println();

            out.println("DDL   CREATE SCHEMA " + NAME + " AUTHORIZATION SYSDBA     （裸写小写）");
            exec(c, out, "CREATE SCHEMA " + NAME + " AUTHORIZATION SYSDBA");

            out.println("--- SYSOBJECTS 中实际存储的名字 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT NAME FROM SYS.SYSOBJECTS "
                       + "WHERE TYPE$ = 'SCH' AND UPPER(NAME) = UPPER('" + NAME + "')")) {
                while (rs.next()) {
                    String actual = rs.getString(1);
                    out.println("  存储名 = [" + actual + "]  长度 = " + actual.length()
                            + "  " + (actual.equals(NAME) ? "→ 保持小写" : "→ 被折叠为大写"));
                }
            }

            out.println();
            out.println("--- 访问方式验证 ---");
            out.println("  小写访问 cur_schema = "
                    + scalar(c, "SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL"));
            try (Statement st = c.createStatement()) {
                st.execute("SET SCHEMA " + NAME);
                out.println("  SET SCHEMA " + NAME + "  -> ok");
                out.println("  当前 schema = " + scalar(c,
                        "SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL"));
            } catch (SQLException e) {
                out.println("  SET SCHEMA " + NAME + "  -> ERR " + e.getErrorCode() + " "
                        + one(e.getMessage()));
            }
            try (Statement st = c.createStatement()) {
                st.execute("SET SCHEMA SYSDBA");
                st.execute("SET SCHEMA " + NAME.toUpperCase());
                out.println("  SET SCHEMA " + NAME.toUpperCase() + "  -> ok（大小写不敏感，可访问）");
            } catch (SQLException e) {
                out.println("  SET SCHEMA " + NAME.toUpperCase() + "  -> ERR " + e.getErrorCode()
                        + " " + one(e.getMessage()));
            }
            try (Statement st = c.createStatement()) {
                st.execute("SET SCHEMA SYSDBA");
            }

            out.println();
            out.println("DDL   DROP SCHEMA " + NAME);
            exec(c, out, "DROP SCHEMA " + NAME + " RESTRICT");

            out.println();
            out.println("--- 清理确认 ---");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM SYS.SYSOBJECTS "
                       + "WHERE TYPE$ = 'SCH' AND UPPER(NAME) = UPPER('" + NAME + "')")) {
                rs.next();
                int left = rs.getInt(1);
                out.println("  残留对象数 = " + left + (left == 0 ? "  （已清理）" : "  << 需手工处理"));
            }
        }
        System.out.println("已写入 dm-name-probe.txt");
    }

    private static void exec(Connection c, PrintWriter out, String sql) {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
            out.println("      -> OK");
        } catch (SQLException e) {
            out.println("      -> ERR " + e.getErrorCode() + " " + one(e.getMessage()));
        }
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
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

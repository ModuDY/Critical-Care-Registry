import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 找 DM 上「能否读出当前会话是否只读」的查询。
 *
 * <p><b>为什么需要它：</b>启动自检要拿到「源库连接确实只读」的可执行证据。
 * 靠 {@code Connection.isReadOnly()} 不行——MariaDB 实测该标志为 true 时写入仍成功，
 * 它只是客户端属性。也不能靠「UPDATE 一张不存在的表」探测，DM 实测解析阶段先报
 * {@code -2106 无效的表或视图名}，把只读错误盖住了。
 *
 * <p>因此尝试从系统视图/函数读出会话只读状态。若找不到可靠来源，
 * 就只能退回到「固定一条已知存在的表做 WHERE 1=0 探测」。
 */
public class DmReadOnlyStateProbe {

    private static final String[][] CANDIDATES = {
            {"V$TRX 当前事务", "SELECT * FROM V$TRX"},
            {"V$SESSIONS 会话", "SELECT * FROM V$SESSIONS WHERE SESS_ID = SESSID()"},
            {"SESSID()", "SELECT SESSID() AS sid FROM DUAL"},
            {"V$TRXWAIT", "SELECT COUNT(*) AS cnt FROM V$TRXWAIT"},
            {"V$DM_INI 只读相关",
                    "SELECT PARA_NAME, PARA_VALUE FROM V$DM_INI WHERE PARA_NAME LIKE '%READ%'"},
    };

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("dm-readonly-state.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("=== 非只读状态 ===");
            for (String[] q : CANDIDATES) {
                dump(out, c, q[0], q[1]);
            }

            c.setReadOnly(true);
            out.println("=== setReadOnly(true) 后 ===");
            out.println("isReadOnly() = " + c.isReadOnly());
            for (String[] q : CANDIDATES) {
                dump(out, c, q[0], q[1]);
            }
        }
        System.out.println("已写入 dm-readonly-state.txt");
    }

    private static void dump(PrintWriter out, Connection c, String label, String sql) {
        out.println("--- " + label + " ---");
        out.println("SQL  " + sql);
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(15);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData m = rs.getMetaData();
                int n = m.getColumnCount();
                int rows = 0;
                while (rs.next() && rows < 3) {
                    StringBuilder sb = new StringBuilder("  ");
                    for (int i = 1; i <= n; i++) {
                        String v = rs.getString(i);
                        if (v != null && v.length() > 40) {
                            v = v.substring(0, 40) + "..";
                        }
                        sb.append(m.getColumnLabel(i)).append('=').append(v);
                        if (i < n) {
                            sb.append(" | ");
                        }
                    }
                    out.println(sb);
                    rows++;
                }
                if (rows == 0) {
                    out.println("  (0 rows)");
                }
            }
        } catch (SQLException e) {
            out.println("  ERR " + e.getErrorCode() + " " + one(e.getMessage()));
        }
        out.println();
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

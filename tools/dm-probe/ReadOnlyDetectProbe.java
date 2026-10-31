import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 验证「只读探测语句」在两个库上的错误码优先级。
 *
 * <p><b>要解决的问题：</b>启动自检需要一条<b>可执行证据</b>证明源库连接确实拒绝写入。
 * 不能靠 {@code isReadOnly()} 返回值——MariaDB 实测 {@code setReadOnly(true)} 后
 * {@code isReadOnly()} 返回 true，但写入照样成功，这个标志是假的。
 *
 * <p>探测语句的设计要求：
 * <ol>
 *   <li>不依赖任何真实表名（源库表清单会变，写死表名会随时失效）；</li>
 *   <li>零数据变更（一切都在「只读已生效」的前提下，但万一失效也不能改到数据）；</li>
 *   <li>能被区分：「被只读拒绝」vs「表不存在」——两者错误码必须不同。</li>
 * </ol>
 *
 * <p>本类就是验证第 3 点。用一条 UPDATE 指向不存在的表：只读生效时报只读错误，
 * 否则报表不存在。若两者错误码相同，这个探测方法就不可用，必须换别的方式。
 */
public class ReadOnlyDetectProbe {

    private static final String GHOST_TABLE = "zz_readonly_probe_no_such_table";

    public static void main(String[] args) throws Exception {
        try (PrintWriter out = new PrintWriter(
                new File("readonly-detect.txt"), StandardCharsets.UTF_8)) {

            out.println("=== DM ===");
            Class.forName("dm.jdbc.driver.DmDriver");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                // 状态 A：非只读
                out.println("  [非只读] UPDATE 不存在的表");
                probe(out, c, "zing_icu_db_prod." + GHOST_TABLE);

                // 状态 B：只读
                c.setReadOnly(true);
                out.println("  [只读 setReadOnly(true)] UPDATE 不存在的表");
                probe(out, c, "zing_icu_db_prod." + GHOST_TABLE);
            }

            out.println();
            out.println("=== MariaDB ===");
            Class.forName("org.mariadb.jdbc.Driver");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                out.println("  [非只读] UPDATE 不存在的表");
                probe(out, c, "zing_icu_db_prod." + GHOST_TABLE);

                // setReadOnly 在本驱动下不下发，预期仍按「非只读」表现
                c.setReadOnly(true);
                out.println("  [setReadOnly(true)，已知不下发] UPDATE 不存在的表");
                probe(out, c, "zing_icu_db_prod." + GHOST_TABLE);

                // 会话级只读
                try (Statement st = c.createStatement()) {
                    st.execute("SET SESSION TRANSACTION READ ONLY");
                }
                out.println("  [SET SESSION TRANSACTION READ ONLY] UPDATE 不存在的表");
                probe(out, c, "zing_icu_db_prod." + GHOST_TABLE);

                try (Statement st = c.createStatement()) {
                    st.execute("SET SESSION TRANSACTION READ WRITE");
                }
            }
        }
        System.out.println("已写入 readonly-detect.txt");
    }

    private static void probe(PrintWriter out, Connection c, String table) {
        try (Statement st = c.createStatement()) {
            int n = st.executeUpdate("UPDATE " + table + " SET id = id WHERE 1=0");
            out.println("     执行成功，影响 " + n + " 行  << 未拦截");
        } catch (SQLException e) {
            out.println("     errorCode=" + e.getErrorCode() + "  " + one(e.getMessage()));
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

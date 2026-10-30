import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.TreeSet;

/**
 * 创建 ICU_* 四个目标 schema（幂等：已存在则跳过）。
 * <p>
 * 只创建空 schema，不建任何表，不触碰任何存量数据。
 * 输出写 UTF-8 文件，避免 Windows 控制台编码问题。
 * <p>
 * 用法：java -cp DmJdbcDriver.jar DmInitSchemas.java [--dry-run]
 */
public class DmInitSchemas {

    static final String URL = DmEnv.dmUrl();
    static final String USER = DmEnv.dmUser();
    static final String PWD = DmEnv.dmPwd();
    static final String[] TARGETS = {"ICU_STG", "ICU_CORE", "ICU_DERIVED", "ICU_RESEARCH"};

    public static void main(String[] args) throws Exception {
        boolean dryRun = args.length > 0 && "--dry-run".equals(args[0]);

        try (PrintWriter out = new PrintWriter(new File("init-schemas.txt"), StandardCharsets.UTF_8)) {
            out.println("mode = " + (dryRun ? "DRY-RUN（只打印，不执行）" : "EXECUTE"));
            out.println("target = " + URL + "   user = " + USER);
            out.println();

            try (Connection c = DriverManager.getConnection(URL, USER, PWD)) {
                TreeSet<String> existing = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                try (ResultSet rs = c.getMetaData().getSchemas()) {
                    while (rs.next()) {
                        String s = rs.getString("TABLE_SCHEM");
                        if (s != null) existing.add(s);
                    }
                }

                int created = 0;
                for (String t : TARGETS) {
                    if (existing.contains(t)) {
                        out.println("SKIP   " + t + "  已存在");
                        continue;
                    }
                    // DM8 标准语法：CREATE SCHEMA <name> AUTHORIZATION <user>
                    String ddl = "CREATE SCHEMA " + t + " AUTHORIZATION " + USER;
                    out.println("DDL    " + ddl);
                    if (dryRun) continue;
                    try (Statement st = c.createStatement()) {
                        st.execute(ddl);
                        created++;
                        out.println("CREATED " + t);
                    } catch (SQLException e) {
                        out.println("FAILED  " + t + "  -> " + e.getMessage());
                    }
                }
                out.println();
                out.println("created = " + created);

                // 复核
                out.println("\n复核：");
                TreeSet<String> after = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                try (ResultSet rs = c.getMetaData().getSchemas()) {
                    while (rs.next()) {
                        String s = rs.getString("TABLE_SCHEM");
                        if (s != null) after.add(s);
                    }
                }
                for (String t : TARGETS) {
                    out.println("  " + String.format("%-13s", t) + (after.contains(t) ? "存在" : "缺失"));
                }
            }
        }
    }
}

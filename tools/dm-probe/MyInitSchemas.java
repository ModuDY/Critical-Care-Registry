import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * 执行 deploy/sql/mysql/001_schemas.sql，创建 icu_* 四个库。
 *
 * <p><b>为什么不在这里另写一份 CREATE DATABASE：</b>
 * 建库语句一旦有第二份，就会和交付脚本分叉——改了一处忘了另一处，
 * 交付时 DBA 跑的脚本与本地实测过的不是同一段文字。
 * 本类直接读仓库里那份脚本、去掉注释后逐句执行，保证「跑过的」就是「要交付的」。
 *
 * <p>默认 DRY-RUN，只打印将执行的语句；加 {@code --execute} 才真正执行。
 * 之所以默认不执行，是因为这个脚本连的是院内实例，误连一次就会多出四个库。
 *
 * <p>用法（在 tools/dm-probe 下）：
 * <pre>
 *   java -cp ".cls;mariadb-java-client.jar" MyInitSchemas
 *   java -cp ".cls;mariadb-java-client.jar" MyInitSchemas --execute
 * </pre>
 */
public class MyInitSchemas {

    private static final Path SQL = Paths.get("..", "..", "deploy", "sql", "mysql", "001_schemas.sql");
    private static final String[] TARGETS = {"icu_stg", "icu_core", "icu_derived", "icu_research"};

    public static void main(String[] args) throws Exception {
        boolean execute = false;
        for (String a : args) {
            if ("--execute".equals(a)) {
                execute = true;
            }
        }

        if (!Files.exists(SQL)) {
            System.out.println("找不到脚本: " + SQL.toAbsolutePath().normalize());
            return;
        }

        List<String> stmts = statements(Files.readString(SQL, StandardCharsets.UTF_8));

        try (PrintWriter out = new PrintWriter(new File("init-schemas-mysql.txt"), StandardCharsets.UTF_8)) {
            out.println("mode   = " + (execute ? "EXECUTE" : "DRY-RUN（只打印，不执行）"));
            out.println("script = " + SQL.toAbsolutePath().normalize());
            out.println("statements = " + stmts.size());
            out.println();

            try (Connection c = DriverManager.getConnection(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                // 执行前：记录现状，便于事后区分「本次新建」与「原本就有」
                TreeSet<String> before = liveSchemas(c);
                out.println("--- 执行前 ---");
                for (String t : TARGETS) {
                    out.println("  " + String.format("%-14s", t) + (before.contains(t) ? "已存在" : "缺失"));
                }
                out.println();

                for (String s : stmts) {
                    out.println("SQL    " + s);
                    if (!execute) {
                        continue;
                    }
                    try (Statement st = c.createStatement()) {
                        st.execute(s);
                        out.println("OK");
                    } catch (SQLException e) {
                        out.println("FAILED -> " + e.getErrorCode() + " " + e.getMessage());
                    }
                }
                out.println();

                // 执行后复核：不只看名字，还要看字符集——utf8mb3 存不下 μmol/L 的 μ
                out.println("--- 执行后 ---");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT SCHEMA_NAME, DEFAULT_CHARACTER_SET_NAME, DEFAULT_COLLATION_NAME "
                           + "FROM information_schema.SCHEMATA "
                           + "WHERE SCHEMA_NAME IN ('icu_stg','icu_core','icu_derived','icu_research') "
                           + "ORDER BY SCHEMA_NAME")) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        String cs = rs.getString(2);
                        String coll = rs.getString(3);
                        String flag = "utf8mb4".equalsIgnoreCase(cs) ? "" : "  << 不是 utf8mb4";
                        out.println("  " + String.format("%-14s", name) + cs + " / " + coll + flag);
                    }
                }

                TreeSet<String> after = liveSchemas(c);
                int missing = 0;
                for (String t : TARGETS) {
                    if (!after.contains(t)) {
                        missing++;
                    }
                }
                out.println();
                out.println("missing = " + missing);
            }
        }
        System.out.println("已写入 init-schemas-mysql.txt");
    }

    /** 去掉 -- 行注释后按分号切句，忽略空白句与纯注释 */
    static List<String> statements(String sql) {
        List<String> out = new ArrayList<>();
        for (String line : sql.split("\\R")) {
            int i = line.indexOf("--");
            if (i >= 0) {
                line = line.substring(0, i);
            }
            line = line.trim();
            if (!line.isEmpty()) {
                out.add(line.endsWith(";") ? line.substring(0, line.length() - 1) : line);
            }
        }
        return out;
    }

    /**
     * 复核用的 schema 列表。
     * <p>
     * <b>不要改用 {@code getMetaData().getSchemas()}：</b>该调用在本驱动上有缓存，
     * 建库后同一条连接里仍返回旧列表，于是「四条都 OK」与「missing = 4」同时出现。
     * 复核必须直查 {@code information_schema}——它不是缓存，是当前事实。
     */
    static TreeSet<String> liveSchemas(Connection c) throws SQLException {
        TreeSet<String> s = new TreeSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA "
                   + "WHERE SCHEMA_NAME IN ('icu_stg','icu_core','icu_derived','icu_research')")) {
            while (rs.next()) {
                s.add(rs.getString(1));
            }
        }
        return s;
    }
}

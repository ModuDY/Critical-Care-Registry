import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.TreeSet;

/**
 * 在真实实例上执行 deploy/sql 下的建表脚本（默认 007~009 STG 三份）。
 *
 * <p><b>为什么必须真跑：</b>这些脚本只在测试里做过静态检查（表名、主键、唯一键、禁 DATETIME），
 * 静态检查看不出方言层面的执行错误——比如 DM 的 IDENTITY 与自增列冲突、
 * MySQL 的索引长度超限（utf8mb4 下单个索引键上限 3072 字节）、
 * 或者 VARCHAR 宽度在 LENGTH_IN_CHAR=0 的实例上不够。
 * 这些问题只会在 DBA 执行时爆出来，那时已经排到交付当天了。
 *
 * <p><b>只在自己的库上执行：</b>脚本里所有表都在 zing_ccr_db_prod 下。
 * 执行前逐句检查，任何语句的目标不在该库内即整体中止——
 * 因为本类直连生产实例，一条误发的 DDL 没有撤销机会。
 *
 * <p>默认 DRY-RUN，加 {@code --execute} 才真正执行。
 *
 * <p>用法（在 tools/dm-probe 下）：
 * <pre>
 *   java -cp ".cls;dm.jar;mariadb.jar" RunDdlScripts
 *   java -cp ".cls;dm.jar;mariadb.jar" RunDdlScripts --execute
 *   java -cp ".cls;dm.jar;mariadb.jar" RunDdlScripts --execute 007_stg_events.sql
 * </pre>
 */
public class RunDdlScripts {

    private static final String TARGET_DB = "zing_ccr_db_prod";

    private static final String[] DEFAULT_SCRIPTS = {
            "007_stg_events.sql",
            "008_stg_pipeline_lab.sql",
            "009_stg_advice_tube_patient.sql"
    };

    public static void main(String[] args) throws Exception {
        boolean execute = false;
        List<String> scripts = new ArrayList<>();
        for (String a : args) {
            if ("--execute".equals(a)) {
                execute = true;
            } else if (a.endsWith(".sql")) {
                scripts.add(a);
            }
        }
        if (scripts.isEmpty()) {
            for (String s : DEFAULT_SCRIPTS) {
                scripts.add(s);
            }
        }

        Class.forName("dm.jdbc.driver.DmDriver");
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("run-ddl.txt"), StandardCharsets.UTF_8)) {
            out.println("mode = " + (execute ? "EXECUTE" : "DRY-RUN（只打印，不执行）"));
            out.println("target_db = " + TARGET_DB);
            out.println("scripts = " + scripts);
            out.println();

            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                runSide(out, c, Path.of("..", "..", "deploy", "sql", "dm"), scripts, execute, true);
            }
            out.println();

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                runSide(out, c, Path.of("..", "..", "deploy", "sql", "mysql"), scripts, execute, false);
            }
        }
        System.out.println("已写入 run-ddl.txt");
    }

    private static void runSide(PrintWriter out, Connection c, Path dir, List<String> scripts,
                                boolean execute, boolean isDm) throws Exception {
        int ok = 0;
        int failed = 0;

        for (String name : scripts) {
            Path p = dir.resolve(name);
            out.println("=== " + name + " ===");
            if (!Files.exists(p)) {
                out.println("  文件不存在: " + p.toAbsolutePath().normalize());
                failed++;
                continue;
            }

            List<String> stmts = statements(Files.readString(p, StandardCharsets.UTF_8));

            // 安全检查先于执行：任何语句目标不在 TARGET_DB 内即中止整份脚本
            for (String s : stmts) {
                String why = unsafe(s);
                if (why != null) {
                    out.println("  【拒绝执行】" + why);
                    out.println("    " + one(s));
                    failed++;
                    name = null;
                    break;
                }
            }
            if (name == null) {
                continue;
            }

            for (String s : stmts) {
                if (!execute) {
                    continue;
                }
                try (Statement st = c.createStatement()) {
                    st.execute(s);
                    ok++;
                } catch (SQLException e) {
                    failed++;
                    out.println("  FAILED " + e.getErrorCode() + " :: " + one(e.getMessage()));
                    out.println("    语句: " + one(s));
                }
            }
            out.println("  语句数 = " + stmts.size() + (execute ? "，已执行" : "（DRY-RUN）"));
        }

        out.println("  ok=" + ok + " failed=" + failed);
        out.println("  --- 库内表清单 ---");
        TreeSet<String> tables = listTables(c, isDm);
        if (tables.isEmpty()) {
            out.println("    （空）");
        } else {
            for (String t : tables) {
                out.println("    " + t);
            }
        }
    }

    /**
     * 安全检查：只允许在 TARGET_DB 内建对象。
     * <p>
     * 返回 null 表示放行。拒绝的三种情况：
     * 语句触碰任何生产库、目标带别的库名前缀、
     * 或者无法确定目标库（宁可拒绝，直连生产实例时不能赌）。
     * <p>
     * 注意索引的两种写法目标位置不同：
     * <pre>
     *   MySQL: CREATE INDEX idx_x ON db.tbl (...)          —— db.tbl 在 ON 之后
     *   DM  : CREATE INDEX idx_x ON db.tbl (...)          —— 同上
     *   MySQL 内联: CREATE TABLE db.tbl (..., KEY idx_x (...)) —— KEY 不带库名
     * </pre>
     * 第一版只找 CREATE 后面第一个标识符，于是把索引名当成了目标库名，
     * 把合法语句判成「未写库名前缀」。这里按语句类型分开取目标。
     */
    private static String unsafe(String sql) {
        String lower = sql.toLowerCase(java.util.Locale.ROOT);
        for (String prod : new String[]{"zing_icu_db_prod", "zing_doctor_db_prod",
                "zing_sci_db_prod", "zing_api_db_prod"}) {
            if (lower.contains(prod)) {
                return "语句触碰生产库 " + prod;
            }
        }
        if (!lower.startsWith("create ")) {
            return null;
        }

        String target = null;
        java.util.regex.Matcher on = java.util.regex.Pattern
                .compile("\\bon\\s+([\\w.]+)").matcher(lower);
        if (lower.startsWith("create index") || lower.startsWith("create unique index")) {
            // 索引：目标是 ON 后面的表
            if (on.find()) {
                target = on.group(1);
            }
        } else if (lower.startsWith("create table")) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^create\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?([\\w.]+)")
                    .matcher(lower);
            if (m.find()) {
                target = m.group(1);
            }
        } else {
            // 其他语句（COMMENT 等）不建对象，放行
            return null;
        }

        if (target == null) {
            return "无法解析建表/建索引的目标对象";
        }
        int dot = target.indexOf('.');
        if (dot < 0) {
            return "建表/建索引语句未写库名前缀，无法确认目标库: " + target;
        }
        String schema = target.substring(0, dot);
        return TARGET_DB.equals(schema) ? null : "目标是 " + schema + "，不是 " + TARGET_DB;
    }

    /** 去注释后按分号切句 */
    private static List<String> statements(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\\R")) {
            int i = line.indexOf("--");
            if (i >= 0) {
                line = line.substring(0, i);
            }
            sb.append(line).append('\n');
        }
        List<String> out = new ArrayList<>();
        for (String part : sb.toString().split(";")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static TreeSet<String> listTables(Connection c, boolean isDm) throws SQLException {
        TreeSet<String> s = new TreeSet<>();
        String sql = isDm
                ? "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + TARGET_DB + "' ORDER BY TABLE_NAME"
                : "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='"
                  + TARGET_DB + "' ORDER BY TABLE_NAME";
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                s.add(rs.getString(1));
            }
        }
        return s;
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * 执行 deploy/sql/dm/001_schemas.sql，创建 icu_* 四个 schema。
 *
 * <p><b>为什么读仓库脚本而不是另写 DDL：</b>建库语句一旦有第二份，
 * 本地跑过的和交付给 DBA 的就会分叉。本类读原文件、替换占位符后逐句执行，
 * 保证跑的就是交付的那份文字。
 *
 * <p><b>只读约束（本类最重要的一条）：</b>
 * {@code zing_icu_db_prod} 与 {@code zing_doctor_db_prod} 是院内生产库，只允许 SELECT。
 * 因此每句执行前都做一次检查：只要语句含 {@code zing_}、或含 DDL/DML 关键字
 * 而目标不是 {@code icu_*}，立即拒绝并终止。这条检查不是形式主义——
 * 本类直连生产实例，一次误执行没有撤销的机会。
 *
 * <p>默认 DRY-RUN，加 {@code --execute} 才真正执行。
 *
 * <p>用法（在 tools/dm-probe 下）：
 * <pre>
 *   java -cp ".cls;DmJdbcDriver18.jar" DmInitSchemas
 *   java -cp ".cls;DmJdbcDriver18.jar" DmInitSchemas --execute
 * </pre>
 */
public class DmInitSchemas {

    private static final Path SQL = Paths.get("..", "..", "deploy", "sql", "dm", "001_schemas.sql");
    private static final String PLACEHOLDER = "<RESEARCH_RW_USER>";
    private static final String[] TARGETS = {"icu_stg", "icu_core", "icu_derived", "icu_research"};

    /** 生产只读库前缀：任何含该子串的写语句一律拒绝 */
    private static final String PROTECTED = "zing_";

    public static void main(String[] args) throws Exception {
        boolean execute = false;
        for (String a : args) {
            if ("--execute".equals(a)) {
                execute = true;
            }
        }
        Class.forName("dm.jdbc.driver.DmDriver");

        if (!Files.exists(SQL)) {
            System.out.println("找不到脚本: " + SQL.toAbsolutePath().normalize());
            return;
        }

        String user = DmEnv.dmUser();
        List<String> stmts = statements(Files.readString(SQL, StandardCharsets.UTF_8), user);

        try (PrintWriter out = new PrintWriter(new File("init-schemas.txt"), StandardCharsets.UTF_8)) {
            out.println("mode   = " + (execute ? "EXECUTE" : "DRY-RUN（只打印，不执行）"));
            out.println("script = " + SQL.toAbsolutePath().normalize());
            out.println("user   = " + user + "   （AUTHORIZATION 替换值）");
            out.println("statements = " + stmts.size());
            out.println();

            // 静态检查先于连接：连上之前就把危险语句挡掉
            for (String s : stmts) {
                if (!safe(s)) {
                    out.println("【拒绝执行】语句触碰生产只读库或目标不在 icu_*：");
                    out.println("  " + s);
                    out.println("已中止，未执行任何语句。");
                    System.out.println("安全检查未通过，见 init-schemas.txt");
                    return;
                }
            }

            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

                out.println("product = " + c.getMetaData().getDatabaseProductName()
                        + " " + c.getMetaData().getDatabaseProductVersion());
                out.println("CASE_SENSITIVE = " + scalar(c, "SELECT SF_GET_CASE_SENSITIVE_FLAG() FROM DUAL")
                        + "   LENGTH_IN_CHAR = " + scalar(c, "SELECT SF_GET_PARA_VALUE(2,'LENGTH_IN_CHAR') FROM DUAL")
                        + "   PAGE_SIZE = " + scalar(c, "SELECT SF_GET_PAGE_SIZE() FROM DUAL")
                        + "   UNICODE_FLAG = " + scalar(c, "SELECT SF_GET_UNICODE_FLAG() FROM DUAL"));
                out.println();

                TreeSet<String> before = liveSchemas(c);
                out.println("--- 执行前 ---");
                for (String t : TARGETS) {
                    out.println("  " + String.format("%-14s", t) + (containsIgnoreCase(before, t) ? "已存在" : "缺失"));
                }
                out.println();

                for (String s : stmts) {
                    String target = schemaOf(s);
                    if (containsIgnoreCase(before, target)) {
                        out.println("SKIP   " + target + " 已存在（DM 的 CREATE SCHEMA 不支持 IF NOT EXISTS，重跑会报错）");
                        continue;
                    }
                    out.println("SQL    " + s);
                    if (!execute) {
                        continue;
                    }
                    try (Statement st = c.createStatement()) {
                        st.execute(s);
                        out.println("CREATED " + target);
                    } catch (SQLException e) {
                        out.println("FAILED -> " + e.getErrorCode() + " " + one(e.getMessage()));
                    }
                }
                out.println();

                out.println("--- 执行后 ---");
                TreeSet<String> after = liveSchemas(c);
                int missing = 0;
                for (String t : TARGETS) {
                    String actual = find(after, t);
                    if (actual == null) {
                        missing++;
                        out.println("  " + String.format("%-14s", t) + "缺失");
                    } else {
                        out.println("  " + String.format("%-14s", t) + "存在（存储名 " + actual + "）");
                    }
                }
                out.println();
                out.println("missing = " + missing);
            }
        }
        System.out.println("已写入 init-schemas.txt");
    }

    /**
     * 语句安全检查。
     * <p>
     * 两条规则同时成立才放行：① 不含 {@code zing_}（生产只读库）；
     * ② 若是写类语句，目标 schema 必须在 {@link #TARGETS} 内。
     * 之所以还要查 {@code zing_}，是因为 {@code CREATE TABLE zing_icu_db_prod.x}
     * 的目标名看起来也像合法表名，单靠 ② 拦不住。
     */
    static boolean safe(String sql) {
        String s = sql.toLowerCase(Locale.ROOT);
        if (s.contains(PROTECTED)) {
            return false;
        }
        String target = schemaOf(sql);
        if (target == null) {
            // 无 schema 前缀的写语句无法证明目标是 icu_*，一律拒绝
            return !isWrite(s);
        }
        for (String t : TARGETS) {
            if (t.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    static boolean isWrite(String s) {
        return s.startsWith("create") || s.startsWith("alter") || s.startsWith("drop")
                || s.startsWith("insert") || s.startsWith("update") || s.startsWith("delete")
                || s.startsWith("truncate") || s.startsWith("merge") || s.startsWith("grant")
                || s.startsWith("revoke");
    }

    /** 取语句里的目标 schema：CREATE SCHEMA x / CREATE TABLE a.b / ALTER TABLE a.b ... */
    static String schemaOf(String sql) {
        String[] t = sql.trim().split("\\s+");
        if (t.length < 3) {
            return null;
        }
        String head = t[0].toLowerCase(Locale.ROOT);
        if ("create".equals(head) && "schema".equalsIgnoreCase(t[1])) {
            return strip(t[2]);
        }
        // CREATE TABLE / ALTER TABLE / DROP TABLE / INSERT INTO / UPDATE ...
        for (int i = 1; i < t.length && i < 5; i++) {
            String w = t[i].toLowerCase(Locale.ROOT);
            if ("table".equals(w) || "into".equals(w) || "index".equals(w)
                    || "view".equals(w) || "update".equals(w)) {
                if (i + 1 < t.length) {
                    return strip(t[i + 1]);
                }
            }
        }
        if ("update".equals(head) && t.length >= 2) {
            return strip(t[1]);
        }
        return null;
    }

    private static String strip(String name) {
        name = name.replaceAll("[;,(]", "");
        int dot = name.indexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** 去注释后按分号切句，并替换 AUTHORIZATION 占位符 */
    static List<String> statements(String sql, String user) {
        List<String> out = new ArrayList<>();
        for (String line : sql.split("\\R")) {
            int i = line.indexOf("--");
            if (i >= 0) {
                line = line.substring(0, i);
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            line = line.replace(PLACEHOLDER, user);
            out.add(line.endsWith(";") ? line.substring(0, line.length() - 1) : line);
        }
        return out;
    }

    /**
     * 实时 schema 列表。
     * <p>
     * <b>不用 ALL_SCHEMAS</b>：本实例（DM 8.1.4.80）报「无效的表或视图」。
     * 也不用 {@code getMetaData().getSchemas()}：MySQL 侧实测该调用有缓存，
     * 建库后同连接仍返回旧列表，DM 侧不保证实时。
     * {@code SYS.SYSOBJECTS} 是本实例验证可用的来源，且返回存储原名，便于核对大小写。
     */
    static TreeSet<String> liveSchemas(Connection c) throws SQLException {
        TreeSet<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT NAME FROM SYS.SYSOBJECTS WHERE TYPE$ = 'SCH'")) {
            while (rs.next()) {
                String n = rs.getString(1);
                if (n != null) {
                    s.add(n);
                }
            }
        }
        return s;
    }

    private static boolean containsIgnoreCase(TreeSet<String> set, String v) {
        return find(set, v) != null;
    }

    private static String find(TreeSet<String> set, String v) {
        for (String s : set) {
            if (s.equalsIgnoreCase(v)) {
                return s;
            }
        }
        return null;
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

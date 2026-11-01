import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 在真库上执行 DDL 语句（只执行 CREATE TABLE / CREATE INDEX，不做任何 DROP）。
 *
 * <p><b>为什么用探针而不是直接 mysql 客户端：</b>DM 侧的 {@code COMMENT ON}、
 * {@code IDENTITY(1,1)}、{@code CONSTRAINT pk_*} 语法与 MySQL 完全不同，
 * 两套脚本必须分别连对应库执行；而这里已经把连接参数集中到
 * {@link DmEnv}，避免口令出现在命令行历史里。
 *
 * <p><b>只跑 CREATE：</b>本工具不接受 DROP / TRUNCATE / ALTER，
 * 以免一次手误把已有事实表清掉。重建需要先手工删表。
 *
 * <p>用法：{@code java RunDdl <A|B> <sqlfile> [--only <table>]}
 */
public class RunDdl {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args[0].toUpperCase();
        Path file = Path.of(args[1]);
        String only = args.length > 2 && "--only".equals(args[2]) ? args[3] : null;

        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();

        String raw = Files.readString(file, StandardCharsets.UTF_8);
        String sql = raw.replaceAll("(?m)--.*$", "");
        List<String> statements = split(sql);

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            int ok = 0;
            int skipped = 0;
            for (String s : statements) {
                String t = s.trim();
                if (t.isEmpty()) {
                    continue;
                }
                String upper = t.toUpperCase();
                if (!(upper.startsWith("CREATE TABLE") || upper.startsWith("CREATE INDEX")
                        || upper.startsWith("CREATE UNIQUE INDEX")
                        || upper.startsWith("COMMENT ON"))) {
                    System.out.println("  [跳过非 CREATE] "
                            + t.substring(0, Math.min(60, t.length())));
                    skipped++;
                    continue;
                }
                if (only != null && upper.startsWith("CREATE TABLE")
                        && !t.contains(only)) {
                    System.out.println("  [不在本次范围] " + only);
                    skipped++;
                    continue;
                }
                try {
                    st.execute(t);
                    ok++;
                    String head = t.substring(0, Math.min(90, t.length()))
                            .replaceAll("\\s+", " ");
                    System.out.println("  [OK] " + head);
                } catch (Exception e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    m = m.replaceAll("\\s+", " ");
                    if (m.contains("already exists") || m.contains("已存在")
                            || m.contains("-6010") || m.contains("1061")) {
                        System.out.println("  [已存在] " + t.substring(0,
                                Math.min(70, t.length())));
                        skipped++;
                    } else {
                        System.out.println("  ❌ " + m.substring(0, Math.min(200, m.length())));
                        System.out.println("     语句：" + t.substring(0,
                                Math.min(200, t.length())));
                    }
                }
            }
            System.out.println("完成：成功 " + ok + "，跳过/已存在 " + skipped);
        }
    }

    /** 按分号切分，忽略括号与引号内的分号 */
    private static List<String> split(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inStr = false;
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (inStr) {
                cur.append(ch);
                if (ch == quote) {
                    inStr = false;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                inStr = true;
                quote = ch;
                cur.append(ch);
                continue;
            }
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
            }
            if (ch == ';' && depth == 0) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        if (cur.toString().trim().length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }
}

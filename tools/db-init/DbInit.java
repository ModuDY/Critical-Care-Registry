import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 科研库建表工具（JDBC 通道）。供 deploy/install.sh 在「本机无 disql / 无 mysql 客户端」时使用。
 *
 * <p><b>为什么需要它：</b>交付现场常常只有 Java，没有达梦的 {@code disql}，也没有 mysql 客户端。
 * 而建表脚本必须在装机器上执行——否则应用启动时 schema 不存在会直接拒绝启动。
 *
 * <p><b>为什么探测与执行合并在一个类里：</b>医生决策系统的 DbInit / DbCheck 分成了两个类，
 * 后果是「只编译了 DbInit、漏了 DbCheck」时探测抛 {@code ClassNotFoundException}，
 * 异常被 stderr 吞掉后探测结果为空，于是被当成全新库走了全量初始化——
 * 而它的全量脚本里有一份配置快照会整表 DELETE + INSERT，把现场配置打回快照日期。
 * 合并成一个类之后，只要这个类能跑，探测能力就一定跟着在，不存在「产物不全」这种半残状态。
 *
 * <p><b>与本项目脚本的强约束：</b>{@code deploy/sql} 下的 12 份脚本全部是裸
 * {@code CREATE TABLE}，<b>不带 IF NOT EXISTS</b>，因此<b>不可重复执行</b>。
 * 本工具不做任何"已存在就跳过"的智能处理——那会让失败后的重跑看起来成功、
 * 实际只建了一半的表。失败就必须停手，由人确认后 DROP 重来。
 *
 * <p>用法（由 install.sh 调用，一般不手工执行）：
 * <pre>
 *   DbInit --probe &lt;url&gt; &lt;user&gt; &lt;pwd&gt; &lt;schema&gt; &lt;table1&gt;[,&lt;table2&gt;...]
 *   DbInit --exec  &lt;url&gt; &lt;user&gt; &lt;pwd&gt; &lt;file.sql&gt; [&lt;file.sql&gt; ...]
 * </pre>
 *
 * <p>{@code --probe} 输出两个信息，供脚本判断：首行是方言，末行是「找到的表数」。
 * 探测本身失败时<b>不输出数字</b>并以非 0 退出——脚本据此区分「库里确实没有」与「探测没跑成」，
 * 这两种情况必须分开处理，混为一谈就会误判成空库。
 */
public final class DbInit {

    /** 一条语句的执行结果，仅用于汇总与日志。 */
    private record Failure(String file, int index, String sql, String error) {
    }

    public static void main(String[] args) {
        if (args.length < 5) {
            System.err.println("用法: DbInit --probe <url> <user> <pwd> <schema> <tables>");
            System.err.println("      DbInit --exec  <url> <user> <pwd> <file.sql>...");
            System.exit(2);
        }
        String mode = args[0];
        String url = args[1];
        String user = args[2];
        String pwd = args[3];

        try {
            Connection conn = connect(url, user, pwd);
            try (conn) {
                if ("--probe".equals(mode)) {
                    String schema = args[4];
                    String[] tables = args.length > 5 ? args[5].split(",") : new String[0];
                    probe(conn, schema, tables);
                } else if ("--exec".equals(mode)) {
                    List<String> files = new ArrayList<>();
                    for (int i = 4; i < args.length; i++) {
                        files.add(args[i]);
                    }
                    int rc = exec(conn, files);
                    System.exit(rc);
                } else {
                    System.err.println("未知模式: " + mode);
                    System.exit(2);
                }
            }
        } catch (Exception e) {
            // 连接失败也要给出链条上每一层的消息：只报「网络通信异常」看不出是端口、认证还是库名
            System.err.println("[db-init] 失败: " + rootMessage(e));
            System.exit(1);
        }
    }

    private static Connection connect(String url, String user, String pwd) throws Exception {
        // 两个驱动都在 app.jar 的 BOOT-INF/lib 下，由 install.sh 解压后放进 classpath。
        // 类名写死而不是靠 SPI 自动发现：SPI 在「驱动没进 classpath」时给出的是
        // 「No suitable driver」这种看不出根因的消息。
        loadQuietly("org.mariadb.jdbc.Driver");
        loadQuietly("dm.jdbc.driver.DmDriver");
        return DriverManager.getConnection(url, user, pwd);
    }

    private static void loadQuietly(String cls) {
        try {
            Class.forName(cls);
        } catch (ClassNotFoundException ignored) {
            // 另一种方言的驱动不存在是正常的：A 院 MariaDB、B 院达梦，只需其中一个能用
        }
    }

    /**
     * 探测指定表是否存在。
     * <p>成功时首行输出方言、末行输出「命中的表数」，中间逐表输出明细。
     * <p>失败一律非 0 退出且不输出数字，让脚本能区分「确实没有」与「没探成」。
     */
    private static void probe(Connection conn, String schema, String[] tables) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        String product = md.getDatabaseProductName();
        String dialect = product.toLowerCase().contains("dm") ? "dm" : "mysql";
        System.out.println("dialect=" + dialect + " product=" + product);

        int found = 0;
        for (String t : tables) {
            String name = t.trim();
            if (name.isEmpty()) {
                continue;
            }
            boolean exists = tableExists(conn, dialect, schema, name);
            System.out.println("  " + name + " = " + (exists ? "存在" : "缺失"));
            if (exists) {
                found++;
            }
        }
        // 末行必须是纯数字：脚本用 tail -1 取它，前面任何日志都不能混进来
        System.out.println(found);
    }

    /**
     * 判断表是否存在。
     * <p>按方言走两套查法：项目里 {@code SchemaVerifier} 已经记过一笔——
     * MariaDB 把 database 当 catalog、{@code getSchemas()} 返回空，达梦则相反。
     * 这里不绕元数据接口，直接查各自的系统视图，行为更可预期。
     */
    private static boolean tableExists(Connection conn, String dialect, String schema, String table)
            throws SQLException {
        String sql;
        if ("mysql".equals(dialect)) {
            sql = "SELECT COUNT(*) FROM information_schema.TABLES"
                    + " WHERE TABLE_SCHEMA = '" + schema.replace("'", "''") + "'"
                    + " AND TABLE_NAME = '" + table.replace("'", "''") + "'";
        } else {
            sql = "SELECT COUNT(*) FROM ALL_TABLES"
                    + " WHERE UPPER(OWNER) = UPPER('" + schema.replace("'", "''") + "')"
                    + " AND UPPER(TABLE_NAME) = UPPER('" + table.replace("'", "''") + "')";
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    /**
     * 逐文件、逐语句执行。
     *
     * <p><b>一条语句失败后仍继续执行同一文件剩余语句的理由</b>：脚本内部本身有依赖顺序
     * （例如先建主表再建索引），停在第 N 条会让故障范围难以判断。全部跑完后一次性汇总，
     * 现场能一眼看到「到底错了几条、错在哪」。
     *
     * <p><b>但返回值一定非 0</b>：本项目脚本不幂等，任何一条失败都意味着库处于半成品状态，
     * 不能当作成功继续启动应用。
     */
    private static int exec(Connection conn, List<String> files) throws Exception {
        List<Failure> failures = new ArrayList<>();
        int total = 0;

        for (String f : files) {
            Path p = Path.of(f);
            if (!Files.exists(p)) {
                failures.add(new Failure(p.getFileName().toString(), 0, "", "文件不存在: " + p));
                continue;
            }
            String raw = Files.readString(p, StandardCharsets.UTF_8);
            List<String> stmts = split(raw);
            if (stmts.isEmpty()) {
                failures.add(new Failure(p.getFileName().toString(), 0, "", "文件里没有可执行语句"));
                continue;
            }
            System.out.println("[db-init] 执行 " + p.getFileName() + "（" + stmts.size() + " 条语句）");
            for (int i = 0; i < stmts.size(); i++) {
                String sql = stmts.get(i);
                total++;
                try (Statement st = conn.createStatement()) {
                    st.execute(sql);
                } catch (SQLException e) {
                    failures.add(new Failure(p.getFileName().toString(), i + 1, sql, oneLine(e.getMessage())));
                }
            }
        }

        System.out.println("[db-init] 共执行 " + total + " 条语句，失败 " + failures.size() + " 条");
        for (Failure x : failures) {
            System.out.println("  FAILED " + x.file() + " 第" + x.index() + "条: " + x.error());
            System.out.println("    语句: " + abbreviate(x.sql()));
        }
        return failures.isEmpty() ? 0 : 1;
    }

    /**
     * 把一份 SQL 文件切成单条语句。
     *
     * <p><b>不能简单用 {@code split(";")}：</b>一行注释里带分号会把语句切歪，
     * 而 {@code COMMENT '含分号'} 这样的字符串同理。这里用一个最小的状态机跟踪
     * 单引号 / 双引号 / 反引号 / 行注释，只在「不在任何字面量、不在注释」时按分号切。
     *
     * <p>达梦的 PL/SQL 块用 {@code /} 结尾而不用分号，本项目 12 份脚本里没有这种写法
     * （已逐份确认），故不做支持——如果需要，那应该先改脚本而不是改工具。
     */
    static List<String> split(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inBacktick = false;
        boolean inLineComment = false;

        char[] cs = sql.toCharArray();
        for (int i = 0; i < cs.length; i++) {
            char c = cs[i];

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    cur.append(c);
                }
                // 注释内容整段丢弃，但保留换行以免把两行拼成一行
                continue;
            }
            if (!inSingle && !inDouble && !inBacktick && c == '-' && i + 1 < cs.length && cs[i + 1] == '-') {
                inLineComment = true;
                i++;
                continue;
            }
            if (!inSingle && !inDouble && !inBacktick && c == '#' ) {
                // MySQL 的另一种行注释写法；达梦脚本里不用，但切分器要能容忍
                inLineComment = true;
                continue;
            }
            if (c == '\'' && !inDouble && !inBacktick) {
                // 连续两个单引号 '' 是转义，不改变状态
                if (inSingle && i + 1 < cs.length && cs[i + 1] == '\'') {
                    cur.append("''");
                    i++;
                    continue;
                }
                inSingle = !inSingle;
                cur.append(c);
                continue;
            }
            if (c == '"' && !inSingle && !inBacktick) {
                inDouble = !inDouble;
                cur.append(c);
                continue;
            }
            if (c == '`' && !inSingle && !inDouble) {
                inBacktick = !inBacktick;
                cur.append(c);
                continue;
            }
            if (c == ';' && !inSingle && !inDouble && !inBacktick) {
                addIfMeaningful(out, cur.toString());
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        addIfMeaningful(out, cur.toString());
        return out;
    }

    private static void addIfMeaningful(List<String> out, String s) {
        String t = s.trim();
        // 只剩空白的片段直接丢弃：文件末尾通常有一个孤立分号或空行
        if (!t.isEmpty()) {
            out.add(t);
        }
    }

    private static String oneLine(String s) {
        if (s == null) {
            return "null";
        }
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String abbreviate(String s) {
        String t = oneLine(s);
        return t.length() > 200 ? t.substring(0, 200) + "..." : t;
    }

    /** 把异常链上每层的消息拼起来，穿透 Hikari/驱动包装后的真正原因。 */
    private static String rootMessage(Throwable e) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 6) {
            String m = t.getMessage();
            if (m != null && !m.isBlank() && sb.indexOf(m) < 0) {
                if (sb.length() > 0) {
                    sb.append(" <- ");
                }
                sb.append(m);
            }
            t = t.getCause();
        }
        pw.flush();
        return sb.length() == 0 ? e.getClass().getSimpleName() : sb.toString();
    }

    private DbInit() {
    }
}

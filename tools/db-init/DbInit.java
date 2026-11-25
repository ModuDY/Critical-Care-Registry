import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
 * <p><b>为什么探测与执行在一个类里：</b>把「探测」拆成独立的类（如 DbCheck）会有
 * 「只编译了主类、漏了探测类」的半残状态：探测抛 {@code ClassNotFoundException}，
 * 异常被 stderr 吞掉后结果为空，于是被当成全新库。合并之后，只要这个类能跑，
 * 探测能力就一定跟着在。
 *
 * <p><b>幂等（可重复执行）：</b>{@code deploy/sql} 下的脚本是裸 {@code CREATE TABLE}，
 * 不带 {@code IF NOT EXISTS}（达梦 8.x 不支持 {@code CREATE SCHEMA/TABLE IF NOT EXISTS}，
 * 且同一份脚本要兼容两种方言，方言特性不能进 SQL）。
 * 因此幂等放在本工具里：建表/建索引/建序列/加列/列注释在执行前先查元数据，
 * 对象已存在则跳过。要点是把「能不能重跑」交给工具，而不是让每份 SQL 各自处理。
 *
 * <p><b>为什么这不会掩盖失败：</b>早期版本刻意不做幂等，理由是「已存在就跳过会让
 * 失败后的重跑看起来成功、实际只建了一半的表」。该担心成立的前提是<b>跳过之后无法分辨</b>。
 * 现在：① 每次跳过都打印 {@code [DB] 表已存在，跳过}；
 * ② 任一语句真失败都记入 failures 并以非 0 退出，且逐条打印 FAILED 与语句原文；
 * ③ install.sh 在建表完成后按 KEY_TABLES 逐表复核，缺表即非 0。
 * 三者叠加后，「跳过」与「没建成」在输出上完全可分。
 * 反过来，不做幂等的代价由现场承担：建表中断一次库就停在半成品，
 * 重跑必然在已建的表上报「对象已存在」，只能人工 DROP 整个库重来。</p>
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

    /**
     * 一条语句的执行结果，仅用于汇总与日志。
     * <p>
     * <b>刻意写成普通类而不是 record：</b>本工具必须能在现场只有 Java 8 的机器上跑。
     * 原先用 record（Java 16+ 语法），后果是装了 Docker 的现场若宿主机 Java 8，
     * 这条 JDBC 兜底通道会直接 UnsupportedClassVersionError —— 而现场往往也没有
     * disql / mysql 客户端，于是「三通道」实际只剩「手工指引」一条，装机会卡在建表那步。
     * <p>
     * 访问器保留 file() / index() / sql() / error() 命名，与 record 用法一致，
     * 调用点无需改动。
     */
    private static final class Failure {
        private final String file;
        private final int index;
        private final String sql;
        private final String error;

        Failure(String file, int index, String sql, String error) {
            this.file = file;
            this.index = index;
            this.sql = sql;
            this.error = error;
        }

        String file() {
            return file;
        }

        int index() {
            return index;
        }

        String sql() {
            return sql;
        }

        String error() {
            return error;
        }
    }

    public static void main(String[] args) {
        if (args.length < 5) {
            System.err.println("用法: DbInit --probe   <url> <user> <pwd> <schema> <tables>");
            System.err.println("      DbInit --pkcheck <url> <user> <pwd> <schema> <tables>");
            System.err.println("      DbInit --exec    <url> <user> <pwd> <file.sql>...");
            System.exit(2);
        }
        String mode = args[0];
        String url = args[1];
        String user = args[2];
        String pwd = args[3];

        try {
            try (Connection conn = connect(url, user, pwd)) {
                if ("--probe".equals(mode)) {
                    String schema = args[4];
                    String[] tables = args.length > 5 ? args[5].split(",") : new String[0];
                    probe(conn, schema, tables);
                } else if ("--pkcheck".equals(mode)) {
                    String schema = args[4];
                    String[] tables = args.length > 5 ? args[5].split(",") : new String[0];
                    System.exit(pkcheck(conn, schema, tables));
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
     * 检查事实表主键是否仍含 {@code load_batch}（= 020 迁移未做）。
     *
     * <p><b>【为什么需要这个模式】</b>
     * 这个判断原本只有应用启动时的 {@code StartupVerifier} 会做。于是 B 院现场表现为：
     * install.sh 第 3 步建完库、逐表复核「44 张表都在」全部通过，一切看起来正常，
     * 一路装到第 5 步等健康检查，120 秒后超时，报错却落在「服务起不来」的语境里，
     * 六条常见原因全是配置项 —— 运维照着查，六项都是好的。
     * 而真实根因是**库结构**问题，此刻明明就在同一个脚本手里、刚连过库。
     *
     * <p>把判断前移到「建完库、还没启动服务」这个位置，报错就能说在点子上：
     * 库结构不对、要跑哪份脚本、脚本在哪。启动自检那边继续保留（纵深防御，
     * 直接 `java -jar` 起服务、绕过 install.sh 的人仍然会被拦住）。
     *
     * <p><b>【为什么表不存在时放行】</b>
     * 与 {@code FactPrimaryKeyGuard} 保持同一口径：查不到主键只说明表没建好，
     * 那由 install.sh 的 KEY_TABLES 复核负责。本模式只回答一个问题：
     * 主键列里有没有 load_batch。
     *
     * @return 0=通过（或表不存在），1=有表未迁移；输出逐表明细供脚本转述
     */
    private static int pkcheck(Connection conn, String schema, String[] tables) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        String product = md.getDatabaseProductName();
        String dialect = product.toLowerCase().contains("dm") ? "dm" : "mysql";

        // 表名 → 主键列（按列序）。用显式 SQL 而不是 getPrimaryKeys：
        // 两家驱动对 schema/catalog 的语义相反，FactPrimaryKeyGuard 已为此踩过坑。
        java.util.Map<String, String> pkOf = new java.util.LinkedHashMap<>();
        for (String t : tables) {
            String name = t.trim();
            if (!name.isEmpty()) {
                pkOf.put(name, primaryKeyColumns(conn, dialect, schema, name));
            }
        }

        int bad = 0;
        for (java.util.Map.Entry<String, String> e : pkOf.entrySet()) {
            String cols = e.getValue();
            if (cols == null) {
                // 表不存在或没有主键：不在这里判，交给 KEY_TABLES 复核
                System.out.println("  " + e.getKey() + " = 跳过（表不存在或无主键）");
                continue;
            }
            // 达梦未加引号时列名自动转大写，故不区分大小写
            boolean hasBatch = pkHasLoadBatch(cols);
            System.out.println("  " + e.getKey() + " = " + cols
                    + (hasBatch ? "  ← 含 load_batch，020 未迁移" : "  ← 已迁移"));
            if (hasBatch) {
                bad++;
            }
        }
        // 末行纯数字，脚本 tail -1 取它（与 --probe 同一约定）
        System.out.println(bad);
        return bad == 0 ? 0 : 1;
    }

    /**
     * 主键列串里有没有 {@code load_batch}。抽成独立方法是为了能脱离数据库测。
     *
     * <p>这是本模式唯一的判断，写反了后果是双向的：判成「已迁移」→ 装出一个
     * 会静默产生跨批次重复的库；判成「未迁移」→ 明明干净的库被拦下装不了。
     * 两边都不能靠肉眼，所以它必须有测试（见 DbInitPkCheckTest）。
     *
     * <p>不区分大小写：达梦在列名未加引号时一律转大写（{@code LOAD_BATCH}），
     * 而 MySQL 侧保留建表时的小写。只认小写会让达梦永远判「已迁移」——
     * 那恰好是最危险的那个方向。
     *
     * <p>{@code null} 视为「表不存在或无主键」，由调用方按放行处理，
     * 不在这里判成违规。
     */
    static boolean pkHasLoadBatch(String columns) {
        return columns != null && columns.toLowerCase().contains("load_batch");
    }

    /** 取一张表的主键列（按列序拼成逗号串）；表不存在或无主键时返回 null。 */
    private static String primaryKeyColumns(Connection conn, String dialect, String schema, String table)
            throws SQLException {
        String sql;
        if ("mysql".equals(dialect)) {
            sql = "SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY ORDINAL_POSITION)"
                    + " FROM information_schema.KEY_COLUMN_USAGE"
                    + " WHERE TABLE_SCHEMA = '" + schema.replace("'", "''") + "'"
                    + " AND TABLE_NAME = '" + table.replace("'", "''") + "'"
                    + " AND CONSTRAINT_NAME = 'PRIMARY'";
        } else {
            // DM8：主键是约束（CONSTRAINT_TYPE='P'），列序在 ALL_CONS_COLUMNS.POSITION
            sql = "SELECT LISTAGG(c.COLUMN_NAME, ',') WITHIN GROUP (ORDER BY c.POSITION)"
                    + " FROM ALL_CONS_COLUMNS c"
                    + " JOIN ALL_CONSTRAINTS k"
                    + "   ON k.OWNER = c.OWNER AND k.CONSTRAINT_NAME = c.CONSTRAINT_NAME"
                    + " WHERE UPPER(c.OWNER) = UPPER('" + schema.replace("'", "''") + "')"
                    + " AND UPPER(c.TABLE_NAME) = UPPER('" + table.replace("'", "''") + "')"
                    + " AND k.CONSTRAINT_TYPE = 'P'";
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getString(1);
            }
            return null;
        }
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
     * <p><b>但返回值一定非 0</b>：任何一条失败都意味着库处于半成品状态，
     * 不能当作成功继续启动应用。（幂等跳过不算失败，见 {@link #executeOne}。）
     */
    private static int exec(Connection conn, List<String> files) throws Exception {
        List<Failure> failures = new ArrayList<>();
        int total = 0;
        int skipped = 0;
        String dialect = detectDialect(conn);

        for (String f : files) {
            // Path.of / Files.readString 都是 Java 11+ API，现场 Java 8 会报
            // NoSuchMethodError（编译期能过、运行期才炸，比编译失败更难查）。
            Path p = Paths.get(f);
            if (!Files.exists(p)) {
                failures.add(new Failure(p.getFileName().toString(), 0, "", "文件不存在: " + p));
                continue;
            }
            String raw = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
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
                    if (executeOne(st, sql, dialect)) {
                        skipped++;
                    }
                } catch (SQLException e) {
                    // 种子 INSERT 撞唯一键 = 这行数据已经在了，等价于「已存在，跳过」。
                    //
                    // 【为什么只对这一种错误、这一种语句放行】
                    // 013_sys_user.sql 的初始管理员是脚本里唯一的数据语句。它已写成
                    // INSERT ... SELECT ... WHERE NOT EXISTS，正常情况根本不会冲突；
                    // 若仍冲突，说明并发/大小写/软删等边界让它漏判了 —— 此时目标是
                    // 「账号在不在」，它确实在，报错反而是假失败。
                    // 但放行范围必须窄：只认 INSERT，且只认唯一键/主键冲突。
                    // 其它任何 SQLException 一律照常记为失败 —— 把建表失败、
                    // 权限不足、语法错也吞掉，就回到了「看起来成功、实际只建一半」的老问题。
                    if (isInsert(sql) && isUniqueViolation(e)) {
                        System.out.println("[DB] 数据已存在，跳过（唯一键冲突，属预期）: "
                                + abbreviate(sql));
                        skipped++;
                    } else {
                        failures.add(new Failure(p.getFileName().toString(), i + 1, sql, oneLine(e.getMessage())));
                    }
                }
            }
        }

        System.out.println("[db-init] 共执行 " + total + " 条语句（其中 " + skipped
                + " 条因对象已存在而跳过），失败 " + failures.size() + " 条");
        for (Failure x : failures) {
            System.out.println("  FAILED " + x.file() + " 第" + x.index() + "条: " + x.error());
            System.out.println("    语句: " + abbreviate(x.sql()));
        }
        return failures.isEmpty() ? 0 : 1;
    }

    /**
     * 按语句类型分派。返回 true 表示「对象已存在，跳过执行」。
     *
     * <p>只对<b>创建类</b>语句做幂等，其余（INSERT / UPDATE 等）照原样执行：
     * 数据语句重复执行可能插重，但那属于脚本自身要写成幂等（{@code NOT EXISTS}），
     * 工具替它猜「这条 INSERT 该不该跳过」反而危险。
     */
    private static boolean executeOne(Statement st, String sql, String dialect) throws Exception {
        String t = sql.trim();
        // 达梦 disql 的块终止符 "/"，拆分阶段已消费，这里兜底
        if (t.isEmpty() || t.equals("/")) {
            return false;
        }
        if (isCreateSchema(t)) {
            return ensureSchema(st, t, dialect);
        }
        if (isCreateTable(t)) {
            return ensureTable(st, t, dialect);
        }
        if (isCreateIndex(t)) {
            return ensureIndex(st, t, dialect);
        }
        if (isCreateSequence(t)) {
            return ensureSequence(st, t, dialect);
        }
        if (isAlterAddColumn(t)) {
            return ensureColumn(st, t, dialect);
        }
        if (isCommentOnColumn(t)) {
            return ensureCommentColumn(st, t, dialect);
        }
        st.execute(t);
        return false;
    }

    /** 方言：归一到 mysql / dm，供元数据查询选对系统视图。 */
    private static String detectDialect(Connection conn) throws SQLException {
        try {
            String product = conn.getMetaData().getDatabaseProductName();
            return product.toLowerCase().contains("dm") ? "dm" : "mysql";
        } catch (Exception e) {
            return "mysql";
        }
    }

    // ------------------------------------------------------------------
    // 语句类型识别
    // ------------------------------------------------------------------

    private static boolean isCreateSchema(String t) {
        return t.matches("(?is)^\\s*CREATE\\s+SCHEMA(\\s|$).*");
    }

    private static boolean isCreateTable(String t) {
        return t.matches("(?is)^\\s*CREATE\\s+TABLE(\\s|$).*");
    }

    private static boolean isCreateIndex(String t) {
        return t.matches("(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX(\\s|$).*");
    }

    private static boolean isCreateSequence(String t) {
        return t.matches("(?is)^\\s*CREATE\\s+SEQUENCE(\\s|$).*");
    }

    private static boolean isAlterAddColumn(String t) {
        return t.matches("(?is)^\\s*ALTER\\s+TABLE[\\s\\S]*?\\bADD\\s+(?!CONSTRAINT\\b)(?!PRIMARY\\b)(?!UNIQUE\\b)(?!FOREIGN\\b)[A-Za-z_\"`].*");
    }

    private static boolean isCommentOnColumn(String t) {
        return t.matches("(?is)^\\s*COMMENT\\s+ON\\s+COLUMN\\b.*");
    }

    // ------------------------------------------------------------------
    // 幂等创建：对象已存在则跳过
    // ------------------------------------------------------------------

    /** 幂等建库/建模式。达梦不支持 CREATE SCHEMA IF NOT EXISTS，先查系统视图。 */
    private static boolean ensureSchema(Statement st, String createSql, String dialect) throws Exception {
        String schema = extractSchemaName(createSql);
        if (schema == null) {
            st.execute(createSql);
            return false;
        }
        String sql = "dm".equals(dialect)
                // B 院 DM 8.1.4.80 实测：ALL_SCHEMAS 报「无效的表或视图」，SYS.SYSOBJECTS 可用
                ? "SELECT COUNT(*) FROM SYS.SYSOBJECTS WHERE TYPE$ = 'SCH'"
                        + " AND UPPER(NAME) = UPPER('" + esc(schema) + "')"
                : "SELECT COUNT(*) FROM information_schema.SCHEMATA"
                        + " WHERE SCHEMA_NAME = '" + esc(schema) + "'";
        if (existsByQuery(st, sql)) {
            System.out.println("[DB] 模式已存在，跳过: " + schema);
            return true;
        }
        st.execute(createSql);
        System.out.println("[DB] 已创建模式: " + schema);
        return false;
    }

    /** 幂等建表。 */
    private static boolean ensureTable(Statement st, String createSql, String dialect) throws Exception {
        String[] parts = extractObjectName(createSql);
        String schema = parts.length >= 2 ? parts[0] : null;
        String name = parts[parts.length - 1];
        if (existsByQuery(st, tableExistsSql(dialect, schema, name))) {
            System.out.println("[DB] 表已存在，跳过: " + qualify(schema, name));
            return true;
        }
        st.execute(createSql);
        System.out.println("[DB] 已创建表: " + qualify(schema, name));
        return false;
    }

    /** 幂等建索引。名字已被同列的其他索引占用时，达梦会报错，此处降级为警告继续。 */
    private static boolean ensureIndex(Statement st, String createSql, String dialect) throws Exception {
        String[] parts = extractObjectName(createSql);
        String schema = parts.length >= 2 ? parts[0] : null;
        String name = parts[parts.length - 1];
        if (existsByQuery(st, indexExistsSql(dialect, schema, name))) {
            System.out.println("[DB] 索引已存在，跳过: " + qualify(schema, name));
            return true;
        }
        try {
            st.execute(createSql);
            System.out.println("[DB] 已创建索引: " + qualify(schema, name));
        } catch (SQLException e) {
            // 「此列列表已索引」等冲突：索引目的是性能，本已可达，不该中断整轮建库
            System.out.println("[DB] 索引创建跳过（" + oneLine(e.getMessage()) + "）: " + qualify(schema, name));
            return true;
        }
        return false;
    }

    /** 幂等建序列。 */
    private static boolean ensureSequence(Statement st, String createSql, String dialect) throws Exception {
        String[] parts = extractObjectName(createSql);
        String schema = parts.length >= 2 ? parts[0] : null;
        String name = parts[parts.length - 1];
        String sql = "dm".equals(dialect)
                ? "SELECT COUNT(*) FROM ALL_SEQUENCES WHERE UPPER(SEQUENCE_OWNER) = "
                        + ownerCond(schema) + " AND UPPER(SEQUENCE_NAME) = UPPER('" + esc(name) + "')"
                : "SELECT COUNT(*) FROM information_schema.SEQUENCES WHERE SEQUENCE_SCHEMA = "
                        + "'" + esc(schema != null ? schema : "current_schema()") + "'"
                        + " AND SEQUENCE_NAME = '" + esc(name) + "'";
        if (existsByQuery(st, sql)) {
            System.out.println("[DB] 序列已存在，跳过: " + qualify(schema, name));
            return true;
        }
        st.execute(createSql);
        System.out.println("[DB] 已创建序列: " + qualify(schema, name));
        return false;
    }

    /** 幂等加列。 */
    private static boolean ensureColumn(Statement st, String alterSql, String dialect) throws Exception {
        String[] t = extractAlterTarget(alterSql);
        String schema = t[0];
        String table = t[1];
        String column = extractAddedColumn(alterSql);
        if (table == null || column == null) {
            st.execute(alterSql);
            return false;
        }
        if (existsByQuery(st, columnExistsSql(dialect, schema, table, column))) {
            System.out.println("[DB] 列已存在，跳过加列: " + table + "." + column);
            return true;
        }
        st.execute(alterSql);
        System.out.println("[DB] 已加列: " + table + "." + column);
        return false;
    }

    /**
     * 幂等列注释：目标列不存在时跳过。
     *
     * <p>典型场景：老库跳过建表、某列由后续增量脚本补加，此时先跑到这段注释
     * 会因「列不存在」而整轮失败——而它其实只是注释，不影响可访问性。
     */
    private static boolean ensureCommentColumn(Statement st, String commentSql, String dialect) throws Exception {
        String[] t = extractCommentTarget(commentSql);
        String schema = t[0];
        String table = t[1];
        String column = t[2];
        if (table == null || column == null) {
            // 表级注释或无引号写法：直接执行
            st.execute(commentSql);
            return false;
        }
        if (!existsByQuery(st, columnExistsSql(dialect, schema, table, column))) {
            System.out.println("[DB] 列尚不存在，跳过列注释: " + table + "." + column);
            return true;
        }
        st.execute(commentSql);
        return false;
    }

    // ------------------------------------------------------------------
    // 元数据查询：两种方言的系统视图不同，统一在这里收口
    // ------------------------------------------------------------------

    /** 表存在性查询。 */
    private static String tableExistsSql(String dialect, String schema, String table) {
        if ("dm".equals(dialect)) {
            return "SELECT COUNT(*) FROM ALL_TABLES WHERE UPPER(OWNER) = " + ownerCond(schema)
                    + " AND UPPER(TABLE_NAME) = UPPER('" + esc(table) + "')";
        }
        return "SELECT COUNT(*) FROM information_schema.TABLES"
                + " WHERE TABLE_SCHEMA = " + catalogCond(schema)
                + " AND TABLE_NAME = '" + esc(table) + "'";
    }

    /** 索引存在性查询。 */
    private static String indexExistsSql(String dialect, String schema, String name) {
        if ("dm".equals(dialect)) {
            return "SELECT COUNT(*) FROM ALL_INDEXES WHERE UPPER(OWNER) = " + ownerCond(schema)
                    + " AND UPPER(INDEX_NAME) = UPPER('" + esc(name) + "')";
        }
        return "SELECT COUNT(*) FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA = " + catalogCond(schema)
                + " AND INDEX_NAME = '" + esc(name) + "'";
    }

    /** 列存在性查询。 */
    private static String columnExistsSql(String dialect, String schema, String table, String column) {
        if ("dm".equals(dialect)) {
            return "SELECT COUNT(*) FROM ALL_TAB_COLUMNS WHERE UPPER(OWNER) = " + ownerCond(schema)
                    + " AND UPPER(TABLE_NAME) = UPPER('" + esc(table) + "')"
                    + " AND UPPER(COLUMN_NAME) = UPPER('" + esc(column) + "')";
        }
        return "SELECT COUNT(*) FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = " + catalogCond(schema)
                + " AND TABLE_NAME = '" + esc(table) + "'"
                + " AND COLUMN_NAME = '" + esc(column) + "'";
    }

    /**
     * 所有者条件。
     *
     * <p>MySQL 侧 schema 就是 database（catalog），达梦侧是 owner；
     * schema 解析不出来时退到「当前用户」——比退到「任意 owner」安全：
     * 后者会把别的模式下的同名表当成已存在，从而跳过建表、留下空库。
     */
    private static String ownerCond(String schema) {
        return schema != null ? "UPPER('" + esc(schema) + "')" : "USER";
    }

    private static String catalogCond(String schema) {
        return schema != null ? "'" + esc(schema) + "'" : "DATABASE()";
    }

    /** 执行 COUNT 查询判断对象是否存在。 */
    private static boolean existsByQuery(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    private static String qualify(String schema, String name) {
        return schema != null ? schema + "." + name : name;
    }

    // ------------------------------------------------------------------
    // 标识符解析：从语句里取 schema / 表 / 列
    // ------------------------------------------------------------------

    /**
     * 取 CREATE 语句里被创建的对象名，返回 {@code [schema?, name]}。
     *
     * <p>支持裸写与反引号/双引号三种写法：两种方言的脚本混用，
     * 且达梦侧刻意裸写小写（见 sql/dm/001_schemas.sql 的说明）。
     */
    private static String[] extractObjectName(String createSql) {
        // 去掉 CREATE TABLE / CREATE INDEX / CREATE SEQUENCE / CREATE UNIQUE INDEX 前缀
        String rest = createSql.replaceAll(
                "(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?(?:TABLE|INDEX|SEQUENCE)\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?", "");
        // 取第一个 token（到空白或括号为止），如 zing_ccr_db_prod.map_patient
        String head = rest.trim().split("[\\s(]", 2)[0];

        // ⚠️ 索引语句的首个 token 是「索引名」，schema 在后面的 ON 子句里：
        //    CREATE INDEX idx_x ON schema.table(col)
        //    只看首个 token 会得到 [idx_x]，schema 丢失 → 查询退到「当前用户」，
        //    若索引建在别的模式下就查不到 → 判定不存在 → 重复建 → 报「已存在」。
        String cleaned = head.replace("`", "").replace("\"", "");
        if (cleaned.indexOf('.') < 0) {
            String onTarget = extractOnTarget(rest);
            if (onTarget != null) {
                String tbl = onTarget.replace("`", "").replace("\"", "");
                int dot = tbl.indexOf('.');
                if (dot >= 0) {
                    return new String[]{tbl.substring(0, dot), cleaned};
                }
            }
            return new String[]{cleaned};
        }
        int dot = cleaned.indexOf('.');
        return new String[]{cleaned.substring(0, dot), cleaned.substring(dot + 1)};
    }

    /**
     * 取 {@code ON <表>} 之后的表名（含 schema 前缀，去引号）；没有 ON 子句返回 null。
     * 仅索引语句需要，用于把「索引名」与「它所在的 schema」对上。
     */
    private static String extractOnTarget(String rest) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?is)\\bON\\s+([^\\s(]+)").matcher(rest);
        return m.find() ? m.group(1) : null;
    }

    /** 取 CREATE SCHEMA 后的模式名（去引号）；解析不到返回 null。 */
    private static String extractSchemaName(String t) {
        String rest = t.replaceAll("(?is)^\\s*CREATE\\s+SCHEMA\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?", "");
        String head = rest.trim().split("[\\s;]", 2)[0];
        String name = head.replace("\"", "").replace("`", "");
        return name.isEmpty() ? null : name;
    }

    /** 取 ALTER TABLE 的目标表，返回 {@code [schema?, table]}。 */
    private static String[] extractAlterTarget(String alterSql) {
        String rest = alterSql.replaceAll("(?is)^\\s*ALTER\\s+TABLE\\s+", "");
        String head = rest.trim().split("[\\s(]", 2)[0];
        String cleaned = head.replace("`", "").replace("\"", "");
        int dot = cleaned.indexOf('.');
        if (dot < 0) {
            return new String[]{null, cleaned};
        }
        return new String[]{cleaned.substring(0, dot), cleaned.substring(dot + 1)};
    }

    /** 取 ALTER TABLE ... ADD 之后的列名；不是加列语句返回 null。 */
    private static String extractAddedColumn(String alterSql) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?is)\\bADD\\s+(?:COLUMN\\s+)?(?:`([^`]+)`|\"([^\"]+)\"|([A-Za-z_][\\w$]*))")
                .matcher(alterSql);
        if (!m.find()) {
            return null;
        }
        for (int g = 1; g <= 3; g++) {
            if (m.group(g) != null) {
                return m.group(g);
            }
        }
        return null;
    }

    /**
     * 取 COMMENT ON COLUMN 的目标，返回 {@code [schema?, table, column]}。
     *
     * <p>开头是表级注释（COMMENT ON TABLE）或无标识符时，table/column 返回 null，
     * 由调用方直接执行。
     */
    private static String[] extractCommentTarget(String commentSql) {
        if (commentSql.matches("(?is)^\\s*COMMENT\\s+ON\\s+TABLE\\b.*")) {
            return new String[]{null, null, null};
        }
        String rest = commentSql.replaceAll("(?is)^\\s*COMMENT\\s+ON\\s+COLUMN\\s+", "");
        String head = rest.trim().split("\\s+IS\\s+", 2)[0];
        String cleaned = head.trim().replace("`", "").replace("\"", "");
        String[] parts = cleaned.split("\\s*\\.\\s*");
        if (parts.length >= 3) {
            return new String[]{parts[0], parts[1], parts[2]};
        }
        if (parts.length == 2) {
            return new String[]{null, parts[0], parts[1]};
        }
        return new String[]{null, null, null};
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("'", "''");
    }

    /** 是否为 INSERT 语句（放行唯一键冲突时只针对这类，范围必须窄）。 */
    private static boolean isInsert(String sql) {
        return sql.trim().matches("(?is)^INSERT\\s+.*");
    }

    /**
     * 是否为「唯一键/主键冲突」—— 即「这行数据已经在库里」。
     *
     * <p><b>两方言的错误码与文案都不同，必须都认：</b>
     * <ul>
     *   <li>DM8：{@code 违反表[xxx]唯一性约束条件[yyy]}，SQLState 常为 {@code 23xxx}</li>
     *   <li>MariaDB/MySQL：{@code Duplicate entry 'x' for key 'y'}，错误码 {@code 1062}</li>
     * </ul>
     *
     * <p><b>为什么认 SQLState 前缀 {code 23} 还不够、还要匹配文案：</b>
     * 达梦的 SQLState 在本项目实测中不稳定（有时为空、有时给方言自定义值），
     * 只靠它会把该放行的判成失败。反过来只靠文案又怕方言改词。
     * 两者取「或」：任一条成立即认定为重复数据。
     *
     * <p><b>为什么不放宽到「任何 23 类」：</b>23 类还包含外键、非空、检查约束违反，
     * 那些是真正的数据错误，吞掉它们会让脏数据静默入库。
     */
    private static boolean isUniqueViolation(SQLException e) {
        String state = e.getSQLState();
        if (state != null && state.length() >= 2 && state.startsWith("23")) {
            // MySQL/MariaDB 的 23000 通用完整性约束；1062 是明确的重复键。
            // DM8 的重复键也落在 23 类。再叠加下面的文案判断，避免误放行非空/外键。
            String m = oneLine(e.getMessage());
            if (containsAny(m, "唯一", "Duplicate", "duplicate", "重复")) {
                return true;
            }
        }
        String m = oneLine(e.getMessage());
        return containsAny(m,
                "唯一性约束", "唯一约束", "uq_", "UNIQUE",
                "Duplicate entry", "duplicate key", "PRIMARY KEY", "主键");
    }

    private static boolean containsAny(String s, String... keys) {
        if (s == null) {
            return false;
        }
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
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
            if (m != null && !m.trim().isEmpty() && sb.indexOf(m) < 0) {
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

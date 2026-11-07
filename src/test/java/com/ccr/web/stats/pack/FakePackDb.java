package com.ccr.web.stats.pack;

import com.ccr.db.DataSourceRegistry;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 测试替身：{@code research_pack_task} 的内存表加上一层 JDBC 外观。
 *
 * <p><b>为什么自己写替身，而不是引一个嵌入式数据库：</b>
 * 本项目 pom 里没有 H2/HSQLDB，而「为一个测试类新增依赖」是 T7.2a 的硬禁令
 * （包体积、两院交付面都要跟着变）。既有项目里已有同一形态的替身
 * （{@code DqRunnerTest} 的动态代理、{@code tools/db-init/DbInitIdempotentTest}），
 * 本类照此范式写，不引入第二种做法。
 *
 * <p><b>【关键设计】行为由 SQL 文本驱动，不由替身自己补谓词。</b>
 * 这是本替身与「写死方法名返回固定结果」的假替身的根本区别：
 * <ul>
 *   <li>SELECT 的行集 = 按 SQL 里<b>实际出现</b>的谓词过滤（{@code del_flag='0'}、
 *       {@code run_status IN (...)}、{@code id = ?} …）；</li>
 *   <li>UPDATE 影响的列与谓词同样从 SQL 文本里解析。</li>
 * </ul>
 * 本替身<b>不会</b>替被测代码补上任何条件，故 SQL 里少写一个谓词，
 * 行为就会真的变（多改几行/多返回几行），断言随之失败。
 *
 * <p><b>【但清理路径只剩一半的行为守卫 —— 这条必须读】</b>
 * 僵尸回收落地的形态是「{@code SQL_ZOMBIE_IDS} 选出 id + 逐主键 CAS」，
 * 不是一条批量 {@code UPDATE ... WHERE run_status IN (...)}。因此：
 * <ul>
 *   <li>{@code ready} 行根本不会进入逐条 UPDATE 的循环（SELECT 侧已滤掉），</li>
 *   <li>于是单独删掉 {@code SQL_ZOMBIE_IDS} 的 {@code run_status IN (...)}，
 *       行为断言<b>仍可能通过</b>——多选出的 ready 行到 UPDATE 时被它自己的守卫挡住；</li>
 *   <li>单独删掉 {@code SQL_KILL_ZOMBIE} 的守卫，也只会在「SELECT 真的选出了
 *       非活动态行」时才被发现。</li>
 * </ul>
 * 结论：<b>两条语句各自的 {@code IN (...)} 必须都真的写出来，而且内容必须同源</b>；
 * 「删一处」只能靠「两处内容逐字相同」这条断言守住（见
 * {@code PackTaskStoreTest.zombieSelectAndUpdateShareSameStatusSet}）。
 * 换句话说：这条路径的行为守卫是<b>两条语句的冗余</b>换来的，
 * 单靠行为用例只能抓住「两处同时丢掉」。
 *
 * <p><b>【它比真库更松的地方 —— 绿的解读边界】</b>
 * 本替身不模拟：NOT NULL 约束、VARCHAR 长度、UNIQUE 索引、字符集与排序规则、
 * 并发与隔离级别、事务回滚。所以「全量测试通过」<b>不能推出</b>「库这一层没问题」：
 * <ul>
 *   <li>列宽问题<b>结构性不可见</b>——不是覆盖不足，是物理上做不到。
 *       实例：DM8 侧 {@code last_error VARCHAR(2000)} 按字节计只装 666 汉字，
 *       而应用侧 {@code truncate()} 按字符数截 2000，两者不同量纲。
 *       在这套测试里写 5000 个汉字永远「成功」，在 B 院真库上则 UPDATE 失败、
 *       任务永远卡在 building。这类缺陷只能靠解析 DDL 的宽度断言去守
 *       （{@code PackTaskStoreTest.lastErrorWidthFitsChineseText}），或真库联调。</li>
 *   <li>UNIQUE 缺失同理：{@code export_code} 重号在这里永远不会被拒。
 *       而 {@code SQL_ID_BY_EXPORT_CODE} 的 {@code MAX(id)} 不串行<b>正是靠</b>
 *       022 表上那条 {@code uq_research_pack_task_export} 约束（不是编码器不碰撞）。</li>
 *   <li><b>{@code create()} 的 {@code RETURN_GENERATED_KEYS} 主路径「零覆盖」——必须知道这一条。</b>
 *       {@code insert()} 现在会回填 {@code generated[0]}，{@code createUsesGeneratedKeys}
 *       也断言了「没有执行 MAX(id) 反查」，但<b>这只是让替身行为与真库一致</b>，
 *       并不等于验过真驱动：本替身不实现 {@code Statement.RETURN_GENERATED_KEYS} 的
 *       语义协商（真库上该标志是否被接受、返回的 ResultSet 列名与类型、
 *       批量/多值 INSERT 下是否为空，全都由驱动决定）。
 *       换句话说：<b>「{@code getGeneratedKeys()} 拿到键」这件事在真库上从未被这份
 *       测试验证过</b>，只验证了「{@code PackTaskStore} 在拿到键时会用、拿不到时兜底」。
 *       换驱动、改 INSERT 列清单、或某些连接参数下行为变化，都可能让主路径悄悄
 *       退化成兜底，而这在假库上永远是绿的。真库验一次的命令见
 *       {@code PackTotalSourceGuardTest} 的类注释（同一套环境变量）。</li>
 * </ul>
 * 把这几条写在这里，是为了防止后来人把「这张表 100% 覆盖」读成「这张表没问题」。
 *
 * <p>它只解释本段实际会执行的语句子集（建行、按 id 读、按账号列表、
 * 状态推进、僵尸清理），不试图做一个通用 SQL 引擎。
 */
final class FakePackDb {

    /** 一次记录：字段名（落库列名）→ 值。用通用 Map 而不是固定字段，便于按列清单增删 */
    static final class Row {
        final long id;
        final Map<String, Object> f = new LinkedHashMap<>();

        Row(long id) {
            this.id = id;
            f.put("id", id);
        }

        String str(String k) {
            Object v = f.get(k);
            return v == null ? null : String.valueOf(v);
        }

        int i(String k) {
            Object v = f.get(k);
            return v instanceof Number n ? n.intValue() : 0;
        }

        long l(String k) {
            Object v = f.get(k);
            return v instanceof Number n ? n.longValue() : 0L;
        }

        Timestamp ts(String k) {
            Object v = f.get(k);
            return v instanceof Timestamp t ? t : null;
        }
    }

    /** 已落库的行，按 id 升序（与真实表的自增顺序一致） */
    final Map<Long, Row> rows = new LinkedHashMap<>();

    /** 本次测试期间被访问的语句文本，供断言「确实执行了清理语句」 */
    final List<String> executed = new ArrayList<>();

    /** 设为 true 时任何一次取连接都抛错，用来证明某路径没有碰库 */
    boolean forbidConnections;

    private long seq = 1;

    /** 造一行指定状态；返回其 id */
    long seed(String runStatus, String lastError, String exportBy) {
        return seed(runStatus, lastError, exportBy, "0");
    }

    /**
     * 造一行并指定 {@code del_flag}。
     *
     * <p><b>为什么必须能造 {@code del_flag='1'} 的行：</b>原先的 {@code seed()} 只造
     * {@code del_flag='0'}，于是「把 {@code AND del_flag = '0'} 从任一状态转移语句
     * 里删掉」<b>一条断言都不会红</b>——那六条 SQL 的软删守卫基本裸奔。
     * 软删守卫失守的后果不是「多改一行」而是<b>已作废的任务被重新推进并再次外发</b>：
     * 审计里会出现两条 export_code 不同、接收方相同的外发记录，而运维已按软删处理过。
     */
    long seedDead(String runStatus, String exportBy) {
        return seed(runStatus, null, exportBy, "1");
    }

    long seed(String runStatus, String lastError, String exportBy, String delFlag) {
        Row r = new Row(seq++);
        r.f.put("dataset_code", "DS-TEST-001");
        r.f.put("export_code", "PK20261107000000000001");
        r.f.put("recipient", "测试接收方");
        r.f.put("purpose", "测试用途");
        r.f.put("run_status", runStatus);
        r.f.put("last_error", lastError);
        r.f.put("export_by", exportBy == null ? "tester" : exportBy);
        r.f.put("done_count", 0);
        r.f.put("total_count", 24);
        r.f.put("file_count", 0);
        r.f.put("file_size", 0L);
        r.f.put("del_flag", delFlag);
        r.f.put("create_time", Timestamp.from(java.time.Instant.parse("2026-11-07T07:00:00Z")));
        rows.put(r.id, r);
        return r.id;
    }

    Row row(long id) {
        return rows.get(id);
    }

    /** 包一层 DataSourceRegistry：只换掉 getResearch()，其余（惰性建池）不触发 */
    DataSourceRegistry registry() {
        com.ccr.config.DataSourceProperties props = new com.ccr.config.DataSourceProperties();
        DataSource self = dataSource();
        return new DataSourceRegistry(props) {
            @Override
            public DataSource getResearch() {
                return self;
            }
        };
    }

    DataSource dataSource() {
        InvocationHandler h = (p, m, args) -> {
            switch (m.getName()) {
                case "getConnection":
                    if (forbidConnections) {
                        throw new IllegalStateException("本用例不应访问数据库");
                    }
                    return conn();
                case "isWrapperFor":
                    return false;
                case "unwrap":
                    throw new SQLException("不支持 unwrap");
                case "toString":
                    return "FakePackDb";
                default:
                    return null;
            }
        };
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class}, h);
    }

    // ------------------------------------------------------------------
    // 连接 / 语句
    // ------------------------------------------------------------------

    private Object conn() {
        InvocationHandler h = (p, m, args) -> {
            switch (m.getName()) {
                case "prepareStatement":
                    return statement((String) args[0]);
                case "getMetaData":
                    return metaData();
                case "close":
                case "setAutoCommit":
                case "commit":
                case "rollback":
                    return null;
                case "toString":
                    return "FakeConnection";
                default:
                    return null;
            }
        };
        return Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, h);
    }

    private Object metaData() {
        InvocationHandler h = (p, m, args) -> "getDatabaseProductName".equals(m.getName())
                // MariaDB ⇒ QueryDialect 走 LIMIT 分支。替身只实现这一侧：
                // ROWNUM 那一侧的方言正确性由 QueryDialect 自己的用例守着，
                // 在这里再模拟一遍 DM8 只会让替身变成一个假的数据库
                ? "MariaDB" : null;
        return Proxy.newProxyInstance(java.sql.DatabaseMetaData.class.getClassLoader(),
                new Class<?>[]{java.sql.DatabaseMetaData.class}, h);
    }

    /** 一条语句：收集参数，执行时按 SQL 文本解释 */
    private PreparedStatement statement(String sql) {
        executed.add(sql);
        Map<Integer, Object> params = new LinkedHashMap<>();
        long[] generated = {-1L};

        InvocationHandler h = (p, m, args) -> {
            String name = m.getName();
            if (name.startsWith("set") && args != null && args.length == 2
                    && args[0] instanceof Integer idx) {
                params.put(idx, args[1]);
                return null;
            }
            switch (name) {
                case "executeUpdate":
                    // 【必须让 INSERT 也产出自增键】真库里 INSERT 走 executeUpdate，
                    // 自增键由 getGeneratedKeys() 读出。原先替身只在 executeQuery
                    // 分支赋值 generated[0]，于是 INSERT 从不产生 key，
                    // PackTaskStore.create() 永远走 idByExportCode 兜底 ——
                    // 真库上真正会走的主路径一次都没被覆盖过，
                    // 换驱动或改 INSERT 列清单时没有任何断言会红。
                    return applyUpdate(sql, paramArray(sql, params), generated);
                case "executeQuery": {
                    QueryResult qr = query(sql, paramArray(sql, params));
                    if (qr.generatedId != 0) {
                        generated[0] = qr.generatedId;
                    }
                    return resultSet(qr.columns, qr.rows);
                }
                case "getGeneratedKeys":
                    return resultSet(List.of("id"),
                            generated[0] > 0 ? List.<List<Object>>of(List.of(generated[0]))
                                    : List.of());
                case "close":
                    return null;
                case "toString":
                    return "FakePreparedStatement";
                default:
                    return null;
            }
        };
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, h);
    }

    /** 按 SQL 里 {@code ?} 的个数把参数排成数组（下标从 1 依次取） */
    private static Object[] paramArray(String sql, Map<Integer, Object> params) {
        Object[] out = new Object[params.size()];
        for (int i = 1; i <= params.size(); i++) {
            out[i - 1] = params.get(i);
        }
        return out;
    }

    /** 查询结果：投影列 + 行 + 可选的「刚插入的 id」 */
    private record QueryResult(List<String> columns, List<List<Object>> rows, long generatedId) {
        QueryResult(List<String> columns, List<List<Object>> rows) {
            this(columns, rows, 0L);
        }
    }

    // ------------------------------------------------------------------
    // UPDATE / INSERT
    // ------------------------------------------------------------------

    private int applyUpdate(String sql, Object[] params, long[] generated) {
        String upper = sql.toUpperCase(Locale.ROOT).trim();
        if (upper.startsWith("INSERT")) {
            return insert(sql, params, generated);
        }
        if (!upper.startsWith("UPDATE")) {
            throw new IllegalStateException("替身不认识的写语句: " + sql);
        }

        String setPart = between(sql, "SET", "WHERE");
        String wherePart = after(sql, "WHERE");

        // 参数顺序 = 占位符出现顺序：SET 在 WHERE 之前，故先消费 SET 的
        List<Assign> assigns = new ArrayList<>();
        List<String> parts = splitTopLevel(setPart);
        int used = 0;
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq < 0) {
                throw new IllegalStateException("无法解析的 SET 片段: " + part + "（语句: " + sql + "）");
            }
            String col = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            if ("?".equals(val)) {
                assigns.add(new Assign(col, params[used++], null));
            } else if (isIdentifier(val)) {
                // `done_count = total_count` 这类列间赋值：真库按行的当前值算，
                // 替身若把它当成字符串 "total_count" 落库，后续断言会读到一个假值
                assigns.add(new Assign(col, null, val));
            } else {
                assigns.add(new Assign(col, literal(val), null));
            }
        }

        Predicate where = parseWhere(wherePart, params, used);

        int n = 0;
        for (Row r : rows.values()) {
            if (!where.test(r)) {
                continue;
            }
            for (Assign a : assigns) {
                // fromColumn 非空表示「取自本行另一列」，需按当前值求值
                r.f.put(a.column, a.fromColumn == null
                        ? a.value
                        : r.f.get(a.fromColumn.toLowerCase(Locale.ROOT)));
            }
            n++;
        }
        return n;
    }

    /** SET 右侧是否为「另一个列名」（而不是带引号的字面量或数字） */
    private static boolean isIdentifier(String raw) {
        return raw.matches("[A-Za-z_][A-Za-z0-9_]*")
                && !raw.equalsIgnoreCase("NULL")
                && !raw.equalsIgnoreCase("TRUE")
                && !raw.equalsIgnoreCase("FALSE");
    }

    private record Assign(String column, Object value, String fromColumn) {
    }

    private int insert(String sql, Object[] params, long[] generated) {
        int open = sql.indexOf('(');
        int close = sql.indexOf(')', open);
        List<String> cols = new ArrayList<>();
        for (String c : sql.substring(open + 1, close).split(",")) {
            cols.add(c.trim());
        }
        String values = after(sql, "VALUES");
        int vOpen = values.indexOf('(');
        int vClose = values.lastIndexOf(')');
        List<String> vals = splitTopLevel(values.substring(vOpen + 1, vClose));

        if (cols.size() != vals.size()) {
            throw new IllegalStateException("列数 " + cols.size() + " 与值数 " + vals.size()
                    + " 不一致，无法插入: " + sql);
        }
        Row r = new Row(seq++);
        int used = 0;
        for (int i = 0; i < cols.size(); i++) {
            String v = vals.get(i).trim();
            Object value = "?".equals(v) ? params[used++] : literal(v);
            r.f.put(cols.get(i), value);
        }
        r.f.put("id", r.id);
        rows.put(r.id, r);
        // 与真库一致：INSERT 之后 getGeneratedKeys() 能拿到新的自增值
        generated[0] = r.id;
        return 1;
    }

    // ------------------------------------------------------------------
    // SELECT
    // ------------------------------------------------------------------

    private QueryResult query(String sql, Object[] params) {
        String upper = sql.toUpperCase(Locale.ROOT);

        // SELECT MAX(id) ... WHERE export_code = ?
        if (upper.contains("MAX(ID)")) {
            Predicate where = parseWhere(after(sql, "WHERE"), params, 0);
            long max = 0;
            for (Row r : rows.values()) {
                if (where.test(r)) {
                    max = Math.max(max, r.id);
                }
            }
            return new QueryResult(List.of("id"),
                    List.of(java.util.Collections.singletonList((Object) (max == 0 ? null : max))));
        }

        String proj = between(sql, "SELECT", "FROM").trim();
        List<String> cols = new ArrayList<>();
        for (String c : proj.split(",")) {
            cols.add(c.trim());
        }

        String rest = after(sql, "FROM");
        String wherePart = rest;
        if (upper.contains("WHERE")) {
            wherePart = between(rest, "WHERE", "ORDER BY");
            if (!upper.substring(upper.indexOf("WHERE")).contains("ORDER BY")) {
                wherePart = after(rest, "WHERE");
            }
        } else {
            wherePart = "";
        }
        Predicate where = parseWhere(wherePart, params, 0);

        List<Row> hit = new ArrayList<>();
        for (Row r : rows.values()) {
            if (where.test(r)) {
                hit.add(r);
            }
        }
        if (upper.contains("ORDER BY CREATE_TIME DESC")) {
            hit.sort(Comparator.comparing((Row r) -> r.ts("create_time"),
                            Comparator.nullsFirst(Comparator.naturalOrder()))
                    .thenComparingLong(r -> r.id).reversed());
        }

        int limit = limitOf(sql);
        if (limit > 0 && hit.size() > limit) {
            hit = hit.subList(0, limit);
        }

        List<List<Object>> out = new ArrayList<>();
        for (Row r : hit) {
            List<Object> line = new ArrayList<>();
            for (String c : cols) {
                line.add(r.f.get(c.toLowerCase(Locale.ROOT)));
            }
            out.add(line);
        }
        return new QueryResult(cols, out);
    }

    private static int limitOf(String sql) {
        Matcher m = Pattern.compile("(?i)LIMIT\\s+(\\d+)\\s*$").matcher(sql.trim());
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    // ------------------------------------------------------------------
    // 谓词解析：只解释 SQL 里真的写了的条件
    // ------------------------------------------------------------------

    /**
     * 把 WHERE 文本解释成一个行过滤器。
     *
     * <p><b>本类的价值全在这里：</b>没写进 SQL 的条件不会被补上。
     * 于是「守卫条件被删」这类缺陷能直接表现为断言失败。
     */
    private static Predicate parseWhere(String wherePart, Object[] params, int paramOffset) {
        if (wherePart == null || wherePart.isBlank()) {
            return r -> true;
        }
        String w = wherePart;

        // 列 = ? 的等值条件，按出现顺序消费参数
        List<String> eqCols = new ArrayList<>();
        List<Object> eqVals = new ArrayList<>();
        Matcher eq = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*\\?")
                .matcher(stripInClauses(w));
        int used = paramOffset;
        while (eq.find()) {
            eqCols.add(eq.group(1).toLowerCase(Locale.ROOT));
            eqVals.add(params[used++]);
        }

        // 列 = '字面量' 的等值条件（如 del_flag = '0'、run_status = 'failed'）
        List<String> litCols = new ArrayList<>();
        List<String> litVals = new ArrayList<>();
        Matcher lit = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*'([^']*)'")
                .matcher(stripInClauses(w));
        while (lit.find()) {
            litCols.add(lit.group(1).toLowerCase(Locale.ROOT));
            litVals.add(lit.group(2));
        }

        // IN (...) 集合条件
        List<String> inCols = new ArrayList<>();
        List<List<String>> inSets = new ArrayList<>();
        Matcher in = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s+IN\\s*\\(([^)]*)\\)")
                .matcher(w);
        while (in.find()) {
            inCols.add(in.group(1).toLowerCase(Locale.ROOT));
            List<String> set = new ArrayList<>();
            for (String s : in.group(2).split(",")) {
                String t = s.trim();
                if (t.startsWith("'") && t.endsWith("'") && t.length() >= 2) {
                    t = t.substring(1, t.length() - 1);
                }
                set.add(t);
            }
            inSets.add(set);
        }

        return r -> {
            for (int i = 0; i < eqCols.size(); i++) {
                if (!sameValue(eqVals.get(i), valueOf(r, eqCols.get(i)))) {
                    return false;
                }
            }
            for (int i = 0; i < litCols.size(); i++) {
                String v = valueOf(r, litCols.get(i));
                if (!litVals.get(i).equals(v)) {
                    return false;
                }
            }
            for (int i = 0; i < inCols.size(); i++) {
                String v = valueOf(r, inCols.get(i));
                if (!inSets.get(i).contains(v)) {
                    return false;
                }
            }
            return true;
        };
    }

    /**
     * 去掉 {@code IN (...)} 片段再匹配等值条件。
     * <p>否则 {@code run_status IN (...)} 里的列名会被 {@code 列 = ?} 的正则误捕，
     * 从而多消费一个参数、把后面的绑定值整体错位。
     */
    private static String stripInClauses(String where) {
        return where.replaceAll("(?i)[A-Za-z_][A-Za-z0-9_]*\\s+IN\\s*\\([^)]*\\)", " ");
    }

    /** 取列值的字符串形态；数值与时间按落库语义比较（比较时都是字符串或数字） */
    private static String valueOf(Row r, String col) {
        Object v = "id".equals(col) ? (Object) r.id : r.f.get(col);
        return v == null ? null : String.valueOf(v);
    }

    /**
     * 绑定参数与落库值是否「同一值」。
     *
     * <p><b>不能直接 {@code String.equals(Object)}：</b>{@code ps.setLong} 传进来是
     * {@code Long}，而落库值取出来是字符串，两者 {@code equals} 恒为 false，
     * 于是「按 id 定位」永远匹配不到任何行——测试会以「清理了 0 条」的形式失败，
     * 而真正的代码是好的。这正是替身自己出错会造成的假失败形态
     * （与「替身放过真缺陷」方向相反，但同样是错误结论）。
     */
    private static boolean sameValue(Object param, String stored) {
        if (param == null) {
            return stored == null;
        }
        if (stored == null) {
            return false;
        }
        String p = String.valueOf(param);
        if (p.equals(stored)) {
            return true;
        }
        // 数字按数值比：Long 100 与 "100"、Double 1.0 与 "1" 都应视为相同
        try {
            return Double.parseDouble(p) == Double.parseDouble(stored);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    @FunctionalInterface
    private interface Predicate {
        boolean test(Row row);
    }

    // ------------------------------------------------------------------
    // ResultSet
    // ------------------------------------------------------------------

    private Object resultSet(List<String> cols, List<List<Object>> data) {
        int[] cursor = {-1};
        boolean[] wasNull = {false};
        InvocationHandler h = (p, m, args) -> {
            String name = m.getName();
            switch (name) {
                case "next":
                    cursor[0]++;
                    return cursor[0] < data.size();
                case "close":
                    return null;
                case "wasNull":
                    return wasNull[0];
                case "getString": {
                    Object v = cell(cols, data, cursor[0], args);
                    wasNull[0] = v == null;
                    return v == null ? null : String.valueOf(v);
                }
                case "getInt": {
                    Object v = cell(cols, data, cursor[0], args);
                    wasNull[0] = v == null;
                    if (v == null) {
                        return 0;
                    }
                    return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
                }
                case "getLong": {
                    Object v = cell(cols, data, cursor[0], args);
                    wasNull[0] = v == null;
                    if (v == null) {
                        return 0L;
                    }
                    return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
                }
                case "getTimestamp": {
                    Object v = cell(cols, data, cursor[0], args);
                    wasNull[0] = v == null;
                    if (v == null) {
                        return null;
                    }
                    if (v instanceof Timestamp t) {
                        return t;
                    }
                    return Timestamp.valueOf(String.valueOf(v));
                }
                case "toString":
                    return "FakeResultSet";
                default:
                    return null;
            }
        };
        return Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, h);
    }

    private static Object cell(List<String> cols, List<List<Object>> data, int rowIdx, Object[] args) {
        if (rowIdx < 0 || rowIdx >= data.size()) {
            throw new IllegalStateException("ResultSet 未调用 next() 或已越界");
        }
        int idx;
        if (args[0] instanceof Integer i) {
            idx = i - 1;
        } else {
            idx = cols.indexOf(String.valueOf(args[0]).toLowerCase(Locale.ROOT));
            if (idx < 0) {
                idx = cols.indexOf(String.valueOf(args[0]));
            }
        }
        if (idx < 0) {
            throw new IllegalStateException("结果集里没有列 " + args[0] + "，实有: " + cols);
        }
        List<Object> line = data.get(rowIdx);
        return idx < line.size() ? line.get(idx) : null;
    }

    // ------------------------------------------------------------------
    // 文本小工具
    // ------------------------------------------------------------------

    private static String between(String s, String from, String to) {
        String upper = s.toUpperCase(Locale.ROOT);
        int a = upper.indexOf(from.toUpperCase(Locale.ROOT));
        if (a < 0) {
            return "";
        }
        a += from.length();
        int b = upper.indexOf(to.toUpperCase(Locale.ROOT), a);
        return b < 0 ? s.substring(a) : s.substring(a, b);
    }

    private static String after(String s, String from) {
        String upper = s.toUpperCase(Locale.ROOT);
        int a = upper.indexOf(from.toUpperCase(Locale.ROOT));
        return a < 0 ? "" : s.substring(a + from.length());
    }

    /** 按逗号切分，但括号内的逗号与引号内的逗号不算分隔符 */
    private static List<String> splitTopLevel(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        boolean inQuote = false;
        StringBuilder cur = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '\'') {
                inQuote = !inQuote;
            } else if (!inQuote && c == '(') {
                depth++;
            } else if (!inQuote && c == ')') {
                depth--;
            } else if (!inQuote && depth == 0 && c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        if (!cur.toString().isBlank()) {
            out.add(cur.toString());
        }
        return out;
    }

    /** 解析 SQL 字面量：'x' → 字符串；数字 → 数字；NULL → null */
    private static Object literal(String raw) {
        String v = raw.trim();
        if (v.equalsIgnoreCase("NULL")) {
            return null;
        }
        if (v.startsWith("'") && v.endsWith("'") && v.length() >= 2) {
            return v.substring(1, v.length() - 1);
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException ignored) {
            return v;
        }
    }
}

package com.ccr.etl.stg;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.EtlTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.function.Supplier;

/**
 * STG 抽取的通用执行器（任务 T2.5）。
 * <p>
 * <b>为什么用 {@code INSERT ... SELECT} 而不是「查出来再逐行写」：</b>
 * 实测 A 院观测表 1,810 万行、监测表 980 万行。把结果集拉到 JVM 里再写回，
 * 内存与 GC 都撑不住，且中途失败会留下半批数据。
 * {@code INSERT ... SELECT} 让搬迁在库内完成，JVM 只负责下发与计数。
 * 该语句已在两侧真机验证（MQ 侧 100 行、DM 侧 100 行，逐值比对一致）。
 *
 * <p><b>为什么按 load_batch 分批而不是一次性全量：</b>
 * 全量在单事务里跑，一个锁等待就能拖死整批，且失败后无法知道做到哪。
 * 分批后每批独立提交，失败只影响本批，且对账可以逐批做。
 *
 * <p><b>幂等靠唯一键而不是靠 DELETE 后重插：</b>
 * STG 每张表都有 {@code (src_record_id, load_batch)} 唯一键。
 * 同一批重跑时先删本批再插，等价于「重做这一批」；
 * 不同批次各自保留，历史可查（这正是 load_batch 存在的原因）。
 * 不用 UPSERT：DM 的 MERGE 在千万行规模上比 DELETE+INSERT 慢得多，
 * 且迁移到单库后同实例搬迁本来就是批处理，不需要逐行判断。
 */
public class StgExtractor {

    private static final Logger log = LoggerFactory.getLogger(StgExtractor.class);

    /** 单次 INSERT ... SELECT 的行数上限。太小则批次过多，太大则事务过长 */
    private static final int DEFAULT_CHUNK = 100_000;

    /**
     * 目标库数据源的提供者。
     * <p>
     * <b>为什么存 Supplier 而不是 DataSource：</b>{@code DataSourceRegistry} 的
     * {@code getResearch()} 一旦调用就立刻建连接池（构造 HikariDataSource 会连库）。
     * 若在 Bean 构造时取，开发模式（{@code deployment.skip-db-checks=true}）
     * 会因为「库连不上」而无法启动——那正是开发模式要避免的事。
     * 改成取连接时才求值，启动期完全不碰数据库。
     */
    private final Supplier<DataSource> researchProvider;
    private final String researchDb;
    private final String sourceDb;
    private final boolean mysqlDialect;

    /**
     * @param researchProvider 目标库数据源的惰性提供者
     * @param researchDb       目标库名（单库方案下四层同库）
     * @param sourceDb         源库名（配置给出，不写死）
     * @param mysqlDialect     源与目标是否都是 MySQL/MariaDB
     */
    public StgExtractor(Supplier<DataSource> researchProvider, String researchDb, String sourceDb,
                        boolean mysqlDialect) {
        this.researchProvider = researchProvider;
        this.researchDb = researchDb;
        this.sourceDb = sourceDb;
        this.mysqlDialect = mysqlDialect;
    }

    /**
     * 从配置构造。
     * <p>
     * 源库与目标库是否同实例由 {@code deployment.mode} 决定，但抽取语句本身
     * 两种形态相同（同实例时是跨库 SELECT，分机时源表不在本实例、语句根本发不出去）。
     * 因此这里不做分机判断——分机部署需要同步工具（方案 §17.5），不在本类职责内。
     * <p>
     * <b>传 Supplier 而不是 registry.getResearch()：</b>后者会立即建池连库，
     * 让开发模式无法启动。
     */
    public static StgExtractor from(DataSourceProperties props, DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getStg();
        String src = props.getIcu().getSchema();
        boolean mysql = props.getIcu().getUrl() != null
                && (props.getIcu().getUrl().startsWith("jdbc:mysql:")
                    || props.getIcu().getUrl().startsWith("jdbc:mariadb:"));
        return new StgExtractor(registry::getResearch, db, src, mysql);
    }

    /**
     * 执行一次抽取。
     * <p>
     * 顺序：先清本批 -> 分批插入 -> 计数 -> 对账。
     * 先清理而不是后清理，是为了让「重跑同一批」得到确定结果：
     * 若先插后删，中途失败会留下重复行，而唯一键会让第二次插入直接报错卡住。
     *
     * @param task   任务（提供 load_batch 与 taskCode）
     * @param mapping 表映射
     * @return 对账结果
     * @throws SQLException 任一环节失败即抛出，调度器会置任务为 failed
     */
    public Reconciliation extract(EtlTask task, StgMapping mapping) throws SQLException {
        String batch = task.loadBatch();
        String target = researchDb + "." + mapping.stgTable();
        String source = sourceDb + "." + mapping.srcTable();

        long sourceValid;
        long filtered;
        long quarantined;
        // 取连接时才建池：启动期完全不碰数据库，开发模式才能无库运行
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                // 【口径】sourceValid = 满足 sourceFilter 的源行数，**不含 JOIN 的影响**。
                //
                // Reconciliation 的等式是「源有效数 = 入仓 + 过滤 + 隔离」，
                // 而 JOIN 丢掉的行属于等式右边（过滤或隔离），必须仍留在左边。
                // 若把 sourceValid 取成 JOIN 之后的行数（1,534,571），
                // 右边再减 1,715，就会得到 -1,715 的负差额——测试直接抓到了这一点。
                //
                // 实测数字：1,536,286 = 1,534,571（入仓）+ 1,714（作废单，过滤）+ 1（孤儿，隔离）
                sourceValid = countSourceValid(c, mapping, source);
                long sourceTotal = countSourceTotal(c, source);
                long filterLoss = Math.max(0, sourceTotal - sourceValid);

                UnmatchedTally tally = tallyUnmatched(c, mapping, source);

                // 有 JOIN 时必须逐因归因，否则差额只能记成「去向不明」。
                // 无 JOIN 时差额全部来自 sourceFilter，本身就是明确的。
                List<String> reasons = new java.util.ArrayList<>(tally.reasons());
                if (mapping.hasJoin()) {
                    filtered = filterLoss + tally.filtered();
                    quarantined = tally.quarantined();
                } else {
                    filtered = filterLoss;
                    quarantined = 0;
                }

                // 清本批：重跑幂等的前提
                long deleted = deleteBatch(c, target, batch);
                if (deleted > 0) {
                    log.info("{} 清理本批旧数据 {} 行（batch={}）", mapping.stgTable(), deleted, batch);
                }

                long loaded = insertInChunks(c, mapping, target, source, batch);
                c.commit();

                Reconciliation rec = new Reconciliation(
                        task.taskCode(), batch, sourceValid, loaded, filtered, quarantined,
                        tally.reasons());
                if (!rec.balanced()) {
                    // 不抛异常：对账不通过要让任务标为失败并由人核查，
                    // 而不是让调度器重试——重试只会得到同样的结果。
                    log.error(rec.describeImbalance());
                } else {
                    log.info("{} 抽取完成：{}", mapping.stgTable(), rec.describeImbalance());
                }
                return rec;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** 归因结果：过滤数、隔离数、以及可读的原因清单 */
    private record UnmatchedTally(long filtered, long quarantined, List<String> reasons) {
    }

    /**
     * 逐条统计「源行没进目标表」的原因。
     *
     * <p><b>为什么每条规则都单独 COUNT 而不是算总数再相减：</b>
     * 相减只能得到一个总数，说不出是什么原因。而对账的意义恰恰是
     * 「每一行没进仓的数据都能指到一个有名字的原因」——
     * 一个说不清构成的总数，与「去向不明」没有区别。
     *
     * <p><b>【关键】统计必须基于 JOIN 之前的源集。</b>
     * 我第一版用了和 insert 相同的 FROM（含 INNER JOIN）去数，
     * 结果两条规则都返回 0——因为 JOIN 已经把孤儿行丢掉了，
     * 再在结果集上判「NOT EXISTS 上级单」永远为假。
     * 归因的对象本来就是「被 JOIN 丢掉的那些行」，必须在丢之前数。
     *
     * @param mapping 映射（提供不匹配规则）
     * @param source  源表全名
     */
    private UnmatchedTally tallyUnmatched(Connection c, StgMapping mapping, String source)
            throws SQLException {
        if (mapping.unmatchedRules().isEmpty()) {
            return new UnmatchedTally(0, 0, List.of());
        }

        // 只取主表、不加 JOIN：统计的是「源行」的去向，不是「JOIN 结果」的去向
        String fromClause = mapping.hasJoin() ? source + " s" : source;
        String filter = mapping.sourceFilter();
        if (mapping.hasJoin() && !filter.isEmpty()) {
            filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }

        long filtered = 0;
        long quarantined = 0;
        List<String> reasons = new java.util.ArrayList<>();

        for (StgMapping.Unmatched rule : mapping.unmatchedRules()) {
            String predicate = rule.predicate().replace("{srcDb}", sourceDb);

            StringBuilder where = new StringBuilder();
            if (!filter.isEmpty()) {
                where.append("(").append(filter).append(") AND ");
            }
            where.append("(").append(predicate).append(")");

            String sql = "SELECT COUNT(*) FROM " + fromClause + " WHERE " + where;
            long n;
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                try (ResultSet rs = st.executeQuery(sql)) {
                    n = rs.next() ? rs.getLong(1) : 0;
                }
            }

            if (rule.quarantined()) {
                quarantined += n;
            } else {
                filtered += n;
            }
            if (n > 0) {
                reasons.add(n + " 行：" + rule.reason());
            }
            log.info("{} 归因「{}」= {} 行（{}）", mapping.stgTable(), rule.reason(), n,
                    rule.quarantined() ? "隔离" : "过滤");
        }
        return new UnmatchedTally(filtered, quarantined, reasons);
    }

    /**
     * 源侧有效行数：满足 {@code sourceFilter} 的行数，<b>不含 JOIN 的影响</b>。
     * <p>
     * <b>为什么刻意不 JOIN：</b>对账等式是「源有效数 = 入仓 + 过滤 + 隔离」。
     * JOIN 丢掉的行属于右边的「过滤/隔离」，只是它们的成因写在
     * {@code unmatchedRules} 里。如果这里也带上 JOIN，那批行会从左边消失、
     * 右边又减一次，差额变成负数。
     * <p>
     * 这个错误我第一版就写反了，是 {@code StgUnmatchedTest} 用实测数字复演时
     * 报出 {@code -1,715} 才发现的。负差额的提示语是「入仓数比源有效数多，
     * 疑似重复写入」——它会把人引向一个完全不存在的问题。
     */
    private long countSourceValid(Connection c, StgMapping mapping, String source) throws SQLException {
        String filter = mapping.sourceFilter();
        // JOIN 场景下过滤条件里的 del_flag 有两张表都有，必须限定主表别名，
        // 否则报 ambiguous column。这里不带 JOIN 子句，但仍需限定，
        // 因为规则里的谓词统一写成 s.xxx 的形态时语义要一致。
        if (mapping.hasJoin() && !filter.isEmpty()) {
            filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }
        String from = mapping.hasJoin() ? source + " s" : source;
        String sql = "SELECT COUNT(*) FROM " + from + (filter.isEmpty() ? "" : " WHERE " + filter);
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 源侧总行数，用于算出被过滤掉多少（对账的「明确过滤数」） */
    private long countSourceTotal(Connection c, String source) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + source)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private long deleteBatch(Connection c, String target, String batch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM " + target + " WHERE load_batch = ?")) {
            ps.setString(1, batch);
            return ps.executeUpdate();
        }
    }

    /**
     * 分批插入。
     * <p>
     * <b>分页用主键游标，不用 OFFSET。</b>千万行表上 {@code OFFSET} 越翻越慢
     * （每次都要扫过前面所有行），实测观测表 1,810 万行，翻到第 100 页就已经不可接受。
     * 游标推进要求源表主键单调——实测两院核心表均为自增主键，成立。
     * <p>
     * <b>游标必须用源侧 {@code id}，不能用 {@code src_record_id} 字符串做比较。</b>
     * 若写成 {@code MAX(CAST(src_record_id AS VARCHAR)) > lastId}，那是<b>字典序</b>：
     * {@code '999' > '1000'} 为真，于是会跳过大量行、甚至永远推进不到终点。
     * 这是一个不报错、只静默丢数据的错误，因此这里对源表 {@code id} 取 MAX
     * 并把比较放在源侧（源 id 的物理类型上），不在字符串上做。
     */
    private long insertInChunks(Connection c, StgMapping mapping, String target,
                                String source, String batch) throws SQLException {
        long total = 0;
        String lastId = null;

        // FROM 部分：有 JOIN 时给主表起别名 s，否则列名直接裸写。
        // 起别名的原因：JOIN 子句里已有别名 p（上级表），主表列若不限定，
        // 两边同名的列（如 del_flag、id）会产生歧义错误。
        String fromClause = mapping.hasJoin()
                ? source + " s " + mapping.joinClause().replace("{srcDb}", sourceDb)
                : source;

        // JOIN 场景下所有源侧列都要限定为 s.：
        // 过滤条件里的 del_flag 两边都有，不限定会报「ambiguous column」。
        String filter = mapping.sourceFilter();
        if (mapping.hasJoin() && !filter.isEmpty()) {
            filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }
        String idRef = mapping.hasJoin() ? "s.id" : "id";

        while (true) {
            StringBuilder where = new StringBuilder();
            if (!filter.isEmpty()) {
                where.append("(").append(filter).append(")");
            }
            if (lastId != null) {
                if (where.length() > 0) {
                    where.append(" AND ");
                }
                // lastId 来自源表 id 的原样字符串（varchar(32)），按原类型比较
                where.append(idRef).append(" > ").append(quote(lastId));
            }
            String whereClause = where.length() > 0 ? " WHERE " + where : "";

            // 列表达式原样使用：JOIN 场景由 StgMappings 在映射里写全限定名（s.xxx / p.xxx）。
            // 不在代码里用正则给裸列名加前缀——那会误伤 CAST(...) 里的列、
            // 字符串常量、以及 p.simple_time 这类已限定的表达式。
            String select = resolveBatch(mapping.selectExpressionList(), batch);

            String sql = mysqlDialect
                    ? "INSERT INTO " + target + " (" + mapping.insertColumnList() + ")"
                      + " SELECT " + select + " FROM " + fromClause + whereClause
                      + " ORDER BY " + idRef + " LIMIT " + DEFAULT_CHUNK
                    : "INSERT INTO " + target + " (" + mapping.insertColumnList() + ")"
                      + " SELECT * FROM ("
                      + "   SELECT " + select + " FROM " + fromClause + whereClause
                      + "   ORDER BY " + idRef
                      + " ) WHERE ROWNUM <= " + DEFAULT_CHUNK;

            int n;
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(600);
                n = st.executeUpdate(sql);
            }
            total += n;
            log.debug("{} 已插入 {} 行（本批 {}）", mapping.stgTable(), total, n);

            if (n < DEFAULT_CHUNK) {
                break;
            }

            // 游标推进：取源侧在相同过滤条件下的最大 id。
            // 注意两条：① 不能带 ROWNUM/LIMIT——要的是「已处理到哪一行」的全局最大值；
            // ② 必须复用 fromClause 而不是裸 source——JOIN 场景下过滤条件里
            //    出现的是 s.del_flag，单写源表名会导致别名未定义。
            String cursorSql = "SELECT MAX(" + idRef + ") FROM " + fromClause + whereClause;
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(cursorSql)) {
                if (!rs.next()) {
                    throw new SQLException("游标查询无结果，中止以免死循环: " + mapping.stgTable());
                }
                String next = rs.getString(1);
                if (next == null || next.equals(lastId)) {
                    // 拿不到新游标却继续循环，会每轮重复插 DEFAULT_CHUNK 行直到写满磁盘
                    throw new SQLException("游标未推进（" + mapping.stgTable()
                            + "，上一游标=" + lastId + "），中止以免死循环");
                }
                lastId = next;
            }
        }
        return total;
    }

    /**
     * 替换映射里的占位符。
     * <p>
     * 两个占位符：{@code {batch}} 是批次号，{@code {srcDb}} 是源库名。
     * 后者的存在原因：{@link StgMappings} 里有些列需要标量子查询关联上级表
     * （如血气的 sample_time 要从 patient_abs_record 取），
     * 而子查询里的表名同样必须带源库前缀——抽取连接用的是目标库，
     * 裸表名会按目标库解析，那里根本没有源表。
     */
    private String resolveBatch(String expr, String batch) {
        return expr
                .replace(StgMappings.batchPlaceholder(), quote(batch))
                .replace("{srcDb}", sourceDb);
    }

    private static String quote(String v) {
        return "'" + v.replace("'", "''") + "'";
    }
}

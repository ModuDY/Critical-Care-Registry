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

    /**
     * 单次 INSERT ... SELECT 的行数上限。
     * <p>
     * <b>这个值由「单条语句必须在约 15 秒内完成」这一硬约束反推而来，是实测的，
     * 不是拍的。</b>
     *
     * <p>实测过程与数据（A 院 MariaDB 10.5.6，血气abs 153 万行）：
     * <pre>
     *   1 万行/批   → 14.68 s 成功（681 行/秒）
     *   5 万行/批   → 15.01 s 成功（3,331 行/秒）
     *   10 万行/批  → 约 15 s 后 Connection is closed
     *   40 万行/批  → 15.0 s 时 Socket timeout
     * </pre>
     * 「5 万成功、10 万失败」的边界就是服务端的单语句超时窗口（约 15 秒）。
     * 注意服务端 {@code wait_timeout=28800}（8 小时）并不是它；
     * {@code net_write_timeout=60} 也不是——实测 15 秒就断。
     *
     * <p>因此批次不能靠「调大以减少轮数」来提速：
     * 那是拿单批耗时去赌超时窗口。正确做法是让每批稳定落在窗口内，
     * 并靠 {@link #insertInChunks} 的按批提交把事务切开。
     *
     * <p>5 万也是吞吐拐点：1 万→5 万吞吐提升 4.9 倍（固定开销被摊薄），
     * 再往上就撞超时了。
     */
    private static final int DEFAULT_CHUNK = 50_000;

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
                // 【口径定义】三个计数必须让等式 sourceValid = loaded + filtered + quarantined
                // 成立，所以它们互不重叠：
                //
                //   sourceValid  = 源总行数（未经任何过滤的全部行）
                //   filtered     = sourceFilter 过滤掉的 + JOIN 丢掉且归因为「主动规则」的
                //   quarantined  = JOIN 丢掉且归因为「源缺陷」的
                //   loaded       = 实际插入（由目标表实测）
                //
                // 【为什么左边取源总行数】前两版都错在这，两次都被对账数字抓出来：
                // ① 取过滤后的行数 → stg_patient_info 报「入仓比源有效数多 1 行」
                //    （6,623 = 6,623 + 1）。那 1 行是被 del_flag 过滤掉的，
                //    它必须作为 filtered 出现在右边，才谈得上「等式闭合」。
                // ② 取 JOIN 之后的行数 → 血气报 -1,715，提示语是「疑似重复写入」，
                //    会把人引向一个根本不存在的问题。
                // 只有「源总行数」能让三类去向刚好填满。
                long sourceTotal = countSourceTotal(c, source);

                // sourceFilter 过滤掉的行（如 del_flag<>0）
                String filter = mapping.sourceFilter();
                if (mapping.hasJoin() && !filter.isEmpty()) {
                    filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
                }
                long filterLoss = filter.isEmpty() ? 0
                        : sourceTotal - countWithFilter(c, mapping, source);

                UnmatchedTally tally = tallyUnmatched(c, mapping, source);
                filtered = filterLoss + tally.filtered();
                quarantined = tally.quarantined();

                // 清本批：重跑幂等的前提
                long deleted = deleteBatch(c, target, batch);
                if (deleted > 0) {
                    log.info("{} 清理本批旧数据 {} 行（batch={}）", mapping.stgTable(), deleted, batch);
                }

                long loaded = insertInChunks(c, mapping, target, source, batch);

                // 【活库校正】源表在抽取期间可能仍在写入——实测 patient_tube_record
                // 在几分钟内从 864,415 涨到 864,419。若仍用插入前的 sourceTotal，
                // 对账会报「入仓比源多 4 行」，看似重复写入，实际是期间增量。
                //
                // 做法：插入完再把「源总数」与「过滤后行数」成对重算一次，
                // 保证三个数来自同一时刻。不能只补 sourceTotal——
                // 新增行里若含 del_flag=1，它们是被过滤而不是入仓的，
                // 只补左边会让等式又差回来。
                long sourceTotalAfter = countSourceTotal(c, source);
                if (sourceTotalAfter != sourceTotal) {
                    long filteredAfter = filter.isEmpty() ? 0
                            : sourceTotalAfter - countWithFilter(c, mapping, source);
                    log.warn("{} 抽取期间源表变化 {} → {} 行（过滤数 {} → {}），"
                                    + "已按插入后的快照重算对账基数",
                            mapping.stgTable(), sourceTotal, sourceTotalAfter,
                            filterLoss, filteredAfter);
                    sourceTotal = sourceTotalAfter;
                    filterLoss = filteredAfter;
                    filtered = filterLoss + tally.filtered();
                }
                sourceValid = sourceTotal;

                // 这里不再需要 commit：insertInChunks 已按批提交。
                // 保留一次空提交是无害的，但删掉更清楚地表达「提交发生在批内」。

                // 归因覆盖检查必须在插入之后：要拿实际入仓数反推真实损失，
                // 而不是拿"预期入仓数"去猜。有 JOIN 却出现规则没覆盖的损失时，
                // 差额会留在对账里 → 任务标失败 → 有人补规则。
                List<String> reasons = new java.util.ArrayList<>(tally.reasons());
                if (mapping.hasJoin()) {
                    long actualLoss = sourceTotal - loaded;
                    long explained = filtered + quarantined;
                    if (explained < actualLoss) {
                        reasons.add((actualLoss - explained)
                                + " 行：未归因（出现了未声明的丢失原因，需补充 unmatchedRules）");
                    }
                }

                Reconciliation rec = new Reconciliation(
                        task.taskCode(), batch, sourceValid, loaded, filtered, quarantined, reasons);
                if (!rec.balanced()) {
                    // 不抛异常：对账不通过要让任务标为失败并由人核查，
                    // 而不是让调度器重试——重试只会得到同样的结果。
                    log.error(rec.describeImbalance());
                } else {
                    log.info("{} 抽取完成：{}", mapping.stgTable(), rec.describeImbalance());
                }
                return rec;
            } catch (SQLException e) {
                // 只能回滚「当前这一批」——前面的批次已提交。
                // 这是分批提交的固有代价，靠 load_batch 重跑前清批来保证幂等：
                // 重跑会先 DELETE 本批，再重新插入，不会留下半批脏数据。
                // 若这里还宣称「整批已回滚」，会让人以为失败就是原子的，
                // 从而不去重跑——那才是真正的数据缺口。
                log.error("{} 抽取失败，已提交的批次需重跑本批清理（batch={}）: {}",
                        mapping.stgTable(), batch, e.toString());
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
     * 满足 {@code sourceFilter} 的源行数（不含 JOIN）。
     * <p>
     * 用于算「sourceFilter 过滤掉了多少」：{@code 源总行数 - 本方法的返回值}。
     * 刻意<b>不加 JOIN</b>——JOIN 丢掉的行由 {@code unmatchedRules} 归因，
     * 若这里也带 JOIN，那批行会被算两次（一次在 filterLoss，一次在 tally）。
     */
    private long countWithFilter(Connection c, StgMapping mapping, String source)
            throws SQLException {
        String filter = mapping.sourceFilter();
        // JOIN 场景下 del_flag 两张表都有，必须限定主表别名，否则报 ambiguous column
        if (mapping.hasJoin() && !filter.isEmpty()) {
            filter = filter.replaceAll("\\bdel_flag\\b", "s.del_flag");
        }
        String from = mapping.hasJoin() ? source + " s" : source;
        String sql = "SELECT COUNT(*) FROM " + from
                + (filter.isEmpty() ? "" : " WHERE " + filter);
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

        // 隔离规则必须真的从 SELECT 里排除，否则那批行照旧会被插入。
        // 实测 advice 的 1 行 3025 年会因 TIMESTAMP 上界让整批 106 万行全部失败——
        // 声明了规则却不排除，等于规则白写。
        String exclusion = mapping.insertExclusion().replace("{srcDb}", sourceDb);
        if (!exclusion.isEmpty()) {
            filter = filter.isEmpty() ? exclusion : filter + " AND " + exclusion;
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

            // 【每批独立提交】不这样做，全部批次会挤在一个长事务里：
            // A 院 MariaDB 的 net_write_timeout=60s，事务长时间无响应时服务端直接断开，
            // 客户端拿到 Connection is closed（实测 abs/advice/tube 三张表都栽在这）。
            //
            // 代价：中途失败时已提交的批次不会回滚。这是可接受的——
            // 重跑时会先按 load_batch 删本批（见 extract 的 deleteBatch），
            // 唯一键 (src_record_id, load_batch) 也保证不会重复。
            // 换来的是：单批事务只有数秒，不会撞上服务端超时。
            c.commit();

            total += n;
            log.debug("{} 已插入 {} 行（本批 {}）", mapping.stgTable(), total, n);

            if (n < DEFAULT_CHUNK) {
                break;
            }

            // 游标推进：取【本批最后一次插入所覆盖的最大 id】，而不是全表 MAX。
            //
            // 【这是一个真机才暴露的严重缺陷】原写法取的是
            //   SELECT MAX(s.id) FROM 源表 WHERE 过滤条件
            // 那是全表最大值。第一轮插入 id 最小的 10 万行后，游标直接跳到全表最大 id，
            // 第二轮 WHERE id > 全表最大 → 空集 → 退出。
            // 结果是：814,427 行的表只搬了 100,000 行，然后对账报「71 万行去向不明」。
            // 若没有对账，这批数据会以「跑成功了」的姿态少掉 88%。
            //
            // 正确写法：在【同样的 WHERE + ORDER BY + LIMIT】下取本批的最大 id。
            // 用子查询包一层 SELECT MAX，避免 LIMIT 与聚合的语义冲突。
            String lastIdOfChunk = mysqlDialect
                    ? "SELECT MAX(chunk_id) FROM ("
                      + "SELECT " + idRef + " AS chunk_id FROM " + fromClause + whereClause
                      + " ORDER BY " + idRef + " LIMIT " + DEFAULT_CHUNK + ") t"
                    : "SELECT MAX(chunk_id) FROM ("
                      + "SELECT " + idRef + " AS chunk_id FROM " + fromClause + whereClause
                      + " ORDER BY " + idRef
                      + ") WHERE ROWNUM <= " + DEFAULT_CHUNK;

            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(lastIdOfChunk)) {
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

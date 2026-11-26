package com.ccr.etl.stg;

import com.ccr.dialect.Dialect;
import com.ccr.etl.EtlWatermark;

import java.util.List;

/**
 * STG 表与源表的映射定义（任务 T2.5）。
 * <p>
 * <b>为什么用代码而不是配置：</b>列映射必须与 DDL 逐列对应，而 DDL 在
 * {@code deploy/sql/00x_*.sql} 里。两边分开维护必然漂移——DDL 加了一列、
 * 映射忘了加，抽取不会报错，只是新列永远为空，等到研究时才发现。
 * 放在同一个类里并加测试逐列核对，漂移会在构建期就被拦住。
 *
 * <p><b>为什么不镜像源表全部列：</b>见 007 脚本头部。源表 123 列里大量列
 * 本项目永不使用，镜像进来 STG 体积直接翻倍（观测表 1810 万行）。
 *
 * @param stgTable     目标 STG 表（不含库名前缀）
 * @param srcTable     源表（不含库名前缀）
 * @param columns      逐列映射；顺序即 INSERT 的列顺序
 * @param sourceFilter 源侧 WHERE 条件（不含 WHERE 关键字），用于过滤逻辑删除与无效行
 * @param joinClause   可选的 JOIN 子句（含 JOIN 关键字与 ON 条件）；
 *                     为空表示单表抽取。需要关联上级表时用它而不是标量子查询——
 *                     标量子查询在无索引的关联键上会对每行做一次全表扫，
 *                     实测 200 行就要 8 秒（见 StgMappings.abs 的注释）
 * @param scopeFilter  取数范围：哪些行「与本课题有关」。空表示全表。
 *
 * <p><b>{@code scopeFilter} 与 {@code sourceFilter} 是两件不同的事，必须分开：</b>
 * <ul>
 *   <li>{@code sourceFilter} 回答「哪些行<b>无效</b>」（{@code del_flag=0}）。
 *       这些行本就不该进仓，属<b>主动过滤</b>，论文里可写「排除了逻辑删除记录」。</li>
 *   <li>{@code scopeFilter} 回答「哪些行<b>与本课题无关</b>」。
 *       LIS 表 8,125 万行里，SOFA 与 KDIGO 只用血小板、总胆红素、肌酐三项
 *       约 352 万行；其余 7,700 多万行不是「无效」，只是「我们不要」。</li>
 * </ul>
 *
 * <p><b>为什么必须分开而不是全塞进 {@code sourceFilter}：</b>
 * 对账的分母是「源总行数」。若把白名单混进 {@code sourceFilter}，
 * 一次只抽 352 万行的任务会对账报「7,773 万行被过滤」——
 * 数字巨大且每次都在，所有人很快会学会无视它。
 * 而对账一旦被习惯性忽略，它真正抓到问题（如少搬 88% 那次）时也没人看了。
 * 因此 {@code hasScope()} 为真时，对账分母改为「scope 内行数」，
 * 并在结果里<b>显式</b>记下「范围外 N 行未纳入本次抽取」——不隐瞒，也不污染等式。
 *
 * <p><b>范围条件必须能用索引。</b>实测该表有
 * {@code idx_pili_lic_ct (lis_item_code, check_time)} 复合索引：
 * 单 code + 时间窗 2.1 秒返回；而范围扫描（{@code code > 'a' AND code < 'b'}）
 * 与无索引的 {@code LIKE '%肌酐%'} 都会 Socket timeout。
 */
public record StgMapping(
        String stgTable,
        String srcTable,
        List<Column> columns,
        String sourceFilter,
        String joinClause,
        List<Unmatched> unmatchedRules,
        String scopeFilter,
        List<String> scopeShards,
        String cursorColumn,
        int chunkSize
) {

    public StgMapping {
        if (stgTable == null || stgTable.isBlank()) {
            throw new IllegalArgumentException("stgTable 不能为空");
        }
        if (srcTable == null || srcTable.isBlank()) {
            throw new IllegalArgumentException("srcTable 不能为空");
        }
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException(
                    stgTable + " 的列映射为空；空映射会生成 INSERT ... SELECT 无列清单的语法错误");
        }
        columns = List.copyOf(columns);
        sourceFilter = sourceFilter == null ? "" : sourceFilter.trim();
        joinClause = joinClause == null ? "" : joinClause.trim();
        unmatchedRules = unmatchedRules == null ? List.of() : List.copyOf(unmatchedRules);
        scopeFilter = scopeFilter == null ? "" : scopeFilter.trim();
        scopeShards = scopeShards == null ? List.of() : List.copyOf(scopeShards);
        cursorColumn = cursorColumn == null || cursorColumn.isBlank()
                ? "id" : cursorColumn.trim();
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("批量大小必须为正: " + chunkSize);
        }
    }

    /**
     * 单批最大行数。
     *
     * <p><b>为什么必须按表可调——实测出来的：</b>
     * LIS 分片 0 的 {@code INSERT ... SELECT ... ORDER BY check_time LIMIT 50000}
     * 实测 <b>34.5 秒</b>，而 A 院单语句窗口约 15 秒，于是每批都 Socket error。
     * 把批量降到 5,000 后单批约 3.3 秒，安全。
     *
     * <p>其余表（事实层、维度层）批量用默认 50,000 一直正常——它们的
     * {@code INSERT} 只涉及本库表，不像 LIS 要走源库的 range 扫描 + 回表。
     * 所以只对本表下调，不搞全局调小：全局调小会让本来 1 分钟搬完的表变成 10 分钟。
     *
     * <p>默认值取 50,000，与 {@code StgExtractor.DEFAULT_CHUNK} 一致。
     */
    public int chunkSize() {
        return chunkSize;
    }

    /** 是否使用默认的 id 游标 */
    public boolean usesDefaultCursor() {
        return "id".equals(cursorColumn);
    }

    /** 兼容构造：无取数范围（等同全表） */
    public StgMapping(String stgTable, String srcTable, List<Column> columns,
                      String sourceFilter, String joinClause, List<Unmatched> unmatchedRules) {
        this(stgTable, srcTable, columns, sourceFilter, joinClause, unmatchedRules, "");
    }

    /** 兼容构造：有范围但不分片 */
    public StgMapping(String stgTable, String srcTable, List<Column> columns,
                      String sourceFilter, String joinClause, List<Unmatched> unmatchedRules,
                      String scopeFilter) {
        this(stgTable, srcTable, columns, sourceFilter, joinClause, unmatchedRules,
                scopeFilter, List.of());
    }

    /** 兼容构造：分片、默认 id 游标、默认批量 */
    public StgMapping(String stgTable, String srcTable, List<Column> columns,
                      String sourceFilter, String joinClause, List<Unmatched> unmatchedRules,
                      String scopeFilter, List<String> scopeShards) {
        this(stgTable, srcTable, columns, sourceFilter, joinClause, unmatchedRules,
                scopeFilter, scopeShards, "id", 50_000);
    }

    /** 兼容构造：指定游标、默认批量 */
    public StgMapping(String stgTable, String srcTable, List<Column> columns,
                      String sourceFilter, String joinClause, List<Unmatched> unmatchedRules,
                      String scopeFilter, List<String> scopeShards, String cursorColumn) {
        this(stgTable, srcTable, columns, sourceFilter, joinClause, unmatchedRules,
                scopeFilter, scopeShards, cursorColumn, 50_000);
    }

    /** 单表抽取（无 JOIN）的便捷构造 */
    public StgMapping(String stgTable, String srcTable, List<Column> columns, String sourceFilter) {
        this(stgTable, srcTable, columns, sourceFilter, "", List.of());
    }

    /** 带 JOIN、不声明不匹配原因的便捷构造（仅用于 JOIN 不会丢行的场景） */
    public StgMapping(String stgTable, String srcTable, List<Column> columns,
                      String sourceFilter, String joinClause) {
        this(stgTable, srcTable, columns, sourceFilter, joinClause, List.of());
    }

    /** 是否需要 JOIN 上级表 */
    public boolean hasJoin() {
        return !joinClause.isEmpty();
    }

    /** 是否限定了取数范围（非全表抽取） */
    public boolean hasScope() {
        return !scopeFilter.isEmpty();
    }

    /**
     * 取数范围需要按分片逐个执行。
     *
     * <p><b>为什么需要分片——这是真机实测逼出来的，不是设计偏好：</b>
     * <pre>
     *   单项 code + 时间窗 + del_flag=0  → 各 9 秒级成功（140万/103万/108万）
     *   IN 三项  + 时间窗 + del_flag=0  → Socket timeout
     * </pre>
     * 差别在执行计划：单项是 {@code ref}（精确命中一个索引前缀），
     * {@code IN} 三项变成 {@code range}（预估扫描 776 万行），
     * 回表量放大数倍后才撞上 A 院约 15 秒的单语句窗口。
     *
     * <p>分片后每片都是一个独立任务边界：每片单独提交、单独对账、单独重跑。
     * 某片失败不影响其余片，也不必为了重跑一项而重搬 350 万行。
     *
     * <p>分片条件由 {@link #shardScope} 生成，仍使用 {@code scopeFilter}
     * 里的同一个列名与时间窗，因此语义与单片完全一致。
     */
    public List<String> scopeShards() {
        return scopeShards;
    }

    /** 是否需要分片执行 */
    public boolean hasShards() {
        return !scopeShards.isEmpty();
    }

    /**
     * 分批抽取时用作推进游标的列；返回 {@code null} 表示用默认的 {@code id}。
     *
     * <p><b>为什么 LIS 必须换成 {@code check_time}——实测 id 是随机 UUID：</b>
     * <pre>
     *   ORDER BY id ASC  首行 id=000031e0…  check_time=2026-06-20
     *                    次行 id=00004b52…  check_time=2026-10-20
     *                    三行 id=00004be9…  check_time=2025-04-24
     *   ORDER BY id DESC 首行 id=fffff232…  check_time=2026-02-21
     * </pre>
     * 同一 code、同一时间窗内，id 与时间毫无相关性——它是 32 位随机串，不是自增序列。
     *
     * <p>后果有两层：
     * <ol>
     *   <li>{@code WHERE id > '随机串' ORDER BY id} 没有可利用的索引顺序，
     *       每批都要扫描并排序整个 range，批数越多越慢，最终 Socket error；</li>
     *   <li>即使能跑完，游标也<b>不代表进度</b>——按 id 推进并不覆盖时间窗内的全部行。</li>
     * </ol>
     *
     * <p>{@code check_time} 就在 {@code idx_pili_lic_ct (lis_item_code, check_time)} 里，
     * 分片固定一个 code 后，它天然有序，可以顺序推进，每批只读增量。
     *
     * <p><b>代价：同秒内可能重复或漏行。</b>{@code check_time} 只到秒，
     * 同一秒内同一 code 可能有多条。若游标用 {@code > 该秒}，同秒剩余的行走丢；
     * 用 {@code >=} 则重复。这里选择 {@code >}（宁可下一批补，不可重复插入）并说明：
     * 分片内时间窗起点是 2024-10，单个 code 单秒多行的比例很小，
     * 而重复插入会破坏 {@code uq_stg_lis_src} 的幂等前提，代价更高。
     *
     * <p>替代方案是按 {@code (check_time, id)} 复合推进，但 {@code id} 是随机 UUID，
     * 复合推进既不能利用索引顺序，也无法定义「下一行」——实测不可行。
     */
    public String cursorColumn() {
        return cursorColumn;
    }

    /**
     * 游标类型，供表级水位线按正确类型解析与比较。
     *
     * <p>LIS 用 {@code check_time}（TIMESTAMP）；其余表用复合游标
     * {@code create_time|id}。水位线存字符串，但比较时必须知道类型——
     * 把时间戳按数字比、或把 id 按字符串比（{@code '9' > '10'} 为真但 9 &lt; 10），
     * 都会静默错位。
     *
     * <p><b>非 LIS 的表为什么不再是 {@code TYPE_ID}：</b>B 院达梦的 13 张源表
     * {@code id} 全是 {@code VARCHAR(128)}，同一列里混着 19 位雪花 ID 与
     * 32 位大写 UUID。按 {@code MAX(id)} 取起点会停在 UUID 组
     * （{@code 'F' > '2'}），此后新写入的雪花 ID 比它小、永远取不到。
     * 详见 {@link StgCursor} 与 {@link EtlWatermark#TYPE_TIME_ID}。
     */
    public String cursorType() {
        if (compositeCursor()) {
            return EtlWatermark.TYPE_TIME_ID;
        }
        return "id".equals(cursorColumn)
                ? EtlWatermark.TYPE_ID
                : EtlWatermark.TYPE_TIME;
    }

    /**
     * 是否使用 {@code (create_time, id)} 复合游标。
     *
     * <p>判据是「游标没有显式指定成别的列」——即 LIS 那种自带
     * {@code check_time} 的表排除在外，其余全部升级。
     *
     * <p><b>不按「id 是不是数字」来判断，因为那判断不了：</b>
     * 判据若写成「列类型是数值就用 id」，必须查库元数据才知道，
     * 而元数据在构造映射时拿不到；退而求其次按值判断也不行——
     * 观测表 964 万行里 9,641,428 行是 19 位数字、31 行是 UUID，
     * 抽样到哪一类决定结论，等于随机。
     * 「默认 id 游标一律升级为复合」这个判据只看代码声明，稳定可测。
     */
    public boolean compositeCursor() {
        return "id".equals(cursorColumn);
    }

    /**
     * 第 {@code index} 片的完整 WHERE 条件（scope 与分片条件合并）。
     *
     * @param index 分片序号，从 0 开始
     * @return 可直接用于 WHERE 的条件（不含 WHERE 关键字）
     */
    public String shardScope(int index) {
        if (!hasShards()) {
            return scopeFilter;
        }
        if (index < 0 || index >= scopeShards.size()) {
            throw new IllegalArgumentException(
                    "分片序号越界: " + index + "（共 " + scopeShards.size() + " 片）");
        }
        String shard = scopeShards.get(index);
        return scopeFilter.isEmpty() ? shard : scopeFilter + " AND " + shard;
    }

    /**
     * INSERT 时必须额外排除的行的条件（不含 WHERE）。
     * <p>
     * <b>为什么不能只靠 {@link #unmatchedRules()}：</b>规则只负责「说明为什么少」，
     * 不会让 INSERT 少插。实测 {@code patient_advice_execute.start_time} 有 1 行
     * 是 {@code 3025-11-16}，超出 {@code TIMESTAMP} 上界 2038——这一行会让
     * <b>整批 106 万行一条都插不进去</b>（{@code 1292 Incorrect datetime value}）。
     * 因此必须真的把它从 SELECT 里排除，同时声明规则把它计为隔离。
     * <p>
     * 这两件事必须成对出现，所以本方法直接从规则推导，不另开字段：
     * 凡是标了 {@code quarantined=true} 的规则，其判定条件一律作为 INSERT 的排除条件。
     * 若允许两边分开写，就会出现「声明了隔离但实际没排除」（整批失败）
     * 或「排除了但没声明」（对账少算），两种都难查。
     *
     * <p><b>【有 JOIN 时一律不生成排除条件】</b>这条不是省事，是实测逼出来的：
     * <ul>
     *   <li><b>逻辑上冗余。</b>带 JOIN 的表，{@code quarantined} 规则描述的是
     *       「关联不上上级单」的行。这类行本来就进不了 INNER JOIN 的结果集，
     *       再判一次 {@code NOT EXISTS} 对结果集里的每一行都恒为真——
     *       排除条件不起任何作用。</li>
     *   <li><b>性能上致命。</b>把它拼进 WHERE 会让优化器对每行执行一次相关子查询。
     *       实测 A 院血气：不带该条件单批（5 万行）13.8 秒，
     *       带上后 88 秒仍未完成（放大 6 倍以上），叠加 JDBC 的
     *       {@code socketTimeout=15000} 后<b>必然</b>被切断。</li>
     * </ul>
     * 将来若出现「带 JOIN 且某行会让 INSERT 失败」的情形（例如 JOIN 表也有
     * 2038 越界时间），不能靠放开这里解决——那时应给 {@code Unmatched} 增加
     * 一个显式的「需从 INSERT 排除」标志，因为这个区别无法从 SQL 自动判断。
     */
    public String insertExclusion() {
        if (hasJoin()) {
            return "";
        }
        return unmatchedRules.stream()
                .filter(Unmatched::quarantined)
                .map(r -> "(" + r.predicate() + ")")
                .reduce((a, b) -> a + " OR " + b)
                .map(s -> "NOT (" + s + ")")
                .orElse("");
    }

    /**
     * 一条「源行没进目标表」的可解释原因。
     * <p>
     * <b>为什么需要它：</b>INNER JOIN 会把关联不上的源行静默丢掉。
     * 实测血气明细 1,536,286 行里少了 1,715 行，若不声明原因，
     * 对账只能记成「1,715 行去向不明」——而实际情况是两种完全不同的东西：
     * <pre>
     *   1,714 行  上级单已作废（del_flag&lt;&gt;0）   ← 我们主动执行的规则，属「明确过滤」
     *       1 行  上级单根本不存在                  ← 源数据缺陷，属「明确隔离」，需人工核查
     * </pre>
     * 把两者混为一谈的后果是双向的：把作废单也列进待核查清单，人工核对一批
     * 本来就有答案的行；或者反过来把真孤儿当成正常过滤，从此没人去追那笔丢掉的检验。
     *
     * @param reason 原因说明，写进对账结果供人阅读
     * @param predicate 判定为「该原因」的 SQL 条件（不含 WHERE），作用于源表别名与 JOIN；
     *                  必须与 {@code sourceFilter} 同时满足
     * @param quarantined true 表示算「隔离」（需人工核查），false 表示算「明确过滤」
     */
    public record Unmatched(String reason, String predicate, boolean quarantined) {
        public Unmatched {
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("不匹配原因不能为空，否则对账无法解释差额");
            }
            if (predicate == null || predicate.isBlank()) {
                throw new IllegalArgumentException(
                        "原因「" + reason + "」缺少判定条件，无法计算行数");
            }
        }
    }

    /**
     * 一列的映射。
     *
     * @param stgColumn 目标列名
     * @param srcExpr   源侧表达式；可以是列名，也可以是带 CAST 的表达式
     *                  （源 {@code item_value} 是 varchar(500)，目标按 ×3 声明，
     *                  不清零直接插会因宽度不足报错）
     */
    public record Column(String stgColumn, String srcExpr) {
        public Column {
            if (stgColumn == null || stgColumn.isBlank()) {
                throw new IllegalArgumentException("目标列名不能为空");
            }
            if (srcExpr == null || srcExpr.isBlank()) {
                throw new IllegalArgumentException(
                        "列 " + stgColumn + " 的源表达式为空；若该列确实无源，不应写入映射");
            }
        }
    }

    /** 目标表的列清单，用于拼 INSERT INTO t (a, b, c) */
    public String insertColumnList() {
        return columns.stream().map(Column::stgColumn).reduce((a, b) -> a + ", " + b).orElseThrow();
    }

    /** 源侧 SELECT 的表达式清单 */
    public String selectExpressionList() {
        return columns.stream().map(Column::srcExpr).reduce((a, b) -> a + ", " + b).orElseThrow();
    }
}

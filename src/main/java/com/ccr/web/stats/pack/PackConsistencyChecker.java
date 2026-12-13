package com.ccr.web.stats.pack;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.ManifestService;
import com.ccr.web.QueryDialect;
import com.ccr.web.ResearchQueryService;
import com.ccr.web.VariableService;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.stats.Table1Service;
import com.ccr.web.stats.export.ChartExportService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一致性校验器：PRD §6 的全部规则在这里落地。
 *
 * <p><b>为什么独立成一个类：</b>判定是 PRD 的核心，必须能<b>脱离库、渲染、
 * 落盘、审计</b>单测——构造一个 {@link PackMeasures} 即可断言 PASS / FAIL / UNKNOWN。
 * 塞进编排层会让测试必须凑齐四套依赖，而其中三套与判定无关；
 * 测试难写的直接后果是只测 happy path，而本特性的价值恰在「不 happy 的那几条」。
 * 本类只做判定，<b>不渲染、不写文件、不落审计</b>。
 *
 * <p><b>两条取数入口的差别：</b>
 * <ul>
 *   <li>{@link #precheck} —— 同步预检，用户点了按钮就在等。Table 1 的分母走
 *       {@link Table1Service#total}（一次 {@code COUNT}，实测 68–153 ms），
 *       不是 {@code build()}（它会把最多 5 万行读进内存算 SMD 与 p 值）。
 *       <b>预检结果绝不复用于生成</b>：预检与生成之间隔着用户读差异表、
 *       改分组、犹豫的几分钟，期间可能有人重建数据集或补数据。
 *       「N 个数字算两次都对但两次不同」是本包唯一不能接受的事。</li>
 *   <li>{@link #fetch} —— 任务内一次全量取数，产出唯一的 {@link PackSnapshot}。
 *       后续 {@code fingerprintOf} 与 {@code check} 都只读它，<b>零额外查询</b>；
 *       构建阶段更是编译期拿不到取数能力（{@code PackBuilder} 不注入取数服务）。</li>
 * </ul>
 *
 * <p><b>{@code P-001} 是本类唯一承认的平台缺陷：</b>Table 1 与数据集宽表的取数
 * 条件缺少「入科时间非空」，而纳排漏斗与三张图都有。当前实测四处数字恰好相等，
 * 纯粹因为这批数据里没有缺入科时间的停留；一旦出现一条，A 组就比 B 组多 1。
 * 本类<b>发现并拒绝</b>，不悄悄统一——悄悄统一意味着用户手里的旧稿件与新包
 * 数字不一致，而没人知道为什么（PRD §6.1）。
 */
@Service
public class PackConsistencyChecker {

    private static final Logger log = LoggerFactory.getLogger(PackConsistencyChecker.class);

    /** 指纹输入的字段分隔符。用 {@code \u0001}（标题开始控制字符），避免与任何列值撞 */
    private static final String FINGERPRINT_SEP = "\u0001";

    /**
     * 取不到的值在指纹输入里的占位。
     * <b>不能写空串</b>：空串与「真的空文本」在串接后不可区分，
     * 而「证据缺失」与「证据是空值」是两件事（前者要判 UNKNOWN）。
     */
    private static final String FINGERPRINT_NULL = "\u0000MISSING";

    /**
     * 字典全量的「实测总项数」，<b>只作报告用，不作判定条件</b>。
     *
     * <p>PRD §6.5.1 给的实测值是 10,672（{@code drug=8745 / io=1725 /
     * observe=175 / abs=15 / lab=12}）。若把它写成「不等于 10,672 就拒绝出包」，
     * 字典合法更新后功能就永久焊死了——而字典的价值恰在「当时生效的那一版」
     * （{@code dictionary_version} 正是为这件事存在的）。
     * 故本常量只出现在报告文案与真库守卫测试里。
     */
    public static final long DICTIONARY_TOTAL_MEASURED = 10672L;

    private final DataSourceRegistry registry;
    private final String db;
    private final Table1Service table1;
    private final ChartExportService charts;
    private final VariableService variables;
    private final ManifestService manifests;
    private final ResearchQueryService queries;
    /** 课题表在 core schema（与 {@code ProjectService} 同一个库），不是 research schema */
    private final String coreDb;

    public PackConsistencyChecker(DataSourceRegistry registry, DataSourceProperties props,
                                  Table1Service table1, ChartExportService charts,
                                  VariableService variables, ManifestService manifests,
                                  ResearchQueryService queries) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getResearch();
        this.coreDb = props.getResearch().getSchemas().getCore();
        this.table1 = table1;
        this.charts = charts;
        this.variables = variables;
        this.manifests = manifests;
        this.queries = queries;
    }

    // ================================================================
    // 入口一：同步预检（≤5 s 预算）
    // ================================================================

    /**
     * 同步预检。**独立取数，结果绝不复用于生成**。
     *
     * <p>数据集不存在 / 未 ready / 无 manifest 时抛 {@link PackRefused}——
     * 那三种情形连「校验什么」都无从谈起，不该伪装成一份「校验未通过」的报告。
     */
    public PrecheckResult precheck(PackSpec spec) {
        return precheck(spec, null);
    }

    /**
     * 带「出包发起时所在的课题」的预检。
     *
     * <p><b>为什么需要这一项（产品已定：出表/出图用课题快照、出包强制数据集，两者并存）：</b>
     * 并存的前提是两侧口径一致。课题快照与数据集条件若已分叉——最典型的是
     * 「用户在队列页重新筛了一次并绑回课题，却没重建数据集」——那么包里的
     * 分母来自旧数据集，而用户以为自己在看新队列。这个偏差不会被
     * {@code where.frozen} 发现：那一项比的是「本次提交的条件 vs manifest 记录的条件」，
     * 两边都不是课题快照，全都一致却都过期。
     *
     * <p>课题不存在 / 课题表未建时<b>不做判定</b>（返回原结果）：
     * 出包的合法性由数据集与 manifest 决定，课题只是发起入口，
     * 一个已被删除的课题不该让出包失败——那会让人以为数据有问题。
     */
    public PrecheckResult precheck(PackSpec spec, String projectCode) {
        DatasetMeta meta = requireDataset(spec.datasetCode());
        Map<String, Object> manifest = manifests.load(spec.datasetCode());
        requireManifest(manifest);

        CohortFilter filter = spec.filter();
        String batch = meta.snapshotBatch();
        CohortFilterSql.Compiled compiled = compile(filter, batch);

        long table1Total = countTable1(filter, batch);
        Map<String, Object> funnel = queries.funnel(filter, batch);
        ChartExportService.Built los = charts.build("los", filter, batch);
        ChartExportService.Built outcome = charts.build("outcome", filter, batch);
        ChartExportService.Built score = charts.build("score", filter, batch);

        List<Map<String, Object>> dictRows = variables.listRowsUncapped();
        Map<String, Long> dictCounts = variables.moduleCountsUncapped();

        PackMeasures m = PackMeasures.fromLite(meta, manifest, table1Total, funnel,
                los, outcome, score, dictRows, dictCounts);
        WhereCheck where = WhereCheck.compare(filter, compiled,
                str(manifest.get("cohortWhereSql")), str(manifest.get("cohortParams")));

        List<ConsistencyItem> items = evaluate(m, dictRows);
        items.add(whereItem(where));
        ConsistencyItem scope = projectScopeItem(projectCode, meta);
        if (scope != null) {
            items.add(scope);
        }
        ConsistencyItem size = projectSizeItem(projectCode);
        if (size != null) {
            items.add(size);
        }
        return PrecheckResult.of(items, denominators(m), dictCounts, where);
    }

    // ================================================================
    // 入口二：任务内一次全量取数
    // ================================================================

    /**
     * 任务内一次全量取数，产出唯一的 {@link PackSnapshot}。
     *
     * <p>Table 1 走 {@code build()}（它要的是真正的表体，不是分母），其余与预检同源。
     * 字典走 {@link VariableService#listRowsUncapped()} +
     * {@link VariableService#moduleCountsUncapped()}——<b>绝不复用
     * {@code list()} 的 {@code items}</b>，那条路径会丢 79%（{@code drug=8745 → 1,000}，
     * PRD §6.5.1 正在发生的缺陷）。
     *
     * <p>内容哈希在这里重算（预检不重算）：checking 阶段本来就要读宽表，
     * 且此时算出的值会被 {@link #check} 用。重算的成本是「整张宽表全列一次扫描」，
     * 实测 6,623 行可接受——比「包声称宽表未变但没人验过」便宜得多。
     */
    public PackSnapshot fetch(PackSpec spec) {
        DatasetMeta meta = requireDataset(spec.datasetCode());
        Map<String, Object> manifest = manifests.load(spec.datasetCode());
        requireManifest(manifest);

        CohortFilter filter = spec.filter();
        String batch = meta.snapshotBatch();
        CohortFilterSql.Compiled compiled = compile(filter, batch);

        Map<String, Object> t1 = table1.build(filter, spec.groupKey(), batch);
        Map<String, Object> funnel = queries.funnel(filter, batch);
        ChartExportService.Built los = charts.build("los", filter, batch);
        ChartExportService.Built outcome = charts.build("outcome", filter, batch);
        ChartExportService.Built score = charts.build("score", filter, batch);
        List<Map<String, Object>> dictRows = variables.listRowsUncapped();
        Map<String, Long> dictCounts = variables.moduleCountsUncapped();

        return new PackSnapshot(spec.datasetCode(), meta.tableName(), manifest, filter,
                t1, funnel, los, outcome, score, dictRows, dictCounts,
                meta.rowCount(), meta.columnCount(),
                compiled.whereClause(), compiled.params(),
                null, null, null,
                // 【db_engine 只在这里读一次】
                // 本类是唯一允许碰库的层；构建器拿到的是已取好的值。
                // 若改到构建器里读，就把「不得中途取数」从编译期保证降级成注释约定
                DbEngine.read(registry.getResearch()));
    }

    // ================================================================
    // 入口三：指纹
    // ================================================================

    /**
     * 计算指纹（{@code compute_fingerprint}）。
     *
     * <p><b>输入串接顺序固定，就在这里，不得在别处再造一份：</b>
     * <pre>
     * whereClause ␁ paramsJson ␁ algorithmVersions ␁ dictionaryVersion ␁ appVersion
     * ␁ baseAvailable ␁ cohort ␁ t1.total ␁ t1.rows ␁ los.total ␁ los.counted
     * ␁ outcome.total ␁ outcome.settled ␁ score.cohortTotal ␁ score.cohortScored
     * ␁ score.n
     * </pre>
     *
     * <p><b>不含 {@code git_commit}：</b>它结构性恒为 null（pom 未接入
     * git-commit-id）。纳入一个恒空字段会让指纹看起来「覆盖了代码版本」，
     * 而它什么都没覆盖——那比不纳入更危险，因为它制造虚假的确定性。
     *
     * <p><b>不含任何产物字节：</b>指纹回答「算的是不是同一件事」，
     * 不回答「产出的字节是否相同」。后者对应「文件被改过要重发」，
     * 前者对应「数据变了要重写论文数字」——两种问题、两种处置，
     * 混进一个值里就再也分不开（架构判断 5）。
     */
    public String fingerprintOf(PackSnapshot s) {
        // 指纹必须与 check 用同一份数字。若两次分别构造 PackMeasures，
        // 一次读到 6,623、一次读到 6,624，「指纹对应的那批数」就无从说起。
        // 故这里复用同一个构造入口，并把内容哈希沿用快照侧的结果
        PackMeasures m = PackMeasures.fromSnapshot(s);
        StringBuilder sb = new StringBuilder();
        append(sb, s.whereClause());
        append(sb, ManifestService.paramsJson(s.params()));
        append(sb, str(s.manifest().get("algorithmVersions")));
        append(sb, str(s.manifest().get("dictionaryVersion")));
        append(sb, str(s.manifest().get("appVersion")));
        append(sb, m.baseAvailable);
        append(sb, m.funnelFinal);
        append(sb, m.table1Total);
        append(sb, table1RowCount(s));
        append(sb, m.losTotal);
        append(sb, m.losCounted);
        append(sb, m.outcomeTotal);
        append(sb, m.outcomeSettled);
        append(sb, m.scoreCohortTotal);
        append(sb, m.scoreScored);
        append(sb, m.scoreN);
        return ManifestService.sha256(sb.toString());
    }

    /**
     * 表 1 的行数（{@code table1.rows}）。
     *
     * <p>与 {@code table1.total} 分开纳入指纹：{@code total} 是「这批人有多少」，
     * {@code rows} 是「出了几行变量」。新增或删掉一个 {@code Table1Variables} 条目
     * 会让 {@code rows} 变而 {@code total} 不变——那是「这张表的样子变了」，
     * 两份包的数字不能混用。
     */
    private static long table1RowCount(PackSnapshot s) {
        Object rows = s.table1() == null ? null : s.table1().get("rows");
        return rows instanceof List<?> l ? l.size() : 0L;
    }

    private static void append(StringBuilder sb, Object v) {
        sb.append(v == null ? FINGERPRINT_NULL : String.valueOf(v)).append(FINGERPRINT_SEP);
    }

    // ================================================================
    // 入口四：判定
    // ================================================================

    /**
     * 判定（任务内）。**零额外取数**：只读传入的快照。
     *
     * <p>内容哈希的重算在这里触发——它读的是<b>同一个库连接语义下的宽表</b>，
     * 而快照里的 manifest 是构建时的记录。这两者的比对正是本项的全部内容。
     */
    public List<ConsistencyItem> check(PackSnapshot s) {
        Map<String, Object> manifest = s.manifest();
        HashResult hr = recomputeContentHash(manifest, s.tableName());

        // 【哈希必须先写回快照，再判定】判定只从快照读，不自己重算——
        // 否则「写进 consistency-check.csv 的哈希」与「判定用的哈希」会变成
        // 两次不同查询的结果，而两次之间宽表可能刚被重写。
        // withContentHash 只换这两个字段，其余字段引用不变（同一对象引用纪律）
        PackSnapshot sc = s.withContentHash(hr.hash(), hr.why());
        PackMeasures m = PackMeasures.fromSnapshot(sc);
        List<ConsistencyItem> items = evaluate(m, sc.dictionaryRows());
        // 【空条件判据来自快照自己的 filter】不从 manifest 的字符串反推：
        // manifest 里「编译失败」与「真的没条件」落成同一个字面量，字符串层面不可区分
        WhereCheck wc = WhereCheck.compare(sc.filter(),
                new CohortFilterSql.Compiled(sc.whereClause(), sc.params()),
                str(manifest.get("cohortWhereSql")), str(manifest.get("cohortParams")));
        items.add(whereItem(wc));
        return items;
    }

    /**
     * 附加图件的三项一致性记录（P4）。**纯函数、零取数、可离线调用**。
     *
     * <p>由 {@link PackBuilder} 在写 {@code consistency-check.csv} 之前并入本次校验项，
     * 于是「附加图的口径」与包内其余数字来自同一个 {@link PackSnapshot}：
     * <ol>
     *   <li><b>口径三件套齐全</b>：分母/进图/排除非负且 {@code 分母 = 进图 + 排除}；</li>
     *   <li><b>filter 同源</b>：从<b>将写进包的 CSV 正文</b>里读回筛选回显，与
     *       {@code snapshot.filter().describe()} 逐字比对。规格里的 filterSummary 只是
     *       用户意图说明，<b>绝不作为本次生效条件</b>，也绝不重新解析条件原文；</li>
     *   <li><b>进清单与指纹</b>：四件路径唯一且由构建器以 {@code verified=true} 产出，
     *       故按 {@link PackFile#verifiedTotalWith(int)} 进 SHA256SUMS 与 pack_fingerprint；
     *       件数不符时构建器直接抛，不产出「校验通过但少了图」的包。</li>
     * </ol>
     *
     * <p>没有附加图时返回空列表——默认包的 {@code consistency-check.csv} 逐字节不变。
     */
    public static List<ConsistencyItem> checkExtraFigures(PackSpec spec, PackSnapshot snapshot) {
        List<ConsistencyItem> out = new ArrayList<>();
        if (spec == null || spec.extraFigureSpecs().isEmpty()) {
            return out;
        }
        PackExtraFigures.Metrics m = PackExtraFigures.metrics(snapshot);
        String expectedEcho = PackExtraFigures.filterEcho(snapshot);
        for (PackSpec.ExtraFigureSpec f : spec.extraFigureSpecs()) {
            String prefix = "extra." + f.key();

            // (a) 分母 = 进图 + 排除；不满足时是分母类不一致，必须阻断
            boolean tripleOk = m.coherent();
            out.add(new ConsistencyItem(
                    prefix + ".scope", "附加图「" + f.key() + "」口径三件套", "-",
                    "分母（可用基数）", m.denominator(), "同一 PackSnapshot.funnel.baseAvailable",
                    "进图 + 排除", m.included() + m.excluded(),
                    "同一 PackSnapshot.funnel.finalCount + (分母 − 进图)",
                    tripleOk ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL,
                    tripleOk ? null : m.denominator() - m.included() - m.excluded(),
                    tripleOk
                            ? "分母 " + m.denominator() + " = 进图 " + m.included()
                                + " + 排除 " + m.excluded() + "，三项均已写入图的 CSV 首部与图内口径条。"
                            : "附加图口径不自洽：分母不等于进图 + 排除。"
                                + "这张图的 n 无法自证，不得入包。",
                    ConsistencyItem.ItemClass.DENOMINATOR));

            // (b) 从真的 CSV 正文读回回显，确认它来自快照的同一个 filter 对象
            String actualEcho = echoFromCsv(
                    PackExtraFigures.csv(f, m, "offline-check"));
            boolean sameFilter = expectedEcho.equals(actualEcho);
            out.add(new ConsistencyItem(
                    prefix + ".filter", "附加图「" + f.key() + "」筛选条件同源", "-",
                    "包内条件（快照）", expectedEcho, "PackSnapshot.filter().describe()",
                    "CSV 回显", actualEcho, f.fileBase() + "-data.csv 首部 # 筛选回显",
                    sameFilter ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL,
                    null,
                    sameFilter
                            ? "附加图的筛选回显取自包内同一个条件对象，未重新解析条件原文；"
                                + "规格中的用户绘图条件摘要只作说明，不参与取数。"
                            : "附加图 CSV 的筛选回显与包内条件不一致——"
                                + "同一份包出现两套口径，不得入包。",
                    ConsistencyItem.ItemClass.EVIDENCE));

            // (c) 路径与清单归属。真实件数由 builder 按动态常量校验
            List<String> paths = PackExtraFigures.paths(f);
            boolean pathsOk = paths.size() == PackFile.EXTRA_FIGURE_FORMATS
                    && paths.stream().distinct().count() == paths.size();
            out.add(new ConsistencyItem(
                    prefix + ".manifest", "附加图「" + f.key() + "」四件入清单与指纹", "-",
                    "预期格式数", PackFile.EXTRA_FIGURE_FORMATS,
                    "PackFile.EXTRA_FIGURE_FORMATS（png/svg/pdf/csv）",
                    "实际路径数", paths.size(),
                    "figures/" + f.fileBase() + ".*",
                    pathsOk ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL,
                    null,
                    pathsOk
                            ? "四件均为被校验件，进 SHA256SUMS.txt 与 pack_fingerprint；"
                                + "件数由构建器按 PackFile.verifiedTotalWith("
                                + spec.extraFigureSpecs().size() + ") 校验。"
                            : "附加图路径不足或重名：重名会让 SHA256SUMS 只覆盖一行，"
                                + "形成「校验全过但少一张图」的包。",
                    ConsistencyItem.ItemClass.EVIDENCE));
        }
        return out;
    }

    /** 从 CSV 首部读回筛选回显；缺失时返回空串（与任何真实回显都不等，判 FAIL） */
    private static String echoFromCsv(String csv) {
        if (csv == null) {
            return "";
        }
        final String prefix = "# 筛选回显,";
        for (String line : csv.split("\n", -1)) {
            if (line.startsWith(prefix)) {
                return unquote(line.substring(prefix.length()).trim());
            }
        }
        return "";
    }

    private static String unquote(String v) {
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1).replace("\"\"", "\"");
        }
        return v;
    }

    /** 内容哈希重算的结果 */
    private record HashResult(String hash, String why) {
    }

    /**
     * 重算宽表内容哈希，<b>复用 {@code ManifestService.contentHash} 同一实现</b>
     * （PRD §6.9 硬约束）。另写一份的失败模式不是「算错」，而是<b>两份渐渐不同</b>：
     * 表现为每次出包都报「内容哈希不一致」，用户会以为数据被篡改。
     *
     * <p>取不到 {@code hashColumns} 或列名不可用时返回 {@code (null, 原因)}，
     * 由判定记 UNKNOWN——<b>允许 UNKNOWN，不允许假 PASS</b>。
     */
    private HashResult recomputeContentHash(Map<String, Object> manifest, String tableName) {
        String cols = str(manifest.get("hashColumns"));
        if (cols == null || cols.isBlank()) {
            return new HashResult(null, "manifest 未记录 hash_columns，无法复现构建时的列序");
        }
        if (tableName == null || tableName.isBlank()) {
            return new HashResult(null, "数据集未关联物化宽表，无对象可哈希");
        }
        List<String> columns = new ArrayList<>();
        for (String c : cols.split(",")) {
            String t = c.trim();
            if (!t.isEmpty()) {
                columns.add(t);
            }
        }
        if (columns.isEmpty()) {
            return new HashResult(null, "hash_columns 解析后为空列表");
        }
        try (Connection c = registry.getResearch().getConnection()) {
            return new HashResult(manifests.contentHash(c, tableName, columns), null);
        } catch (SQLException e) {
            log.warn("重算宽表 {} 内容哈希时读库失败", tableName, e);
            return new HashResult(null, "取连接失败：" + e.getMessage());
        }
    }

    /**
     * 冻结条件比对（独立入口）。
     *
     * <p>空条件的判据必须显式来自包侧 {@code filter}：manifest 里 {@code where == null}
     * （编译失败）与「真的没有条件」落成同一个字面量 {@code "(无附加条件)"}，
     * <b>字符串层面不可区分</b>。故本方法强制传 {@code filter}，不让调用方省这一步。
     */
    public WhereCheck whereMatchesManifest(CohortFilter filter, CohortFilterSql.Compiled compiled,
                                           Map<String, Object> manifest) {
        return WhereCheck.compare(filter, compiled,
                str(manifest.get("cohortWhereSql")), str(manifest.get("cohortParams")));
    }

    /**
     * 字典全量断言：逐模块「库里条目数 == 取到的行数」。
     *
     * <p><b>为什么必须挂在校验阶段而不是构建末尾：</b>构建时的「成功」可能正是
     * 静默截断后的成功——{@code list()} 返回了 Map、没抛异常、{@code groups} 非空，
     * 一路绿灯。只有把「库里查到多少」与「拿到多少」摆在一起比，才能发现丢了一整批。
     *
     * <p><b>为什么两侧是两次不同的查询：</b>用同一次查询的结果自比
     * （{@code items.size() == count}）它恒成立而毫无用处。这里 {@code rows}
     * 来自 {@code listRowsUncapped()}（一次全量 SELECT），{@code counts} 来自
     * {@code moduleCountsUncapped()}（一次 {@code GROUP BY}）。两条独立路径
     * 给出同一个数，才说明「全量」成立。
     */
    public List<ConsistencyItem> requireDictionaryFull(List<Map<String, Object>> rows,
                                                       Map<String, Long> counts) {
        List<ConsistencyItem> out = new ArrayList<>();
        Map<String, Long> actual = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String module = str(r.get("module"));
            actual.merge(module == null ? "?" : module, 1L, Long::sum);
        }
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            long expected = e.getValue() == null ? 0L : e.getValue();
            long got = actual.getOrDefault(e.getKey(), 0L);
            boolean ok = got == expected;
            out.add(new ConsistencyItem(
                    "dictionary." + e.getKey(),
                    "变量字典模块「" + e.getKey() + "」条目数", "-",
                    "库里条目数", expected,
                    "SELECT COUNT(*) FROM dim_item WHERE del_flag='0' GROUP BY source_module",
                    "取到的行数", got, "VariableService.listRowsUncapped()",
                    ok ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL,
                    // 差额符号：正数 = 「少了多少项」。与 relation() 同向（正数 = 差额量），
                    // 与 equal() 不同向（那里是有符号的 A−B，因为两侧地位对等）。
                    // 截断只会少不会多，写成负数会让读者以为多出 7,745 项
                    expected - got,
                    ok ? "全量一致：库里 " + fmt(expected) + " 项，取到 " + fmt(got) + " 项，"
                            + "没有一项被静默跳过。"
                        : "字典被静默截断：模块「" + e.getKey() + "」应有 " + fmt(expected)
                            + " 项，实际取到 " + fmt(got) + " 项。包内字典不完整，故不出包。"
                            + "不得生成一个缺项但看起来完整的 CSV。",
                    // 分母类：它比的是「这批数据有多少条」，
                    // 而条目缺失无法用任何标注补救——缺的项根本不在文件里，
                    // 接收方连「该有 8,745 项」都无从知道
                    ConsistencyItem.ItemClass.DENOMINATOR));
        }
        // 反向也要查：出现库内计不到的模块，说明两条查询的 WHERE 已不同
        for (Map.Entry<String, Long> e : actual.entrySet()) {
            if (!counts.containsKey(e.getKey())) {
                out.add(new ConsistencyItem(
                        "dictionary." + e.getKey(),
                        "变量字典模块「" + e.getKey() + "」条目数", "-",
                        "库里条目数", 0L, "GROUP BY source_module",
                        "取到的行数", e.getValue(), "VariableService.listRowsUncapped()",
                        ConsistencyItem.Verdict.FAIL, e.getValue(),
                        "模块「" + e.getKey() + "」在全量行里存在 " + fmt(e.getValue())
                                + " 条，但逐模块计数查不到它——两条查询的 WHERE 条件已经不同。",
                        ConsistencyItem.ItemClass.DENOMINATOR));
            }
        }
        return out;
    }

    // ================================================================
    // 判定核心
    // ================================================================

    /**
     * 按 PRD §6.2 / §6.4 / §6.6 逐项判定。
     *
     * <p>顺序是设计的一部分：<b>先阻断项、后允许不同项</b>。
     * 用户先看到「为什么不能出」，再看到「这些不等是正常的」。
     *
     * <p>包内可见（非 {@code private}）是为了单测直接构造 {@link PackMeasures}
     * 驱动它——不必假造 {@code PackSnapshot} 的三个 {@code Built}。
     */
    List<ConsistencyItem> evaluate(PackMeasures m, List<Map<String, Object>> dictRows) {
        List<ConsistencyItem> items = new ArrayList<>();

        // ---------------- 组内 A ----------------
        // 两者都声称「这批人有多少」，且都不含入科时间条件。
        // 不等说明数据集不是用这份筛选条件物化的，或构建后 dim_stay 变了
        items.add(equal("A", "table1.total", m.table1Total, "Table 1 取数行数",
                "/api/stats/table1?filter=…（build() 的 raw.size()）",
                "dataset.row_count", m.datasetRowCount,
                "research_dataset.row_count（构建时写入的真实值）",
                "组内 A：Table 1 与数据集行数",
                "两者都声称「这批人有多少」，且都不含入科时间条件。"
                        + "不等说明数据集不是用这份筛选条件物化的，或构建后 dim_stay 变了。"));

        // ---------------- 组内 B ----------------
        // 三张图各自独立实现取数、没有共用模板（T5.3b 实测已踩到：
        // 两张有 scope、一张忘了）。不逐一比对，同类问题必然复发
        items.add(equal("B", "funnel.finalCount", m.funnelFinal, "纳排漏斗最终纳入",
                "/api/cohort/funnel?filter=…",
                "los.cohortTotal", m.losCohortTotal,
                "ChartService.losDistribution().cohortTotal",
                "组内 B：漏斗与停留时长图的队列分母",
                "两个分母都带入科时间条件。三图独立实现取数，不比对则同类问题必然复发。"));
        items.add(equal("B", "funnel.finalCount", m.funnelFinal, "纳排漏斗最终纳入",
                "/api/cohort/funnel?filter=…",
                "outcome.cohortTotal", m.outcomeCohortTotal,
                "ChartService.outcomeMix().cohortTotal",
                "组内 B：漏斗与结局构成图的队列分母",
                "与上一项同源。三图逐一比对，不用「一张相等就推定另两张」。"));
        items.add(equal("B", "funnel.finalCount", m.funnelFinal, "纳排漏斗最终纳入",
                "/api/cohort/funnel?filter=…",
                "score.cohortTotal", m.scoreCohortTotal,
                "ChartService.scoreCompare().cohortTotal",
                "组内 B：漏斗与评分图的队列分母",
                "与上两项同源。"));

        // ---------------- 跨组 A 与 B ----------------
        // PRD §6.3 唯一定了取舍的地方：拒绝出包，绝不提供「忽略并继续生成」
        items.add(equal("AB", "table1.total", m.table1Total, "Table 1 取数行数",
                "/api/stats/table1?filter=…",
                "funnel.finalCount", m.funnelFinal, "纳排漏斗最终纳入",
                "跨组分母：Table 1（不含入科时间）与漏斗（含入科时间）",
                "单独看都对，放进同一个包里就是错的：Table 1 说「这批人有多少」，"
                        + "图表说「有入科时间的才画得出来」。当前实测两者相等，"
                        + "纯因此这批数据里没有缺入科时间的停留；一旦出现一条就会差 1。"
                        + "平台已知缺陷 P-001，需由系统管理员修复口径后重试。"));

        // ---------------- 基数组：实时与冻结 ----------------
        Long manifestBase = longOf(m.manifest.get("baseRowCount"));
        items.add(new ConsistencyItem(
                "base.funnel.vs.manifest", "基数组：漏斗实时基数与 manifest 冻结基数", "B",
                "funnel.baseAvailable", m.baseAvailable, "/api/cohort/funnel?filter=…",
                "manifest.baseRowCount", manifestBase, "research_dataset_manifest.base_row_count",
                // manifest 没记基线时判 UNKNOWN，不判 PASS：没有记录不等于一致
                manifestBase == null ? ConsistencyItem.Verdict.UNKNOWN
                        : (m.baseAvailable == manifestBase.longValue()
                            ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL),
                manifestBase == null ? null : m.baseAvailable - manifestBase,
                manifestBase == null
                        ? "manifest 未记录 base_row_count，无法证明构建读过的库与现在读的是同一批人。"
                        : (m.baseAvailable == manifestBase.longValue()
                            ? "出包时算出的可用停留数与构建宽表时算出的相等（"
                                + manifestBase + "），两者是同一批人。"
                            : "构建读过的库与现在读的库不是同一批人：差额 "
                                + (m.baseAvailable - manifestBase) + " 例。"),
                ConsistencyItem.ItemClass.DENOMINATOR));

        // ---------------- 漏斗自洽 ----------------
        items.add(funnelConsistency(m));

        // ---------------- 允许不同的数字（§6.4） ----------------
        // 每一项都必须写出差额原因；「只是不报错」是不够的
        items.add(relation("B", "los.total ≤ los.cohortTotal", "停留时长图分母 ≤ 队列分母",
                m.losCohortTotal, m.losTotal,
                "差额 = 缺入科时间、无法进入本图的停留数。差额 > 0 时包内图注必须写出这一层；"
                        + "差额 = 0 时不得写——凭空暗示有一批人被排除（实测已因此修过一处）。"));
        items.add(relation("B", "los.counted ≤ los.total", "停留时长图进图例数 ≤ 图分母",
                m.losTotal, m.losCounted,
                "counted = total − missing − nonPositive。实测空条件 6,623 / 6,515，"
                        + "差额 108 = 103（los_hours 为空，已入科未出科）+ 5（时长≤0）。"
                        + "「>90d」档（实测 118 例）是 counted 内部的一档，不是扣减项——"
                        + "当成扣减项会让差额算不平。"));
        items.add(relation("B", "outcome.settled ≤ outcome.total", "结局已结算例数 ≤ 图分母",
                m.outcomeTotal, m.outcomeSettled,
                "settled = total − unknown。unknown 单列而不并入存活或死亡——两种合并都是编造；"
                        + "死亡率的分母用 settled，含进 total 会系统性低估死亡率。"));
        items.add(relation("B", "score.cohortScored ≤ score.cohortTotal",
                "队列内已有评分例数 ≤ 队列分母", m.scoreCohortTotal, m.scoreScored,
                "差额 = 该队列内无 SOFA 评分者。"));
        items.add(relation("B", "score.n ≤ score.cohortScored", "可判读例数 ≤ 已有评分例数",
                m.scoreScored, m.scoreN,
                "实测「停留≥3天」为 3,849 / 3,849 / 94。94 远小于 3,849 是正常现象"
                        + "（SOFA 六项中缺项 ≤1 才可判读，齐全要求缺项 =0），"
                        + "但必须写出来，否则读者会拿 94 当分母。"));
        // 字典条目数与宽表列数：不等是预期的，但必须写明。
        // A 侧值取 m.dictRowCount（= 那批行的条数），不取 dictRows.size()——
        // 两处各算一次，某人只改一处就会出现「报告写 10,672、CSV 写 8,745」
        items.add(new ConsistencyItem(
                "dictionary.vs.columnCount", "变量字典条目数与宽表列数（不等属预期）", "-",
                "字典条目数", m.dictRowCount, "VariableService.listRowsUncapped()",
                "宽表列数", m.datasetColumnCount, "research_dataset.column_count",
                ConsistencyItem.Verdict.PASS, null,
                "字典是 dim_item 全量，宽表列由 MetricRegistry 派生，两者维度不同，"
                        + "此处不等属预期——写明是为了避免接收方以为字典与表不匹配。",
                // 证据类：比的是「维度不同」这件事，不是两个分母
                ConsistencyItem.ItemClass.EVIDENCE));

        // ---------------- 字典全量（PRD §6.5.1，硬阻断） ----------------
        items.addAll(requireDictionaryFull(dictRows, m.dictCounts));

        // ---------------- 宽表内容哈希（PRD §6.9） ----------------
        items.add(contentHashItem(m));

        return items;
    }

    /**
     * 漏斗自洽：{@code baseAvailable − Σ(steps.excluded) == finalCount}。
     *
     * <p><b>不能直接读 {@code consistent} 键的形态判 FAIL：</b>
     * {@code ResearchQueryService.funnel()} 的 catch 分支只写
     * {@code error / steps / baseAvailable=0 / finalCount=0}，<b>不写 {@code consistent}</b>。
     * 若这里写 {@code Boolean.TRUE.equals(map.get("consistent"))}，DB 异常时会得到
     * {@code false} → 命中「纳排漏斗不自洽」→ 页面文案让用户去查纳排条件，
     * 而真因是库连不上。
     * <p>故判定顺序固定为：<b>{@code error} 非空 → UNKNOWN；{@code error} 空且
     * {@code consistent==false} → FAIL；否则 PASS</b>。
     */
    private static ConsistencyItem funnelConsistency(PackMeasures m) {
        Object err = m.funnel.get("error");
        long sumExcluded = sumExcluded(m.funnel);
        long derived = m.baseAvailable - sumExcluded;
        ConsistencyItem.Verdict v;
        String explain;
        if (err != null && !String.valueOf(err).isBlank()) {
            v = ConsistencyItem.Verdict.UNKNOWN;
            // 【文案不得出现「纳排条件」四个字】它会让用户去改条件，而真因是取数异常。
            // 故这里只说取数失败与「改条件解决不了」，把下一步动作指向重试/找管理员
            explain = "纳排漏斗取数失败，无法判断自洽性——这是取数异常导致的，"
                    + "改筛选条件解决不了，请稍后重试或联系管理员：" + err;
        } else if (!Boolean.TRUE.equals(m.funnel.get("consistent"))) {
            v = ConsistencyItem.Verdict.FAIL;
            explain = "纳排漏斗自身不自洽（基数 − 各步排除之和不等于最终剩余），"
                    + "包内数字无法自证，不出包。";
        } else {
            v = ConsistencyItem.Verdict.PASS;
            explain = "基数 − 各步排除之和 = 最终剩余（" + m.baseAvailable + " − "
                    + sumExcluded + " = " + m.funnelFinal + "）。这是审稿人查的第一条等式。";
        }
        return new ConsistencyItem(
                "funnel.consistent", "纳排漏斗自洽性", "B",
                "基数 − 各步排除之和", derived, "/api/cohort/funnel?filter=…（steps[].excluded 累加）",
                "最终纳入", m.funnelFinal, "/api/cohort/funnel?filter=…（finalCount）",
                v, derived - m.funnelFinal, explain,
                // 分母类：比的是人数
                ConsistencyItem.ItemClass.DENOMINATOR);
    }

    /**
     * 课题快照 vs 数据集建库条件。
     *
     * <p>返回 {@code null} 表示「本项不适用」：没有传课题、课题不存在、
     * 或课题表未建。这三种情形都不该出现在一致性报告里——报告只写
     * 真正比过的东西，凭空多一行「不适用」会让读者去猜它是不是漏了。
     */
    private ConsistencyItem projectScopeItem(String projectCode, DatasetMeta meta) {
        if (projectCode == null || projectCode.isBlank()) {
            return null;
        }
        String projectFilter;
        Integer projectSize = null;
        String sql = "SELECT cohort_filter, cohort_size FROM " + coreDb + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, projectCode.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    // 课题已被删除：出包的合法性由数据集决定，不因此拦人
                    return null;
                }
                projectFilter = rs.getString("cohort_filter");
                Object sz = rs.getObject("cohort_size");
                projectSize = sz == null ? null : ((Number) sz).intValue();
            }
        } catch (SQLException e) {
            log.warn("读取课题队列快照失败 code={}：{}", projectCode, e.getMessage());
            return null;
        }

        CohortFilter pf = parseQuietly(projectFilter);
        CohortFilter df = parseQuietly(meta.cohortFilter());
        // 批次单独查：032 未执行时这一列不存在，并进主查询会让整项静默消失
        // （已删除课题/表未建时本就返回 null，两者在界面上无法区分）
        String projectBatch = projectBatch(projectCode.trim());
        return scopeItem(projectCode.trim(), pf, projectSize, projectBatch, meta, df);
    }

    /**
     * 读课题绑定时所用的派生批次（{@code research_project.snapshot_batch}，032）。
     *
     * <p><b>为什么要单独一条查询：</b>032 未执行的库上这一列不存在。并进
     * {@link #projectScopeItem} 的主查询，会抛 SQLException，而那里对异常的处置是
     * 「整项不进报告」——于是这一项在一部分院静默消失，另一部分院正常出现，
     * 而没有任何现象说明差别在哪。单独查、只在本列上降级，故障面就止步于
     * 「批次未知」这个可以如实标注的状态。
     *
     * <p>{@code null} 的含义是「没有记录」，<b>不是</b>「不分批次」：032 之前绑的
     * 课题都没有这个值。下游据此判 UNKNOWN（放行但包内标注），不判 FAIL——
     * 判 FAIL 会让所有历史课题从此出不了包，而真因只是当时没记。
     */
    private String projectBatch(String projectCode) {
        String sql = "SELECT snapshot_batch FROM " + coreDb + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, projectCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String b = rs.getString(1);
                return b == null || b.isBlank() ? null : b;
            }
        } catch (SQLException e) {
            log.warn("读取课题派生批次失败 code={}（032 是否已执行？）：{}",
                    projectCode, e.getMessage());
            return null;
        }
    }

    /**
     * 「课题快照 vs 数据集口径」的判据本体 —— <b>不连库的纯函数</b>。
     *
     * <p>把判定与取数分开，是为了让五种结论都能被钉住：
     * 条件不一致必须拦（分母错）、条件相同但批次不同也必须拦、条件文本坏了只能标注。
     * 这几条方向相反，靠读代码判断很容易把 UNKNOWN 也当分母类，
     * 而那个错误的表现是「某个历史课题从此永远出不了包」，
     * 且报错信息里全是与真因无关的「条件无法解析」。
     *
     * <p><b>为什么条件相同还不够、必须比批次：</b>批号在
     * {@code CohortFilterSql} 里不是 WHERE 的一部分，而是挂在 LEFT JOIN 子查询上的
     * 谓词（见 {@code Table1Service.cohortFromFull} 与 {@code DerivedSnapshot.filter}）。
     * 也就是说两个条件的 {@code equals} 为 true 时，它们背后可能是<b>完全两批数据</b>
     * ——同一个 SOFA≥8 按 20261101 那批筛出 200 人、按 20261109 那批筛出 203 人。
     * 只比条件就判 PASS，等于声称「同一批人」而手里唯一的依据只是一段文字。
     *
     * @param pf      课题侧条件；{@code null} = 原文解析失败（与空条件区分开）
     * @param pBatch  课题侧批次；{@code null} = 未记录（032 之前绑的、或该列不存在）
     * @param df      数据集侧条件；{@code null} = 原文解析失败
     */
    static ConsistencyItem scopeItem(String projectCode, CohortFilter pf, Integer projectSize,
                                     String pBatch, DatasetMeta meta, CohortFilter df) {
        String dBatch = meta.snapshotBatch();
        ConsistencyItem.Verdict v;
        String explain;
        if (pf == null || df == null) {
            v = ConsistencyItem.Verdict.UNKNOWN;
            explain = "有一侧的队列条件无法解析（"
                    + (pf == null ? "课题快照" : "数据集记录")
                    + "），无法判断两侧是否同一批人。本项允许出包，但包内会标注这一缺口——"
                    + "请先修正该侧的条件文本，再重出。";
        } else if (!pf.equals(df)) {
            v = ConsistencyItem.Verdict.FAIL;
            explain = "课题「" + projectCode + "」当前的队列条件与数据集「"
                    + meta.datasetCode() + "」建库时的条件<b>不是同一组</b>，"
                    + "包里的分母是旧数据集那一批人，而用户以为在看新队列。"
                    + "这不是数据缺陷，是口径分叉：请按课题当前条件重建数据集后重出。";
        } else if (pBatch != null && dBatch != null && !pBatch.equals(dBatch)) {
            // 条件一字不差，人却不是同一批 —— 这是最容易被判成 PASS 的一种分叉，
            // 因为条件文本比对起来完全相等
            v = ConsistencyItem.Verdict.FAIL;
            explain = "课题与数据集的<b>筛选条件完全相同</b>，但两侧记录的派生批次不同"
                    + "（课题 " + pBatch + "，数据集 " + dBatch + "）。"
                    + "派生表按批次累积，同一个 SOFA/APACHE II 条件在不同批次上会筛出"
                    + "不同的人——条件一字不差，人却不是同一批。"
                    + "故本条不能按「条件相同」放行：请用课题当前批次重建数据集，"
                    + "或确认要出的是数据集那一批并说明理由。";
        } else if (pBatch == null || dBatch == null) {
            // 一侧没记批次：条件虽同，仍不能声称「同一批人」
            v = ConsistencyItem.Verdict.UNKNOWN;
            explain = "两侧的筛选条件相同，但" + (pBatch == null ? "课题" : "数据集")
                    + "一侧<b>没有记录派生批次</b>（"
                    + (pBatch == null ? "032 之前绑定的课题均无此值" : "建库时未解析出公共批次")
                    + "），故无法确认是否同一批人。本项允许出包，但包内会标注这一缺口——"
                    + "若需彻底可信，请重新绑定队列（会记下批次）后再重建数据集。";
        } else {
            v = ConsistencyItem.Verdict.PASS;
            explain = "课题「" + projectCode + "」的队列条件与数据集建库时的条件等价，"
                    + "且两侧都在派生批次 " + pBatch + " 上取数"
                    + "（课题记 " + (projectSize == null ? "未知" : projectSize + " 例")
                    + "，数据集 " + meta.rowCount() + " 行）。"
                    + "两侧条件与批次相同不代表行数必须相等：数据集是某一刻的物化产物，"
                    + "源数据后续新增不会改变它。";
        }
        return new ConsistencyItem(
                "project.scope", "课题快照与数据集口径", "AB",
                "课题队列例数", projectSize == null ? "未记录" : projectSize + " 例",
                "/api/projects/" + projectCode + "（cohort_size）",
                "数据集行数", meta.rowCount() + " 行",
                "research_dataset(" + meta.datasetCode() + ").row_count",
                v, null, explain,
                // 分叉必然是分母类（判的是「这批人是不是同一批」，错了整个包的分母就错）；
                // 判不了（UNKNOWN）归证据类，允许出包但须在包内标注——把它当分母类会
                // 让一个条件文本写坏的历史课题永久出不了包，而真因并不在数据上
                v == ConsistencyItem.Verdict.FAIL
                        ? ConsistencyItem.ItemClass.DENOMINATOR
                        : ConsistencyItem.ItemClass.EVIDENCE);
    }

    /**
     * 课题记录的队列例数是否<b>现在仍然成立</b>。
     *
     * <p><b>这是「绑定时一次性成立」的补丁。</b>课题绑队列那一刻，条件、人数、批次
     * 是一起落库的，自洽。但 {@code derived_*} 按批次累积、装载器只删本批——
     * <b>重装同一个 {@code load_batch} 是完全正常的操作</b>。那批数据被重装后，
     * 批号没变、内容换了，而课题里那个数字没有任何东西会去复算。
     *
     * <p>{@code project.scope} 也救不了：它比的是条件与批号，两者都相符，判 PASS。
     * 于是包里的分母按现在的数据算（比如 1,800），论文方法学里引用的却是课题页上
     * 那个 1,807——<b>两者从一开始就不同，且没有任何一处会报错</b>。
     *
     * <p>为什么只在预检里做、不进 {@code check(snapshot)}：那条路径拿不到课题编码，
     * 而这一项的全部内容就是「去读课题行」。同样的边界见 {@code projectScopeItem}。
     *
     * <p>两次读课题行（本方法与 {@code projectScopeItem} 各读一次）是刻意的：
     * 两项判的是两件事，一项读失败不该连坐另一项——合成一次读取会让一个
     * 偶然的读错误同时吃掉「口径」与「人数」两条结论。
     */
    private ConsistencyItem projectSizeItem(String projectCode) {
        if (projectCode == null || projectCode.isBlank()) {
            return null;
        }
        String code = projectCode.trim();
        String filterText;
        Integer size;
        String sql = "SELECT cohort_filter, cohort_size FROM " + coreDb + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                filterText = rs.getString("cohort_filter");
                Object sz = rs.getObject("cohort_size");
                size = sz == null ? null : ((Number) sz).intValue();
            }
        } catch (SQLException e) {
            log.warn("读取课题队列例数失败 code={}：{}", code, e.getMessage());
            return null;
        }
        if (size == null) {
            // 没记人数就没有可验证的对象。不补一条「不适用」——报告只写真正比过的东西
            return null;
        }
        CohortFilter pf = parseQuietly(filterText);
        String batch = projectBatch(code);

        String blocked = null;
        Long actual = null;
        if (pf == null) {
            blocked = "课题的队列条件原文无法解析，没法按它复算人数，"
                    + "故这条记录<b>尚未被验证</b>（不代表它错，只是没验过）。";
        } else if (batch == null) {
            blocked = "课题没有记录派生批次（032 之前绑定的队列均无此值）。"
                    + "复算必须钉住同一批派生数据：不钉批次算出的是跨批次取最大值的结果，"
                    + "与记录值不可比，比出来的差额是假的。故这条记录<b>尚未被验证</b>。";
        } else {
            actual = recountCohort(pf, batch);
        }
        return sizeItem(code, size, batch, actual, blocked);
    }

    /**
     * 按课题自己的条件与批次复算队列例数。
     *
     * <p><b>必须复用 {@link Table1Service#total}：</b>它和 Table 1 分母、数据集构建
     * 走同一套 {@code CohortFilterSql} 编译。另写一条 COUNT 之后，三处口径会慢慢分叉，
     * 而分叉的表现是「课题说 1,807、包里说 1,800，两个数各自都算得通」——
     * 那正是这一项要消灭的形态，不能再由它自己制造一次。
     */
    private Long recountCohort(CohortFilter f, String batch) {
        try {
            return table1.total(f, batch);
        } catch (SQLException e) {
            log.warn("复算课题队列例数失败（batch={}）：{}", batch, e.getMessage());
            return null;
        }
    }

    /**
     * 「课题记录的人数 vs 复算人数」的判据本体 —— <b>不连库的纯函数</b>。
     *
     * @param recorded 课题记录的 cohort_size；{@code null} 表示本项不适用（返回 null）
     * @param batch    课题记录的派生批次；复算时钉的那一批
     * @param actual   复算结果；{@code null} 表示没复算成功
     * @param blocked  没复算的原因；非 null 时按 UNKNOWN 处理，且文案用它
     */
    static ConsistencyItem sizeItem(String projectCode, Integer recorded, String batch,
                                    Long actual, String blocked) {
        if (recorded == null) {
            return null;
        }
        ConsistencyItem.Verdict v;
        Long gap = null;
        String explain;
        if (blocked != null) {
            v = ConsistencyItem.Verdict.UNKNOWN;
            // 【这句话必须由本方法加，不能交给调用方】复算是本项的全部内容。
            // 没复算成时，读者最容易把它读成「不一致」——那是完全相反的两个结论：
            // 一个要去修数据，一个什么都不用做。措辞统一在判据里，调用方只管说原因。
            explain = blocked + "本项据此记为「未验证」：放行，但包内会标注，"
                    + "不代表记录有误。";
        } else if (actual == null) {
            v = ConsistencyItem.Verdict.UNKNOWN;
            explain = "按课题条件与派生批次 " + batch + " 复算人数时查询失败，本次无法验证这条记录。";
        } else if (actual.longValue() == recorded.longValue()) {
            v = ConsistencyItem.Verdict.PASS;
            explain = "按课题「" + projectCode + "」记下的条件与派生批次 " + batch
                    + " 复算，得到 " + actual + " 例停留，与记录值一致——这条记录现在仍然成立。"
                    + "（绑定时一致只是当时；这一项每次出包都重新证明一次。）";
        } else {
            v = ConsistencyItem.Verdict.FAIL;
            gap = actual - recorded.longValue();
            explain = "课题「" + projectCode + "」记着 " + recorded + " 例，"
                    + "而按它<b>自己的条件与批次 " + batch + "</b> 现在复算出 " + actual + " 例"
                    + "（差额 " + gap + "）。批号没变、内容换了——"
                    + "最可能是那一批派生数据在绑定之后被重装或补过数。"
                    + "包里的分母会按现在的数据算（" + actual + "），"
                    + "而论文方法学引用的是课题页上那个 " + recorded + "，两者从一开始就不同。"
                    + "处置：回队列页重新绑定一次（会记下新的人数与批次）后重出，"
                    + "或确认要以哪个数字为准再重建数据集——不要带着两个数出包。";
        }
        return new ConsistencyItem(
                "project.cohortSize", "课题记录的队列例数与复算结果", "AB",
                "课题记录人数", recorded + " 例",
                "/api/projects/" + projectCode + "（cohort_size）",
                "按同条件同批复算", actual == null ? "未复算" : actual + " 例",
                "Table1Service.total(cohort_filter, snapshot_batch)",
                v, gap, explain,
                // 与 project.scope 同一处置：真不等是分母类（整个包的分母都依赖它）；
                // 判不了归证据类——若把 UNKNOWN 当分母类，所有 032 之前绑的课题
                // 会永久出不了包，而真因只是当年没记批次
                v == ConsistencyItem.Verdict.FAIL
                        ? ConsistencyItem.ItemClass.DENOMINATOR
                        : ConsistencyItem.ItemClass.EVIDENCE);
    }

    /** 条件文本解析；解析不了返回 null（与「空条件」区分开：空条件返回 empty 对象） */
    private static CohortFilter parseQuietly(String json) {
        if (json == null || json.isBlank()) {
            return CohortFilter.empty();
        }
        try {
            return com.ccr.web.cohort.CohortFilterParser.parse(json);
        } catch (com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
            return null;
        }
    }

    /**
     * 宽表内容哈希重算比对。
     *
     * <p><b>{@code 说明} 列必须写明「本项 PASS 只证明宽表未被改过，
     * 不证明包内图表与宽表一致」</b>：包里的图不是宽表算的，
     * 缺这一句会让接收方做一个错误外推（PRD §6.9 末段）。
     */
    private static ConsistencyItem contentHashItem(PackMeasures m) {
        String manifestHash = str(m.manifest.get("contentHash"));
        ConsistencyItem.Verdict v;
        String explain;
        if (manifestHash == null || manifestHash.isBlank()) {
            v = ConsistencyItem.Verdict.UNKNOWN;
            explain = "manifest 未记录内容哈希，无法证明宽表未被改过；本项值取自构建时记录。";
        } else if (m.contentHashNow == null) {
            v = ConsistencyItem.Verdict.UNKNOWN;
            explain = "内容哈希未在出包时重算：" + (m.contentHashWhy == null
                    ? "出包侧无法复现构建时列序" : m.contentHashWhy)
                    + "；本项值取自构建时记录。";
        } else if (m.contentHashNow.equals(manifestHash)) {
            v = ConsistencyItem.Verdict.PASS;
            explain = "重算的宽表内容哈希与构建时记录相同。"
                    + "本项 PASS 只证明宽表未被改过，不证明包内图表与宽表一致——"
                    + "图表的数字来自各自取数，不是宽表算出来的。";
        } else {
            v = ConsistencyItem.Verdict.FAIL;
            explain = "重算的宽表内容哈希与构建时记录不同：该数据集物化出的宽表已被改写。"
                    + "包声称「这批数字是在 dataset_code 锚定的那一版上算出来的」，"
                    + "而那一版已不是我拿到的这一份，故不出包。";
        }
        return new ConsistencyItem(PackTextWriter.CONTENT_HASH_ITEM_KEY,
                "宽表内容哈希是否仍与构建时一致", "-",
                "重算哈希", m.contentHashNow,
                "ManifestService.contentHash(connection, table, hashColumns)",
                "manifest.contentHash", manifestHash,
                "research_dataset_manifest.content_hash",
                v, v == ConsistencyItem.Verdict.FAIL ? 1L : null, explain,
                // 证据类：比的是宽表这一份数据的哈希，不是两个分母
                ConsistencyItem.ItemClass.EVIDENCE);
    }

    // ---------------------------------------------------------------- 小工具

    /** 必须相等的一项（分母类） */
    private static ConsistencyItem equal(String group, String aLabel, long aValue, String aName,
                                         String aSource, String bLabel, long bValue,
                                         String bSource, String itemName, String whyEqualMatters) {
        boolean ok = aValue == bValue;
        return new ConsistencyItem(
                group + "." + aLabel + ".vs." + bLabel, itemName, group,
                aLabel, aValue, aSource, bLabel, bValue, bSource,
                ok ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL,
                ok ? null : aValue - bValue,
                ok ? "两者相等（" + fmt(aValue) + "）。" + whyEqualMatters
                   : "两者不等：差额 " + fmt(aValue - bValue) + "。这是分母类不一致，"
                     + "包内数字会自相矛盾，故不出包。" + whyEqualMatters,
                ConsistencyItem.ItemClass.DENOMINATOR);
    }

    /** 允许不同的一项：{@code small ≤ big} 且差额要能解释 */
    private static ConsistencyItem relation(String group, String key, String name,
                                            long big, long small, String whyDiffers) {
        boolean ok = small <= big;
        return new ConsistencyItem(
                "relation." + key, name, group,
                "分母（较大侧）", big, "/api/…（分母）", "子集（较小侧）", small, "/api/…（子集）",
                ok ? ConsistencyItem.Verdict.PASS : ConsistencyItem.Verdict.FAIL,
                big - small,
                ok ? "子集 " + small + " ≤ 分母 " + big + "，差额 " + (big - small) + "。"
                        + "差额必须能在包内被解释：" + whyDiffers
                   : "子集 " + small + " 大于分母 " + big
                     + "：同一条件下子集不可能超过分母，说明两处取数条件已分叉。",
                // 分母类：一旦不成立，包内比例就错了
                ConsistencyItem.ItemClass.DENOMINATOR);
    }

    /**
     * 数字的显示形态：千分位分隔（{@code 10672 → 10,672}）。
     *
     * <p><b>为什么诊断文案里要加千分位：</b>本特性所有差额都是几百到几千的量级
     * （{@code 8745 vs 1000}、{@code 6623 vs 3849}），裸数字在页面上要数位才能读出差多少。
     * 文案是给人看的第一手材料，而用户正是在「差多少」这个数上做判断。
     * 统一走这一个方法，避免各处 {@code String.format} 格式不一致
     * （{@code %,d} 在 {@link java.util.Locale} 不同地区会给出不同的分隔符）。
     */
    private static String fmt(long v) {
        return java.text.NumberFormat.getIntegerInstance(java.util.Locale.CHINA).format(v);
    }

    private static long sumExcluded(Map<String, Object> funnel) {
        long sum = 0;
        Object steps = funnel == null ? null : funnel.get("steps");
        if (steps instanceof List<?> list) {
            for (Object e : list) {
                if (e instanceof Map<?, ?> step) {
                    Object ex = step.get("excluded");
                    if (ex instanceof Number n) {
                        sum += n.longValue();
                    }
                }
            }
        }
        return sum;
    }

    /**
     * 冻结条件那一条的 {@link ConsistencyItem} 形态（供 {@code consistency-check.csv} 一行）。
     *
     * <p>它同时把 {@code whereCheck} 的三层降级信息压成一句话——
     * 完整信息仍在 {@code PrecheckResult.whereCheck()} 里，
     * CSV 那一行只需要让接收方知道「本项可不可信」。
     */
    private static ConsistencyItem whereItem(WhereCheck wc) {
        return new ConsistencyItem(
                "where.frozen", "冻结条件：本次编译出的 WHERE 与绑定参数", "-",
                "本次", wc.compiledWhere(), "/api/…（Compiled.whereClause）",
                "manifest", wc.manifestWhere(), "research_dataset_manifest.cohort_where_sql",
                wc.verdict(),
                wc.verdict() == ConsistencyItem.Verdict.PASS ? null : 1L,
                wc.compareNote() + (wc.differences().isEmpty()
                        ? "" : "差异：" + String.join("；", wc.differences())),
                // 【证据类，不是分母类】比的是条件文本，不是「这批人有多少」。
                // 按分母类处理会让所有带长条件的数据集都出不了包，
                // 而症状会被误读成「数据有问题」——用户去重建数据集，全都无效
                ConsistencyItem.ItemClass.EVIDENCE);
    }

    /**
     * 各项分母（供诊断页、{@code consistency-check.csv} 与 {@code INDEX.md} 的分母表回显）。
     *
     * <p>{@code dictTotal} 取 {@code m.dictCounts} 逐模块求和，不另收一个参数：
     * 「同一个数字有两个入参」是同一种分叉源，而这里的分叉表现是
     * 「诊断页写 10,672、CSV 写 8,745」。
     *
     * <p><b>为什么是 {@code static}（去掉了原来的 {@code private}）：</b>
     * 出包侧的 {@code PackBuilder} 也要这张表（{@code INDEX.md} 的四分母表与
     * {@code consistency-check.csv} 的字典合计），而它在另一个类里。
     * 原来 {@code private} 时 builder 只能<b>另拼一份等价副本</b>——
     * 两份分叉的失败形态是：{@code consistency-check.csv} 的分母按本类这份算、
     * {@code INDEX.md} 的分母表按副本算，<b>两份文件各自都通顺</b>，
     * 而没有任何测试会红。这与你之前遇到的「schema 说第 2 版、PACK-LOG 说 1.0」
     * 是同一类缺陷：重复本身不可怕，<b>重复而没有守卫</b>才可怕。
     * 放开可见性比加一条「两处必须相同」的断言更稳——断言可以被绕过，单一来源不能。
     */
    static Map<String, Long> denominators(PackMeasures m) {
        Map<String, Long> d = new LinkedHashMap<>();
        d.put("base", m.baseAvailable);
        d.put("cohort", m.funnelFinal);
        d.put("table1", m.table1Total);
        d.put("los", m.losCohortTotal);
        d.put("outcome", m.outcomeCohortTotal);
        d.put("score", m.scoreCohortTotal);
        d.put("scoreN", m.scoreN);
        long total = 0;
        for (Long v : m.dictCounts.values()) {
            total += v == null ? 0 : v;
        }
        d.put("dictTotal", total);
        return d;
    }

    // ================================================================
    // 分母的取数入口（PRD §3.4.1 的 source_api 列）
    // ================================================================

    /**
     * 各分母的取数入口路径。**只写相对路径，不带 host**（PRD §3.4「不写项」表）。
     *
     * <p><b>为什么提成常量、由本类与 {@code PackBuilder} 共用：</b>
     * 同一串来源文本此前在本类的每个 {@code ConsistencyItem} 里各写一遍，
     * 而 {@code analysis-config.json} 的
     * {@code denominators[].source_api}（PRD §3.4.1）也要给出同一批路径。
     * 若 builder 另拼一份，两份会在某人只改一处时分叉——那时接收方按
     * {@code analysis-config.json} 里那条调不通，而他会以为「系统坏了」，
     * 不会想到是包里两处写了不同的路径。
     *
     * <p>{@code SRC_LOS / SRC_OUTCOME / SRC_SCORE} 指的是图接口的「取数入口」，
     * 但包内图件的实际来源是 {@code ChartService} 的同名方法（页面走
     * {@code /api/charts/{key}}）。写路径而不写方法名，是因为接收方拿到的
     * 是一份包、不是一个工程——他能调的是接口。
     */
    static final String SRC_TABLE1 = "/api/stats/table1?q=&filter=…&groupBy=…";

    static final String SRC_FUNNEL = "/api/cohort/funnel?q=&filter=…";

    static final String SRC_LOS = "/api/charts/los?filter=…";

    static final String SRC_OUTCOME = "/api/charts/outcome?filter=…";

    static final String SRC_SCORE = "/api/charts/score?filter=…";

    /** 数据集快照证据的入口 */
    static final String SRC_MANIFEST = "/api/datasets/{code}/manifest";

    /** 变量字典的入口（全量摊平在包内，页面侧走分模块接口） */
    static final String SRC_VARIABLES = "/api/variables";

    // ================================================================
    // 前置检查
    // ================================================================

    /**
     * 数据集元信息。{@code row_count} 与 {@code build_status} 都从这里来，不另查一遍。
     *
     * @param snapshotBatch 该数据集冻结时的派生层批次（{@code research_dataset.snapshot_batch}）。
     *        <b>出包的所有派生读取都用它</b>，而不是在出包时重新解析当前的"最新公共批次"——
     *        后者会让同一份数据集在不同日子出包得到不同数字，而那正是"不可复现"的定义。
     *        {@code null} 表示该数据集建于 023 脚本之前、没有记录批次，
     *        此时由下游各读取点实时解析，并在包的证据里显式声明这一点。
     */
    public record DatasetMeta(String datasetCode, String tableName, String buildStatus,
                              long rowCount, long columnCount, String cohortFilter,
                              String snapshotBatch) {
    }

    /**
     * 数据集必须存在、未软删、且 {@code build_status='ready'}。
     *
     * <p>三种情形给三段不同的中文原文（PRD §7.1 第 1/2 条）：用户的下一步动作
     * 完全不同——不存在就换一个数据集；构建中/失败就去看构建原因。
     */
    public DatasetMeta requireDataset(String datasetCode) {
        String sql = "SELECT dataset_code, table_name, build_status, row_count, column_count,"
                + " cohort_filter FROM " + db + ".research_dataset"
                + " WHERE dataset_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new PackRefused("该数据集不存在或已删除，无法出包。",
                            List.of("dataset_code=" + datasetCode
                                    + " 在 research_dataset 中不存在或已软删"));
                }
                String status = rs.getString("build_status");
                String tableName = rs.getString("table_name");
                long rowCount = rs.getLong("row_count");
                long colCount = rs.getLong("column_count");
                String cohortFilter = rs.getString("cohort_filter");
                if (!"ready".equals(status)) {
                    throw new PackRefused(
                            "数据集状态为「" + statusLabel(status) + "」，"
                                    + "只有构建完成的数据集才能出包。构建失败原因见数据集详情。",
                            List.of("build_status=" + status));
                }
                if (tableName == null || tableName.isBlank()) {
                    // ready 却没有物理表：构建登记了状态却没建成表。这是数据一致性问题，
                    // 不能当成「表名为空也能出包」蒙混过去
                    throw new PackRefused("数据集标记为构建完成，但没有关联的物化宽表。",
                            List.of("research_dataset.table_name 为空而 build_status='ready'"));
                }
                if (tableName.startsWith("research_ds_t1_")) {
                    throw new PackRefused("请在数据集页复现自定义基线表。完整研究包需要标准宽表。",
                            List.of("研究包的图表与纳排流程需要另行取数，无法从该版本复现。"));
                }
                return new DatasetMeta(datasetCode, tableName, status, rowCount, colCount,
                        cohortFilter, snapshotBatch(c, datasetCode, tableName));
            }
        } catch (SQLException e) {
            throw new PackBuildException("requireDataset",
                    "读取数据集登记信息失败：" + e.getMessage(), e);
        }
    }

    /**
     * 读数据集记录里的派生快照批次（{@code research_dataset.snapshot_batch}）。
     *
     * <p><b>为什么单独一条查询、而不是并进上面那条 SELECT：</b>023 脚本未执行时这一列
     * 根本不存在，并进主查询会让整条 {@code requireDataset} 抛 SQLException，
     * 用户看到的是「读取数据集登记信息失败」——而那与「数据集不存在」在界面上无法区分，
     * 真正该做的事（跑一个 ALTER）完全不会出现在他的选项里。
     * 单独查、只在本列上降级，故障面就止步于「按当前批次解析」。
     *
     * <p><b>降级不等于无害：</b>列缺失与值为 NULL 对出包的含义相同（都没记录批次），
     * 处置也相同，但必须打日志——「这份数据集没有记录批次」是复现性的缺口，
     * 不是可以默默接受的默认。
     *
     * @param tableName 仅用于日志，便于把告警与具体数据集对上
     */
    private String snapshotBatch(Connection c, String datasetCode, String tableName) {
        String sql = "SELECT snapshot_batch FROM " + db + ".research_dataset"
                + " WHERE dataset_code = ? AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            log.warn("读取数据集 {} 的 snapshot_batch 失败（023 脚本可能未执行），"
                    + "本次按当前派生批次实时解析：table={}", datasetCode, tableName, e);
            return null;
        }
    }

    private static String statusLabel(String status) {        return switch (status == null ? "" : status) {
            case "building" -> "构建中";
            case "failed" -> "构建失败";
            case "pending" -> "待构建";
            default -> status == null ? "未知" : status;
        };
    }

    /** manifest 必须可用。{@code available=false} 时按 PRD §7.1 第 3 条拒绝 */
    public void requireManifest(Map<String, Object> manifest) {
        if (manifest == null || !Boolean.TRUE.equals(manifest.get("available"))) {
            Object note = manifest == null ? null : manifest.get("note");
            throw new PackRefused(
                    "该数据集没有快照 manifest，无法证明用的是哪批数据、哪版算法。"
                            + "不应声称可复现，故不出包。"
                            + "生成 manifest 请先执行 021 脚本并重建数据集。",
                    List.of(note == null ? "manifest.available=false" : String.valueOf(note)));
        }
    }

    /**
     * 编译条件。
     *
     * <p><b>方言必须由连接元数据判定</b>（{@code DATE_ADD} vs {@code DATEADD}）。
     * 取不到连接就无法给出正确方言；按 MySQL 猜会让 DM8 站点编译出错误的日期表达式，
     * 而那种错误在比对阶段表现成「条件不一致」——真因是连不上库，
     * 用户会去重建数据集。故这里抛技术异常而不是猜。
     */
    private CohortFilterSql.Compiled compile(CohortFilter filter, String batch) {
        try (Connection c = registry.getResearch().getConnection()) {
            return CohortFilterSql.compile(filter, db, QueryDialect.isMysql(c), batch);
        } catch (SQLException e) {
            throw new PackBuildException("compile",
                    "无法判定方言，条件编译失败：" + e.getMessage(), e);
        }
    }

    private long countTable1(CohortFilter filter, String batch) {
        try {
            return table1.total(filter, batch);
        } catch (SQLException e) {
            throw new PackBuildException("table1Total",
                    "Table 1 分母查询失败：" + e.getMessage(), e);
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }
}

package com.ccr.web.stats;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.QueryDialect;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.cohort.DerivedSnapshot;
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
 * 科研图表数据（T5.3）。
 *
 * <p><b>本类只负责「把可以画成图的数据取准」，不负责好看。</b>
 * 同一份数据下，图的正确性由三件事决定：分母是多少、缺了多少、
 * 哪些条被排除了。三件里少任何一件，图都能画得很整齐但读错。
 *
 * <p><b>为什么独立成类而不塞进 {@code ResearchQueryService}：</b>
 * 那个类已有 9 个注入依赖的位置参数，且自身注释写明「下一轮若还要加，
 * 应改为按需注入」。图表又是一族独立语义（分布 / 构成 / 子项对比），
 * 与首页 KPI 那种「数一下有多少」不是同一件事。
 *
 * <p><b>三张图的选择依据来自实测，不是来自需求字面：</b>
 * <ol>
 *   <li><b>分布</b>（{@link #losDistribution}）：停留时长分档。
 *       实测 6,623 例中 p50=106.6h、p99=2,688.2h，而 24 条记录落在
 *       「负值 / 零 / ≥365 天」区间（最大 641 天，多为出科时间跨年录入错误）。
 *       若按原始时长画连续轴，这 24 条会把横轴撑到 641 天，
 *       其余 99.6% 压成左侧一条细柱——图看起来完整，实则读不出分布。</li>
 *   <li><b>结局构成</b>（{@link #outcomeMix}）：写标书时「预计纳入 6,600 例、
 *       其中死亡 168 例」直接来自这张图。</li>
 *   <li><b>评分对比</b>（{@link #scoreCompare}）：SOFA 六项子分。
 *       实测发现「缺项 ≤1」在本库筛出的 145 例
 *       <b>全部是 {@code missing_item_codes='coag'} 一种</b>——
 *       凝血项全库只有 1,714/6,623（25.9%）有值，故「缺项 ≤1」
 *       实际等价于「恰好只缺凝血」，不是「测得最全」。
 *       因此本类额外返回完整度分层，让这一层可见，而不是只给一个 145。</li>
 * </ol>
 *
 * <p><b>为什么 APACHE II 不出现在任何图里：</b>T5.11 已实测
 * 最高完整度仅 8/14、14 项齐全 0 例，缺 13 项那 3,294 例的总分均值 4.41
 * 正落在年龄分区间内——它不是病情评分。再画一张它的分布图，
 * 等于把一个不成立的指标做成一个看起来很正规的图。
 *
 * <p><b>治疗区间泳道图为什么没做：</b>{@code fact_medication} 实测只覆盖
 * 486/6,623 次停留（7.3%），且时间窗仅 2025-04 至 2025-07 四个月。
 * 用 7% 的病人画「全院 ICU 用药区间」，是一条看起来很专业但完全不成立的图。
 * 待用药事实装载覆盖后再做。
 */
@Service
public class ChartService {

    private static final Logger log = LoggerFactory.getLogger(ChartService.class);

    /**
     * 一次取数的范围：队列条件 + 编译结果 + <b>钉住的派生快照批次</b>。
     *
     * <p><b>为什么要把「编译结果」和「条件」放在一起：</b>图的取数与队列、
     * Table 1、数据集宽表必须是<b>同一份</b> WHERE。各自编译一次也能跑通，
     * 但只要哪天两处对某个字段的解释不同（比如年龄估算用入科年还是当前年），
     * 就会出现「队列 3,849 例、图里 3,851 例」这种差两例的不一致——
     * 而两处单独看都完全正确，最难查。故条件只在
     * {@link CohortFilterSql#compile} 一处编译。
     *
     * <p><b>为什么同时保留原 {@link CohortFilter}：</b>回显要用
     * {@code describe()} 的中文条件（「停留天数：≥3 天」），而编译结果只有
     * SQL 片段与参数，反推不出人话。图注要把条件原样写出来，
     * 否则导出的图离开页面后无从知道它是按哪批人算的。
     *
     * <p><b>为什么「派生批次」是取数范围的一部分，而不是某个方法的内部分支：</b>
     * 派生表按批次累积，{@code derived_sofa} 里同一个 stay 会有多行
     * （每批一行）。「取哪一批」决定了每一列的值，它与「筛哪些 stay」
     * 同属取数口径：两者任一变，图就换了一批数。把它和条件一起编译，
     * 才能保证队列筛选（{@link CohortFilterSql} 里按 SOFA 判定的子查询）
     * 与取数聚合（{@link #sofaSub}）读的是<b>同一批</b>派生行——
     * 否则「按 SOFA≥8 筛出 200 人」与「图里 SOFA 均值」建立在两份数据上，
     * 而两边各自都算得通。
     *
     * @param filter 原条件，仅用于回显；空条件用 {@link CohortFilter#empty()}
     * @param sql    编译结果，WHERE 片段与参数
     * @param batch  钉住的派生批次（见 {@link DerivedSnapshot#resolve}）。
     *               {@code null} 表示<b>没有钉子</b>：{@link DerivedSnapshot#filter}
     *               返回空串，读取会跨批次混合。这个状态必须由调用方显式选择，
     *               不允许当成默认值悄悄发生
     */
    record Scope(CohortFilter filter, CohortFilterSql.Compiled sql, String batch) {

        /**
         * 编译一次取数范围。
         *
         * @param filter 队列条件；{@code null} 视为空条件（全院口径）
         * @param db     目标库名，用于子查询里的库名限定
         * @param mysql  目标库是否 MySQL 系
         * @param batch  派生批次；{@code null} = 不钉批次
         */
        static Scope of(CohortFilter filter, String db, boolean mysql, String batch) {
            CohortFilter f = filter == null ? CohortFilter.empty() : filter;
            return new Scope(f, CohortFilterSql.compile(f, db, mysql, batch), batch);
        }

        /** 队列口径的额外 WHERE 片段（已带括号，可直接 AND 进任何已有的 WHERE） */
        String andClause() {
            return sql.hasWhere() ? " AND (" + sql.whereClause() + ")" : "";
        }

        /**
         * 条件的中文回显。
         *
         * <p>空条件返回「全院（未设筛选）」而不是空串：空串在图上会变成
         * 一处看不见的空白，读者只会以为导出漏了内容；
         * 写明「未设筛选」才能让人确认「这确实是全部，不是忘了带条件」。
         */
        String describe() {
            List<String> parts = filter.describe();
            return parts.isEmpty() ? "全院（未设筛选）" : String.join("；", parts);
        }

        boolean isEmpty() {
            return filter.isEmpty();
        }
    }

    /**
     * 分布图末档下限（天）。
     *
     * <p><b>取 90 天的依据：</b>实测 p99=2,688.2h（112 天），
     * 而 &lt;30 天占 6,020/6,520（92.3%）。90 天覆盖 95% 以上，
     * 又足以容纳真实的长期机械通气 / ECMO 停留。
     *
     * <p><b>超限记录不丢弃，单独计数并显式返回。</b>
     * 方案 §5.5 第 6 条要求「不静默剔除异常值或缺失值」——
     * 静默剔除会让分母在图上看起来是全部，实际不是。
     */
    public static final int LOS_MAX_DAYS = 90;

    /** SOFA 完整度阈值：与 {@code SofaScore.researchUsable()} 一致（缺项 ≤1） */
    public static final int SOFA_USABLE_MISSING = 1;

    /**
     * SOFA 六项：字段名、中文名、满分。顺序与 {@code SofaScore.ITEM_NAMES} 一致。
     *
     * <p>每项 0–4 分。这里写死满分而不是从别处推断：
     * SOFA 各器官项固定 0–4，是定义的一部分，不是数据属性。
     */
    static final List<String[]> SOFA_ITEMS = List.of(
            new String[]{"resp_score", "呼吸", "4"},
            new String[]{"coag_score", "凝血", "4"},
            new String[]{"liver_score", "肝", "4"},
            new String[]{"cardio_score", "循环", "4"},
            new String[]{"cns_score", "神经", "4"},
            new String[]{"renal_score", "肾", "4"});

    /**
     * 分档的日界（天）。<b>7 档 = 6 个日界 + 末档开口。</b>
     *
     * <p><b>90 天的唯一来源是 {@link #LOS_MAX_DAYS}，这里是它唯一被读成「天界」的地方。</b>
     * 边界原先在四处分写：本类的分档表达式与中文标签、导出侧 CSV 的小时边界、
     * 以及常量 {@code LOS_MAX_DAYS} 本身。前三处都是它的副本，且改一处不会连带
     * 改另一处——最坏的结果是 SQL 的末档边界变了而 CSV 的「区间小时数」没变，
     * 于是同一份 {@code los.csv} 里图注与数据表各说一个天数区间，两边看起来都对。
     *
     * <p><b>本数组必须声明在 {@link #BUCKET_ORDER} 之前</b>：类初始化按源码顺序执行，
     * 而 {@code BUCKET_ORDER} 由本数组派生。调换顺序会读到全 0 的数组。
     */
    private static final int[] BUCKET_DAYS = {1, 3, 7, 14, 30, LOS_MAX_DAYS};

    /** 分档的稳定顺序。DB 分组返回的顺序不保证，排序放到 Java 侧 */
    static final List<String> BUCKET_ORDER = List.of(
            bucketKeyAt(0), bucketKeyAt(1), bucketKeyAt(2), bucketKeyAt(3),
            bucketKeyAt(4), bucketKeyAt(5), bucketKeyAt(6));

    private final DataSourceRegistry registry;
    private final String db;

    public ChartService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /**
     * 停留时长分布（分档，不按原始小时展开）。
     *
     * <p><b>为什么分档：</b>临床读停留时长关心的是「几天」这个量级，
     * 不是 106.6 小时这种精度。分档让「多数人在 1–3 天」一眼可读。
     *
     * <p><b>四个数必须同时出现，缺一个就会被读错：</b>
     * {@code total}（分母）、{@code counted}（实际进图的）、
     * {@code overMax}（落在末档的超长停留）、{@code missing}（时长缺失）、
     * {@code nonPositive}（时长 ≤0）。只给 {@code counted}
     * 会让读者以为那就是全部。
     *
     * <p><b>缺失与非正各自单独报出，不塞进任一分档：</b>
     * 若把「没记出科时间」塞进「不足 1 天」，
     * 「一天内出院」与「没记出科时间」会混成一件事。
     */
    public Map<String, Object> losDistribution() {
        return losDistribution(null);
    }

    /**
     * 停留时长分布（跟随队列筛选，按<b>当前</b>派生批次取数）。
     *
     * <p>保留这个单参入口是为了既有调用点（{@code ChartController}）与既有
     * 守卫测试的签名契约：它与 {@code losDistribution(filter, null)} 完全等价，
     * 即「不指定批次 → 进方法后按当前批次实时解析」。
     * 需要固定到某个已发布的批次（研究包重建）时走两参入口。
     */
    public Map<String, Object> losDistribution(CohortFilter filter) {
        return losDistribution(filter, null);
    }

    /**
     * 停留时长分布（跟随队列筛选 + 指定派生批次）。
     *
     * <p><b>分母是多级递减的，每一级都要说出原因。</b>按
     * 「队列分母 → 有入科时间 → 时长可入档」逐级往下，任何一级被静默跳过，
     * 读者就会拿一个比真实分母大的数去算百分比。实测（空条件）：
     * 队列 6,623 → 有入科时间 6,623 → 进图 6,515。
     *
     * <p><b>为什么要跟随筛选。</b>见本类 {@link Scope} 的注释：
     * Table 1 一直是队列口径，而这些图一直是全院口径。两者一旦同框
     * （例如一键研究包里），就会出现同一个版本下「Table 1 的 n」与
     * 「图注的分母」相差数千例。研究包的全部意义是「从同一冻结版本
     * 可重建论文数字与图表」，数字对不上等于包不成立。
     *
     * @param filter 队列条件；{@code null} 等于全院口径
     * @param batch  派生快照批次（出包侧传 {@code research_dataset.snapshot_batch}）；
     *               {@code null} 表示按<b>当前</b>批次实时解析（见 {@link DerivedSnapshot#resolve}）
     */
    public Map<String, Object> losDistribution(CohortFilter filter, String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            // 【先钉批次，再谈聚合】派生表按批次累积（DerivedLoadTemplate 每次只删本批），
            // 实测某院同表并存 3 个批次、每批 6,623 行，且每个 stay 在三批里都有行。
            // 不钉批次时，下游的 EXISTS 子查询与 MAX 聚合会在三次装载之间取值。
            // 入参 batch 为空 = 「取当前批次」，与队列 / Table 1 / 数据集读到的是同一批；
            // 解析不出公共批次时 pinned 保持 null（不过滤），这个降级由 resolve 自己记日志。
            // 【变量名不叫 b】本方法下方有 rows.sort((a, b) -> ...)，Java 禁止 lambda
            // 形参遮蔽所在方法的局部变量，用 b 会直接编译失败。
            String pinned = batch != null ? batch : DerivedSnapshot.resolve(c, db);
            Scope scope = Scope.of(filter, db, mysql, pinned);
            String bucketExpr = bucketCase();

            // 图自身的边界（有入科时间）在前，队列条件在后。
            // 顺序只影响可读性，不影响结果；但「基础边界」
            // 必须写在队列条件之前，读者才能一眼看出这是图的前提而非筛选项。
            String figBase = " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL"
                    + scope.andClause();

            String sql = "SELECT " + bucketExpr + " AS bucket, COUNT(*) AS n"
                    + figBase
                    + " AND s.los_hours > 0"
                    + " GROUP BY " + bucketExpr;

            long counted = 0;
            long overMax = 0;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bindAll(ps, scope);
                ps.setQueryTimeout(30);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String bucket = rs.getString("bucket");
                        long n = rs.getLong("n");
                        counted += n;
                        if (bucketKeyAt(bucketCount() - 1).equals(bucket)) {
                            overMax = n;
                        }
                        Map<String, Object> o = new LinkedHashMap<>();
                        o.put("bucket", bucket);
                        o.put("label", bucketLabel(bucket));
                        o.put("n", n);
                        rows.add(o);
                    }
                }
            }

            // 顺序由 Java 侧固定：DB 的 GROUP BY 返回顺序不在契约里，
            // 依赖它会让同一份数据在两次查询间出现不同的档位排列
            rows.sort((a, b) -> Integer.compare(
                    BUCKET_ORDER.indexOf(a.get("bucket")),
                    BUCKET_ORDER.indexOf(b.get("bucket"))));

            // 队列分母与图分母必须分开算。
            // 队列分母 = 该筛选条件下的全部停留（与 Table 1 / 漏斗 / 数据集的 n 同数）；
            // 图分母 = 队列里「有入科时间」的那部分（图自身的前提）。
            // 实测空条件时两者都是 6,623（全库没有缺入科时间的停留），
            // 但换院后可能不等，届时差额必须能被解释，不能凭空消失。
            long cohortTotal = scalarCount(c, "SELECT COUNT(*) AS n"
                    + " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0'" + scope.andClause(), scope);

            long total = scalarCount(c, "SELECT COUNT(*) AS n" + figBase, scope);
            long missing = scalarCount(c, "SELECT COUNT(*) AS n" + figBase
                    + " AND s.los_hours IS NULL", scope);
            long nonPositive = scalarCount(c, "SELECT COUNT(*) AS n" + figBase
                    + " AND s.los_hours <= 0", scope);

            // 有入科时间但时长缺失：这批人是「已入科尚未出科」，
            // 与「los_hours 列为空」是同一件事的两种说法，单独计数即可。
            long noInTime = cohortTotal - total;

            m.put("buckets", rows);
            m.put("total", total);
            m.put("cohortTotal", cohortTotal);
            m.put("noInDepartTime", noInTime);
            m.put("scope", scope.describe());
            m.put("scopeEmpty", scope.isEmpty());
            m.put("counted", counted);
            m.put("missing", missing);
            m.put("nonPositive", nonPositive);
            m.put("overMax", overMax);
            m.put("maxDays", LOS_MAX_DAYS);
            m.put("unit", "例");
            m.put("note", losNote(scope, cohortTotal, total, counted,
                    missing, nonPositive, overMax));
        } catch (SQLException e) {
            log.error("停留时长分布查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("buckets", List.of());
            m.put("total", 0);
        }
        return m;
    }

    /**
     * 结局构成。
     *
     * <p><b>为什么这张图有必要：</b>它回答「这批人是怎么走的」。
     * 与 Table 1 的分组比较不同——后者给组间差异，这张给整体构成。
     *
     * <p><b>unknown 必须单列而不合并：</b>实测 108 例
     * {@code outcome='unknown'}（未结算）。并进「存活」会让死亡率偏低，
     * 并进「死亡」会让偏高，两种合并都是编造。
     *
     * <p><b>死亡率分母用「已结算」而非全部：</b>未结算的结局本就未知，
     * 含进分母会系统性低估死亡率。这是本类唯一一处「分母不等于总数」
     * 的地方，故必须显式返回 {@code settled} 而不能让读者自己算。
     */
    public Map<String, Object> outcomeMix() {
        return outcomeMix(null);
    }

    /**
     * 结局构成（跟随队列筛选，按<b>当前</b>派生批次取数）。
     *
     * <p>与 {@link #outcomeMix(CohortFilter, String)} 传 {@code batch=null} 等价。
     * 保留单参入口是为了既有调用点的签名契约。
     */
    public Map<String, Object> outcomeMix(CohortFilter filter) {
        return outcomeMix(filter, null);
    }

    /**
     * 结局构成（跟随队列筛选 + 指定派生批次）。分母口径与
     * {@link #losDistribution(CohortFilter, String)} 同一套。
     *
     * <p>本图本身只读 {@code dim_stay}，不读派生表；但队列条件里可能含
     * 按 SOFA / KDIGO 等派生指标判定的子句，而这些子查询同样必须钉到
     * 同一批次——否则「图里的 n」与「筛出这批人的 SOFA 取值」来自
     * 两次不同的装载。
     *
     * @param filter 队列条件；{@code null} 等于全院口径
     * @param batch  派生快照批次；{@code null} 表示按当前批次实时解析
     */
    public Map<String, Object> outcomeMix(CohortFilter filter, String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            // 【先钉批次，再谈聚合】理由见 losDistribution：派生表多批次并存，
            // 不钉批次会让队列条件里的派生指标子查询跨三次装载取值。
            String pinned = batch != null ? batch : DerivedSnapshot.resolve(c, db);
            Scope scope = Scope.of(filter, db, mysql, pinned);
            List<Map<String, Object>> rows = new ArrayList<>();

            String figBase = " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL"
                    + scope.andClause();

            String sql = "SELECT COALESCE(s.outcome, '') AS outcome, COUNT(*) AS n"
                    + figBase
                    + " GROUP BY s.outcome ORDER BY n DESC";

            long total = 0;
            long death = 0;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bindAll(ps, scope);
                ps.setQueryTimeout(30);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String raw = rs.getString("outcome");
                        long n = rs.getLong("n");
                        total += n;
                        if ("death".equals(raw)) {
                            death = n;
                        }
                        Map<String, Object> o = new LinkedHashMap<>();
                        o.put("key", raw);
                        o.put("label", outcomeLabel(raw));
                        o.put("n", n);
                        rows.add(o);
                    }
                }
            }

            // 百分比必须等分母确定后再算：边读边算会让先读到的行用偏小的分母
            for (Map<String, Object> o : rows) {
                long n = ((Number) o.get("n")).longValue();
                o.put("pct", total == 0 ? null : round2(n * 100.0 / total));
            }

            long unknown = unknownCount(rows);
            long settled = total - unknown;

            // 队列分母：与 los / score 同一口径，供「两级分母」显式对照
            long cohortTotal = scalarCount(c, "SELECT COUNT(*) AS n"
                    + " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0'" + scope.andClause(), scope);

            m.put("rows", rows);
            m.put("total", total);
            m.put("cohortTotal", cohortTotal);
            m.put("settled", settled);
            m.put("death", death);
            m.put("mortality", settled == 0 ? null : round2(death * 100.0 / settled));
            m.put("scope", scope.describe());
            m.put("scopeEmpty", scope.isEmpty());
            m.put("unit", "例");
            // 【「del_flag=0 且有入科时间」这半句只在全院口径下成立】
            // 有筛选时这 3,849 例是条件筛出来的，把它归因于 del_flag 是错的；
            // 而且读者需要知道「队列多少人」才能判断 3,849 是子集还是全部。
            String denomNote;
            if (scope.isEmpty()) {
                denomNote = "分母 " + fmt(total) + " 例（del_flag=0 且有入科时间）。";
            } else {
                long noIn = cohortTotal - total;
                denomNote = "队列 " + fmt(cohortTotal) + " 例"
                        + (noIn > 0
                            ? "，其中 " + fmt(total) + " 例有入科时间、可进本图（"
                              + fmt(noIn) + " 例缺入科时间）"
                            : "，全部有入科时间、可进本图")
                        + "。";
            }
            m.put("note", "口径：" + scope.describe() + "。"
                    + denomNote
                    + "死亡率按「死亡 " + fmt(death) + " / 已结算 " + fmt(settled) + "」计，"
                    + "未结算（outcome=unknown）" + fmt(unknown)
                    + " 例不进分母——其结局本就未知，含进分母会系统性低估死亡率。"
                    + "unknown 单列而不并入存活或死亡：两种合并都是编造。");
        } catch (SQLException e) {
            log.error("结局构成查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("rows", List.of());
            m.put("total", 0);
        }
        return m;
    }

    /**
     * 评分对比：SOFA 六个子项的均值 + 完整度分层。
     *
     * <p><b>为什么必须同时返回「完整度分层」：</b>
     * 若只返回「缺项 ≤1 的 145 例六项均值」，读者会以为那 145 例
     * 是测得最全的样本。实测显示它们<b>全部只缺凝血一项</b>，
     * 而凝血全库仅 25.9% 有值——这 145 例是「除凝血外都测了」的病人，
     * 不是「六项都测了」的病人。不把这一层显式返回，
     * 图会伪造出一个并不存在的「完整子集」。
     *
     * <p><b>取不到均值时给 null 并写明分母为 0，不给 0：</b>
     * 0 分表示「该项正常」，与「没测」在临床上完全不同。
     *
     * <p><b>为什么用均值而不是箱线图：</b>每项满分 4 分、实测多数落在 0–2，
     * 整数刻度上箱线会退化成 Q1=Q3 的细线。均值 + 满分参照线
     * 在这个取值域上信息更清晰。
     */
    public Map<String, Object> scoreCompare() {
        return scoreCompare(null);
    }

    /**
     * 评分对比（跟随队列筛选，按<b>当前</b>派生批次取数）。
     *
     * <p>与 {@link #scoreCompare(CohortFilter, String)} 传 {@code batch=null} 等价。
     * 保留单参入口是为了既有调用点的签名契约。
     */
    public Map<String, Object> scoreCompare(CohortFilter filter) {
        return scoreCompare(filter, null);
    }

    /**
     * 评分对比（跟随队列筛选 + 指定派生批次）。
     *
     * <p><b>这里有一处必须用子查询而不能直接 JOIN 的理由。</b>
     * {@code derived_sofa} 的唯一键含 {@code algorithm_version} /
     * {@code window_rule} / {@code baseline_rule} / {@code load_batch}，
     * 也就是<b>一次算法改版、一次重装载都会给同一个停留再加一行</b>。
     * 若直接 {@code JOIN derived_sofa d ON d.stay_id = s.id}，
     * 一个停留会按评分版本数扇出成多行，于是：
     * <ul>
     *   <li>{@code COUNT(*)} 数的是「停留×版本」而不是停留数，n 凭空变大；</li>
     *   <li>{@code AVG} 把旧版本的分也算进去，均值被历史版本稀释；</li>
     *   <li>两者都<b>不会报错</b>，图照常画出来。</li>
     * </ul>
     * 故队列筛选作用在「每个停留取最重的一次」的子查询上，
     * 与 {@code Table1Service.selectSql} / {@code DatasetBuilderService.scoreSub}
     * 同一形态。
     *
     * <p><b>但子查询只是「不让一个停留变成多行」，它<b>不</b>决定「取哪一行」。</b>
     * 上一段原本写着「实测当前库只有 1 个版本、1 个批次，扇出尚未发生」——
     * 这句话已经过期，而且它把两类问题混成了一件：
     * <ol>
     *   <li><b>扇出</b>（一个停留变多行）：{@code GROUP BY s.id} 能挡住，
     *       但它是被动的——挡的方式是让 {@code MAX} 在多个候选取一个；</li>
     *   <li><b>取值口径</b>（从哪个批次的候选里取）：{@code MAX} 挡不住，
     *       因为 {@code MAX} 只会告诉你「选大的那个」，不告诉你「该要哪一批」。</li>
     * </ol>
     * 实测（本轮取证）：{@code derived_sofa} 同表<b>并存 3 个批次、每批 6,623 行，
     * 且每个 stay 在三批里都有行</b>；{@code sofa_total} 有 231/6,623 例
     * 在批次间取值不一致（{@code derived_apache2} 1,663 例、{@code derived_kdigo}
     * 133 例）。也就是说 {@code MAX(d.sofa_total)} 已经悄悄变成了
     * <b>「跨三次装载取最大值」</b>——去重手段被拿去兼任取值口径了。
     * 判据：<b>去重/聚合不能兼任取值口径；先钉批次，再聚合。</b>
     *
     * <p><b>现在的做法：</b>在 {@link #sofaSub} 的 {@code derived_sofa} 连接条件上
     * 追加 {@link DerivedSnapshot#filter}（{@code AND d.load_batch = '<批号>'}），
     * 把候选集先压到「一个停留一行」，{@code MAX} 于是回归它原本的唯一职责
     * （兼容同一批次内因算法版本产生的重复行），不再跨批次做选择。
     * 批次由本方法入口解析后经 {@link Scope#batch()} 下发，与队列条件
     * 用的是同一个批号。
     *
     * @param filter 队列条件；{@code null} 等于全院口径
     * @param batch  派生快照批次；{@code null} 表示按当前批次实时解析
     */
    public Map<String, Object> scoreCompare(CohortFilter filter, String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            // 【先钉批次，再谈聚合】本方法最依赖这一句：下面的 sofaSub 与 EXISTS
            // 都直接读 derived_sofa，不钉批次就等于让 MAX 跨 3 个批次取值。
            String pinned = batch != null ? batch : DerivedSnapshot.resolve(c, db);
            Scope scope = Scope.of(filter, db, mysql, pinned);

            // 每个停留取最重的一次（MAX），再按子分逐项取均值。
            // 「最重的一次」与队列筛选「按最差状态判断是否入组」的临床口径一致；
            // 取平均或首条会系统性少筛，且少得没有规律。
            StringBuilder sel = new StringBuilder("SELECT COUNT(*) AS n");
            for (String[] it : SOFA_ITEMS) {
                sel.append(", AVG(").append(it[0]).append(") AS ").append(it[0]);
                sel.append(", COUNT(").append(it[0]).append(") AS ").append(it[0]).append("_cnt");
            }
            sel.append(" FROM (")
                    .append(sofaSub(scope))
                    .append(") d WHERE d.missing_item_count <= ").append(SOFA_USABLE_MISSING);

            List<Map<String, Object>> items = new ArrayList<>();
            long n = 0;
            try (PreparedStatement ps = c.prepareStatement(sel.toString())) {
                // 【必须绑定参数，否则报「Parameter at position 1 is not set」】
                // sofaSub(scope) 里的 andClause 含着队列条件的占位符（"? "）。
                // 漏掉这一句的效果不是「条件失效」，而是整条 SQL 直接报错——
                // 这比其他图「静默按全院算」好一点，但同样只在设了条件时才暴露，
                // 空条件的测试与守卫全部照绿。
                bindAll(ps, scope);
                ps.setQueryTimeout(30);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        n = rs.getLong("n");
                        for (String[] it : SOFA_ITEMS) {
                            Map<String, Object> o = new LinkedHashMap<>();
                            o.put("key", it[0].replace("_score", ""));
                            o.put("label", it[1]);
                            o.put("max", Integer.parseInt(it[2]));
                            // 【wasNull 必须紧跟在 getDouble 之后调用，中间不得插入 any 读取】
                            // wasNull() 报告的是「上一次 getXXX 是否为 SQL NULL」。
                            // 这里原先写成先取 avg、再取 cnt、最后才 wasNull()，
                            // 检查到的其实是 cnt 那一列（恒非空），于是凝血项
                            // 明明一个值都没有（n=0），却返回 value=0.0。
                            // 那正是本类注释里禁止的「把没测显示成 0 分正常」。
                            //
                            // 故本段顺序固定为：取均值 → 立即判空 → 再取分母。
                            double avg = rs.getDouble(it[0]);
                            boolean avgNull = rs.wasNull();
                            long cnt = rs.getLong(it[0] + "_cnt");
                            o.put("value", avgNull ? null : round2(avg));
                            o.put("n", cnt);
                            o.put("missing", n - cnt);
                            items.add(o);
                        }
                    }
                }
            }

            // 完整度分层：让「这 145 例到底是什么」显式可见。
            // 同样走子查询：分层要按停留计，不能按「停留×版本」计。
            List<Map<String, Object>> layers = new ArrayList<>();
            String layerSql = "SELECT missing_item_count AS miss,"
                    + " COUNT(*) AS n, MIN(missing_item_codes) AS codes"
                    + " FROM (" + sofaSub(scope) + ") d"
                    + " GROUP BY missing_item_count ORDER BY missing_item_count";
            try (PreparedStatement ps = c.prepareStatement(layerSql)) {
                bindAll(ps, scope);
                ps.setQueryTimeout(30);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int miss = rs.getInt("miss");
                        String codes = rs.getString("codes");
                        Map<String, Object> o = new LinkedHashMap<>();
                        o.put("missing", miss);
                        o.put("n", rs.getLong("n"));
                        o.put("codes", codes);
                        o.put("label", miss == 0
                                ? "六项齐全"
                                : "缺 " + miss + " 项" + (codes == null ? "" : "（" + codes + "）"));
                        o.put("usable", miss <= SOFA_USABLE_MISSING);
                        layers.add(o);
                    }
                }
            }

            // 队列分母：该筛选条件下全部停留数（与 Table 1 / 漏斗 / 数据集的 n 同数）。
            long cohortTotal = scalarCount(c, "SELECT COUNT(*) AS n"
                    + " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0'" + scope.andClause(), scope);

            // 队列里有 SOFA 评分的停留数（不论缺项多少），用来说明「可用 145 例」的分母来源。
            // 【队列条件必须放在 WHERE 的最后一个 AND 之后】——
            // 本类所有带参查询都靠「整体顺序绑定」，若队列条件后面再跟一个带参数的子句，
            // 参数就会错位；而错位不报错，典型症状是「筛选条件莫名不生效」。
            // 这里把 EXISTS 写在队列条件之前，正是为了守住这个约定。
            //
            // 【EXISTS 里的 derived_sofa 也必须钉批次】
            // 不钉时它是「该 stay 在任一批次里有评分」，与本方法的 n（已钉批次的
            // 缺项 ≤1 例数）不是同一个集合：note 会写成「队列 6,623 例，其中有
            // SOFA 评分 6,623 例，缺项 ≤1 可判读 145 例」，而 6,623 那个数
            // 由三次装载合并而来，解释不了 145 是怎么筛掉的。
            // DerivedSnapshot.filter 内联字面量、不带占位符，
            // 故把片段加在 d.del_flag='0' 之后不会移动任何 '?' 的位置。
            long cohortScored = scalarCount(c, "SELECT COUNT(*) AS n FROM ("
                    + "SELECT s.id FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0'"
                    + " AND EXISTS (SELECT 1 FROM " + db + ".derived_sofa d"
                    + " WHERE d.stay_id = s.id AND d.del_flag = '0'"
                    + DerivedSnapshot.filter("d", scope.batch())
                    + ")"
                    + scope.andClause()
                    + ") t", scope);

            m.put("n", n);
            m.put("items", items);
            m.put("layers", layers);
            m.put("cohortTotal", cohortTotal);
            m.put("cohortScored", cohortScored);
            m.put("scope", scope.describe());
            m.put("scopeEmpty", scope.isEmpty());
            m.put("threshold", SOFA_USABLE_MISSING);
            m.put("unit", "分");
            m.put("note", scoreCompareNote(scope, cohortTotal, cohortScored, n, items));
        } catch (SQLException e) {
            log.error("评分对比查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("items", List.of());
            m.put("layers", List.of());
            m.put("n", 0);
        }
        return m;
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 分档 SQL 表达式。
     *
     * <p><b>只用 {@code CASE WHEN} 与基本比较，无函数差异，故不分方言。</b>
     * 用 {@code los_hours} 已算好的列而不实时折算，正是为了避免
     * {@code TIMESTAMPDIFF}（MySQL）与 {@code DATEDIFF}（DM8）的分歧。
     *
     * <p><b>本表达式与 {@link #bucketKeyAt(int)} / {@link #bucketUpperHours(int)} 共用
     * {@link #BUCKET_DAYS} 一个来源</b>，故「末档边界叫什么名字」与「末档边界是多少小时」
     * 不可能各说一个天数（改 {@link #LOS_MAX_DAYS} 时两者必然同时变）。
     *
     * <p>调用方固定加 {@code los_hours > 0} 过滤，
     * 故本表达式只需处理正时长。
     */
    static String bucketCase() {
        StringBuilder sb = new StringBuilder("CASE");
        for (int i = 0; i < bucketCount() - 1; i++) {
            sb.append(" WHEN los_hours < ").append(bucketUpperHours(i))
                    .append(" THEN '").append(bucketKeyAt(i)).append('\'');
        }
        return sb.append(" ELSE '").append(bucketKeyAt(bucketCount() - 1)).append("' END").toString();
    }

    /** 分档取值 → 中文标签 */
    static String bucketLabel(String bucket) {
        int i = BUCKET_ORDER.indexOf(bucket);
        // 未知取值原样返回而不是猜一个中文名——猜错比显示英文更误导
        if (i < 0) {
            return bucket;
        }
        if (i == 0) {
            return "不足 " + BUCKET_DAYS[0] + " 天";
        }
        if (i == bucketCount() - 1) {
            return "超过 " + BUCKET_DAYS[i - 1] + " 天";
        }
        // 分隔符是 en dash（U+2013）而不是 ASCII 减号：图注与表格里读的是
        // 「30–90 天」这个区间，写成减号会被读成一个负数区间。
        return BUCKET_DAYS[i - 1] + "–" + BUCKET_DAYS[i] + " 天";
    }

    /**
     * 分档档数（= 日界数 + 1）。
     *
     * <p>供导出侧按同一个顺序枚举边界，避免那边自己再写一遍七档。
     */
    public static int bucketCount() {
        return BUCKET_DAYS.length + 1;
    }

    /**
     * 第 {@code i} 档的取值代号，如 {@code "<1d"} / {@code "30-90d"} / {@code ">90d"}。
     *
     * <p><b>这些代号是拼接结果，不在源码里以字面量形式存在</b>——代号里含有天数，
     * 写成字面量就等于把 {@link #BUCKET_DAYS} 的值又抄了一遍。
     */
    public static String bucketKeyAt(int i) {
        if (i == 0) {
            return "<" + BUCKET_DAYS[0] + "d";
        }
        if (i == bucketCount() - 1) {
            return ">" + BUCKET_DAYS[i - 1] + "d";
        }
        return BUCKET_DAYS[i - 1] + "-" + BUCKET_DAYS[i] + "d";
    }

    /**
     * 第 {@code i} 档的小时下界（左闭）。首档为 {@code "0"}。
     *
     * <p>返回值是字符而不是数字：导出侧要把它原样写进 CSV，
     * 而末档的上界是空串（开口），两者需要同一种类型。
     */
    public static String bucketLowerHours(int i) {
        if (i == 0) {
            return "0";
        }
        return String.valueOf(24 * BUCKET_DAYS[i - 1]);
    }

    /**
     * 第 {@code i} 档的小时上界（右开）。末档为 {@code ""}（开口）。
     *
     * <p><b>本方法是「末档边界」的第二个出口</b>：SQL 里
     * {@code WHEN los_hours < 2160} 与导出 CSV 里末档的下界是同一个数，
     * 两者都从这里取，故不可能分叉。
     */
    public static String bucketUpperHours(int i) {
        if (i == bucketCount() - 1) {
            return "";
        }
        return String.valueOf(24 * BUCKET_DAYS[i]);
    }

    /**
     * 结局取值 → 中文标签。
     *
     * <p>与 {@code StayOutcome} 取值一致。未知取值原样返回而不是猜一个
     * 中文名——猜错比显示英文更误导。
     */
    static String outcomeLabel(String raw) {
        return switch (raw) {
            case "discharge" -> "出院";
            case "transfer_ward" -> "转科";
            case "transfer_hospital" -> "转院";
            case "death" -> "死亡";
            case "unknown" -> "未结算";
            case "" -> "结局空白";
            default -> raw;
        };
    }

    /**
     * 评分对比的说明文案。
     *
     * <p>把「这 145 例是什么」写进 note，而不是只留在代码注释里：
     * 前端会原样展示 note，读者看到的是解释，不是一句「缺项 ≤1」。
     */
    private static String scoreCompareNote(Scope scope, long cohortTotal, long cohortScored,
                                          long n, List<Map<String, Object>> items) {
        StringBuilder sb = new StringBuilder();
        sb.append("口径：").append(scope.describe()).append("。");
        if (scope.isEmpty()) {
            // 空条件时的文案必须与改造前逐字一致地表达同一件事：
            // 「纳入 145 例」而不是「队列 6,623 例，其中…」。
            // 理由：这是全院基线口径，读者看的是「有多少人可判读」，
            // 混进一个 6,623 会让分母看起来像 6,623 而图只有 145 根柱的来源。
            sb.append("纳入 ").append(fmt(n)).append(" 例（SOFA 缺项 ≤")
                    .append(SOFA_USABLE_MISSING).append("，与 SofaScore.researchUsable() 同口径）。");
        } else {
            // 有筛选时三层分母都要给：队列总数 → 其中有评分的 → 其中缺项 ≤1 可判读的。
            // 少给任何一层，读者都无法判断「94 例」是筛出来的还是全院的。
            // 【「有评分」这层只在它与队列不等时才写】
            // 实测「停留 ≥3 天」时队列 3,849、有评分也是 3,849，
            // 于是成了「队列 3,849 例，其中有 SOFA 评分 3,849 例」——
            // 同一个数写两遍，读者会以为第二个数是「测得最全」那批。
            sb.append("队列 ").append(fmt(cohortTotal)).append(" 例");
            long unscored = cohortTotal - cohortScored;
            if (unscored > 0) {
                sb.append("，其中有 SOFA 评分 ").append(fmt(cohortScored)).append(" 例")
                        .append("（").append(fmt(unscored)).append(" 例无评分）");
            }
            sb.append("，缺项 ≤").append(SOFA_USABLE_MISSING)
                    .append(" 可判读 ").append(fmt(n))
                    .append(" 例（与 SofaScore.researchUsable() 同口径）。");
        }
        for (Map<String, Object> it : items) {
            if (it.get("value") == null) {
                sb.append("「").append(it.get("label")).append("」在该子集内无任何值，"
                        + "均值留空而不填 0——0 分表示该项正常，与「没测」不是一回事。");
            }
        }
        sb.append("满分参照：每项 4 分、合计 24 分。"
                + "注意「缺项 ≤1」不等于「测得最全」：见下方完整度分层。");
        return sb.toString();
    }

    private static long unknownCount(List<Map<String, Object>> rows) {
        for (Map<String, Object> o : rows) {
            if ("unknown".equals(o.get("key"))) {
                return ((Number) o.get("n")).longValue();
            }
        }
        return 0;
    }

    /**
     * 「每停留取最重一次」的 SOFA 子查询。
     *
     * <p><b>队列条件写在这里，而不是写在子查询外面。</b>两种写法的结果不同：
     * 写在子查询内是「先按队列筛停留，再取每一停留的最重一次」；
     * 写在外面是「先取全库每停留最重一次，再按队列留停留」。
     * 对 SOFA 而言两者等价（队列条件只涉及 dim_stay / dim_patient，
     * 不涉及评分本身），但写在内侧的语义更明确，且将来若加入
     * 「按 SOFA 阈值筛选」条件时，外侧写法<b>会先取全库最重值再比较</b>，
     * 与「按最差状态判断入组」的口径一致——现在就写在内侧，避免日后改动时
     * 没人注意到这个顺序问题。
     *
     * <p>别名统一为 {@code s} / {@code p}：与 {@link CohortFilterSql} 约定一致，
     * 否则编译出来的片段会引用不存在的别名，报错「未知列 s.id」。
     *
     * <p><b>{@code derived_sofa} 的批次钉子写在这里，而不是在子查询外面。</b>
     * 本方法产出的是「一个停留一行」的候选集，{@code MAX} 是它的去重手段。
     * 而 {@code derived_sofa} 按批累积（详见 {@link DerivedSnapshot} 的类注释）：
     * 实测同表 3 个批次并存、每批 6,623 行，每个 stay 在三批里都有行。
     * 若这里不钉批次，候选集就有 3 行/stay，{@code MAX(d.sofa_total)}
     * 便从「去重」退化成了「跨三次装载取最大值」——实测 231/6,623 例的
     * {@code sofa_total} 在批次间不一致，那些停留取到的值谁也没定义过。
     * 钉批次后候选集回到 1 行/stay，{@code MAX} 只剩一个职责：
     * 兼容同一批次内因 {@code algorithm_version} 产生的重复行。
     *
     * <p><b>为什么用已存在的别名 {@code d} 而不新增别名：</b>
     * 这里 {@code derived_sofa} 已经有别名 {@code d}（{@code MAX(d.sofa_total)} 等
     * 十处引用都靠它），再加一层别名会让这些引用全部失效；
     * {@link DerivedSnapshot#filter(String, String)} 只拼
     * {@code " AND d.load_batch = 'X'"}，插在既有 {@code d.del_flag = '0'}
     * 之后即可生效，不引入第二个表别名、也不新增占位符
     * （本类所有查询依赖「参数按整体顺序绑定」，加一个 {@code ?} 会让
     * 后面的队列条件参数全部错位，而错位不报错）。
     */
    private String sofaSub(Scope scope) {
        return "SELECT s.id AS stay_id,"
                + " MAX(d.missing_item_count) AS missing_item_count,"
                + " MAX(d.missing_item_codes) AS missing_item_codes,"
                + " MAX(d.sofa_total) AS sofa_total,"
                + " MAX(d.resp_score) AS resp_score,"
                + " MAX(d.coag_score) AS coag_score,"
                + " MAX(d.liver_score) AS liver_score,"
                + " MAX(d.cardio_score) AS cardio_score,"
                + " MAX(d.cns_score) AS cns_score,"
                + " MAX(d.renal_score) AS renal_score"
                + " FROM " + db + ".dim_stay s"
                + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                // 【先钉批次，再聚合】把批次过滤加在 JOIN 的连接条件里：
                // 候选行在进入 GROUP BY 之前就已被压到单批次，MAX 不再跨批选择。
                + " JOIN " + db + ".derived_sofa d ON d.stay_id = s.id AND d.del_flag = '0'"
                + DerivedSnapshot.filter("d", scope.batch())
                + " WHERE s.del_flag = '0'" + scope.andClause()
                + " GROUP BY s.id";
    }

    private static long scalarCount(Connection c, String sql) throws SQLException {
        return scalarCount(c, sql, null);
    }

    /**
     * 带参数的计数。
     *
     * <p><b>参数顺序必须与 {@link CohortFilterSql.Compiled#params()} 一致：</b>
     * 编译结果是「所有条件按出现顺序拼接」，故绑定也只能整体顺序绑定。
     * 本类的所有计数查询都把队列条件放在 WHERE 的<b>最后一个</b>
     * {@code AND} 之后，故绑定顺序天然对齐；若哪天有人在队列条件后面
     * 再加一个带参数的子句，就必须改为分段记录参数，否则参数会错位——
     * 而错位不报错的典型症状是「筛选条件莫名失效」。
     */
    private static long scalarCount(Connection c, String sql, Scope scope) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            if (scope != null) {
                bindAll(ps, scope);
            }
            ps.setQueryTimeout(30);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /** 把队列条件的参数整体绑定到语句上 */
    private static void bindAll(PreparedStatement ps, Scope scope) throws SQLException {
        if (scope == null) {
            return;
        }
        int i = 1;
        for (Object v : scope.sql().params()) {
            ps.setObject(i++, v);
        }
    }

    /**
     * 停留时长图的图注。
     *
     * <p><b>必须写明「条件」与「两级分母」。</b>这张图会随筛选条件变化，
     * 而导出的 PNG 离开页面之后就只剩这张图本身——不带条件，
     * 读者无法知道这 3,849 例是筛出来的还是全部。
     * 空条件时明确写「全院（未设筛选）」，避免读者以为「忘了写条件」。
     */
    private static String losNote(Scope scope, long cohortTotal, long figTotal,
                                  long counted, long missing, long nonPositive, long overMax) {
        StringBuilder sb = new StringBuilder();
        sb.append("口径：").append(scope.describe()).append("。");
        if (scope.isEmpty()) {
            sb.append("分母 ").append(fmt(figTotal)).append(" 例（del_flag=0 且有入科时间）。");
        } else {
            // 有筛选时必须同时给出两个分母并解释差额。
            // 只给图分母，读者会拿它当「筛出来多少人」，与队列页的 total 对不上；
            // 只给队列分母，读者会误以为所有筛出来的停留都进了图。
            // 【差额为 0 时不能写「其中 N 例」】
            // 实测「停留 ≥3 天」时队列 3,849 且全部有入科时间，
            // 于是成了「队列 3,849 例，其中 3,849 例有入科时间」——
            // 同一个数写两遍，读者会以为第二个数是别的口径
            // （比如患者数、或「测得最全」那批）。而这句话会进论文图注。
            long noIn = cohortTotal - figTotal;
            sb.append("队列 ").append(fmt(cohortTotal)).append(" 例");
            if (noIn > 0) {
                sb.append("，其中 ").append(fmt(figTotal)).append(" 例有入科时间、可进本图（")
                        .append(fmt(noIn)).append(" 例缺入科时间，无法分档故不进图）");
            } else {
                sb.append("，全部有入科时间、可进本图");
            }
            sb.append("。");
        }
        sb.append("时长缺失 ").append(fmt(missing)).append(" 例、时长 ≤0 的 ")
                .append(fmt(nonPositive)).append(" 例（出科早于入科或零时长）"
                        + "均单独计数、不进任一分档；")
                .append("超过 ").append(LOS_MAX_DAYS).append(" 天的 ")
                .append(fmt(overMax)).append(" 例落在末档而不展开。");
        // 【末句不能再写「其余 99.6%」，与 ChartExportService 同一理由】
        // 那个比例是全院 6,515 例的实测值。筛选后样本不同，沿用就是搬来一个
        // 无法核对的数字，而它会被当作这批人的事实写进图注、甚至论文。
        // 但直接删掉也不行：全院口径下这个理由本身是成立的，读者需要知道
        // 为什么不按时长展开。所以只在空条件时附这句实测比例。
        if (scope.isEmpty()) {
            sb.append("实测最长 641 天；全院实测：落在 90 天内的占 99.6%，"
                    + "按时长展开会把其余各档压成细柱。");
        } else {
            sb.append("实测最长 641 天，按时长展开会把其余各档压成细柱。");
        }
        return sb.toString();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmt(long n) {
        return String.format("%,d", n);
    }
}

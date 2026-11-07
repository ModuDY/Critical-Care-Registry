package com.ccr.web.stats;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.QueryDialect;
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
    static final int LOS_MAX_DAYS = 90;

    /** SOFA 完整度阈值：与 {@code SofaScore.researchUsable()} 一致（缺项 ≤1） */
    static final int SOFA_USABLE_MISSING = 1;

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

    /** 分档的稳定顺序。DB 分组返回的顺序不保证，排序放到 Java 侧 */
    static final List<String> BUCKET_ORDER = List.of(
            "<1d", "1-3d", "3-7d", "7-14d", "14-30d", "30-90d", ">90d");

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
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            String bucketExpr = bucketCase();

            String sql = "SELECT " + bucketExpr + " AS bucket, COUNT(*) AS n"
                    + " FROM " + db + ".dim_stay"
                    + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL"
                    + " AND los_hours > 0"
                    + " GROUP BY " + bucketExpr;

            long counted = 0;
            long overMax = 0;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setQueryTimeout(30);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String bucket = rs.getString("bucket");
                        long n = rs.getLong("n");
                        counted += n;
                        if (">90d".equals(bucket)) {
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

            String base = " FROM " + db + ".dim_stay"
                    + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL";

            long total = scalarCount(c, "SELECT COUNT(*) AS n" + base);
            long missing = scalarCount(c, "SELECT COUNT(*) AS n" + base
                    + " AND los_hours IS NULL");
            long nonPositive = scalarCount(c, "SELECT COUNT(*) AS n" + base
                    + " AND los_hours <= 0");

            m.put("buckets", rows);
            m.put("total", total);
            m.put("counted", counted);
            m.put("missing", missing);
            m.put("nonPositive", nonPositive);
            m.put("overMax", overMax);
            m.put("maxDays", LOS_MAX_DAYS);
            m.put("unit", "例");
            m.put("note", "分母 " + fmt(total) + " 例（del_flag=0 且有入科时间）。"
                    + "时长缺失 " + fmt(missing) + " 例、时长 ≤0 的 " + fmt(nonPositive)
                    + " 例（出科早于入科或零时长）均单独计数、不进任一分档；"
                    + "超过 " + LOS_MAX_DAYS + " 天的 " + fmt(overMax)
                    + " 例落在末档而不展开——实测最长 641 天，"
                    + "按时长展开会把其余 99.6% 压成一条细柱。");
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
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        try (Connection c = registry.getResearch().getConnection()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            String sql = "SELECT COALESCE(outcome, '') AS outcome, COUNT(*) AS n"
                    + " FROM " + db + ".dim_stay"
                    + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL"
                    + " GROUP BY outcome ORDER BY n DESC";

            long total = 0;
            long death = 0;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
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

            m.put("rows", rows);
            m.put("total", total);
            m.put("settled", settled);
            m.put("death", death);
            m.put("mortality", settled == 0 ? null : round2(death * 100.0 / settled));
            m.put("unit", "例");
            m.put("note", "分母 " + fmt(total) + " 例（del_flag=0 且有入科时间）。"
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
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);

            StringBuilder sel = new StringBuilder("SELECT COUNT(*) AS n");
            for (String[] it : SOFA_ITEMS) {
                sel.append(", AVG(").append(it[0]).append(") AS ").append(it[0]);
                sel.append(", COUNT(").append(it[0]).append(") AS ").append(it[0]).append("_cnt");
            }
            sel.append(" FROM ").append(db).append(".derived_sofa")
                    .append(" WHERE missing_item_count <= ").append(SOFA_USABLE_MISSING);

            List<Map<String, Object>> items = new ArrayList<>();
            long n = 0;
            try (PreparedStatement ps = c.prepareStatement(sel.toString())) {
                ps.setQueryTimeout(30);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        n = rs.getLong("n");
                        for (String[] it : SOFA_ITEMS) {
                            Map<String, Object> o = new LinkedHashMap<>();
                            o.put("key", it[0].replace("_score", ""));
                            o.put("label", it[1]);
                            o.put("max", Integer.parseInt(it[2]));
                            // 【wasNull 必须紧跟在 getDouble 之后调用，中间不得插入任何读取】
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

            // 完整度分层：让「这 145 例到底是什么」显式可见
            List<Map<String, Object>> layers = new ArrayList<>();
            String layerSql = "SELECT missing_item_count AS miss,"
                    + " COUNT(*) AS n, MIN(missing_item_codes) AS codes"
                    + " FROM " + db + ".derived_sofa"
                    + " GROUP BY missing_item_count ORDER BY missing_item_count";
            try (PreparedStatement ps = c.prepareStatement(layerSql)) {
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

            m.put("n", n);
            m.put("items", items);
            m.put("layers", layers);
            m.put("threshold", SOFA_USABLE_MISSING);
            m.put("unit", "分");
            m.put("note", scoreCompareNote(n, items));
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
     * <p>调用方固定加 {@code los_hours > 0} 过滤，
     * 故本表达式只需处理正时长。
     */
    static String bucketCase() {
        return "CASE"
                + " WHEN los_hours < " + 24 + " THEN '<1d'"
                + " WHEN los_hours < " + 24 * 3 + " THEN '1-3d'"
                + " WHEN los_hours < " + 24 * 7 + " THEN '3-7d'"
                + " WHEN los_hours < " + 24 * 14 + " THEN '7-14d'"
                + " WHEN los_hours < " + 24 * 30 + " THEN '14-30d'"
                + " WHEN los_hours < " + 24 * LOS_MAX_DAYS + " THEN '30-90d'"
                + " ELSE '>90d' END";
    }

    /** 分档取值 → 中文标签 */
    static String bucketLabel(String bucket) {
        return switch (bucket) {
            case "<1d" -> "不足 1 天";
            case "1-3d" -> "1–3 天";
            case "3-7d" -> "3–7 天";
            case "7-14d" -> "7–14 天";
            case "14-30d" -> "14–30 天";
            case "30-90d" -> "30–90 天";
            case ">90d" -> "超过 90 天";
            default -> bucket;
        };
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
    private static String scoreCompareNote(long n, List<Map<String, Object>> items) {
        StringBuilder sb = new StringBuilder();
        sb.append("纳入 ").append(fmt(n)).append(" 例（SOFA 缺项 ≤")
                .append(SOFA_USABLE_MISSING).append("，与 SofaScore.researchUsable() 同口径）。");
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

    private static long scalarCount(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(30);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmt(long n) {
        return String.format("%,d", n);
    }
}

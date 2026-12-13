package com.ccr.web.stats.export;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.stats.pack.Stamp;
import com.ccr.web.stats.ChartService;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 图表导出服务：把 {@link ChartService} 的取数结果排成 Figure，再交给格式后端。
 *
 * <p><b>为什么导出要重新取数而不复用 HTTP 响应：</b>接口响应里带着
 * {@code placeholder / error} 这类传输层字段，也带着给前端用的短标签；
 * 而导出需要的是完整的类目标签、分母、口径说明，还要把「无值」表达成
 * 画布上的空心框。两边的形状不同，硬复用会让导出层开始判断「这个字段
 * 是不是空的」——那等于把报表逻辑复制一份。故本类只依赖
 * {@link ChartService} 的方法签名与它返回的语义字段。
 *
 * <p><b>导出必须带上绘图数据（方案 §5.5 第 3 条）。</b>图片只能读结论，
 * 数据才能复核。{@link #dataCsv} 输出与图上完全一致的数值，
 * 并且把分母/缺失/排除一并写进注释头——只给「柱高」的数据表，
 * 拿到的人无法判断那些柱子对应多少人。
 *
 * <p><b>取数失败不产出一张空图。</b>{@code error} 非空时直接抛
 * {@link ExportRefused}，由控制器返回 400。导出半张图比导出失败更糟：
 * 空白图会被当成「这批数据确实没有」。
 */
@Service
public class ChartExportService {

    /** 本轮支持的三张图。key 与前端/接口一致 */
    public static final List<String> KEYS = List.of("los", "outcome", "score");

    private final ChartService charts;

    public ChartExportService(ChartService charts) {
        this.charts = charts;
    }

    /**
     * 一张图的构建结果：画布 + 数据表 + 文件名与标题 + <b>取数原文</b>。
     *
     * <p><b>为什么带 {@code source}（第六个字段是后加的）：</b>研究包的一致性校验
     * 要的是聚合值（{@code cohortTotal} / {@code counted} / {@code settled} /
     * {@code cohortScored} / {@code n}），而它们<b>只存在于取数返回的 Map 里</b>，
     * {@code Figure} 与 {@code csv} 都只是它们的投影。若校验侧再调一次
     * {@code ChartService} 拿这些数，就违反了「checking 与 building 共用同一
     * 快照实例、building 零查询」（架构判断 3）——两次取数之间数据可能被重算，
     * 于是「包里写的分母」与「校验用的分母」不是同一批人。
     *
     * <p>另一个选择是把三个 Map 单独存在 {@code PackSnapshot} 里，代价是
     * 「同一批数字存两处」：一处是 {@code Built}（画图用），一处是快照字段
     * （校验用）。两份必然在某人只改一处时分叉。故把原文挂在 {@code Built} 上，
     * 只有一份。
     *
     * <p>它不参与任何字节输出，故不影响既有导出的 PNG/SVG/PDF/CSV。
     */
    public record Built(String key, Figure figure, String title,
                        String csvName, String csv, Map<String, Object> source) {
    }

    /** 导出被拒（取数失败或不支持的图） */
    public static class ExportRefused extends RuntimeException {
        public ExportRefused(String message) {
            super(message);
        }
    }

    /**
     * 构建一张图（页面导出路径：不带标识行）。
     *
     * <p>签名与字节都不得改动：既有「导出」按钮与全部历史基线都基于这条路径。
     * 需要标识行（包内 12 件图件）时走 {@link #build(String, CohortFilter, Stamp)}
     * 或 {@link #restamp}。
     *
     * <p><b>本入口固定等价于 {@code build(key, filter, null)}：按<b>当前</b>派生批次取数。</b>
     * {@code null} 不是「不按批次过滤」，而是「批号现在还不知道」——批号只能从
     * 研究库里读出（{@code DerivedSnapshot.resolve} 要开连接、要跨四张派生表求交集），
     * 导出层在拿不到连接时无法确定它，故把解析推迟到 {@code ChartService} 内。
     *
     * <p>第三参转型 {@code (String)} 是必需的：本类的三参重载有两个
     * （{@code Stamp} 与 {@code String}），第三参传 {@code null} 时不转型无法确定目标。
     *
     * @param key    {@code los / outcome / score}
     * @param filter 队列筛选条件；{@code null} 或空条件等于全院口径
     */
    public Built build(String key, CohortFilter filter) {
        return build(key, filter, (String) null);
    }

    /**
     * 构建一张图，并<b>固定到指定的派生快照批次</b>。研究包重建路径用这条。
     *
     * <p><b>为什么需要显式批次：</b>派生表按批次累积（{@code DerivedLoadTemplate}
     * 每次只删本批），实测 {@code derived_sofa} 同表并存 3 个批次、每批 6,623 行，
     * 且每个 stay 在三批里都有行。包一旦生成，里面的图与数就是「某一批」的快照；
     * 事后重算派生表会新增批次，若重建时按「当前批次」取数，同一份包重跑两次
     * 会得到两份不同的数——那样 {@code compute_fingerprint} 就失去了意义。
     * 故出包侧必须把 {@code research_dataset.snapshot_batch} 原样传进来。
     *
     * <p><b>{@code batch} 的取值：</b>来自 {@code research_dataset.snapshot_batch}
     * （出包侧写进数据集快照的那个批号）；{@code null} 表示「按当前批次实时解析」，
     * 即页面导出这类没有冻结版本可依的调用。
     *
     * @param key    {@code los / outcome / score}
     * @param filter 队列筛选条件；{@code null} 或空条件等于全院口径
     * @param batch  派生快照批次；{@code null} 表示按当前批次实时解析
     */
    public Built build(String key, CohortFilter filter, String batch) {
        return switch (key) {
            case "los" -> buildLos(filter, batch);
            case "outcome" -> buildOutcome(filter, batch);
            case "score" -> buildScore(filter, batch);
            default -> throw new ExportRefused(
                    "不支持的图表「" + key + "」，可选：" + String.join(" / ", KEYS));
        };
    }

    /** 全院口径构建（保留原签名，避免既有调用点与测试被迫改动） */
    public Built build(String key) {
        return build(key, null);
    }

    /**
     * 取数 + 画图 + 标识行。包内用这条。
     *
     * <p><b>为什么实现成 {@code restamp(build(key, filter), stamp)} 而不是另写一遍
     * 「取数 + 画图」：</b>两条路径的图注必然分叉，而分叉的表现是
     * 「页面导出的图没有指纹、包里的图有」——接收方会以为两个文件不同源。
     * 写成转调，「取数与画图」就只有一条路径。
     */
    public Built build(String key, CohortFilter filter, Stamp stamp) {
        return restamp(build(key, filter), stamp);
    }

    /**
     * 零取数重排版：拿一份已取数的 {@link Built}，用它的 {@code source}
     * 重画一次（可带标识行）。
     *
     * <p><b>为什么必须存在这条路径：</b>{@code compute_fingerprint} 的输入包含
     * 取数结果（{@code total} / {@code rows} / {@code cohortTotal} 等），
     * 故它只能在取数<b>之后</b>算出来；而图注要在画的时候写进去。
     * 顺序是「取数 → 算指纹 → 画图」，故「已有数、重画一次」是必需的。
     * 若让包侧自己再调一次 {@code build()}，就违反了「checking 与 building
     * 共用同一快照实例、building 零查询」——两次取数之间数据可能被重算，
     * 于是「包里的图」与「包里的数」不是同一批人。
     *
     * <p><b>本方法不许访问 {@code charts}</b>。它只读 {@code fetched.source()}。
     * 这条由 {@code ChartExportGuardTest} 的「一调就抛的替身」守卫把关：
     * {@code ChartService} 的任何方法被调用都会让那条测试红。
     *
     * @param fetched 已取数的构建结果；{@code null} 直接拒绝（NULL 画不出图）
     * @param stamp   标识行；{@code null} 表示不写（此时与 {@code build(key, filter)} 字节相同）
     */
    public Built restamp(Built fetched, Stamp stamp) {
        if (fetched == null) {
            throw new ExportRefused(
                    "restamp 需要一份已取数的构建结果，收到 null。"
                            + "包内图件必须复用同一快照的取数结果，不得重新取数。");
        }
        return renderSnapshot(fetched.key(), fetched.source(), stamp);
    }

    public Built renderSnapshot(String key, Map<String, Object> source, Stamp stamp) {
        String stampLine = stamp == null ? null : stamp.line();
        return switch (key) {
            case "los" -> renderLos(source, stampLine, stamp);
            case "outcome" -> renderOutcome(source, stampLine, stamp);
            case "score" -> renderScore(source, stampLine, stamp);
            default -> throw new ExportRefused("不支持的图表「" + key + "」");
        };
    }

    // ------------------------------------------------------------ 停留时长分布

    /**
     * 取数那一步。画图在 {@link #renderLos}，两者分开的理由见 {@link #restamp}。
     *
     * @param batch 派生快照批次；{@code null} 交给 {@code ChartService} 按当前批次解析
     */
    private Built buildLos(CohortFilter filter, String batch) {
        Map<String, Object> r = charts.losDistribution(filter, batch);
        requireNoError(r, "停留时长分布");
        return renderLos(r, null, null);
    }

    /**
     * 画图 + 数据表。
     *
     * <p><b>本方法只读 {@code r}，不调 {@code charts}。</b>所有用到的值都来自
     * {@code r}（即取数接口的原始返回），没有一个是在这里重算的——
     * 重算等于同一个数两个来源，那正是本包最不能接受的事。
     *
     * @param stampLine 标识行（图注最后一行）；{@code null} 表示不写
     * @param stamp     {@code Stamp} 原文，用于把前 16 位写进 CSV 首部；{@code null} 不写
     */
    private Built renderLos(Map<String, Object> r, String stampLine, Stamp stamp) {
        List<Map<String, Object>> buckets = maps(r.get("buckets"));
        List<String> cats = new ArrayList<>();
        List<Double> vals = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Map<String, Object> b : buckets) {
            cats.add(String.valueOf(b.get("label")));
            long n = ((Number) b.get("n")).longValue();
            vals.add((double) n);
            labels.add(ChartFigure.fmt(n));
        }

        long total = num(r.get("total"));
        long cohortTotal = num(r.get("cohortTotal"));
        long counted = num(r.get("counted"));
        long missing = num(r.get("missing"));
        long nonPositive = num(r.get("nonPositive"));
        long overMax = num(r.get("overMax"));
        int maxDays = (int) num(r.get("maxDays"));
        String scope = String.valueOf(r.get("scope"));

        // 【图注与副标题都要带口径】
        // 导出的 PNG/PDF 会离开页面被单独转发、贴进 Word。图里没有条件，
        // 读者无法判断这 3,849 例是筛出来的还是全部——而这两种情况
        // 在论文里对应完全不同的样本描述。副标题写「队列 n=…」而不是
        // 只写「n=…」，也是为了让缩略图尺寸下仍能看出这是子集。
        // 【副标题只在两级分母不相等时才并列写两个数】
        // 实测「停留 ≥3 天」时队列也是 3,849、图分母也是 3,849，
        // 于是副标题成了「n = 3,849 次 ICU 停留（队列 3,849 例）」——
        // 同一个数写两遍，读者会以为其中一个是别的什么东西（比如患者数）。
        // 两个分母相等时只写一个，把「这是队列口径」交给后面的图注说清楚。
        boolean twoLevels = cohortTotal > 0 && cohortTotal != total;
        String subtitle = Boolean.TRUE.equals(r.get("scopeEmpty"))
                ? "n = " + ChartFigure.fmt(total) + " 次 ICU 停留（全院口径）"
                : twoLevels
                    ? "n = " + ChartFigure.fmt(total) + " 次 ICU 停留（队列 "
                        + ChartFigure.fmt(cohortTotal) + " 例）"
                    : "n = " + ChartFigure.fmt(total) + " 次 ICU 停留（队列口径）";

        // 【图注必须复用 ChartService 产出的那一份，不得在导出侧另写一份】
        // 本轮实测踩到这个坑：我给导出侧改成「只在全院口径下才引 99.6%」，
        // 而 ChartService 里另有一份字面量相同的图注没跟着改，
        // 结果页面上写着 99.6%、导出的 PNG 里没有——同一张图两种说法。
        // 两份文案一旦分叉，谁也不会发现，因为两边单独看都通顺。
        // 故导出侧只补充「图离开页面后必须自足」的部分（副标题、数据表），
        // 图注正文一律取接口返回值。
        String note = String.valueOf(r.get("note"));

        Figure f = ChartFigure.bars("停留时长分布", subtitle, cats, vals, labels, note,
                stampLine);

        // 绘图数据：与图上柱高完全一致，另附三个排除量
        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,停留时长分布\n");
        // 【指纹行在「# 图表」之后、「# 口径」之前】
        // 身份比口径更基本：口径说的是「这批人是按什么条件筛的」，
        // 指纹说的是「这是哪一份数据」——先确定是哪一份，再谈它按什么筛。
        // 只在 stamp 非空时写，故既有导出路径的 CSV 逐字节不变。
        if (stamp != null) {
            csv.append("# 计算指纹,").append(stamp.fingerprint16()).append('\n');
        }
        // 【条件必须进数据表首部】
        // 数据表会被直接贴进 R/SPSS，贴进去之后没人再回头看一眼图注。
        // 条件不在这张表里，后续复现时无从知道这份数据对应哪批人。
        csv.append("# 口径,").append(csvSafe(scope)).append('\n');
        csv.append("# 分母,").append(total).append(",次停留（del_flag=0 且有入科时间）\n");
        csv.append("# 队列分母,").append(cohortTotal).append(",次停留（该筛选条件下的全部）\n");
        csv.append("# 进图,").append(counted).append('\n');
        csv.append("# 时长缺失,").append(missing).append("\n");
        csv.append("# 时长≤0,").append(nonPositive).append("\n");
        csv.append("# 超").append(maxDays).append("天,").append(overMax).append("\n");
        if (Boolean.TRUE.equals(r.get("synthetic"))) {
            csv.append("# 说明,达到 ").append(maxDays).append(" 天的记录并入末档\n");
        } else {
            csv.append("# 说明,超过 ").append(maxDays).append(" 天并入末档不展开（实测最长 641 天）\n");
        }
        csv.append("档位,区间小时数下限,区间小时数上限,例数,占分母比%\n");
        appendLosRows(csv, buckets, total);

        return new Built("los", f, "停留时长分布", "los.csv", csv.toString(), r);
    }

    private void appendLosRows(StringBuilder csv, List<Map<String, Object>> buckets,
                               long total) {
        // 档位边界写进数据表：只有「<1d」这种标签时，读者无法知道 1 天的
        // 边界是 24 小时还是 24.0001 小时，复现时对不上。
        //
        // 【边界从 ChartService 派生，本文件不写任何天数或小时数】
        // 原先这里手写了七对字面量，其中末档的 2160 = 24 × 90 是 LOS_MAX_DAYS 的
        // 第二份副本。改阈值时 SQL 的末档边界会跟着变、这份 CSV 不会，于是同一份
        // los.csv 里图注（读常量）与数据表（读字面量）各说一个天数区间，
        // 而两边看起来都对——没有断言能发现，因为两边都「自洽」。
        Map<String, String[]> edges = new LinkedHashMap<>();
        for (int i = 0; i < ChartService.bucketCount(); i++) {
            edges.put(ChartService.bucketKeyAt(i),
                    new String[]{ChartService.bucketLowerHours(i), ChartService.bucketUpperHours(i)});
        }
        for (Map<String, Object> b : buckets) {
            String bucket = String.valueOf(b.get("bucket"));
            long n = ((Number) b.get("n")).longValue();
            String[] e = edges.getOrDefault(bucket, new String[]{"", ""});
            String pctVal = total == 0 ? "" : String.format(Locale.ROOT, "%.2f",
                    n * 100.0 / total);
            csv.append(b.get("label")).append(',')
                    .append(e[0]).append(',').append(e[1]).append(',')
                    .append(n).append(',').append(pctVal).append('\n');
        }
    }

    // ------------------------------------------------------------ 结局构成

    /**
     * 取数那一步。画图在 {@link #renderOutcome}。
     *
     * @param batch 派生快照批次；{@code null} 交给 {@code ChartService} 按当前批次解析
     */
    private Built buildOutcome(CohortFilter filter, String batch) {
        Map<String, Object> r = charts.outcomeMix(filter, batch);
        requireNoError(r, "结局构成");
        return renderOutcome(r, null, null);
    }

    /** 画图 + 数据表。只读 {@code r}，不调 {@code charts}（理由见 {@link #restamp}） */
    private Built renderOutcome(Map<String, Object> r, String stampLine, Stamp stamp) {
        List<Map<String, Object>> rows = maps(r.get("rows"));
        List<String> cats = new ArrayList<>();
        List<Double> vals = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Map<String, Object> o : rows) {
            cats.add(String.valueOf(o.get("label")));
            long n = ((Number) o.get("n")).longValue();
            vals.add((double) n);
            labels.add(ChartFigure.fmt(n));
        }

        long total = num(r.get("total"));
        long settled = num(r.get("settled"));
        long death = num(r.get("death"));
        Double mortality = r.get("mortality") instanceof Number nm
                ? nm.doubleValue() : null;
        String scope = String.valueOf(r.get("scope"));

        String subtitle = Boolean.TRUE.equals(r.get("scopeEmpty"))
                ? "n = " + ChartFigure.fmt(total) + " 次 ICU 停留（全院口径）"
                : "n = " + ChartFigure.fmt(total) + " 次 ICU 停留（队列口径）";

        // 【图注复用接口返回的那一份，与 los 同一理由】
        // 导出侧另写一份时，两边文案会各自演化：本轮实测就是导出侧仍写
        // 「分母 3,849 例（del_flag=0 且有入科时间）」，而在筛选条件下
        // 这 3,849 例是条件筛出来的，与 del_flag 无关——
        // 两边单独看都通顺，合起来就是同一张图两种口径描述。
        String note = String.valueOf(r.get("note"));

        Figure f = ChartFigure.bars("结局构成", subtitle, cats, vals, labels, note, stampLine);

        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,结局构成\n");
        if (stamp != null) {
            csv.append("# 计算指纹,").append(stamp.fingerprint16()).append('\n');
        }
        csv.append("# 口径,").append(csvSafe(scope)).append('\n');
        csv.append("# 分母,").append(total).append(",次停留\n");
        csv.append("# 已结算,").append(settled).append(",death + 其他已结算\n");
        csv.append("# 死亡,").append(death).append('\n');
        csv.append("# 死亡率,").append(ChartFigure.pct(mortality))
                .append(",分母为已结算 ").append(settled).append('\n');
        csv.append("# 说明,未结算不计入死亡率分母；unknown 单列不合并\n");
        csv.append("结局编码,结局标签,例数,占分母比%\n");
        for (Map<String, Object> o : rows) {
            long n = ((Number) o.get("n")).longValue();
            String pctVal = total == 0 ? "" : String.format(Locale.ROOT, "%.2f",
                    n * 100.0 / total);
            csv.append(o.get("key")).append(',')
                    .append(o.get("label")).append(',')
                    .append(n).append(',').append(pctVal).append('\n');
        }

        return new Built("outcome", f, "结局构成", "outcome.csv", csv.toString(), r);
    }

    // ------------------------------------------------------------ SOFA 子分

    /**
     * 取数那一步。画图在 {@link #renderScore}。
     *
     * <p>本图的取数最依赖批次：{@code derived_sofa} 多批次并存时，
     * 「每停留取最重一次」的 {@code MAX} 会跨批次取值。批次由这里传下去。
     *
     * @param batch 派生快照批次；{@code null} 交给 {@code ChartService} 按当前批次解析
     */
    private Built buildScore(CohortFilter filter, String batch) {
        Map<String, Object> r = charts.scoreCompare(filter, batch);
        requireNoError(r, "评分分项");
        return renderScore(r, null, null);
    }

    /**
     * 画图 + 数据表。只读 {@code r}，不调 {@code charts}（理由见 {@link #restamp}）。
     *
     * <p>注意本方法里的 {@code fullCount} / {@code layerTotal} 是<b>对
     * {@code r.get("layers")} 的求和</b>，不是另一次取数：它们由返回 Map 里的
     * 分层数组派生。这类「派生但同源」的算法留在这一层是安全的，
     * 因为它与取数侧用的是同一份 {@code layers} 数组，没有第二个来源。
     */
    private Built renderScore(Map<String, Object> r, String stampLine, Stamp stamp) {
        List<Map<String, Object>> items = maps(r.get("items"));
        List<String> cats = new ArrayList<>();
        List<Double> vals = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Map<String, Object> it : items) {
            cats.add(String.valueOf(it.get("label")));
            Object v = it.get("value");
            // value 为 null 表示「该项在该子集内一个值都没有」。绝不能写成 0：
            // 0 分表示该项正常，与「没测」在临床上完全不同
            vals.add(v instanceof Number nv ? nv.doubleValue() : null);
            long cnt = num(it.get("n"));
            labels.add(v == null ? null : ChartFigure.fmt(cnt) + " 例");
        }

        long n = num(r.get("n"));
        // 满分从 items 的 max 字段取，不硬编码：SOFA 每项上限 4 分是数据给出的
        // 事实，写死在导出层会让「换一套评分」时图上的参考线悄悄错位
        int fullMark = 0;
        for (Map<String, Object> it : items) {
            fullMark = Math.max(fullMark, (int) num(it.get("max")));
        }
        if (fullMark <= 0) {
            fullMark = 4;
        }
        String baseNote = String.valueOf(r.get("note"));
        // 【必须改写这句「见下方完整度分层」】
        // 它来自 ChartService 的页面图注，指的是 charts.html 里表格下方那张
        // 分层表。而导出的 PNG/PDF 里没有那张表——图被单独转发、贴进 Word 后，
        // 这句话指向一片空白。读者会以为导出漏了内容，或者去找一个不存在的东西。
        // 故导出侧改为把结论直接说完，且覆盖率由实测数据算出而非写死。
        long layerTotal = 0;
        long fullCount = 0;
        for (Map<String, Object> l : maps(r.get("layers"))) {
            long ln = num(l.get("n"));
            layerTotal += ln;
            if (num(l.get("missing")) == 0) {
                fullCount = ln;
            }
        }
        baseNote = baseNote.replace("注意「缺项 ≤1」不等于「测得最全」：见下方完整度分层。",
                "注意「缺项 ≤1」不等于「测得最全」：全库六项齐全仅 "
                        + ChartFigure.fmt(fullCount) + " 例（"
                        + pctOf(fullCount, layerTotal) + "），"
                        + "故本图样本是「除缺项最少的那批」而非「测得最全」。");

        // 【不得再拼一次「口径：」】
        // baseNote 自己就以「口径：…。」开头（它来自 ChartService），
        // 前面再写一次会让导出的图注读成
        // 「口径：停留天数：≥3。n = 94 次停留。…口径：停留天数：≥3。队列 3,849 例…」
        // ——像两段图注被拼在一起，读者不知道哪一段才是正经的分母说明。
        // 故导出侧只补「空心框的含义」这一句离页必需信息。
        String note = "n = " + ChartFigure.fmt(n) + " 次停留。"
                + "基线处的空心框表示该项在本子集内无任何取值。"
                + baseNote;

        Figure f = ChartFigure.barsWithRef("SOFA 器官功能分项均值",
                "n = " + ChartFigure.fmt(n) + " 次 ICU 停留", cats, vals, labels,
                fullMark, "该项满分 " + fullMark + " 分", note, stampLine);

        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,SOFA 器官功能分项均值\n");
        if (stamp != null) {
            csv.append("# 计算指纹,").append(stamp.fingerprint16()).append('\n');
        }
        csv.append("# 口径,").append(csvSafe(String.valueOf(r.get("scope")))).append('\n');
        // 队列分母与「其中有评分」也要进表：只写 n=94 时，
        // 拿到数据的人无法知道该筛选条件下原本有多少人、有多少人有评分。
        csv.append("# 队列分母,").append(num(r.get("cohortTotal")))
                .append(",次停留（该筛选条件下的全部）\n");
        csv.append("# 队列有评分,").append(num(r.get("cohortScored")))
                .append(",次停留（其中有任一 SOFA 评分）\n");
        csv.append("# 分母,").append(n).append(Boolean.TRUE.equals(r.get("synthetic"))
                ? ",次代表停留（六项齐全）\n" : ",次停留（缺项 ≤1）\n");
        csv.append("# 满分,").append(fullMark).append(",单项上限\n");
        csv.append("# 说明,value 为空表示该子集内该项无任何取值；0 分表示该项正常，两者不可互换\n");
        csv.append("器官系统,子分均值,有值例数,该项满分\n");
        for (Map<String, Object> it : items) {
            Object v = it.get("value");
            csv.append(it.get("label")).append(',')
                    .append(v == null ? "" : String.valueOf(v)).append(',')
                    .append(num(it.get("n"))).append(',')
                    .append(fullMark).append('\n');
        }

        return new Built("score", f, "SOFA 器官功能分项均值", "score.csv",
                csv.toString(), r);
    }

    // ------------------------------------------------------------ 辅助

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object o) {
        if (o instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object e : list) {
                if (e instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        return List.of();
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    /** 占比文案。分母为 0 时返回「不可计算」而不是 0%——后者是虚假的确定性 */
    private static String pctOf(long part, long whole) {
        if (whole <= 0) {
            return "不可计算";
        }
        return String.format(Locale.ROOT, "%.1f%%", part * 100.0 / whole);
    }

    /**
     * 把条件文本转成可安全嵌入注释行的形式。
     *
     * <p><b>条件里一定有逗号</b>：多个条件是「；」分隔，但单个条件内部
     * 就可能出现英文逗号（年龄区间、日期区间由前端拼装时用的是半角）。
     * 直接写进 {@code # 口径,<文本>} 会让 CSV 解析器把它当成第三个字段，
     * 于是整行错列——而错列不会报错，只会让读数据的人看到一列名为
     * 「停留天数：≥3 天」的怪东西。
     *
     * <p>此外注释行里也不能留换行（{@code describe()} 不会产生换行，
     * 但条件是用户可控输入，防御性地替换掉）。
     */
    private static String csvSafe(String s) {
        if (s == null) {
            return "";
        }
        return s.replace(",", "，").replace("\r", " ").replace("\n", " ");
    }

    private static void requireNoError(Map<String, Object> r, String what) {
        Object err = r.get("error");
        if (err != null) {
            throw new ExportRefused(what + "取数失败，已取消导出：" + err
                    + "。不导出空白图——空白图会被误读为「这批数据确实没有」。");
        }
        if (marksPlaceholder(r)) {
            throw new ExportRefused(what + "当前返回占位数据，已取消导出。"
                    + "论文图必须来自真实数据。");
        }
    }

    private static boolean marksPlaceholder(Map<String, Object> r) {
        Object p = r.get("placeholder");
        return p instanceof Boolean b && b;
    }

    /** 导出格式的 MIME 与扩展名。集中一处，避免控制器里散落 if 分支 */
    public static String contentType(String format) {
        return switch (format) {
            case "png" -> "image/png";
            case "svg" -> "image/svg+xml; charset=UTF-8";
            case "pdf" -> "application/pdf";
            case "csv" -> "text/csv; charset=UTF-8";
            default -> throw new ExportRefused("不支持的格式「" + format + "」");
        };
    }

    /** 导出字节。三后端共用同一个 Figure，故三种格式必然一致 */
    public byte[] render(Built built, String format) throws IOException {
        return switch (format) {
            case "png" -> PngBackend.render(built.figure(), PngBackend.TARGET_DPI);
            case "svg" -> SvgBackend.render(built.figure(), built.title())
                    .getBytes(StandardCharsets.UTF_8);
            case "pdf" -> PdfBackend.render(built.figure(), built.title());
            case "csv" -> built.csv().getBytes(StandardCharsets.UTF_8);
            default -> throw new ExportRefused("不支持的格式「" + format + "」");
        };
    }

    /** 供接口返回：导出说明。让用户在下载前就知道会得到什么 */
    public Map<String, Object> options() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (String key : KEYS) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("key", key);
            o.put("formats", List.of("png", "svg", "pdf", "csv"));
            o.put("widthPt", ChartFigure.WIDTH);
            o.put("heightPt", ChartFigure.HEIGHT);
            o.put("widthInch", 4.0);
            o.put("heightInch", 3.0);
            items.add(o);
        }
        m.put("charts", items);
        m.put("dpi", PngBackend.TARGET_DPI);
        m.put("pngPixels", (int) Math.round(ChartFigure.WIDTH / 72 * PngBackend.TARGET_DPI)
                + "×" + Math.round(ChartFigure.HEIGHT / 72 * PngBackend.TARGET_DPI));
        m.put("font", GlyphOutline.describe());
        m.put("textAsOutline", true);
        m.put("note", "三种矢量/位图格式共用同一份画布模型，故同一张图在"
                + "png / svg / pdf 中的数据、标签与口径说明完全一致。"
                + "文字已转为矢量轮廓，导出文件不依赖阅读者机器上的字体。");
        return m;
    }
}

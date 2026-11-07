package com.ccr.web.stats.export;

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

    /** 一张图的构建结果：画布 + 数据表 + 文件名与标题 */
    public record Built(String key, Figure figure, String title,
                        String csvName, String csv) {
    }

    /** 导出被拒（取数失败或不支持的图） */
    public static class ExportRefused extends RuntimeException {
        public ExportRefused(String message) {
            super(message);
        }
    }

    /**
     * 构建一张图。
     *
     * @param key {@code los / outcome / score}
     */
    public Built build(String key) {
        return switch (key) {
            case "los" -> buildLos();
            case "outcome" -> buildOutcome();
            case "score" -> buildScore();
            default -> throw new ExportRefused(
                    "不支持的图表「" + key + "」，可选：" + String.join(" / ", KEYS));
        };
    }

    // ------------------------------------------------------------ 停留时长分布

    private Built buildLos() {
        Map<String, Object> r = charts.losDistribution();
        requireNoError(r, "停留时长分布");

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
        long counted = num(r.get("counted"));
        long missing = num(r.get("missing"));
        long nonPositive = num(r.get("nonPositive"));
        long overMax = num(r.get("overMax"));
        int maxDays = (int) num(r.get("maxDays"));

        String note = "分母 " + ChartFigure.fmt(total) + " 次停留（del_flag=0 且有入科时间），"
                + "进图 " + ChartFigure.fmt(counted) + " 次。"
                + "时长缺失 " + ChartFigure.fmt(missing) + " 次、时长≤0 的 "
                + ChartFigure.fmt(nonPositive) + " 次单独计数、不进任何一档；"
                + "超过 " + maxDays + " 天的 " + ChartFigure.fmt(overMax)
                + " 次并入末档不展开。"
                + "末档不展开的理由：实测最长 641 天，按时长展开会把其余 99.6% 压成一条细柱。";

        Figure f = ChartFigure.bars("停留时长分布",
                "n = " + ChartFigure.fmt(total) + " 次 ICU 停留", cats, vals, labels, note);

        // 绘图数据：与图上柱高完全一致，另附三个排除量
        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,停留时长分布\n");
        csv.append("# 分母,").append(total).append(",次停留（del_flag=0 且有入科时间）\n");
        csv.append("# 进图,").append(counted).append('\n');
        csv.append("# 时长缺失,").append(missing).append("\n");
        csv.append("# 时长≤0,").append(nonPositive).append("\n");
        csv.append("# 超").append(maxDays).append("天,").append(overMax).append("\n");
        csv.append("# 说明,超过 ").append(maxDays).append(" 天并入末档不展开（实测最长 641 天）\n");
        csv.append("档位,区间小时数下限,区间小时数上限,例数,占分母比%\n");
        appendLosRows(csv, buckets, total);

        return new Built("los", f, "停留时长分布", "los.csv", csv.toString());
    }

    private void appendLosRows(StringBuilder csv, List<Map<String, Object>> buckets,
                               long total) {
        // 档位边界写进数据表：只有「<1d」这种标签时，读者无法知道 1 天的
        // 边界是 24 小时还是 24.0001 小时，复现时对不上
        Map<String, String[]> edges = new LinkedHashMap<>();
        edges.put("<1d", new String[]{"0", "24"});
        edges.put("1-3d", new String[]{"24", "72"});
        edges.put("3-7d", new String[]{"72", "168"});
        edges.put("7-14d", new String[]{"168", "336"});
        edges.put("14-30d", new String[]{"336", "720"});
        edges.put("30-90d", new String[]{"720", "2160"});
        edges.put(">90d", new String[]{"2160", ""});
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

    private Built buildOutcome() {
        Map<String, Object> r = charts.outcomeMix();
        requireNoError(r, "结局构成");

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

        String note = "分母 " + ChartFigure.fmt(total) + " 次停留。"
                + "死亡率 " + ChartFigure.pct(mortality) + "（死亡 " + ChartFigure.fmt(death)
                + " / 已结算 " + ChartFigure.fmt(settled) + "），"
                + "未结算 " + ChartFigure.fmt(total - settled)
                + " 次不进分母——结局本就未知，含进分母会系统性低估死亡率。"
                + "「未结算」单列而不并入存活或死亡：两种合并都是编造。";

        Figure f = ChartFigure.bars("结局构成",
                "n = " + ChartFigure.fmt(total) + " 次 ICU 停留", cats, vals, labels, note);

        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,结局构成\n");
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

        return new Built("outcome", f, "结局构成", "outcome.csv", csv.toString());
    }

    // ------------------------------------------------------------ SOFA 子分

    private Built buildScore() {
        Map<String, Object> r = charts.scoreCompare();
        requireNoError(r, "评分分项");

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

        String note = "n = " + ChartFigure.fmt(n) + " 次停留。"
                + "基线处的空心框表示该项在本子集内无任何取值。"
                + baseNote;

        Figure f = ChartFigure.barsWithRef("SOFA 器官功能分项均值",
                "n = " + ChartFigure.fmt(n) + " 次 ICU 停留", cats, vals, labels,
                fullMark, "该项满分 " + fullMark + " 分", note);

        StringBuilder csv = new StringBuilder();
        csv.append("# 图表,SOFA 器官功能分项均值\n");
        csv.append("# 分母,").append(n).append(",次停留（缺项 ≤1）\n");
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
                csv.toString());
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

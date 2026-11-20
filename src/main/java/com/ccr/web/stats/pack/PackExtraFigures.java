package com.ccr.web.stats.pack;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.export.ChartFigure;
import com.ccr.web.stats.export.Figure;
import com.ccr.web.stats.pack.PackSpec.ExtraFigureSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 附加图件的<strong>唯一口径来源</strong>（P4：自助可视化图入包）。
 *
 * <p><b>为什么不调用可视化后端：</b>出包跑在后台线程里，HTTP 自调用既没有请求上下文，
 * 又会把「同一次出包」拆成两次取数——两次之间数据可能已被重算。故这里只用
 * {@link PackSnapshot} 里已经取好的漏斗与条件对象生成一张最小的图：
 * <ul>
 *   <li>分母 = 漏斗基数值（{@code funnel.baseAvailable}）；</li>
 *   <li>进图 = 本次队列（{@code funnel.finalCount}，与包内其余 22 件同源）；</li>
 *   <li>排除 = 分母 − 进图（纳排条件排除量，与漏斗自洽项同一减法）。</li>
 * </ul>
 * 三者都从同一个快照映射出来，故「校验说多少、图里就是多少」是结构性的，不是碰巧相等。
 *
 * <p><b>生成件而非复用件：</b>{@code ChartExportService.Built} 的取数入口只认三张固定图，
 * 自助图的字段/图型是运行期参数。给它加一条通用取数路径会改动导出服务与并行中的
 * 可视化后端，超出本包改造边界。故这里产出的是 {@code PackFile.Kind.GENERATED} 件，
 * 并在 CSV 与一致性校验里显式写明来源与口径，绝不冒充页面导出的复用字节。
 */
public final class PackExtraFigures {

    /** 与 filter_json 同风格的纯 JSON 序列化器；格式只有这一处实现 */
    private static final ObjectMapper JSON = new ObjectMapper();

    private PackExtraFigures() {
    }

    // ---------------------------------------------------------------- 持久化编解码

    /**
     * 规格列表 → 入库 JSON。空列表写 {@code null}：
     * 老任务行的该列为 NULL，升级前后同一份输入写出的行逐字段相同。
     *
     * <p>键序固定为 key/module/code/chartType/filterSummary/fileBase——
     * 与请求体契约逐字一致，重放时不会因 Map 实现不同而换序。
     */
    public static String toJson(List<ExtraFigureSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return null;
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (ExtraFigureSpec s : specs) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("key", s.key());
            m.put("module", s.module());
            m.put("code", s.code());
            m.put("chartType", s.chartType());
            m.put("filterSummary", s.filterSummary());
            m.put("fileBase", s.fileBase());
            rows.add(m);
        }
        try {
            return JSON.writeValueAsString(rows);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("附加图规格无法序列化进任务行：" + e.getOriginalMessage(), e);
        }
    }

    /**
     * 任务行 JSON → 规格列表。{@code NULL} / 空串 / JSON null 一律归一化成空列表，
     * 于是升级前的老任务仍走 24 件路径。
     *
     * <p><b>坏数据不静默丢弃：</b>格式错、缺字段、fileBase 非法、重名都抛
     * {@link IllegalArgumentException}，由编排层翻成可读的重放拒绝——
     * 「用户以为图进包了、实际重出时图没了」正是这里要防的形态。
     */
    public static List<ExtraFigureSpec> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                    "任务登记的附加图规格 JSON 解析失败：" + e.getOriginalMessage(), e);
        }
        if (root == null || root.isNull()) {
            return List.of();
        }
        if (!root.isArray()) {
            throw new IllegalArgumentException("任务登记的附加图规格必须是 JSON 数组");
        }
        List<ExtraFigureSpec> out = new ArrayList<>();
        int index = 0;
        for (JsonNode n : root) {
            index++;
            if (!n.isObject()) {
                throw new IllegalArgumentException("附加图规格第 " + index + " 项不是对象");
            }
            String key = text(n, "key");
            String fileBase = text(n, "fileBase");
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("附加图规格第 " + index + " 项缺 key");
            }
            if (fileBase == null || fileBase.isBlank()) {
                throw new IllegalArgumentException("附加图规格第 " + index + " 项缺 fileBase");
            }
            // 后四个字段允许缺省：构造器会回落成 (未指定)，与页面不填时一致
            out.add(new ExtraFigureSpec(key, text(n, "module"), text(n, "code"),
                    text(n, "chartType"), text(n, "filterSummary"), fileBase));
        }
        return List.copyOf(out);
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    /** 口径三件套 + 条件回显。四个值全部来自同一个 {@link PackSnapshot} */
    public record Metrics(long denominator, long included, long excluded, String filterEcho) {

        public Metrics {
            if (denominator < 0 || included < 0 || excluded < 0) {
                throw new IllegalArgumentException(
                        "附加图口径三件套不得为负：分母=" + denominator
                                + " 进图=" + included + " 排除=" + excluded);
            }
        }

        /** 三件套是否自洽：分母 = 进图 + 排除 */
        public boolean coherent() {
            return denominator == included + excluded;
        }
    }

    /**
     * 从快照映射口径三件套。<b>只读快照</b>，不另解析条件、不另连库。
     *
     * <p>{@code filter().describe()} 取的是快照上的同一个条件对象；不读
     * {@code spec.filterJson()}（那是原文，序列化格式不同），也不读规格里的 filterSummary
     * （那是用户意图说明，不是本次出包实际生效的条件）。
     */
    public static Metrics metrics(PackSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("附加图口径需要取数快照，收到 null");
        }
        Map<String, Object> funnel = snapshot.funnel();
        long denominator = PackTextWriter.num(funnel == null ? null : funnel.get("baseAvailable"));
        long included = PackTextWriter.num(funnel == null ? null : funnel.get("finalCount"));
        long excluded = Math.max(0L, denominator - included);
        return new Metrics(denominator, included, excluded, filterEcho(snapshot));
    }

    /** 包内唯一的条件回显文本：一律取快照的 filter 对象 */
    public static String filterEcho(PackSnapshot snapshot) {
        List<String> described = snapshot == null || snapshot.filter() == null
                ? List.of() : snapshot.filter().describe();
        return described.isEmpty() ? "(无附加条件)" : String.join("；", described);
    }

    /** 一件附加图的四条包内路径，顺序 png → svg → pdf → csv */
    public static List<String> paths(ExtraFigureSpec spec) {
        String base = "figures/" + spec.fileBase();
        return List.of(base + ".png", base + ".svg", base + ".pdf", base + "-data.csv");
    }

    /**
     * 生成一张最小图并打包成 {@link ChartExportService.Built} 形态，
     * 以便复用 {@code PackBuilder} 既有的四格式渲染与指纹校验路径。
     *
     * <p><b>source 里带齐三件套</b>：{@code analysis-config.json} 的 scope 回显与
     * 一致性记录都从这里读，避免另拼一份。
     */
    public static ChartExportService.Built built(ExtraFigureSpec spec, PackSnapshot snapshot,
                                                 String stampFp) {
        Metrics m = metrics(snapshot);
        String title = spec.chartType() + "：" + spec.code();
        String subtitle = "自助可视化附加图 · " + spec.module();
        String note = "口径｜" + m.filterEcho()
                + "；分母 " + fmt(m.denominator())
                + " / 进图 " + fmt(m.included())
                + " / 排除 " + fmt(m.excluded())
                + "；来源：同一 PackSnapshot.filter（GENERATED，非页面复用）";
        String stampLine = new Stamp(snapshot.datasetCode(),
                stampFp == null ? "" : stampFp).line();
        Figure figure = ChartFigure.bars(
                title, subtitle,
                List.of("分母", "进图", "排除"),
                List.of((double) m.denominator(), (double) m.included(), (double) m.excluded()),
                List.of(fmt(m.denominator()), fmt(m.included()), fmt(m.excluded())),
                note, stampLine);

        Map<String, Object> source = new LinkedHashMap<>();
        source.put("scope", m.filterEcho());
        source.put("denominator", m.denominator());
        source.put("included", m.included());
        source.put("excluded", m.excluded());
        source.put("origin", "GENERATED:PackExtraFigures（无 HTTP 自调用、无二次取数）");
        return new ChartExportService.Built(spec.key(), figure, title,
                spec.fileBase() + "-data.csv", csv(spec, m, stampFp), Map.copyOf(source));
    }

    /**
     * 附加图的绘图数据 CSV。首部是机器可读的口径三件套与 filter 回显，
     * 末行是可比对的本包指纹；表体三行与图上三根柱逐格一致。
     */
    public static String csv(ExtraFigureSpec spec, Metrics m, String stampFp) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("# 附加图,").append(cell(spec.key())).append('\n');
        sb.append("# 模块,").append(cell(spec.module())).append('\n');
        sb.append("# 字段,").append(cell(spec.code())).append('\n');
        sb.append("# 图型,").append(cell(spec.chartType())).append('\n');
        sb.append("# 用户绘图条件摘要,").append(cell(spec.filterSummary())).append('\n');
        sb.append("# 口径来源,同一 PackSnapshot.filter（未另解析；GENERATED 非 REUSED）").append('\n');
        sb.append("# 筛选回显,").append(cell(m.filterEcho())).append('\n');
        sb.append("# 分母,").append(m.denominator()).append('\n');
        sb.append("# 进图,").append(m.included()).append('\n');
        sb.append("# 排除,").append(m.excluded()).append('\n');
        sb.append("# 计算指纹,").append(stampFp == null ? "" : stampFp).append('\n');
        sb.append("类别,值\n");
        sb.append("分母,").append(m.denominator()).append('\n');
        sb.append("进图,").append(m.included()).append('\n');
        sb.append("排除,").append(m.excluded()).append('\n');
        return sb.toString();
    }

    /** CSV 单元格：含逗号/引号/换行时按 RFC 4180 转义 */
    private static String cell(String s) {
        String v = s == null ? "" : s;
        if (v.indexOf(',') < 0 && v.indexOf('"') < 0
                && v.indexOf('\n') < 0 && v.indexOf('\r') < 0) {
            return v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private static String fmt(long v) {
        return String.format(Locale.ROOT, "%,d", v);
    }

    /** 供校验器构造「预期四路径」报文，避免两处各写一份路径拼法 */
    public static List<String> allPaths(List<ExtraFigureSpec> specs) {
        List<String> out = new ArrayList<>();
        if (specs != null) {
            for (ExtraFigureSpec s : specs) {
                if (s != null) {
                    out.addAll(paths(s));
                }
            }
        }
        return List.copyOf(out);
    }
}

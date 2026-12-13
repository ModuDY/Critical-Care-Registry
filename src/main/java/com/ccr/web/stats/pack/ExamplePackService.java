package com.ccr.web.stats.pack;

import com.ccr.web.stats.ExampleStudies.Study;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.export.ChartFigure;
import com.ccr.web.stats.export.PngBackend;
import com.ccr.web.stats.export.SvgBackend;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.ccr.web.stats.pack.PackBuilder.*;

/** 仅对三个内置示例开放。演示包共享正式的表格、图形、指纹和 ZIP 编码器，无临床取数或外发任务。 */
@Service
public class ExamplePackService {
    private final ChartExportService exporter;
    private final ObjectMapper json;
    private final Map<String, Archive> cache = new ConcurrentHashMap<>();

    public record Archive(String id, List<PackFile> files, byte[] zip, String sha256) {
        public byte[] file(String path) {
            return files.stream().filter(f -> f.path().equals(path)).findFirst().orElseThrow().bytes();
        }
    }

    public ExamplePackService(ChartExportService exporter, ObjectMapper json) {
        this.exporter = exporter;
        this.json = json;
    }

    public Archive archive(Study study) {
        return cache.computeIfAbsent(study.code(), code -> {
            try {
                return build(study);
            } catch (IOException e) {
                throw new IllegalStateException("示例研究包生成失败", e);
            }
        });
    }

    private Archive build(Study s) throws IOException {
        var files = new ArrayList<PackFile>();
        var design = s.design();
        String fp = s.fingerprint().substring(0, STAMP_CHARS);
        String scope = String.valueOf(s.charts().get("los").get("scope"));
        Stamp stamp = new Stamp(s.code(), fp);
        String checks = verify(s);
        files.add(text(P_MANIFEST, "来源,示例编号,批次,患者人数,计算指纹\n模拟数据," + s.code() + "," + s.version()
            + "," + s.total() + "," + s.fingerprint() + "\n"));
        files.add(text(P_CONSISTENCY, checks));
        files.add(text("data/synthetic-stays.csv", s.csv()));
        files.add(text("data/source-encounters.csv", s.encounters()));
        files.add(text("data/source-events.csv", s.events()));
        files.add(file(P_CONFIG, json.writerWithDefaultPrettyPrinter().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(Map.of(
            "synthetic", true, "version", s.version(), "study", design, "steps", s.steps(), "variables", s.variables(),
            "fingerprint", s.fingerprint(), "summary", s.summary(), "unit", "每位患者首次符合条件的 ICU 停留"))));
        var dict = new StringBuilder("模块,字段,名称,单位,有记录次数,队列数\n");
        for (var v : s.variables()) {
            dict.append(v.get("module")).append(',').append(v.get("code")).append(',').append(v.get("name"))
                .append(',').append(v.get("unit")).append(',').append(v.get("available")).append(',').append(s.total()).append('\n');
        }
        files.add(text(P_DICT, dict.toString()));
        files.add(file(P_TABLE1_CSV, PackTextWriter.table1Csv(s.table(), s.code(), fp, design.group(), scope)));
        files.add(file(P_TABLE1_MD, PackTextWriter.table1Md(s.table(), s.code(), fp, design.group(), scope)));
        int base = (int) s.steps().getFirst().get("remaining");
        var steps = s.steps().subList(1, s.steps().size());
        var flow = new ArrayList<ChartFigure.FlowStep>();
        for (var step : steps) {
            int remaining = (int) step.get("remaining");
            int excluded = (int) step.get("excluded");
            flow.add(new ChartFigure.FlowStep(step.get("label").toString(), null, remaining, excluded,
                String.format(java.util.Locale.ROOT, "%.1f%%", 100.0 * excluded / (remaining + excluded))));
        }
        var figure = ChartFigure.flow("模拟数据 · " + design.title(), stamp.line(), base, flow, s.total());
        files.add(file(P_STROBE_PNG, PngBackend.render(figure, PngBackend.TARGET_DPI)));
        files.add(file(P_STROBE_SVG, SvgBackend.render(figure)));
        files.add(file(P_STROBE_CSV, PackTextWriter.strobeCsv(Map.of("baseAvailable", base, "steps", steps,
            "finalCount", s.total()), s.code(), fp, List.of(scope))));
        for (var entry : s.charts().entrySet()) {
            String key = entry.getKey();
            var built = exporter.renderSnapshot(key, entry.getValue(), stamp);
            for (String format : List.of("png", "svg", "pdf", "csv")) {
                String path = "figures/" + key + ("csv".equals(format) ? "-data.csv" : "." + format);
                files.add(new PackFile(path, PackFile.Kind.REUSED, true, exporter.render(built, format)));
            }
        }
        int covered = files.size();
        String packFingerprint = PackBuilder.packFingerprint(files, covered);
        String id = "demo-" + packFingerprint.substring(0, PACK_ID_CHARS);
        String report = "# " + design.title() + " · 模拟研究\n\n全部数据由程序生成，仅用于学习操作流程。\n\n"
            + "## 研究问题\n\n" + design.question() + "\n\n## 文献与方法\n\n" + design.citation()
            + "\n\nhttps://pubmed.ncbi.nlm.nih.gov/" + design.pmid() + "/\n\n" + design.reading() + "\n\n"
            + scope + "。" + design.measure() + "\n\n## 结果\n\n" + s.summary() + "\n\n" + design.limitation()
            + "\n\n## 如何复核\n\ndata/synthetic-stays.csv 是一人一行的分析宽表。data/source-encounters.csv 含全部住院、诊断和模拟评分，data/source-events.csv 含检验、监护和用药执行明细。按患者、住院、停留编号匹配，从入科 0 小时起算，含终点，最晚至出科。每人取首个符合条件的停留，均值保留两位小数。数值缺失留空，次数为 0 表示未见匹配记录。"
            + "纳入过程见 strobe，变量见 dictionary，分组基线表见 table1，图表与绘图数据见 figures。"
            + "示例采用固定模拟批次，统计检验仅供演示。\n\n包编号 " + id + "\n\n包指纹 " + packFingerprint + "\n";
        files.add(text(P_INDEX, report));
        files.add(new PackFile(P_LOG, PackFile.Kind.LOG, false, ("内置模拟研究\n" + stamp.line()
            + "\n批次 " + s.version() + "\n仅供教学演示\n").getBytes(StandardCharsets.UTF_8)));
        files.add(new PackFile(P_SUMS, PackFile.Kind.CHECKSUM, false, PackTextWriter.sha256Sums(files, packFingerprint, covered)));
        if (!PackFile.missingPaths(files, PackBuilder.allPaths()).isEmpty()) throw new IllegalStateException("演示包文件缺失");
        byte[] zip = PackZipWriter.write(files);
        return new Archive(id, List.copyOf(files), zip, PackTextWriter.sha256Hex(zip));
    }

    private static PackFile text(String path, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return file(path, path.endsWith(".csv") ? PackTextWriter.withBom(bytes) : bytes);
    }

    private static PackFile file(String path, byte[] bytes) {
        return new PackFile(path, PackFile.Kind.GENERATED, true, bytes);
    }

    private static String verify(Study s) {
        var checks = new LinkedHashMap<String, Long>();
        checks.put("唯一患者", s.rows().stream().map(row -> row.getFirst()).distinct().count());
        checks.put("模拟宽表", s.csv().lines().count() - 1);
        checks.put("筛选结果", PackTextWriter.num(s.steps().getLast().get("remaining")));
        checks.put("基线表分组", PackTextWriter.mapOf(s.table().get("groupSizes")).values().stream()
            .mapToLong(PackTextWriter::num).sum());
        checks.put("停留时长分布", PackTextWriter.maps(s.charts().get("los").get("buckets")).stream()
            .mapToLong(b -> PackTextWriter.num(b.get("n"))).sum());
        checks.put("出科结局", PackTextWriter.maps(s.charts().get("outcome").get("rows")).stream()
            .mapToLong(b -> PackTextWriter.num(b.get("n"))).sum());
        var report = new StringBuilder("校验项,基准数,实际数,结果\n");
        checks.forEach((label, count) -> compare(report, label, s.total(), count));
        long valid = s.variables().stream().filter(v -> "sofa".equals(v.get("code")))
            .mapToLong(v -> PackTextWriter.num(v.get("available"))).findFirst().orElseThrow();
        compare(report, "SOFA 分项图", valid, PackTextWriter.num(s.charts().get("score").get("n")));
        return report.toString();
    }

    private static void compare(StringBuilder report, String label, long expected, long actual) {
        if (expected != actual) throw new IllegalStateException(label + "数量不一致");
        report.append(label).append(',').append(expected).append(',').append(actual).append(",PASS\n");
    }
}

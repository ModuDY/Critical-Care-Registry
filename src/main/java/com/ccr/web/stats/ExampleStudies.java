package com.ccr.web.stats;

import com.ccr.web.ManifestService;
import com.ccr.web.cohort.CohortFilterParser;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** 固定演示批次，仅使用生成的记录，任何筛选条件都不会发送给医院数据源。 */
@Service
public class ExampleStudies {
    public static final String VERSION = "CCR-DEMO-2";
    private static final int BASE = 360;
    private static final List<String> OUTCOMES = List.of("transfer_ward", "discharge", "transfer_hospital", "death");
    private static final List<String> KEYS = List.of("age", "gender", "losDays", "outcome", "sofa", "sofaMissing");

    public record Design(String id, String title, String question, String measure, String limitation,
                         String citation, String pmid, String reading, int age, int minDays, String group) {}

    public static final List<Design> DESIGNS = List.of(
        new Design("los", "肺部感染患者的早期监测与长住 ICU", "肺部感染且早期乳酸或心率达到示例阈值的成人中，多少人首次符合条件的 ICU 停留满 7 天？",
            "按首个符合条件的停留计算 7 天长住比例，同时提取乳酸峰值、早期心率均值和用药执行次数。",
            "示例阈值只用于演示条件组合。短时停留的观察窗口随出科提前结束。",
            "Hannah 等，J Clin Anesth，2009 · The use of mixed-effects logistic regression to classify patients as long-stay patients",
            "19523150", "文献讨论了不同的长住定义。本例预先选择 7 天作为统计分界，只描述分布。", 18, 0, "gender"),
        new Design("outcome", "高龄合并慢病患者的用药与出科去向", "80 岁及以上、合并高血压或糖尿病且有指定用药执行记录的患者中，多少人转入院内其他病区？",
            "排除创伤诊断，按出科去向统计人数，同时观察首日最低心率和前 12 小时乳酸均值。",
            "出科去向只反映本次 ICU 停留结束时的记录，不能据此推断出院后结局。",
            "Flaatten 等，Intensive Care Med，2017 · The impact of frailty on ICU and 30-day mortality and the level of care in very elderly patients",
            "28917002", "借鉴文献对高龄人群的年龄界定。本例仅观察 ICU 出科去向，未模拟衰弱评估和 30 天随访。", 80, 0, "gender"),
        new Design("score", "连续监测患者的首日 SOFA 完整度", "成人 ICU 停留满 24 小时、首日有复测乳酸且前 6 小时有心率记录时，六项评分有多少人齐全？",
            "取入科后首个 24 小时的模拟评分。六项齐全时计算总分和各项均值，另报缺失数。",
            "缺失的评分不补零。各分项用于演示描述统计，无法据此判断个体风险或治疗效果。",
            "Vincent 等，Crit Care Med，1998 · Use of the SOFA score to assess the incidence of organ dysfunction/failure in intensive care units",
            "9824069", "文献按日评估多个器官系统。本例仅展示首日，先核对六项完整度，再计算均值。", 18, 1, "outcome")
    );

    public record Study(Design design, String code, String version, String fingerprint, String summary,
                        List<Map<String, Object>> steps, List<Map<String, Object>> variables,
                        Map<String, Object> table, Map<String, Map<String, Object>> charts,
                        List<String> headers, List<List<String>> rows,
                        @com.fasterxml.jackson.annotation.JsonIgnore String csv,
                        @com.fasterxml.jackson.annotation.JsonIgnore String encounters,
                        @com.fasterxml.jackson.annotation.JsonIgnore String events) {
        public int total() { return ((Number) table.get("total")).intValue(); }
    }

    private record Event(String item, int hour, double value) {}

    private record Stay(int id, int patient, int age, String gender, int hours, String outcome,
                        int[] scores, String diagnoses, List<Event> events) {
        java.util.DoubleSummaryStatistics measure(String item, int end) {
            return events.stream().filter(e -> e.item.equals(item) && e.hour >= 0 && e.hour <= Math.min(hours, end))
                .mapToDouble(Event::value).summaryStatistics();
        }
        int total() { return Arrays.stream(scores).sum(); }
    }

    private final Table1Service tables;
    private final Map<String, Study> studies = new ConcurrentHashMap<>();

    public ExampleStudies(Table1Service tables) { this.tables = tables; }

    public Study get(Design design) {
        return studies.computeIfAbsent(design.id(), id -> calculate(design));
    }

    private static List<Stay> generate() {
        Random random = new Random(20261213L);
        Random observations = new Random(4129L);
        List<Stay> cohort = new ArrayList<>();
        for (int i = 1; i <= BASE; i++) {
            int age = 12 + random.nextInt(85);
            String gender = random.nextBoolean() ? "女" : "男";
            int hours = 2 + (int) (Math.pow(random.nextDouble(), 2) * 345);
            if (i % 17 == 0) hours += 420;
            int category = random.nextInt(100);
            String outcome = OUTCOMES.get(category < 59 ? 0 : category < 80 ? 1 : category < 92 ? 2 : 3);
            int[] scores = i % 9 == 0 ? null : new int[ChartService.SOFA_ITEMS.size()];
            if (scores != null) {
                for (int k = 0; k < scores.length; k++) scores[k] = random.nextInt(k % 3 + 3);
            }
            // 后 90 次为再次住院。模拟序号递增代表入科先后。
            int patient = i <= 270 ? i : i - 270;
            if (i != patient) {
                Stay prior = cohort.get(patient - 1);
                age = prior.age;
                gender = prior.gender;
            }
            String diagnoses = (observations.nextBoolean() ? "肺部感染" : "其他")
                + (observations.nextBoolean() ? "、高血压" : "")
                + (observations.nextBoolean() ? "、糖尿病" : "")
                + (i % 11 == 0 ? "、创伤" : "");
            var events = new ArrayList<Event>();
            for (int hour : new int[]{-1, 0, 2, 6, 12, 24, 36, 48, 60}) {
                if (hour > hours) break;
                if (observations.nextDouble() < .44) events.add(new Event("乳酸", hour, (5 + observations.nextInt(41)) / 10.0));
                if (observations.nextDouble() < .70) events.add(new Event("心率", hour, 55 + observations.nextInt(70)));
                if (observations.nextDouble() < .22) events.add(new Event("药品A", hour, 1));
            }
            cohort.add(new Stay(i, patient, age, gender, hours, outcome, scores, diagnoses, events));
        }
        return cohort;
    }

    private static List<Stay> select(List<Stay> input, Predicate<Stay> rule, String label,
                                     List<Map<String, Object>> steps) {
        List<Stay> output = input.stream().filter(rule).toList();
        steps.add(Map.of("label", label, "remaining", output.size(), "excluded", input.size() - output.size()));
        return output;
    }

    private Study calculate(Design design) {
        String code = "DEMO-" + design.id().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> steps = new ArrayList<>();
        List<Stay> source = generate();
        List<Stay> stays = source;
        steps.add(Map.of("label", "初始模拟 ICU 停留", "remaining", stays.size(), "excluded", 0));
        stays = select(stays, s -> s.age >= 18, "年龄 ≥ 18 岁", steps);
        if (design.age > 18) stays = select(stays, s -> s.age >= design.age, "年龄 ≥ " + design.age + " 岁", steps);
        if (design.minDays > 0) stays = select(stays, s -> s.hours >= design.minDays * 24, "ICU 停留 ≥ 24 小时", steps);

        switch (design.id) {
            case "los" -> {
                stays = select(stays, s -> s.diagnoses.contains("肺部感染"), "住院诊断含肺部感染", steps);
                stays = select(stays, s -> s.measure("乳酸", 24).getMax() >= 3 || s.measure("心率", 6).getMax() >= 110,
                    "24h 乳酸 ≥ 3 或 6h 心率 ≥ 110", steps);
            }
            case "outcome" -> {
                stays = select(stays, s -> s.diagnoses.contains("高血压") || s.diagnoses.contains("糖尿病"),
                    "诊断含高血压或糖尿病", steps);
                stays = select(stays, s -> !s.diagnoses.contains("创伤"), "排除住院诊断含创伤", steps);
                stays = select(stays, s -> s.measure("药品A", 48).getCount() > 0, "48h 内有药品 A 执行记录", steps);
            }
            case "score" -> {
                stays = select(stays, s -> s.measure("乳酸", 24).getCount() >= 2, "24h 内乳酸记录 ≥ 2 条", steps);
                stays = select(stays, s -> s.measure("心率", 6).getCount() > 0, "6h 内有心率记录", steps);
            }
            default -> throw new IllegalArgumentException("未知示例");
        }
        var patients = new java.util.HashSet<Integer>();
        stays = select(stays, s -> patients.add(s.patient), "每人保留首次符合条件的停留", steps);
        var filter = CohortFilterParser.parse("{\"ageMin\":" + design.age +
            (design.minDays == 0 ? "" : ",\"losDaysMin\":" + design.minDays) + ",\"analysisUnit\":\"patient\",\"indexCase\":\"first_eligible\"}");
        boolean elderly = design.id.equals("outcome");
        boolean score = design.id.equals("score");
        String lab = elderly ? "乳酸 12h 均值" : "乳酸 24h 最大值";
        String heart = elderly ? "心率 24h 最小值" : score ? "心率 6h 最大值" : "心率 6h 均值";
        var extra = List.of(metric("lab", lab, "mmol/L", "检验"), metric("repeats", "乳酸 24h 记录数", "条", "检验"),
            metric("heart", heart, "次/分", "监护"), metric("drug", "药品 A 48h 执行数", "条", "用药"));
        var keys = new ArrayList<>(KEYS);
        extra.forEach(c -> keys.add(c.variable().key()));
        var plan = Table1Plan.select(keys, design.group, extra);
        var data = new ArrayList<Map<String, Object>>();
        var headers = new ArrayList<>(List.of("模拟患者", "模拟住院", "模拟停留", "年龄", "性别", "住院诊断",
            "停留小时", "出科去向", lab + " (mmol/L)", "乳酸 24h 记录数", heart + " (次/分)", "药品 A 48h 执行数", "首日SOFA总分", "缺失项数"));
        ChartService.SOFA_ITEMS.forEach(item -> headers.add(item[1]));
        var wide = new ArrayList<List<String>>();
        var csv = new StringBuilder(String.join(",", headers)).append('\n');
        for (Stay s : stays) {
            var row = new LinkedHashMap<String, Object>();
            row.put("age", (double) s.age);
            row.put("gender", s.gender);
            row.put("losDays", s.hours / 24.0);
            row.put("outcome", ChartService.outcomeLabel(s.outcome));
            row.put("sofa", s.scores == null ? null : (double) s.total());
            row.put("sofaMissing", s.scores == null ? 6.0 : 0.0);
            var labs = s.measure("乳酸", elderly ? 12 : 24);
            var pulse = s.measure("心率", elderly ? 24 : 6);
            row.put("lab", labs.getCount() == 0 ? null : rounded(elderly ? labs.getAverage() : labs.getMax()));
            row.put("repeats", (double) s.measure("乳酸", 24).getCount());
            row.put("heart", pulse.getCount() == 0 ? null : rounded(elderly ? pulse.getMin() : score ? pulse.getMax() : pulse.getAverage()));
            row.put("drug", (double) s.measure("药品A", 48).getCount());
            data.add(row);
            var cells = new ArrayList<>(List.of("P-" + s.patient, "E-" + s.id, "SIM-" + s.id, String.valueOf(s.age),
                s.gender, s.diagnoses, String.valueOf(s.hours), row.get("outcome").toString()));
            for (String key : List.of("lab", "repeats", "heart", "drug", "sofa", "sofaMissing")) {
                cells.add(row.get(key) == null ? "" : row.get(key).toString().replaceFirst("\\.0$", ""));
            }
            for (int k = 0; k < ChartService.SOFA_ITEMS.size(); k++) cells.add(s.scores == null ? "" : String.valueOf(s.scores[k]));
            wide.add(List.copyOf(cells));
            csv.append(String.join(",", cells)).append('\n');
        }
        var table = tables.summarize(data, plan, filter, VERSION, "synthetic");
        var variables = new ArrayList<Map<String, Object>>();
        for (var v : plan.columns()) {
            long available = data.stream().filter(row -> row.get(v.key()) != null).count();
            variables.add(Map.of("code", v.key(), "name", v.label(), "module", v.group(), "unit", v.unit(),
                "available", available, "isNumber", v.kind() == Table1Variables.Kind.CONTINUOUS ? 1 : 0));
        }
        table.put("filter", steps.stream().skip(1).map(step -> step.get("label")).toList());
        table.put("resultFingerprint", Table1Service.resultFingerprint(table));
        String scope = "模拟数据 · " + design.title + " · 每人首次符合条件的停留";
        var charts = new LinkedHashMap<String, Map<String, Object>>();
        charts.put("los", lengthChart(stays, scope));
        charts.put("outcome", outcomeChart(stays, scope));
        charts.put("score", scoreChart(stays, scope));
        int n = stays.size();
        long longStays = stays.stream().filter(s -> s.hours >= 168).count();
        long transfers = stays.stream().filter(s -> s.outcome.equals("transfer_ward")).count();
        long scored = stays.stream().filter(s -> s.scores != null).count();
        String summary = switch (design.id) {
            case "los" -> n + " 位患者中，" + longStays + " 人停留满 7 天，占 " + pct(longStays, n) + "。";
            case "outcome" -> n + " 位高龄患者中，" + transfers + " 人转入院内其他病区，占 " + pct(transfers, n) + "。";
            case "score" -> n + " 位患者中，" + scored + " 人六项齐全，占 " + pct(scored, n) + "。其余 " + (n - scored) + " 人未进入分项均值计算。";
            default -> throw new IllegalArgumentException("未知示例");
        };
        var encounters = new StringBuilder("模拟患者,模拟住院,模拟停留,入科顺序,年龄,性别,住院诊断,停留小时,出科去向");
        ChartService.SOFA_ITEMS.forEach(item -> encounters.append(',').append(item[1]));
        encounters.append('\n');
        var events = new StringBuilder("模拟患者,模拟住院,模拟停留,来源,项目,距入科小时,值,单位\n");
        for (Stay s : source) {
            String ids = "P-" + s.patient + ",E-" + s.id + ",SIM-" + s.id + ",";
            encounters.append(ids).append(s.id).append(',').append(s.age).append(',').append(s.gender).append(',')
                .append(s.diagnoses).append(',').append(s.hours).append(',').append(ChartService.outcomeLabel(s.outcome));
            for (int i = 0; i < ChartService.SOFA_ITEMS.size(); i++) encounters.append(',').append(s.scores == null ? "" : s.scores[i]);
            encounters.append('\n');
            for (Event e : s.events) {
                events.append(ids).append(e.item.equals("心率") ? "监护" : e.item.equals("乳酸") ? "检验" : "执行")
                    .append(',').append(e.item).append(',').append(e.hour).append(',').append(e.value).append(',')
                    .append(e.item.equals("心率") ? "次/分" : e.item.equals("乳酸") ? "mmol/L" : "条").append('\n');
            }
        }
        String fingerprint = ManifestService.sha256(VERSION + "\n" + code + "\n" + design.group + "\n"
            + table.get("filter") + "\n" + encounters + events + csv);
        return new Study(design, code, VERSION, fingerprint, summary, steps, variables, table, charts,
            headers, wide, csv.toString(), encounters.toString(), events.toString());
    }

    private static double rounded(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static ProjectVariables.Column metric(String key, String label, String unit, String source) {
        var v = new Table1Variables.Variable(key, label, Table1Variables.Kind.CONTINUOUS, key, unit,
            unit.equals("条"), "模拟记录从入科起计算，含窗口终点，最晚至出科。", source);
        return new ProjectVariables.Column(v, List.of());
    }

    private static String pct(long n, long total) {
        return String.format(Locale.ROOT, "%.1f%%", n * 100.0 / total);
    }

    private static Map<String, Object> lengthChart(List<Stay> rows, String scope) {
        var buckets = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < ChartService.bucketCount(); i++) {
            String key = ChartService.bucketKeyAt(i);
            int min = Integer.parseInt(ChartService.bucketLowerHours(i));
            String upper = ChartService.bucketUpperHours(i);
            int max = upper.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(upper);
            long count = rows.stream().filter(s -> s.hours >= min && s.hours < max).count();
            buckets.add(Map.of("bucket", key, "label", ChartService.bucketLabel(key), "n", count));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("synthetic", true);
        result.putAll(Map.of("buckets", buckets, "total", rows.size(), "counted", rows.size(), "cohortTotal", rows.size(),
            "missing", 0, "nonPositive", 0, "overMax", 0, "maxDays", ChartService.LOS_MAX_DAYS,
            "scope", scope, "note", scope + "。按小时分档，区间包含下限。"));
        return result;
    }

    private static Map<String, Object> outcomeChart(List<Stay> rows, String scope) {
        var groups = new ArrayList<Map<String, Object>>();
        for (String key : OUTCOMES) {
            long n = rows.stream().filter(s -> s.outcome.equals(key)).count();
            groups.add(Map.of("key", key, "label", ChartService.outcomeLabel(key), "n", n));
        }
        long deaths = rows.stream().filter(s -> s.outcome.equals("death")).count();
        return Map.of("rows", groups, "total", rows.size(), "cohortTotal", rows.size(), "settled", rows.size(),
            "death", deaths, "mortality", 100.0 * deaths / rows.size(), "scope", scope, "note", scope + "。每次停留只计一种出科去向。");
    }

    private static Map<String, Object> scoreChart(List<Stay> rows, String scope) {
        List<Stay> complete = rows.stream().filter(s -> s.scores != null).toList();
        var items = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < ChartService.SOFA_ITEMS.size(); i++) {
            final int index = i;
            double mean = complete.stream().mapToInt(s -> s.scores[index]).average().orElseThrow();
            items.add(Map.of("label", ChartService.SOFA_ITEMS.get(i)[1], "n", complete.size(),
                "value", Math.round(mean * 100.0) / 100.0, "max", 4));
        }
        return Map.of("synthetic", true, "items", items, "n", complete.size(), "cohortTotal", rows.size(), "cohortScored", complete.size(),
            "scope", scope, "note", scope + "。仅统计六项齐全的首日评分，柱高为分项均值。",
            "layers", List.of(Map.of("missing", 0, "n", complete.size()), Map.of("missing", 6, "n", rows.size() - complete.size())));
    }
}

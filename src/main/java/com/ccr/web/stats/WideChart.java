package com.ccr.web.stats;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 从宽表同一查询计划汇总，返回分组统计，不向浏览器发送全量明细。 */
final class WideChart {
    record Field(String key, String label, boolean numeric) {}
    record Point(String label, int rows, int valid, Double value) {}

    static List<Field> fields(Table1Plan plan) {
        var fields = new ArrayList<Field>();
        if (plan.scope().diagnosis()) fields.add(new Field("main_diagnosis", "住院推断主诊断", false));
        var headers = plan.headers();
        int offset = plan.scope().headers().size();
        for (var v : plan.columns()) {
            fields.add(new Field(v.key(), headers.get(offset++), v.kind() == Table1Variables.Kind.CONTINUOUS));
        }
        return fields;
    }

    private final Table1Plan plan;
    private final int group;
    private final int metric;
    private final String method;

    WideChart(Table1Plan plan, Map<?, ?> config) {
        this.plan = plan;
        this.method = String.valueOf(config.get("method"));
        if (!Set.of("ROWS", "AVG", "MEDIAN", "SUM", "MAX", "MIN", "COUNT").contains(method)) {
            throw new IllegalArgumentException("请选择有效的统计方式");
        }
        group = "".equals(config.get("group")) ? 0 : column(config.get("group"), false);
        metric = method.equals("ROWS") ? 0 : column(config.get("metric"), true);
    }

    private int column(Object key, boolean numeric) {
        int index = 3 + (plan.scope().includeTime() ? 1 : 0);
        for (var field : fields(plan)) {
            if (field.key().equals(key) && (!numeric || field.numeric())) return index;
            index++;
        }
        throw new IllegalArgumentException("绘图字段无效，请重新选择");
    }

    Map<String, Object> aggregate(ResultSet rs) throws SQLException {
        var groups = new TreeMap<String, Bucket>(Comparator.nullsLast(Comparator.naturalOrder()));
        var pending = new HashSet<>(plan.scope().selected());
        int total = 0;
        int valid = 0;
        while (rs.next()) {
            if (++total > Table1Service.MAX_ROWS) throw new IllegalArgumentException("结果超过 5 万行，请缩小范围后绘图");
            if (!pending.isEmpty()) pending.remove(rs.getLong(1));
            String label = group == 0 ? "全部" : rs.getString(group);
            if (group > plan.scope().headers().size() && label != null) {
                var v = plan.columns().get(group - plan.scope().headers().size() - 1);
                label = v.valueLabels().getOrDefault(label, label);
            }
            var bucket = groups.computeIfAbsent(label, ignored -> new Bucket());
            if (groups.size() > 100) throw new IllegalArgumentException("分组超过 100 类，请更换分组字段或缩小范围");
            bucket.rows++;
            double number = metric == 0 ? 1 : rs.getDouble(metric);
            if (metric == 0 || !rs.wasNull()) {
                bucket.values.add(number);
                valid++;
            }
        }
        if (total == 0 || !pending.isEmpty() || (!plan.scope().selected().isEmpty() && total != plan.scope().selected().size())) {
            throw new IllegalArgumentException("查询范围已变化，请重新预览后选择");
        }
        var points = new ArrayList<Point>();
        groups.forEach((label, bucket) -> points.add(new Point(label == null ? "（分组缺失）" : label,
                bucket.rows, bucket.values.size(), bucket.value(method))));
        return Map.of("total", total, "valid", valid, "missing", total - valid, "points", points);
    }

    private static final class Bucket {
        int rows;
        final List<Double> values = new ArrayList<>();

        Double value(String method) {
            int n = values.size();
            if (method.equals("COUNT") || method.equals("ROWS")) return (double) n;
            if (n == 0) return null;
            var stats = values.stream().mapToDouble(Double::doubleValue).summaryStatistics();
            return switch (method) {
                case "AVG" -> stats.getAverage();
                case "SUM" -> stats.getSum();
                case "MIN" -> stats.getMin();
                case "MAX" -> stats.getMax();
                case "MEDIAN" -> {
                    values.sort(Double::compare);
                    yield (values.get((n - 1) / 2) + values.get(n / 2)) / 2;
                }
                default -> throw new IllegalArgumentException("统计方式无效");
            };
        }
    }
}

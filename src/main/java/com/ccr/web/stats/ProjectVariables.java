package com.ccr.web.stats;

import com.ccr.web.ManifestService;
import com.ccr.web.QueryDialect;
import com.ccr.web.VariableCatalog;
import com.ccr.web.stats.Table1Variables.Variable;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 课题变量按模块和字典编码保存，每次使用前重新核对字典。 */
public final class ProjectVariables {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<Integer> WINDOWS = Set.of(0, 6, 12, 24, 48, 72);
    private static final Map<String, String> METHODS = Map.of(
            "MIN", "最小值", "MAX", "最大值", "AVG", "均值", "COUNT", "记录数",
            "MEDIAN", "中位数", "SUM", "合计", "USED", "是否有执行记录");
    private static final int MAX_COLUMNS = 12;

    private ProjectVariables() {}

    record Column(Variable variable, List<Object> params, String join, String match) {
        Column(Variable variable, List<Object> params) { this(variable, params, "", "all"); }
    }

    static List<Column> load(Connection c, String db, String project) throws SQLException {
        if (project == null || project.isBlank()) return List.of();
        String sql = "SELECT evidence_json FROM " + db + ".research_project_step"
                + " WHERE project_code=? AND step_key='vars' AND del_flag='0' AND done_time IS NOT NULL";
        String evidence;
        try (var ps = c.prepareStatement(sql)) {
            ps.setString(1, project);
            try (var rs = ps.executeQuery()) {
                if (!rs.next()) return List.of();
                evidence = rs.getString(1);
            }
        }
        return resolve(c, db, evidence);
    }

    public static void validate(Connection c, String db, String evidence) throws SQLException {
        resolve(c, db, evidence);
    }

    private static List<Column> resolve(Connection c, String db, String evidence) throws SQLException {
        if (evidence == null || evidence.isBlank()) return List.of();
        JsonNode selected;
        try {
            selected = JSON.readTree(evidence).path("selected");
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("课题变量记录格式异常，请重新核对");
        }
        // 旧版步骤只保存模块覆盖率，没有分析规则。
        if (selected.isMissingNode()) return List.of();
        if (!selected.isArray()) throw new IllegalArgumentException("课题变量清单格式异常");
        return parseColumns(c, db, selected, false, WideScope.DEFAULT, null);
    }

    static List<Column> outputColumns(Connection c, String db, String stg, List<?> rules, WideScope scope) throws SQLException {
        if (rules.size() > 48) throw new IllegalArgumentException("最多添加 48 个输出列");
        return parseColumns(c, db, JSON.valueToTree(rules), true, scope, stg);
    }

    private static List<Column> parseColumns(Connection c, String db, JsonNode selected, boolean output, WideScope scope, String stg) throws SQLException {
        List<Column> columns = new ArrayList<>();
        Map<String, Long> versions = new java.util.HashMap<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode item : selected) {
            if (!output && !item.has("analysis")) continue;
            if (!output && columns.size() >= MAX_COLUMNS) throw new IllegalArgumentException("每个课题最多配置 12 个分析变量");
            String module = item.path("module").asText("");
            String code = item.path("code").asText("");
            boolean event = output && Set.of("measure", "tube").contains(module);
            if ((!event && !Set.of("lab", "observe", "drug", "abs", "io").contains(module)) || code.isBlank() || code.length() > 288
                    || (!output && !seen.add(module + "|" + code))) {
                throw new IllegalArgumentException("课题变量模块、编码无效或重复");
            }
            JsonNode rule = item.path("analysis");
            String method = rule.path("aggregation").asText("");
            JsonNode hours = rule.path("hours");
            if (!METHODS.containsKey(method) || !hours.isInt() || !WINDOWS.contains(hours.intValue())
                    || ("USED".equals(method) && !"drug".equals(module) && !event)) {
                throw new IllegalArgumentException("请选择有效的聚合方式和入科时间窗");
            }
            Column column = resolveColumn(c, db, module, code, method, hours.intValue(), rule, scope, stg, versions);
            if (output && !seen.add(column.variable.key())) throw new IllegalArgumentException("同一项目的取值规则重复");
            columns.add(column);
        }
        return List.copyOf(columns);
    }

    private static Column resolveColumn(Connection c, String db, String module, String code,
                                        String method, int hours, JsonNode rule, WideScope scope,
                                        String stg, Map<String, Long> versions) throws SQLException {
        String savedUnit = rule.path("unit").asText("").trim();
        String match = rule.path("match").asText("all");
        if (!Set.of("all", "present", "absent").contains(match)) throw new IllegalArgumentException("匹配条件无效");
        var low = bound(rule, "min");
        var high = bound(rule, "max");
        if (low != null && high != null && low.compareTo(high) > 0) throw new IllegalArgumentException("取值下限不能高于上限");
        boolean drug = module.equals("drug");
        boolean numeric = !Set.of("COUNT", "USED").contains(method) || low != null || high != null;
        List<Integer> days = new ArrayList<>();
        if (rule.has("days")) {
            JsonNode list = rule.get("days");
            if (!list.isArray() || list.isEmpty() || list.size() > 30 || hours != 0) throw new IllegalArgumentException("请选择有效入组日");
            for (JsonNode day : list) {
                if (!day.isInt() || day.intValue() < 1 || day.intValue() > 30 || days.contains(day.intValue())) {
                    throw new IllegalArgumentException("入组日应为 D1 至 D30 且不可重复");
                }
                days.add(day.intValue());
            }
            days.sort(Integer::compare);
        }
        boolean tube = module.equals("tube");
        boolean event = tube || module.equals("measure");
        if (event && (numeric || !savedUnit.isEmpty())) throw new IllegalArgumentException("措施与导管仅支持记录数和有无记录");
        String sql = "SELECT i.item_code, i.item_name, i.item_unit, i.is_number, d.display_name"
                + (module.equals("io") ? ", i.io_type" : "") + " FROM "
                + db + ".dim_item i LEFT JOIN " + db + ".research_variable_def d"
                + " ON d.module=i.source_module AND d.var_code=i.item_code AND d.del_flag='0'"
                + " WHERE i.source_module=? AND i.item_code=? AND i.del_flag='0'"
                + " AND (d.id IS NULL OR d.enabled='1')";
        String name;
        String unit;
        boolean count = method.equals("COUNT");
        String direction = null;
        if (tube) {
            name = switch (code) {
                case "observations" -> "导管观察";
                case "removed" -> "导管已拔管标记";
                default -> throw new IllegalArgumentException("无效的导管记录类型");
            };
            unit = "";
        } else if (event && code.equals("*")) {
            name = "全部措施";
            unit = "";
        } else try (var ps = c.prepareStatement(sql)) {
            ps.setString(1, module);
            ps.setString(2, code);
            try (var rs = ps.executeQuery()) {
                if (!rs.next() || !code.equals(rs.getString("item_code"))) {
                    throw new IllegalArgumentException("课题变量已停用或字典编码已变化，请重新核对");
                }
                name = rs.getString("display_name");
                if (name == null || name.isBlank()) name = rs.getString("item_name");
                if (name == null || name.isBlank()) name = code;
                unit = rs.getString("item_unit");
                unit = unit == null ? "" : unit.trim();
                if (module.equals("io")) direction = rs.getString("io_type");
                if (numeric && drug) {
                    if (savedUnit.isBlank() || savedUnit.length() > 96) throw new IllegalArgumentException("请填写执行记录的原始剂量单位");
                    unit = savedUnit;
                }
                if (numeric && !drug && (unit.isEmpty() || !unit.equals(savedUnit) || "0".equals(rs.getString("is_number")))) {
                    throw new IllegalArgumentException("字典单位或数值类型已变化，请重新核对课题变量");
                }
                if (rs.next()) throw new IllegalArgumentException("字典编码不唯一，无法取数");
            }
        }

        boolean mysql = QueryDialect.isMysql(c);
        String time = switch (module) {
            case "lab" -> "f.check_time";
            case "observe", "abs", "io", "measure" -> "f.item_time";
            case "tube" -> "f.record_time";
            case "drug" -> "f.execute_time";
            default -> throw new IllegalArgumentException("未知的来源模块");
        };
        List<Object> params = new ArrayList<>();
        String value = null;
        StringBuilder expr;
        if (event) {
            String table = stg + (tube ? ".stg_tube_record" : ".stg_measure_module_item_record");
            if (!versions.containsKey(module)) {
                try (var check = c.prepareStatement("SELECT MAX(id) FROM " + table)) {
                    check.setQueryTimeout(5);
                    try (var rs = check.executeQuery()) {
                        rs.next();
                        long last = rs.getLong(1);
                        if (rs.wasNull()) throw new IllegalArgumentException(name + "来源尚未装载");
                        versions.put(module, last);
                    }
                }
            }
            // 先确定源记录最新版本，再判断删除、停留归属及时间，防止旧版本重新命中。
            long last = versions.get(module);
            expr = new StringBuilder(" FROM ").append(table).append(" f WHERE f.del_flag='0'")
                    .append(" AND f.src_patient_id=s.src_stay_id AND f.id <= ").append(last)
                    .append(" AND NOT EXISTS (SELECT 1 FROM ").append(table)
                    .append(" newer WHERE newer.src_record_id=f.src_record_id AND newer.load_batch>f.load_batch AND newer.id <= ")
                    .append(last).append(")");
            if (tube) {
                expr.append(code.equals("removed") ? " AND f.src_del_flag='2'" : " AND f.src_del_flag IN ('0','2')");
            } else {
                expr.append(" AND f.src_del_flag='0'");
                if (!code.equals("*")) {
                    expr.append(mysql ? " AND BINARY f.item_code=?" : " AND f.item_code=?");
                    params.add(code);
                }
            }
        } else {
            var grain = VariableCatalog.grain(module, direction);
            if (grain == null) throw new IllegalArgumentException("该来源暂不支持聚合");
            value = drug ? "f.drug_dose" : "f." + grain.valueExpr();
            expr = new StringBuilder(" FROM {db}.").append(grain.factTable()).append(" f WHERE f.del_flag='0'")
                .append(" AND f.patient_id=s.patient_id AND f.encounter_id=s.encounter_id");
            if (grain.grainColumn().equals("stay_id")) expr.append(" AND f.stay_id=s.id");
            if (drug) {
                expr.append(mysql ? " AND BINARY f.drug_code=?" : " AND f.drug_code=?");
                params.add(code);
            } else {
                expr.append(" AND f.item_id IN (SELECT di.id FROM {db}.dim_item di")
                        .append(" WHERE di.source_module=? AND di.item_code=? AND di.del_flag='0')");
                params.add(module);
                params.add(code);
            }
        }
        String anchor = scope.anchor();
        expr.append(" AND ").append(time).append(" >= ").append(anchor)
                .append(" AND (s.out_depart_time IS NULL OR ").append(time).append(" <= s.out_depart_time)");
        if (hours > 0) expr.append(" AND ").append(time).append(" <= ").append(shift(anchor, hours, mysql));
        if (!days.isEmpty()) {
            var windows = new ArrayList<String>();
            for (int day : days) {
                windows.add("(" + time + " >= " + shift(anchor, (day - 1) * 24, mysql)
                        + " AND " + time + " < " + shift(anchor, day * 24, mysql) + ")");
            }
            expr.append(" AND (").append(String.join(" OR ", windows)).append(")");
        }
        if (numeric) {
            String unitField = drug ? "f.drug_dose_unit" : "f.item_unit";
            expr.append(mysql ? " AND BINARY TRIM(" : " AND TRIM(").append(unitField).append(")=?");
            params.add(unit);
            expr.append(" AND ").append(value).append(" IS NOT NULL");
            if (module.equals("lab")) expr.append(" AND f.parse_status='numeric' AND f.comparator IS NULL");
        }
        if (low != null) { expr.append(" AND ").append(value).append(" >= ?"); params.add(low); }
        if (high != null) { expr.append(" AND ").append(value).append(" <= ?"); params.add(high); }
        String window = hours == 0 ? "本次 ICU 停留" : "入科 " + hours + "h 内";
        if (scope.enrollment() != null) window = hours == 0 ? "入组至出科" : "入组 " + hours + "h 内";
        if (!days.isEmpty()) window = String.join("+", days.stream().map(d -> "D" + d).toList());
        String range = (low == null ? "" : " ≥" + low.toPlainString()) + (high == null ? "" : " ≤" + high.toPlainString());
        String statistic = event && method.equals("USED") ? "有无记录" : METHODS.get(method);
        String label = name + " · " + window + (drug && count ? "执行记录数" : statistic)
                + (range.isEmpty() ? "" : "（原值" + range + " " + unit + "）");
        String note = module + " / " + code + (days.isEmpty() ? "，含窗口终点" : "，入组日起每 24 小时为一天，左闭右开") + "，最晚至出科。";
        if (numeric) note += "按原始单位 " + unit + " 筛选有效数值。";
        if (numeric && module.equals("lab")) note += "排除非精确检验结果。";
        if (count || method.equals("USED")) note += "0 表示未见满足条件的记录。";
        String identity = String.join("\n", module, code, method, Integer.toString(hours), numeric ? unit : "", name);
        if (event) {
            identity += "\n" + versions.get(module);
            note += "按源记录最新批次统计，装载序号上限 " + versions.get(module) + "。";
            if (tube) note += "按观察时间统计，含已拔管标记，不能推算置管时长。";
        }
        if (!days.isEmpty() || !range.isEmpty() || !match.equals("all") || scope.enrollment() != null) {
            identity += "\n" + days + "|" + range + "|" + match + "|" + anchor;
        }
        String key = "rv_" + ManifestService.sha256(identity).substring(0, 16);
        String join = "";
        String result;
        if ("MEDIAN".equals(method)) {
            // 每次停留独立排序。奇数取中间一项，偶数取中间两项的均值，保留重复测量的权重。
            join = " LEFT JOIN (SELECT sid, AVG(measured) AS mid_value FROM (SELECT s.id AS sid, "
                    + value + " AS measured, ROW_NUMBER() OVER(PARTITION BY s.id ORDER BY " + value + ") AS pos_no,"
                    + " COUNT(*) OVER(PARTITION BY s.id) AS cnt FROM {db}.dim_stay s JOIN "
                    + expr.substring(" FROM ".length()).replace(" f WHERE ", " f ON ")
                    + " WHERE s.del_flag='0') ranked WHERE pos_no * 2 BETWEEN cnt AND cnt + 2 GROUP BY sid) "
                    + key + " ON " + key + ".sid=s.id";
            result = key + ".mid_value";
        } else {
            String aggregate = switch (method) {
                case "COUNT" -> "COUNT(*)";
                case "USED" -> "CASE WHEN COUNT(*) > 0 THEN 1 ELSE 0 END";
                default -> method + "(" + value + ")";
            };
            result = "(SELECT " + aggregate + expr + ")";
        }
        String sqlExpr = "CASE WHEN s.patient_id IS NULL OR s.encounter_id IS NULL OR s.in_depart_time IS NULL"
                + (event ? " OR s.src_stay_id IS NULL" : "")
                + " OR s.out_depart_time < s.in_depart_time THEN NULL ELSE " + result + " END";
        Variable v = new Variable(key, label, Table1Variables.Kind.CONTINUOUS, sqlExpr,
                count ? "条" : method.equals("USED") ? "1/0" : unit, count || method.equals("USED"), note, "课题变量");
        return new Column(v, List.copyOf(params), join, match);
    }

    private static java.math.BigDecimal bound(JsonNode rule, String field) {
        if (!rule.hasNonNull(field)) return null;
        var value = rule.get(field);
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || Math.abs(value.asDouble()) > 1e15
                || value.decimalValue().scale() > 12) throw new IllegalArgumentException("请核对数值范围");
        return value.decimalValue().stripTrailingZeros();
    }

    private static String shift(String anchor, int hours, boolean mysql) {
        return mysql ? "DATE_ADD(" + anchor + ", INTERVAL " + hours + " HOUR)"
                : "DATEADD(HOUR, " + hours + ", " + anchor + ")";
    }
}

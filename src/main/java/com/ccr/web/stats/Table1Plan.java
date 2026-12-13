package com.ccr.web.stats;

import com.ccr.web.stats.Table1Variables.Variable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 分组列参与取数，表体只展示其余变量。所有表达式和列名都来自服务端注册表。 */
public final class Table1Plan {
    private final List<Variable> columns;
    private final Variable group;
    private final List<ProjectVariables.Column> rules;
    private final WideScope scope;

    private Table1Plan(List<Variable> columns, Variable group, List<ProjectVariables.Column> rules, WideScope scope) {
        this.rules = rules;
        this.scope = scope;
        this.columns = columns;
        this.group = group;
    }

    public static Table1Plan select(List<?> keys, String groupKey) {
        return select(keys, groupKey, List.of());
    }

    static Table1Plan select(List<?> keys, String groupKey, List<ProjectVariables.Column> project) {
        List<Variable> available = new ArrayList<>(Table1Variables.all());
        project.forEach(c -> available.add(c.variable()));
        Variable group = null;
        Set<String> selected = new LinkedHashSet<>();
        if (keys == null || keys.isEmpty() || keys.size() > available.size()) {
            throw new IllegalArgumentException("请至少选择一个有效的表体变量");
        }
        for (Object key : keys) {
            if (!(key instanceof String name) || available.stream().noneMatch(v -> v.key().equals(name))) {
                throw new IllegalArgumentException("变量未登记或课题取值规则已变化，请刷新后重新选择");
            }
            if (!selected.add(name)) {
                throw new IllegalArgumentException("变量清单存在重复项");
            }
        }
        if (groupKey != null && !groupKey.isBlank()) {
            group = Table1Variables.byKey(groupKey)
                    .orElseThrow(() -> new IllegalArgumentException("未知的分组变量"));
            if (group.kind() == Table1Variables.Kind.CONTINUOUS) {
                throw new IllegalArgumentException("分组变量不能是连续变量");
            }
            selected.add(group.key());
            if (selected.size() == 1) {
                throw new IllegalArgumentException("请至少选择一个分组列以外的变量");
            }
        }
        var rules = project.stream().filter(c -> selected.contains(c.variable().key())).toList();
        return new Table1Plan(available.stream().filter(v -> selected.contains(v.key())).toList(), group, rules, WideScope.DEFAULT);
    }

    Table1Plan withScope(WideScope scope) {
        return new Table1Plan(columns, group, rules, scope);
    }

    WideScope scope() { return scope; }

    String joins() {
        return String.join("", rules.stream().map(ProjectVariables.Column::join).toList());
    }

    String restrict(String sql) {
        var conditions = new ArrayList<String>();
        for (var rule : rules) {
            if (rule.match().equals("all")) continue;
            boolean present = rule.match().equals("present");
            String column = Table1Service.alias(rule.variable().key());
            if (rule.variable().integer()) conditions.add(column + (present ? " > 0" : " = 0"));
            else conditions.add(column + (present ? " IS NOT NULL" : " IS NULL"));
        }
        if (conditions.isEmpty()) return sql;
        return "SELECT * FROM (" + sql + ") extracted WHERE " + String.join(" AND ", conditions);
    }

    /** SELECT 中的变量占位符位于队列 WHERE 之前。 */
    public List<Object> bindParams(List<Object> whereParams) {
        List<Object> params = new ArrayList<>();
        for (var rule : rules) if (rule.join().isEmpty()) params.addAll(rule.params());
        for (var rule : rules) if (!rule.join().isEmpty()) params.addAll(rule.params());
        params.addAll(whereParams);
        params.addAll(scope.selected());
        return params;
    }

    public List<Variable> columns() {
        return columns;
    }

    public List<String> headers() {
        List<String> headers = scope.headers();
        for (var v : columns) {
            String label = v.label() + (v.unit().isBlank() ? "" : "（" + v.unit() + "）");
            headers.add(label);
        }
        return headers;
    }

    public Variable group() {
        return group;
    }
}

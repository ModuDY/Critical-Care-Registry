package com.ccr.web.stats;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Table 1（群体统计基线表）的接口。
 *
 * <p><b>独立成控制器而不塞进 {@code ApiController}：</b>后者已有 9 个位置参数，
 * 加第 10 个会把"应当按需注入"的警告变成既成事实。
 *
 * <p><b>路径放在 {@code /api/stats} 下</b>而不是 {@code /api/cohort}：
 * 队列是"取人"，统计是"描述这批人"。两者的输入相同（同一个 filter），
 * 但产物、缓存策略与失败的后果完全不同——混在一个命名空间下，
 * 以后要给 statistics 加独立权限或限流会无从下手。
 */
@RestController
@RequestMapping("/api/stats")
public class Table1Controller {

    private final Table1Service service;
    private final com.ccr.web.ProjectService projects;

    public Table1Controller(Table1Service service, com.ccr.web.ProjectService projects) {
        this.service = service;
        this.projects = projects;
    }

    /**
     * Table 1。
     *
     * @param q           关键词（与队列接口一致，会并入筛选条件）
     * @param filter      结构化筛选 JSON（与队列接口完全相同）
     * @param groupBy     分组变量 key，留空则只出整体列
     * @param projectCode 课题编码。<b>给了就按该课题的队列快照取数</b>——
     *                    不只是条件，还包括它绑定时所用的派生批次。
     */
    @GetMapping("/table1")
    public Map<String, Object> table1(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "") String filter,
                                      @RequestParam(defaultValue = "") String groupBy,
                                      @RequestParam(defaultValue = "") String projectCode,
                                      @RequestParam(required = false) String variables) {
        try {
            CohortFilter parsed = CohortFilterParser.parse(filter);
            // 批次只从课题行取，绝不接受页面手填：一个手填的批号能造出一份
            // 分母、Table 1、图表全都自洽却查无此据的结果，事后没人发现得了。
            // 课题行上那个批号有登记、有绑定时刻，才配当复现的依据。
            //
            // 仍传 null 时会由服务侧解析「当前公共批次」——那是「没记录批次」的
            // 退让路径，不是默认路径。前端只在「按课题快照算」时才会带 projectCode。
            String batch = projectCode == null || projectCode.isBlank()
                    ? null : projects.cohortBatchOf(projectCode);
            if (variables != null) {
                return service.build(parsed.withKeyword(q), groupBy, batch, List.of(variables.split(",", -1)), projectCode);
            }
            return service.build(parsed.withKeyword(q), groupBy.isBlank() ? null : groupBy, batch);
        } catch (CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
    }

    /**
     * 可作为分组变量的清单。
     *
     * <p><b>把「哪些变量能分组」由后端给出，而不是前端写死。</b>
     * 连续变量做分组需要先离散化（如年龄按 &lt;65 / ≥65 切），
     * 本版未实现；若前端自己列出全部分组选项，
     * 选到连续变量时会得到 400，而用户不知道为什么。
     * 由后端只返回可分组的那些，界面就不会给出无效选项。
     */
    @GetMapping("/table1/groups")
    public Map<String, Object> groups() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> opts = Table1Variables.all().stream()
                .filter(v -> v.kind() != Table1Variables.Kind.CONTINUOUS)
                .map(v -> {
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("key", v.key());
                    o.put("label", v.label());
                    o.put("kind", v.kind().name().toLowerCase());
                    o.put("note", v.note());
                    return o;
                }).toList();
        m.put("options", opts);
        m.put("note", "连续变量分组需先离散化，本版未实现，故不在此列出");
        return m;
    }

    /**
     * 变量清单（不含数据），供前端渲染表头与说明。
     *
     * <p>与 {@code table1} 分开的理由：前端需要先知道有哪些变量、
     * 分组顺序如何，才能在<b>没有数据</b>时也渲染出骨架。
     * 若让前端从 table1 的 rows 反推，空队列时就渲染不出任何东西。
     */
    @GetMapping("/table1/variables")
    public Map<String, Object> variables(@RequestParam(defaultValue = "") String projectCode) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        int total = Table1Variables.all().size();
        try {
            var project = service.projectVariables(projectCode);
            if (!project.isEmpty()) {
                out.add(variableGroup("课题变量", project));
                total += project.size();
            }
        } catch (IllegalArgumentException e) {
            m.put("projectWarning", e.getMessage());
        }
        for (String group : Table1Variables.orderedGroups()) {
            out.add(variableGroup(group, Table1Variables.byGroup(group)));
        }
        m.put("groups", out);
        m.put("freezeAvailable", service.freezeAvailable());
        m.put("total", total);
        m.put("note", "含 " + total + " 个已登记变量。分组变量自身不重复成行。");
        return m;
    }

    private static Map<String, Object> variableGroup(String label, List<Table1Variables.Variable> variables) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("group", label);
        m.put("variables", variables.stream().map(v -> Map.of(
                "key", v.key(), "label", v.label(), "unit", v.unit(), "note", v.note(),
                "kind", v.kind().name().toLowerCase())).toList());
        return m;
    }
}

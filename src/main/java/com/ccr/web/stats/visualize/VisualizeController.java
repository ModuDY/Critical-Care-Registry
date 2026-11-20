package com.ccr.web.stats.visualize;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 自助可视化取数接口。
 *
 * <p><b>路径独立放在 {@code /api/visualize}：</b>现有 {@code /api/charts} 是三张
 * 固定图，字段与分档写死，且被研究包一致性校验引用；本接口是「选字段 → 选图型」
 * 的通用取数层，两者不能互相改写。
 *
 * <p><b>{@code filter} 用 JSON 字符串而不是若干标量参数：</b>与 {@code /api/charts}
 * 和 {@code /api/cohort} 保持同一种入参形态，前端把队列页那份条件原样带过来，
 * 不必在两个页面各拼一次——拼两次就会有两套空值语义。
 *
 * <p><b>读操作，所有登录角色可用：</b>与现有 charts 页一致；导出图片/数据的
 * 权限约束留给 P2 的前端导出动作，本接口不产生数据资产。
 */
@RestController
@RequestMapping("/api/visualize")
public class VisualizeController {

    private final VisualizeService service;
    private final com.ccr.web.ProjectService projects;

    public VisualizeController(VisualizeService service, com.ccr.web.ProjectService projects) {
        this.service = service;
        this.projects = projects;
    }

    /**
     * 课题侧要钉的派生批次。
     *
     * <p>批次只从课题行取，不接受页面手填（理由同 {@code Table1Controller}）。
     * 空课题编码返回 null，由服务侧按「不钉批次」处理。
     */
    private String batchOf(String projectCode) {
        return projectCode == null || projectCode.isBlank()
                ? null : projects.cohortBatchOf(projectCode);
    }

    /**
     * 通用聚合：柱状 / 折线 / 饼图共用。
     *
     * @param module     必填，dim_item.source_module
     * @param code       必填，主变量 item_code
     * @param filter     可选，队列筛选 JSON
     * @param projectCode 可选，课题编码，用于取派生批次
     * @param seriesCode 可选，分组变量 item_code，用于分组柱状 / 分组折线
     */
    @GetMapping("/aggregate")
    public Map<String, Object> aggregate(
            @RequestParam(defaultValue = "") String module,
            @RequestParam(defaultValue = "") String code,
            @RequestParam(defaultValue = "") String filter,
            @RequestParam(defaultValue = "") String projectCode,
            @RequestParam(defaultValue = "") String seriesCode) {
        require(module, "module");
        require(code, "code");
        String s = seriesCode == null || seriesCode.isBlank() ? null : seriesCode.trim();
        return service.aggregate(module.trim(), code.trim(), parse(filter),
                batchOf(projectCode), s);
    }

    /**
     * 散点成对取值。凑不出同一粒度时由服务侧返回 400，
     * 而不是给出一张「看着像相关性、实际是两套人」的图。
     */
    @GetMapping("/pairs")
    public Map<String, Object> pairs(
            @RequestParam(defaultValue = "") String module,
            @RequestParam(defaultValue = "") String xCode,
            @RequestParam(defaultValue = "") String yCode,
            @RequestParam(defaultValue = "") String filter,
            @RequestParam(defaultValue = "") String projectCode,
            @RequestParam(defaultValue = "5000") int limit) {
        require(module, "module");
        require(xCode, "xCode");
        require(yCode, "yCode");
        return service.pairs(module.trim(), xCode.trim(), yCode.trim(), parse(filter),
                batchOf(projectCode), limit);
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "参数 " + name + " 必填");
        }
    }

    /**
     * 解析队列条件。照抄 {@code ChartController#parse} 的语义：
     * 空串与空对象都等于不筛选；不合法时 400，而不是悄悄按全院算。
     */
    static CohortFilter parse(String filter) {
        try {
            return CohortFilterParser.parse(filter);
        } catch (CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
    }
}

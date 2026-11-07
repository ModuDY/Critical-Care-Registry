package com.ccr.web.stats;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 科研图表接口（T5.3）。
 *
 * <p><b>路径放在 {@code /api/charts} 下</b>而不是并入 {@code /api/stats}：
 * {@code /api/stats} 下的接口接受一个队列筛选条件（{@code filter}），
 * 产物是「这批人的统计」；本控制器的三张图是<b>全院口径</b>的分布与构成，
 * 不接受筛选。混在一个命名空间下，以后给图加「跟随队列」的能力时，
 * 调用方会分不清哪些接口吃 filter、哪些不吃。
 *
 * <p><b>三个接口都是 GET 且无参数</b>：本版不支持「跟随队列筛选」，
 * 也就不该在签名上预留参数——预留了却不用，前端会以为传了会生效。
 */
@RestController
@RequestMapping("/api/charts")
public class ChartController {

    private final ChartService service;

    public ChartController(ChartService service) {
        this.service = service;
    }

    /** 停留时长分档分布（6 档 + 三类单独计数） */
    @GetMapping("/los")
    public Map<String, Object> los() {
        return service.losDistribution();
    }

    /** 结局构成（结局 × 例数），含死亡率与未结算说明 */
    @GetMapping("/outcome")
    public Map<String, Object> outcome() {
        return service.outcomeMix();
    }

    /** SOFA 六项子分均值 + 完整度分层 */
    @GetMapping("/score")
    public Map<String, Object> score() {
        return service.scoreCompare();
    }

    /**
     * 三张图的可用性清单。
     *
     * <p><b>为什么要有这个接口：</b>前端的图例区需要提前知道
     * 「哪些图能画」。实测有三类数据当前不足以支撑图：
     * 治疗区间（用药覆盖仅 7.3%）、APACHE II（无有效完整度）、
     * SOFA 按结局分组（死亡组仅 5 例）。把这些作为「已登记但暂不可用」
     * 返回，前端就能解释「为什么这里没有这张图」，
     * 而不是让读者以为平台忘了做。
     */
    @GetMapping("/catalog")
    public Map<String, Object> catalog() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> items = new java.util.ArrayList<>();

        items.add(chart("los", "停留时长分布", "/api/charts/los", true,
                "6 档分档 + 三类单独计数；超 90 天落末档不展开"));

        items.add(chart("outcome", "结局构成", "/api/charts/outcome", true,
                "按未结算单列；死亡率分母为已结算例数"));

        items.add(chart("score", "SOFA 子项对比", "/api/charts/score", true,
                "六项均值 + 完整度分层；缺项 ≤1 不等于测得最全"));

        items.add(chart("interval", "治疗区间泳道", null, false,
                "用药事实仅覆盖 486/6,623 次停留（7.3%），且时间窗仅 2025-04 至 2025-07 四个月；"
                        + "以 7% 的病人画全院用药区间不成立，待装载覆盖后再做"));

        items.add(chart("apache2", "APACHE II 分布", null, false,
                "最高完整度仅 8/14、14 项齐全 0 例；缺 13 项那 3,294 例总分均值 4.41 "
                        + "正落在年龄分区间内，不是病情评分（见 T5.11）"));

        items.add(chart("scoreGrouped", "SOFA 按结局分组对比", null, false,
                "缺项 ≤1 的 145 例中死亡组仅 5 例，低于 MIN_GROUP_N=10，"
                        + "组间比较给不出结论；且该子集全部只缺凝血一项"));

        m.put("items", items);
        m.put("note", "可用 " + items.stream().filter(i -> (Boolean) i.get("available")).count()
                + " 张，暂不可用 " + items.stream().filter(i -> !(Boolean) i.get("available")).count()
                + " 张。暂不可用的每项都已写明原因——"
                + "不画图不是遗漏，是当前数据不足以支撑可辩护的图。");
        return m;
    }

    private static Map<String, Object> chart(String key, String label, String endpoint,
                                             boolean available, String note) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("key", key);
        o.put("label", label);
        o.put("endpoint", endpoint);
        o.put("available", available);
        o.put("note", note);
        return o;
    }
}

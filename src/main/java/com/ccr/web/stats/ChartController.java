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
 * 科研图表接口（T5.3 / T5.3b）。
 *
 * <p><b>路径放在 {@code /api/charts} 下</b>而不是并入 {@code /api/stats}：
 * {@code /api/stats} 下的接口产物是「这批人的统计」，本控制器原本是
 * <b>全院口径</b>的分布与构成，不接受筛选。
 *
 * <p><b>T5.3b 起三张图都接受 {@code filter}，与队列 / Table 1 / 数据集
 * 共用同一份编译结果。</b>改动的原因是实测出来的一个硬冲突：
 * Table 1 一直是队列口径，而这些图一直是全院口径。实测「停留 ≥3 天」
 * 这一个条件就让两者相差 2,774 例（Table 1 的 n=3,849，图注分母 6,623）。
 * 两者单独看都正确，一旦同框（一键研究包里必然同框）就是
 * 「同一个 dataset_version 下两个分母」——研究包的全部意义是
 * 「从同一冻结版本可重建论文数字与图表」，数字对不上等于包不成立。
 *
 * <p><b>空 {@code filter} 的行为必须与改造前逐位一致。</b>这是本轮的硬约束：
 * 不传条件时 {@code los} 分母仍是 6,623、{@code score} 的 n 仍是 145、
 * 六项均值一位不差（已用真实库回读比对）。若「跟随队列」顺手把全院数字
 * 改掉了，所有既有截图、既有图注、既有投稿材料都会失效。
 *
 * <p><b>为什么 {@code filter} 用 JSON 字符串而不是若干个标量参数：</b>
 * 与 {@code /api/cohort} 保持同一种入参形态。前端只需把队列页那份
 * {@code filter} 原样带过来，不必在两个页面各自拼一次参数——
 * 拼两次就有两套「空值的含义」，而空条件等于不筛选、不是等于筛出 0 条，
 * 这个语义一旦分叉，用户会看到「结果为空」却不知道为什么。
 */
@RestController
@RequestMapping("/api/charts")
public class ChartController {

    private final ChartService service;

    public ChartController(ChartService service) {
        this.service = service;
    }

    /** 停留时长分档分布（6 档 + 三类单独计数），可跟随队列筛选 */
    @GetMapping("/los")
    public Map<String, Object> los(@RequestParam(defaultValue = "") String filter) {
        return service.losDistribution(parse(filter));
    }

    /** 结局构成（结局 × 例数），含死亡率与未结算说明，可跟随队列筛选 */
    @GetMapping("/outcome")
    public Map<String, Object> outcome(@RequestParam(defaultValue = "") String filter) {
        return service.outcomeMix(parse(filter));
    }

    /** SOFA 六项子分均值 + 完整度分层，可跟随队列筛选 */
    @GetMapping("/score")
    public Map<String, Object> score(@RequestParam(defaultValue = "") String filter) {
        return service.scoreCompare(parse(filter));
    }

    /**
     * 解析队列条件。
     *
     * <p><b>空串与空对象一视同仁</b>：{@code CohortFilterParser.parse("")}
     * 返回空条件（等于不筛选），这与前端不传相同的效果。
     * 若把空串当成「筛出 0 条」，队列页清空条件后会显示一张空图，
     * 而用户以为是自己筛得太严。
     *
     * <p><b>不合法时返回 400 而不是静默忽略</b>：条件写错时若悄悄按全院算，
     * 用户会拿到一张数字对但前提错的图，且看不出来。
     */
    private static CohortFilter parse(String filter) {
        try {
            return CohortFilterParser.parse(filter);
        } catch (CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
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
                "6 档分档 + 三类单独计数；超 90 天落末档不展开；跟随队列筛选"));

        items.add(chart("outcome", "结局构成", "/api/charts/outcome", true,
                "按未结算单列；死亡率分母为已结算例数；跟随队列筛选"));

        items.add(chart("score", "SOFA 子项对比", "/api/charts/score", true,
                "六项均值 + 完整度分层；缺项 ≤1 不等于测得最全；跟随队列筛选"));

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

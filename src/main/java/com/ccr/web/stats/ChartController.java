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
 * 不传条件时的分母与各分项均值一位不差（已用真实库回读比对）。
 * <b>验收比的是「同一次装载内是否一致」，不是某几个数字</b>——
 * 数字随派生层重装而变（同一口径的 SOFA 可用例数在三个批次上是 145 / 38 / 38），
 * 把它们写进注释或文案，下一次装载就变成错的。
 * 若「跟随队列」顺手把全院口径改掉了，所有既有截图、既有图注、
 * 既有投稿材料都会失效，那才是本条要防的事。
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
    private final com.ccr.web.ProjectService projects;

    public ChartController(ChartService service, com.ccr.web.ProjectService projects) {
        this.service = service;
        this.projects = projects;
    }

    /**
     * 课题侧要钉的派生批次。
     *
     * <p><b>为什么三张图都要它：</b>SOFA 那张图直接读 {@code derived_sofa}，
     * 而派生表按 {@code load_batch} 累积、同一停留在多批里都有行。不钉批次，
     * 图上的 SOFA 六项均值就是「跨三次装载取最大值」的结果——这个口径
     * 与队列页筛人用的口径（钉了批次）不是同一个，两边各自都算得通。
     *
     * <p>批次只从课题行取，不接受页面手填（理由同 {@code Table1Controller}）。
     * 空课题编码返回 null，由服务侧解析当前公共批次。
     */
    private String batchOf(String projectCode) {
        return projectCode == null || projectCode.isBlank()
                ? null : projects.cohortBatchOf(projectCode);
    }

    /** 停留时长分档分布（6 档 + 三类单独计数），可跟随队列筛选 */
    @GetMapping("/los")
    public Map<String, Object> los(@RequestParam(defaultValue = "") String filter,
                                   @RequestParam(defaultValue = "") String projectCode) {
        return service.losDistribution(parse(filter), batchOf(projectCode));
    }

    /** 结局构成（结局 × 例数），含死亡率与未结算说明，可跟随队列筛选 */
    @GetMapping("/outcome")
    public Map<String, Object> outcome(@RequestParam(defaultValue = "") String filter,
                                       @RequestParam(defaultValue = "") String projectCode) {
        return service.outcomeMix(parse(filter), batchOf(projectCode));
    }

    /** SOFA 六项子分均值 + 完整度分层，可跟随队列筛选 */
    @GetMapping("/score")
    public Map<String, Object> score(@RequestParam(defaultValue = "") String filter,
                                     @RequestParam(defaultValue = "") String projectCode) {
        return service.scoreCompare(parse(filter), batchOf(projectCode));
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
     * 「哪些图能画」。当前有三类数据不足以支撑图：
     * 治疗区间（用药事实的覆盖时间窗与队列不重叠）、APACHE II（无有效完整度）、
     * SOFA 按结局分组（可判读子集内某组例数不足）。把这些作为「已登记但暂不可用」
     * 返回，前端就能解释「为什么这里没有这张图」，
     * 而不是让读者以为平台忘了做。
     *
     * <p><b>本清单的 {@code note} 只写结构性原因，不写实测例数。</b>
     * 这些图正是「装载补齐后就该重新评估」的项，而写死的例数会在那之后
     * 变成一句与表格矛盾的话——读者无从判断该信哪一个。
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
                "用药事实覆盖的时间窗与队列不重叠、覆盖停留占比过低；"
                        + "以极少数病人画全院用药区间不成立，待装载覆盖后再做"));

        items.add(chart("fluid", "72h 液体平衡分布", null, false,
                "入量侧缺主项：io 模块里没有静脉输液类项目（0.9%NS、葡萄糖、血液制品一条都没有），"
                        + "入量只剩口服、鼻饲、冲洗这类小体积记录，而出量侧是完整的；"
                        + "两侧口径不对等，净平衡会整体偏向负值，"
                        + "此时画分布只会画出「入量源缺项」的形状，不是体液平衡的形状。"
                        + "待入量侧补齐（io 补项或改从医嘱执行取输液量）后重启"));

        items.add(chart("apache2", "APACHE II 分布", null, false,
                "生理项多数无事实层来源，无一例构成完整的 14 项评分；"
                        + "各档缺失组合又不同质，凑出的总分只是「若干个已知项之和」，"
                        + "不构成可解释的病情评分（见 T5.11）"));

        // 【理由在 2026-11-09 改写过一次】
        // 原文写的是「可判读子集当前不满足 MIN_GROUP_N，故本版不发布」。
        // 那是事实层只装着 38 例 SOFA 时的快照；本轮补齐 fact_lab 后可用例数到
        // 2,371（出包筛选后 1,396，两组均远超 10），这句话就不再成立。
        // 继续挂着一个已过期的理由，比不给理由更糟：读者会以为「再等等就有了」，
        // 而实际缺的是这个端点本身。
        items.add(chart("scoreGrouped", "SOFA 按结局分组对比", null, false,
                "本图未单独实现：分组对比端点尚不存在，而 Table 1 已对 SOFA 给出"
                        + "完整的组间检验（Welch t 与 SMD）并受 MIN_GROUP_N="
                        + com.ccr.stats.HypothesisTest.MIN_GROUP_N
                        + " 约束，同一指标不另立一套呈现口径；"
                        + "若要单列此图，应先实现端点再按同一门槛发布"));

        m.put("items", items);
        m.put("note", "可用 " + items.stream().filter(i -> (Boolean) i.get("available")).count()
                + " 张，暂不可用 " + items.stream().filter(i -> !(Boolean) i.get("available")).count()
                + " 张。暂不可用的每项都已写明原因——"
                + "不画图不是遗漏，而是数据或实现尚不足以支撑一张可辩护的图。"
                + "两者不可混为一谈：数据不足是「等装载」，实现缺失是「待开发」，"
                + "读者据此才知道该催哪一头。");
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

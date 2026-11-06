package com.ccr.web.cohort;

import java.util.ArrayList;
import java.util.List;

/**
 * 纳排漏斗：把「筛出多少」拆成「每一步排掉多少」（场景 S2 / S3）。
 *
 * <p><b>为什么需要它：</b>现有队列接口只给一个 {@code total}。研究者问的是
 * 「为什么只有 120 例」，而平台只能回答「因为符合条件的是 120 例」——
 * 这不构成回答。写标书时说不清「排除了谁、排除了多少」，
 * 伦理申报与样本量估算都过不去；发表时的 STROBE 流程图也画不出来。
 *
 * <p><b>口径必须逐步累加，不能各步独立计数。</b>一种常见的错做法是：
 * 对每个条件单独跑一次 {@code COUNT}，得到「年龄排除 800、SOFA 排除 900」，
 * 却发现两者之和超过总停留数——因为这些停留被两个条件同时排除，重复计数了。
 * 漏斗必须表达的是<b>序贯</b>关系：在第 N 步的剩余集合里，第 N+1 步又排掉多少。
 *
 * <p>因此本类采用<b>累加式（cascade）</b>：每一步的 SQL 都包含前面所有条件，
 * 差值才是该步的边际排除量。这样「最终剩余 = 总数 − 各步排除之和」恒成立，
 * 可以逐项核对，而不是只看一个总数信或不信。
 *
 * <p><b>不计入漏斗的维度：</b>排序与分页不影响人数，不产生漏斗步骤；
 * 关键词搜索在语义上属于"定位人"而不是"排除人"，但在漏斗里仍作为一步，
 * 因为它确实改变剩余集合，且研究者需要知道它排掉了多少。
 */
public record CohortFunnel(
        long baseAvailable,
        List<Step> steps,
        long finalCount,
        List<String> notes
) {

    /**
     * 一个纳排步骤。
     *
     * @param label      步骤名（用中文，与界面回显一致）
     * @param remaining  执行本步<b>之后</b>剩余的人数
     * @param excluded   本步边际排除人数 = 上一步剩余 − 本步剩余
     */
    public record Step(String label, long remaining, long excluded) {

        /** 排除率，相对上一步剩余。上一步为 0 时返回 null，不返回 0 或 100 */
        public Double excludedPercent(long previousRemaining) {
            if (previousRemaining <= 0) {
                return null;
            }
            return Math.round(excluded * 1000.0 / previousRemaining) / 10.0;
        }
    }

    public CohortFunnel {
        steps = steps == null ? List.of() : List.copyOf(steps);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    /**
     * 校验漏斗自洽性。
     *
     * <p><b>这是一条必须显式暴露的不变式，而不是可选的断言。</b>
     * 若 {@code baseAvailable} 与第一步的剩余对不上（差额既非排除也非 0），
     * 说明分母口径出了问题——例如第一步的 SQL 用了不同的基础过滤。
     * 那种情况下漏斗看起来完整，但每一格数字都不可信。
     *
     * @return 不自洽时的说明；自洽返回空列表
     */
    public List<String> inconsistencies() {
        List<String> out = new ArrayList<>();
        long previous = baseAvailable;
        for (Step s : steps) {
            if (s.remaining() < 0 || s.excluded() < 0) {
                out.add("步骤「" + s.label() + "」出现负数：" + s.remaining() + "/" + s.excluded());
            }
            if (s.remaining() > previous) {
                // 加条件后剩余变多，只可能是分母不同（例如某步漏了基础过滤），
                // 或者条件被解析成了 OR
                out.add("步骤「" + s.label() + "」剩余数（" + s.remaining()
                        + "）大于上一步（" + previous + "），纳排不可能增加样本");
            }
            long expectedExcluded = previous - s.remaining();
            if (s.excluded() != expectedExcluded) {
                out.add("步骤「" + s.label() + "」排除数（" + s.excluded()
                        + "）与相邻两步之差（" + expectedExcluded + "）不符");
            }
            previous = s.remaining();
        }
        if (!steps.isEmpty() && previous != finalCount) {
            out.add("末步剩余（" + previous + "）与最终人数（" + finalCount + "）不符");
        }
        return out;
    }

    /** 是否自洽 */
    public boolean consistent() {
        return inconsistencies().isEmpty();
    }
}

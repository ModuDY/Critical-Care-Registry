package com.ccr.web.stats.pack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预检结果：一次同步校验的全部产出。
 *
 * <p><b>为什么 {@code blocks} 与 {@code items} 同时存在，而不是让前端从 items 里筛：</b>
 * 「能不能出包」这个判定必须<b>只有一个出口</b>。若前端自己按
 * {@code verdict==FAIL || (UNKNOWN && denominatorClass)} 筛，那么这条规则
 * 就存在于两处，而两处必然在某人只改一处时不同——表现为「按钮可点但后端拒绝」
 * 或更糟的「按钮灰但后端其实会出包」。
 *
 * <p><b>{@code blocks} 里的每一条都是可直接渲染给用户的中文整句</b>，
 * 不是错误码：诊断页的第 4 段（差异表）与第 2 段（一句话结论）都直接用它。
 * 用户在压力下不会去查错误码表。
 *
 * @param ok              是否全部为 PASS（{@code softGap} 的 UNKNOWN 也计入 ok，
 *                        因为它允许出包）。注意它与 {@code blocks.isEmpty()} 同义，
 *                        保留两个形态是为了让调用方的意图在代码里显式可读
 * @param items           全部校验项，按「先分母类、后证据类」的顺序。
 *                        **顺序本身是设计的一部分**：用户先看到阻断原因，再看到缺口
 * @param blocks          阻断原因（中文整句），供诊断页逐条渲染
 * @param softGaps        允许出包但必须在包内标注的缺口（中文整句），
 *                        最终要进 {@code INDEX.md} 与 {@code consistency-check.csv}
 * @param denominators    各项分母（{@code base / cohort / table1 / los / outcome /
 *                        score / scoreN / dictTotal}），供诊断页与
 *                        {@code consistency-check.csv} 的回显
 * @param dictionaryCounts 逐模块字典条目数（{@code drug=8745 …}），
 *                        用来证明「字典是全量而非截断」（PRD §6.5.1）
 * @param whereCheck      冻结条件比对的完整结果
 */
public record PrecheckResult(boolean ok,
                             List<ConsistencyItem> items,
                             List<String> blocks,
                             List<String> softGaps,
                             Map<String, Long> denominators,
                             Map<String, Long> dictionaryCounts,
                             WhereCheck whereCheck) {

    public PrecheckResult {
        items = items == null ? List.of() : List.copyOf(items);
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        softGaps = softGaps == null ? List.of() : List.copyOf(softGaps);
        denominators = denominators == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(denominators));
        dictionaryCounts = dictionaryCounts == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(dictionaryCounts));
    }

    /**
     * 由校验项与缺口构造结果，<b>把「哪些项阻断」这条规则固定在本类里</b>。
     *
     * <p>调用方（预检、任务内 check）不得自己再筛一遍——两处各筛一次，
     * 「预检说可出包、任务里却拒绝」这类矛盾就不远了。
     */
    public static PrecheckResult of(List<ConsistencyItem> items,
                                    Map<String, Long> denominators,
                                    Map<String, Long> dictionaryCounts,
                                    WhereCheck whereCheck) {
        List<String> blocks = new java.util.ArrayList<>();
        List<String> gaps = new java.util.ArrayList<>();
        // 冻结条件那一项在 items 里已经有一份（precheck() 里 items.add(whereItem(where))），
        // 所以下面这个循环已经把它算进去了：UNKNOWN 时 softGap() 为真 → 进 gaps。
        // 故此处不能再按 whereCheck.verdict() 加第二条 —— 同一个缺口会在诊断页出现两遍
        // （一句讲差异、一句讲截断），用户会以为发现了两个不同的缺口。
        boolean whereAlreadyInItems = items.stream()
                .anyMatch(it -> "where.frozen".equals(it.key()));

        for (ConsistencyItem it : items) {
            if (it.blocks()) {
                blocks.add(it.name() + "（" + it.verdict() + "）：" + it.explain());
            } else if (it.softGap()) {
                gaps.add(it.name() + "：" + it.explain());
            }
        }

        // 兜底：若调用方没把冻结条件放进 items（例如将来有入口只传 WhereCheck），
        // 这里仍要把它算进去，否则「冻结条件不一致」会成为唯一的漏检项。
        if (!whereAlreadyInItems && whereCheck != null && whereCheck.blocks()) {
            blocks.add("冻结条件不一致："
                    + (whereCheck.differences().isEmpty()
                        ? "WHERE 文本或绑定参数与 manifest 不符"
                        : String.join("；", whereCheck.differences())));
        } else if (!whereAlreadyInItems && whereCheck != null
                && whereCheck.verdict() == ConsistencyItem.Verdict.UNKNOWN) {
            gaps.add("冻结条件比对仅覆盖已存前缀（manifest 存储的该列有长度上限，超出部分被截断为省略号），"
                    + "条件全等未能证明。重建该数据集后重出包可恢复逐字比对。");
        }
        return new PrecheckResult(blocks.isEmpty(), items, blocks, gaps,
                denominators, dictionaryCounts, whereCheck);
    }

    /** 判定摘要：{@code PASS} / {@code FAIL}。写入审计 note 的「校验=…」短码 */
    public String verdictCode() {
        return ok ? "PASS" : "FAIL";
    }

    /**
     * 失败时的首条阻断原因（供数据集列表行内结论用，PRD §6.3 的两态之一）。
     *
     * <p>列表行只显示<b>一条</b>：一行的宽度里显示三条原因，用户一条也读不进去。
     * 要全看就点进诊断页。
     */
    public String firstBlock() {
        return blocks.isEmpty() ? null : blocks.get(0);
    }
}

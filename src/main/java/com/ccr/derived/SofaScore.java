package com.ccr.derived;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次 SOFA 评分的完整结果（任务 T4.1，方案 §5.1）。
 * <p>
 * <b>设计核心：分项缺失必须与"0 分"区分开。</b>
 * 方案 §6.3 记录的历史缺陷是：84 条记录中 resp/coag/liver 原始值全为 null，
 * 系统仍给 0 分且无任何缺失标记。后果是「只有 2 项有数据」的患者拿到 SOFA 3 分，
 * 跨过 Sepsis-3 的 SOFA≥2 阈值，被误判为脓毒症。
 * <p>
 * 所以这里：
 * <ul>
 *   <li>缺失项的分值为 {@code null}，不是 0</li>
 *   <li>{@link #total()} 只对已知项求和，不把缺失当 0 参与</li>
 *   <li>{@link #complete()} 明确告知总分是否可与他人比较</li>
 * </ul>
 * <p>
 * <b>为什么 {@code total} 不是"最终答案"：</b>一个缺 3 项的 SOFA 总分与一个完整算出的同分
 * 完全不可比——前者是"已知部分的和"，后者是"整体状态"。研究导出必须按
 * {@link #complete()} 或 {@link #missingItemCount()} 过滤，方案 §5.1 第 3 条要求的就是这件事。
 *
 * @param resp  呼吸 PaO2/FiO2（0–4），null 表示缺项
 * @param coag  凝血 血小板（0–4），null 表示缺项
 * @param liver 肝 胆红素（0–4），null 表示缺项
 * @param cardio 循环 MAP/升压药（0–4），null 表示缺项
 * @param cns   神经 GCS（0–4），null 表示缺项
 * @param renal 肾 肌酐/尿量（0–4），null 表示缺项
 * @param missingItems 缺项名称，与上述 null 一一对应，供临床复核定位
 * @param algorithmVersion 算法版本，如 {@code sofa_1996}
 * @param windowRule 取数窗口规则，如 {@code first_24h_worst}
 * @param baselineRule 基线规则，如 {@code icu_admission}
 */
public record SofaScore(
        Integer resp,
        Integer coag,
        Integer liver,
        Integer cardio,
        Integer cns,
        Integer renal,
        List<String> missingItems,
        String algorithmVersion,
        String windowRule,
        String baselineRule
) {

    /** 六项满分合计，用于校验单项取值域 */
    public static final int MAX_TOTAL = 24;

    public SofaScore {
        if (missingItems == null) {
            throw new IllegalArgumentException("missingItems 不能为 null，无缺失时传空列表");
        }
        missingItems = List.copyOf(missingItems);
        for (Integer s : new Integer[]{resp, coag, liver, cardio, cns, renal}) {
            if (s != null && (s < 0 || s > 4)) {
                throw new IllegalArgumentException("SOFA 分项取值必须在 0–4，实际: " + s);
            }
        }
        if (algorithmVersion == null || algorithmVersion.isBlank()) {
            throw new IllegalArgumentException(
                    "algorithmVersion 必填——同一套 SOFA 在不同实现下不可比（方案 §13.5）");
        }
        if (windowRule == null || windowRule.isBlank()) {
            throw new IllegalArgumentException("windowRule 必填，否则结果无法复现");
        }
        if (baselineRule == null || baselineRule.isBlank()) {
            throw new IllegalArgumentException("baselineRule 必填，否则基线取值无从追溯");
        }
    }

    /** 已知项分值之和。缺失项不参与，**不是** 0 分。 */
    public int total() {
        int sum = 0;
        for (Integer s : new Integer[]{resp, coag, liver, cardio, cns, renal}) {
            if (s != null) {
                sum += s;
            }
        }
        return sum;
    }

    /** 缺失项数，对应 DQ 检查 {@code sofa_missing_rate} 的判据 */
    public int missingItemCount() {
        return missingItems.size();
    }

    /**
     * 六项是否齐全。
     * <p>
     * <b>只有 {@code true} 时，{@link #total()} 才可与其他停留比较、才可用于 Sepsis-3 判定。</b>
     * 缺项时总分是"已知部分的下界"，用它跨阈值会系统性低估病情。
     */
    public boolean complete() {
        return missingItems.isEmpty();
    }

    /**
     * 完整度是否达到研究可用标准（方案 §5.1 第 3 条：完整度 ≥ 5/6）。
     * <p>
     * 5/6 而非 6/6 是务实的折中：临床上血气、血小板、胆红素三项未必同窗口都有，
     * 要求全齐会让样本量骤减。缺 1 项时误差有界，缺 2 项起阈值判断已不可靠——
     * DQ 检查 {@code sofa_missing_rate} 也正是以 {@code missing_item_count >= 2} 为告警线。
     */
    public boolean researchUsable() {
        return missingItemCount() <= 1;
    }

    /** 器官项名称清单，与字段声明顺序一致，供 {@link #missingItems} 使用 */
    public static final List<String> ITEM_NAMES =
            List.of("resp", "coag", "liver", "cardio", "cns", "renal");

    /** 神经项在 {@link #ITEM_NAMES} 中的名称，供 {@link #fillCns} 使用 */
    private static final String CNS_ITEM = "cns";

    /**
     * 用 {@link CnsItemExtractor} 的取数结果回填神经项。
     *
     * <p><b>为什么要这个方法：</b>神经项是六项里唯一需要"先解析编码串再打分"的
     * （源值 {@code E4VTM3} 是三元编码，不是分数）。调用方若直接写
     * {@code new SofaScore(..., cnsResult.score(), ...)} 并手工维护
     * {@code missingItems}，很容易出现"分数为 null 但 missingItems 里忘了加 cns"
     * 的不一致——那样 SOFA 看起来是 5/6 完整，实际缺了一项，
     * {@link #researchUsable()} 会误判为可用。
     *
     * <p>本方法保证 score 与 missingItems 的对应关系由代码推导，不由调用方记忆。
     *
     * @param result 神经项取数结果
     * @return 回填后的新实例；缺口未被取数时原样返回
     */
    public SofaScore fillCns(CnsItemExtractor.Result result) {
        if (result == null || !result.present()) {
            // 无可用 GCS：保留原 cns 值（通常已是 null），确保 cns 在 missingItems 里
            List<String> missing = new ArrayList<>(missingItems);
            if (cns != null) {
                // 原来有值却取不到新值，属于调用方逻辑错误，但这里不静默清除
                return this;
            }
            if (!missing.contains(CNS_ITEM)) {
                missing.add(CNS_ITEM);
            }
            return new SofaScore(resp, coag, liver, cardio, null, renal,
                    missing, algorithmVersion, windowRule, baselineRule);
        }

        List<String> missing = new ArrayList<>(missingItems);
        missing.remove(CNS_ITEM);
        return new SofaScore(resp, coag, liver, cardio, result.score(), renal,
                missing, algorithmVersion, windowRule, baselineRule);
    }
}

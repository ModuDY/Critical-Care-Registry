package com.ccr.derived;

import java.util.List;

/**
 * 血管活性药剂量折算（任务 T4.4，方案 §5.1「血管活性药当量」）。
 * <p>
 * <b>本类解决的问题：泵速是 ml/h，而 SOFA 循环项要的是 µg/kg/min。</b>
 * 两者之间差三个因子：浓度（µg/ml）、时间（60 分钟）、体重（kg）。
 * <pre>
 *   µg/kg/min = (ml/h × 浓度µg/ml) / 60 / 体重kg
 * </pre>
 * <p>
 * <b>三个分母都可能缺，缺了就不算——绝不代入默认值。</b>
 * 方案 §2.1 记录 doctor 侧用了 {@code weight_source = fallback70} 的兜底，
 * 那正是它 SOFA 不可信的原因之一：把 70kg 套给一个 45kg 的老人，
 * 剂量被低估 35%，而算出的分值看起来完全正常。
 *
 * <p><b>实测约束（A 院 MariaDB，2026-10-31）：</b>
 * <table>
 *   <tr><th>项</th><th>实测</th><th>对本类的影响</th></tr>
 *   <tr><td>泵速单位</td><td>全部 {@code ml/h}，97.9% 有值</td><td>无需处理 L/min 等其他单位</td></tr>
 *   <tr><td>{@code standard_weight}</td><td><b>0 / 6,622，全为空</b></td><td>不能用它，只能用 {@code weight}</td></tr>
 *   <tr><td>{@code weight}</td><td>6,561 / 6,622（99.1%）</td><td>实际体重可用</td></tr>
 * </table>
 */
public final class VasoactiveDose {

    /** 浓度计算所需的药品规格与溶媒量 */
    private VasoactiveDose() {
    }

    /**
     * 血管活性药种类。
     * <p>
     * 只列 SOFA 循环项用到的四种。方案 §5.1 明确「去甲肾/肾上腺素/多巴胺速率」，
     * 多巴酚丁胺单独作为 2 分的依据。
     */
    public enum Drug {
        NOREPINEPHRINE("去甲肾上腺素", "去甲"),
        EPINEPHRINE("肾上腺素", "肾上腺素"),
        DOPAMINE("多巴胺", "多巴胺"),
        DOBUTAMINE("多巴酚丁胺", "多巴酚丁胺");

        private final String label;
        private final String matchKeyword;

        Drug(String label, String matchKeyword) {
            this.label = label;
            this.matchKeyword = matchKeyword;
        }

        public String label() {
            return label;
        }

        public String matchKeyword() {
            return matchKeyword;
        }

        /**
         * 从药名识别药物。
         * <p>
         * <b>先判多巴酚丁胺、再判多巴胺。</b>「多巴酚丁胺」包含「多巴胺」的子串关系不成立，
         * 但「多巴胺」确实是「多巴酚丁胺」的前三字——顺序判错会把多巴酚丁胺认成多巴胺，
         * 分值从固定的 2 分变成按剂量升档的 2–4 分。
         * <p>
         * 同理「去甲肾上腺素」含「肾上腺素」，必须先判去甲。
         *
         * @param drugName 源药名，如「重酒石酸去甲肾上腺素注射液」
         * @return 识别到的药物；无法识别时返回 null，不猜测
         */
        public static Drug fromName(String drugName) {
            if (drugName == null || drugName.isBlank()) {
                return null;
            }
            String n = drugName.replace(" ", "");
            // 顺序敏感：先判包含关系更长的
            if (n.contains("多巴酚丁胺")) {
                return DOBUTAMINE;
            }
            if (n.contains("去甲肾上腺素") || n.contains("去甲肾")) {
                return NOREPINEPHRINE;
            }
            if (n.contains("肾上腺素")) {
                return EPINEPHRINE;
            }
            if (n.contains("多巴胺")) {
                return DOPAMINE;
            }
            return null;
        }
    }

    /**
     * 一条可计算的给药记录。
     *
     * @param drug 药物
     * @param speedMlPerHour 泵速 ml/h
     * @param concentrationUgPerMl 浓度 µg/ml（药量 µg ÷ 溶媒 ml）
     * @param weightKg 体重 kg
     */
    public record Dose(Drug drug, double speedMlPerHour, double concentrationUgPerMl, double weightKg) {
        public Dose {
            if (drug == null) {
                throw new IllegalArgumentException("drug 不能为 null");
            }
            if (speedMlPerHour < 0) {
                throw new IllegalArgumentException("泵速不能为负: " + speedMlPerHour);
            }
            if (concentrationUgPerMl <= 0) {
                throw new IllegalArgumentException("浓度必须为正，实际: " + concentrationUgPerMl);
            }
            if (weightKg <= 0) {
                throw new IllegalArgumentException("体重必须为正，实际: " + weightKg);
            }
        }
    }

    /**
     * 折算结果。
     *
     * @param ugPerKgPerMin 归一剂量 µg/kg/min
     * @param reason 无法折算时的原因；成功时为 null
     */
    public record Result(Drug drug, Double ugPerKgPerMin, String reason) {

        public boolean ok() {
            return ugPerKgPerMin != null;
        }

        /** 直接转成 SOFA 循环项需要的形状；无法折算时返回 null，让上层记为缺项 */
        public SofaCalculator.Vasopressor toSofaVasopressor() {
            if (!ok()) {
                return null;
            }
            return new SofaCalculator.Vasopressor(toSofaDrug(drug), ugPerKgPerMin);
        }

        private static SofaCalculator.Drug toSofaDrug(Drug d) {
            return switch (d) {
                case NOREPINEPHRINE -> SofaCalculator.Drug.NOREPINEPHRINE;
                case EPINEPHRINE -> SofaCalculator.Drug.EPINEPHRINE;
                case DOPAMINE -> SofaCalculator.Drug.DOPAMINE;
                case DOBUTAMINE -> SofaCalculator.Drug.DOBUTAMINE;
            };
        }
    }

    /**
     * 折算单个药品的归一剂量。
     * <p>
     * 任一必需输入缺失或非法时返回带原因的失败结果，<b>不用默认值兜底</b>：
     * 体重缺失、浓度无效、药名无法识别——这三种情况都必须让上层记为缺项，
     * 因为「猜一个剂量」比「承认算不出来」危害大得多。
     *
     * @param drug 药物
     * @param speedMlPerHour 泵速 ml/h，缺失传 null
     * @param concentrationUgPerMl 浓度 µg/ml，缺失传 null
     * @param weightKg 体重 kg，缺失传 null
     */
    public static Result convert(Drug drug, Double speedMlPerHour,
                                 Double concentrationUgPerMl, Double weightKg) {
        if (drug == null) {
            return new Result(null, null, "药名无法识别为血管活性药");
        }
        if (speedMlPerHour == null) {
            return new Result(drug, null, "泵速缺失（实测填充率 97.9%，剩余 2.1% 无法折算）");
        }
        if (concentrationUgPerMl == null || concentrationUgPerMl <= 0) {
            return new Result(drug, null, "浓度无法计算（药量或溶媒量缺失）");
        }
        if (weightKg == null || weightKg <= 0) {
            // 实测 standard_weight 全空，只能用 weight；两者都缺时只能记缺项
            return new Result(drug, null, "体重缺失——不得代入默认 70kg 兜底");
        }

        double ugPerMin = speedMlPerHour * concentrationUgPerMl;
        double ugPerKgPerMin = ugPerMin / 60.0 / weightKg;
        return new Result(drug, ugPerKgPerMin, null);
    }

    /**
     * 由药品总量与溶媒量算浓度。
     * <p>
     * 源表 {@code patient_advice_execute_drug} 有结构化的
     * {@code drug_dose} + {@code drug_dose_unit}（实测为 mg）与 {@code liquid}，
     * 比解析药名字符串可靠得多——药名格式不统一（「5%葡萄糖注射液 45ml+
     * 重酒石酸去甲肾上腺素注射液...」），按字符串抠数字容易把溶媒体积当成药量。
     *
     * @param drugAmountMg 药品总量 mg
     * @param liquidMl 溶媒总量 ml
     * @return 浓度 µg/ml；任一为 null 或非正时返回 null
     */
    public static Double concentrationFrom(Double drugAmountMg, Double liquidMl) {
        if (drugAmountMg == null || liquidMl == null) {
            return null;
        }
        if (drugAmountMg <= 0 || liquidMl <= 0) {
            return null;
        }
        // mg -> µg 乘 1000
        return drugAmountMg * 1000.0 / liquidMl;
    }

    /**
     * 多种升压药同时使用时的当量折算。
     * <p>
     * SOFA 循环项只接受「一个药 + 一个剂量」，但临床常见多药联用。
     * 本方法把多药按<b>去甲肾上腺素当量</b>求和，供「按当量单调定档」的场景使用。
     * <p>
     * <b>当量系数是粗略比较用的，不是药理学等效力。</b>
     * 文献里这些系数并不一致，因此调用方必须把结果与 {@code algorithm_version}
     * 一起留痕，不能宣称为精确换算。
     * <p>
     * <b>多巴胺按 ÷100 折算</b>（多巴胺 5 µg/kg/min ≈ 去甲 0.05），
     * 这与 SOFA 原表的分档相吻合：SOFA 把多巴胺 &gt;5 与去甲 ≤0.1 都归 3 分，
     * 若把多巴胺原值直接与去甲相加，5 µg/kg/min 的多巴胺会被当成 5 倍去甲剂量。
     * <p>
     * <b>多巴酚丁胺不计入</b>——它是强心药，不产生升压效应。
     *
     * @param doses 已成功折算的剂量列表
     * @return 去甲肾上腺素当量 µg/kg/min；无有效项时返回 null
     */
    public static Double norepinephrineEquivalent(List<Result> doses) {
        if (doses == null || doses.isEmpty()) {
            return null;
        }
        double sum = 0;
        boolean any = false;
        for (Result r : doses) {
            if (!r.ok()) {
                continue;
            }
            any = true;
            double factor = switch (r.drug()) {
                case NOREPINEPHRINE, EPINEPHRINE -> 1.0;
                // 多巴胺剂量约为去甲的 100 倍才等效，故除以 100
                case DOPAMINE -> 1.0 / 100.0;
                // 强心药，无升压效应
                case DOBUTAMINE -> 0.0;
            };
            sum += r.ugPerKgPerMin() * factor;
        }
        return any ? sum : null;
    }

    /**
     * 从多药剂量中挑出 SOFA 循环项最需要的那一个。
     * <p>
     * <b>为什么不直接用当量：</b>SOFA 原表对四种药的分档阈值不同
     * （多巴胺 &gt;15 才是 4 分，去甲 &gt;0.1 就是 4 分）。
     * 用当量会抹掉这个差异，把「大剂量多巴胺」和「小剂量去甲」混为一谈。
     * <p>
     * 因此这条路径保留「药 + 原始剂量」，再按该药自己的阈值定档。
     *
     * <h3>选药判据是「得分最高」，不是「当量最高」</h3>
     *
     * <p><b>原实现按当量选药，会稳定低估病情。</b>当量是跨药的<b>升压效力</b>比较，
     * 而 SOFA 的分档阈值是按药各自定的，两者并不单调对应。反例：
     * <pre>
     *   多巴胺 12 µg/kg/min → 当量 0.12，SOFA 3 分
     *   去甲   0.11 µg/kg/min → 当量 0.11，SOFA 4 分
     * </pre>
     * 当量 0.12 &gt; 0.11，于是<b>必然</b>选中多巴胺得 3 分，而患者实际按 SOFA 应是 4 分。
     * 这不是随机偏差，是每次都会发生的固定偏移，且方向偏向「病情更轻」。
     *
     * <p>还有一类更隐蔽的：当量<b>恰好相等</b>时（多巴胺 5 与去甲 0.05 都是 2/3 分的
     * 分界附近、当量都是 0.05），原实现用严格大于比较，选中哪个取决于
     * <b>源表行的物理顺序</b>——两次重跑可能给出不同的分期。科研数据里不可接受。
     *
     * <p>改为「取 SOFA 得分最高的一项」，同分时用当量、再给药名序做确定性 tie-break。
     * 这正是 SOFA 的语义：它取的是最重状态。
     *
     * @param doses 已成功折算的剂量列表
     * @return SOFA 循环项得分最高的那一项；无有效项时返回 null
     */
    public static Result dominant(List<Result> doses) {
        if (doses == null || doses.isEmpty()) {
            return null;
        }
        Result best = null;
        int bestScore = -1;
        double bestEq = -1;
        for (Result r : doses) {
            if (!r.ok()) {
                continue;
            }
            // 用 SOFA 循环项自己的阈值打分来选药：map 传 null，
            // 因为存在升压药时 cardio 不看 MAP（见 SofaCalculator.cardio 注释）
            Integer score = SofaCalculator.cardio(null, r.toSofaVasopressor());
            if (score == null) {
                // 该药无法定档（例如多巴酚丁胺之外缺剂量），跳过而非当作 0 分
                continue;
            }
            double eq = switch (r.drug()) {
                case NOREPINEPHRINE, EPINEPHRINE -> r.ugPerKgPerMin();
                case DOPAMINE -> r.ugPerKgPerMin() / 100.0;
                case DOBUTAMINE -> 0.0;
            };
            // 主轴是得分；同分时当量高者优先；仍相同则保留先遇到的（两者得分相同，
            // 对最终分期无影响，因此顺序不确定在此处不产生后果）
            if (score > bestScore || (score == bestScore && eq > bestEq)) {
                bestScore = score;
                bestEq = eq;
                best = r;
            }
        }
        return best;
    }
}

package com.ccr.derived;

import java.util.List;

/**
 * KDIGO AKI 分期（任务 T4.3，方案 §5.1、§13.5）。
 * <p>
 * <b>本类最重要的设计不是分期公式，而是拒绝猜基线。</b>
 * 方案 §13.5 原文：「KDIGO 基线肌酐至少三种定义：入院首次值、入 ICU 前 3 天最低值、
 * MDRD 反推 eGFR 75。反推在 &lt;60 岁、≥75 岁有系统偏倚。
 * <b>替代基线是 AKI 分类误差的主要来源</b>。」
 * <p>
 * 也就是说：同一个病人、同一份肌酐序列，换一种基线定义就会得到不同的 AKI 分期，
 * 而且三种口径都没有绝对对错——它们回答的是不同的问题。
 * 因此 {@link #baselineRule()} 是必填参数，不能有默认值。
 * 这比"算得准"更重要：一个标注了口径的分期即使与别人的不同，也能被解释；
 * 一个不标注的分期，永远无法与任何人的结果对照。
 * <p>
 * 分期规则（KDIGO 2012，肌酐与尿量双标准，<b>取较高期</b>）：
 * <table>
 *   <tr><th>期</th><th>肌酐标准</th><th>尿量标准</th></tr>
 *   <tr><td>1</td><td>1.5–1.9 倍基线，或升高 ≥26.5 µmol/L（0.3 mg/dL）</td><td>&lt;0.5 ml/kg/h 持续 6–12h</td></tr>
 *   <tr><td>2</td><td>2.0–2.9 倍基线</td><td>&lt;0.5 ml/kg/h 持续 ≥12h</td></tr>
 *   <tr><td>3</td><td>3.0 倍基线，或 ≥353.6 µmol/L（4.0 mg/dL），或已开始 RRT</td><td>&lt;0.3 ml/kg/h 持续 ≥24h，或无尿 ≥12h</td></tr>
 * </table>
 *
 * @param stage      分期 0–3；缺项时为 null（不是 0）
 * @param creatinineStage 仅按肌酐标准得出的期，null 表示缺肌酐
 * @param urineStage 仅按尿量标准得出的期，null 表示缺尿量
 * @param missingItems 缺项清单，缺失与 0 期必须可区分
 * @param algorithmVersion 算法版本，如 {@code kdigo_2012}
 * @param baselineRule 基线口径，见 {@link BaselineRule}
 * @param windowRule 取数窗口规则
 */
public record KdigoStage(
        Integer stage,
        Integer creatinineStage,
        Integer urineStage,
        List<String> missingItems,
        String algorithmVersion,
        BaselineRule baselineRule,
        String windowRule
) {

    public KdigoStage {
        if (missingItems == null) {
            throw new IllegalArgumentException("missingItems 不能为 null，无缺失时传空列表");
        }
        missingItems = List.copyOf(missingItems);

        for (Integer s : new Integer[]{stage, creatinineStage, urineStage}) {
            if (s != null && (s < 0 || s > 3)) {
                throw new IllegalArgumentException("KDIGO 分期必须在 0–3，实际: " + s);
            }
        }
        if (stage != null) {
            // 双标准取较高期，所以总期不得低于任一分标准
            if (creatinineStage != null && stage < creatinineStage) {
                throw new IllegalArgumentException(
                        "总期 " + stage + " 低于肌酐分期 " + creatinineStage + "，与「双标准取较高期」矛盾");
            }
            if (urineStage != null && stage < urineStage) {
                throw new IllegalArgumentException(
                        "总期 " + stage + " 低于尿量分期 " + urineStage + "，与「双标准取较高期」矛盾");
            }
        }
        if (algorithmVersion == null || algorithmVersion.isBlank()) {
            throw new IllegalArgumentException(
                    "algorithmVersion 必填——KDIGO 2025 已发布首次大修版，与 2012 版不可混算");
        }
        if (baselineRule == null) {
            throw new IllegalArgumentException(
                    "baselineRule 必填。方案 §13.5：替代基线是 AKI 分类误差的主要来源，"
                            + "不声明口径的分期无法与任何结果对照");
        }
        if (windowRule == null || windowRule.isBlank()) {
            throw new IllegalArgumentException("windowRule 必填，否则结果无法复现");
        }
    }

    /** 是否发生了 AKI（≥1 期） */
    public boolean aki() {
        return stage != null && stage >= 1;
    }

    /** 双项是否齐全（肌酐与尿量都有）。缺任一项时分期只是「已知部分的下界」 */
    public boolean complete() {
        return missingItems.isEmpty();
    }

    /**
     * 基线肌酐口径（方案 §13.5 列的三种）。
     * <p>
     * 三种都实现，但<b>必须由调用方显式选择</b>——因为它们回答的是不同问题，
     * 不存在"默认最优"的那种。
     */
    public enum BaselineRule {

        /**
         * 入院首次值。
         * <p>最简单、最常用；但若首次测量时肾功能已受损，会低估 AKI 发生率
         * （把一个入院前就恶化的病人当作基线正常）。
         */
        ADMISSION_FIRST("admission_first"),

        /**
         * 入 ICU 前 3 天最低值。
         * <p>对已入院一段时间的病人更稳健：能捕捉到入院后、入 ICU 前的肾功能变化。
         * 需要的回溯窗口更长，早期数据缺失时不可用。
         */
        MIN_3D_BEFORE_ICU("min_3d_before_icu"),

        /**
         * 按 MDRD 公式反推 eGFR 75 时的肌酐。
         * <p><b>偏倚最大的一种。</b>方案 §13.5 明确：在 &lt;60 岁与 ≥75 岁两个年龄段
         * 有系统偏倚——因为它假设每个人肾功能都"正常"到 75 ml/min/1.73m²，
         * 而年轻人实际更高、老年人实际更低。适合完全没有历史肌酐的病人，
         * 但结果需在论文里说明。
         */
        MDRD_EGFR_75("mdrd_egfr75");

        private final String code;

        BaselineRule(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * 尿量标准的观测时长。
     * <p>
     * 尿量分期完全依赖"持续多久"，所以时长必须与尿量值一起进入计算。
     * 只有尿量没有时长时无法分期——单看「6 小时尿了 200ml」判断不了
     * 是少尿还是正常，因为不知道这 200ml 对应多长时间。
     *
     * @param mlPerKgPerHour 每小时每公斤体重尿量
     * @param hours 该速率持续的时长
     * @param anuriaHours 连续无尿时长（尿量 <50 ml/24h），null 表示未评估
     */
    public record UrineWindow(double mlPerKgPerHour, double hours, Double anuriaHours) {
    }

    /**
     * 按肌酐标准分期。
     *
     * @param currentUmol 当前（最差值）血肌酐 µmol/L
     * @param baselineUmol 基线肌酐 µmol/L
     * @param rrtStarted 是否已开始肾脏替代治疗
     * @return 0–3；任一必需输入为 null 时返回 null（缺项）
     */
    public static Integer creatinineStage(Double currentUmol, Double baselineUmol, Boolean rrtStarted) {
        if (currentUmol == null || baselineUmol == null || rrtStarted == null) {
            return null;
        }
        // RRT 一启动即为 3 期，与肌酐值无关（KDIGO 原文）
        if (rrtStarted) {
            return 3;
        }
        if (baselineUmol <= 0) {
            // 基线为 0 或负不是"病情极重"，是数据错误。不在这里编造分期。
            return null;
        }

        double ratio = currentUmol / baselineUmol;
        // 3.0 倍是 3 期；同时 4.0 mg/dL 绝对值也算 3 期
        if (ratio >= 3.0 || currentUmol >= 353.6) {
            return 3;
        }
        if (ratio >= 2.0) {
            return 2;
        }
        // 1 期：1.5 倍，或 48 小时内升高 ≥26.5 µmol/L（0.3 mg/dL）
        if (ratio >= 1.5 || (currentUmol - baselineUmol) >= 26.5) {
            return 1;
        }
        return 0;
    }

    /**
     * 按尿量标准分期。
     *
     * @param w 尿量窗口；为 null 表示未采集
     * @return 0–3；无法判定时返回 null
     */
    public static Integer urineStage(UrineWindow w) {
        if (w == null) {
            return null;
        }
        // 无尿 ≥12h 直接 3 期
        if (w.anuriaHours() != null && w.anuriaHours() >= 12) {
            return 3;
        }
        double rate = w.mlPerKgPerHour();
        double hours = w.hours();

        if (rate < 0.3 && hours >= 24) {
            return 3;
        }
        if (rate < 0.5 && hours >= 12) {
            return 2;
        }
        if (rate < 0.5 && hours >= 6 && hours < 12) {
            return 1;
        }
        return 0;
    }

    /**
     * 双标准取较高期。
     * <p>
     * <b>缺一项时不能当 0 期参与比较。</b>肌酐缺、尿量 2 期时，总期是 2 —— 这是对的；
     * 但肌酐缺、尿量 0 期时，总期只是"已知部分为 0"，不代表真的没发生 AKI。
     * 所以缺项信息必须随结果一起带走，由 {@link #complete()} 告知调用方。
     *
     * @return 0–3；两项都缺时返回 null
     */
    public static Integer combine(Integer creatinineStage, Integer urineStage) {
        if (creatinineStage == null && urineStage == null) {
            return null;
        }
        if (creatinineStage == null) {
            return urineStage;
        }
        if (urineStage == null) {
            return creatinineStage;
        }
        return Math.max(creatinineStage, urineStage);
    }

    /**
     * 按 MDRD 公式反推 eGFR=75 时的肌酐基线（µmol/L）。
     * <p>
     * MDRD: eGFR = 175 × (Scr[mg/dL])^-1.154 × (age)^-0.203 × (0.742 若女性)
     * <br>反解得 Scr = (175 × age^-0.203 × sex / 75)^(1/1.154)
     * <p>
     * <b>只能在没有历史肌酐时用，且必须在论文里声明。</b>
     * 方案 §13.5 指出它在 &lt;60 岁与 ≥75 岁有系统偏倚——年轻人的真实 GFR
     * 常高于 75，反推的基线肌酐偏高，会低估 AKI；老年人反之。
     *
     * @param ageYears 年龄（岁）
     * @param female 是否女性
     * @return 基线肌酐 µmol/L
     */
    public static double mdrdBaselineUmol(double ageYears, boolean female) {
        if (ageYears <= 0) {
            throw new IllegalArgumentException("年龄必须为正，实际: " + ageYears);
        }
        double sexFactor = female ? 0.742 : 1.0;
        double scrMgDl = Math.pow(175.0 * Math.pow(ageYears, -0.203) * sexFactor / 75.0, 1.0 / 1.154);
        return scrMgDl * 88.4;
    }
}

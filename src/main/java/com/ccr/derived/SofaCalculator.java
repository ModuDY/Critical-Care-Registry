package com.ccr.derived;

/**
 * SOFA 六项器官功能的打分（任务 T4.1，方案 §5.1）。
 * <p>
 * <b>为什么单独抽成纯函数而不是直接写 SQL：</b>打分的错都在边界上。
 * 例如肌酐恰好 5.0 mg/dL 时该给 3 分还是 4 分，SQL 里写成 {@code > 5.0} 还是 {@code >= 5.0}，
 * 在几十万行的结果里看不出差别，但会稳定偏移一小群人。抽成纯函数后可以用固定用例
 * 逐档钉住边界，这正是方案 §5.1 第 4 条「边界值用固定测试用例验证」的要求。
 * <p>
 * <b>输入为 {@code null} 表示该项数据缺失，返回 {@code null} 而不是 0。</b>
 * 方案 §6.3 记录的历史缺陷就是「缺失静默计 0」——那会让缺 3 项的 2 分患者
 * 看起来像 SOFA 3 分，跨过 Sepsis-3 阈值。缺失必须能一路传到
 * {@link SofaScore#missingItems()}。
 * <p>
 * <b>本类不做数值兜底。</b>负数、超出生理范围的值按阈值原样落档，
 * 由上游 DQ（{@code obs_out_of_range}）打标。在打分函数里加 clamp
 * 会把一个明显的数据错误变成一个看起来正常的分数，从此没人去查（项目工程约定）。
 *
 * <h3>阈值比较一律用严格小于（{@code <}），这是有意为之的约定</h3>
 *
 * <p>Vincent 1996 原文与部分转载表用闭区间（血小板 {@code ≤150} 记 1 分），
 * 另一部分（含 FDA 转载的 Table 2 与 mimic-code 的 {@code sofa.sql}）用严格小于
 * （{@code <150} 记 1 分）。两种写法在文献里<b>并存</code>，本类统一取后者，
 * 理由是方案 §5.1 明确要求「参考 mimic-code 的 sofa.sql」。
 *
 * <p><b>但这不是无所谓的细节：</b>血小板是按整数上报的，
 * 恰好 150、100、50、20 是真实且常见的报告值（150 本身就是正常下限）。
 * 用 {@code <} 时这些值落在<b>轻一档</b>；用 {@code ≤} 则落在重一档。
 * 也就是说，同一份数据按两种约定算出的 SOFA 会不同，
 * 而差异集中在临界病人身上——这正是最影响分类结论的那一小群人。
 * <b>因此换约定必须同时改 {@code algorithm_version}，不能悄悄换。</b>
 * 各用例已成对钉住当前约定（{@code 150→0} 与 {@code 149.9→1}），改动会立即失败。
 *
 * <p>同理，胆红素恰 12.0 mg/dL、肌酐恰 5.0 mg/dL 在原表里没有归属档
 * （3 分写「6.0–11.9 / 3.5–4.9」，4 分写「&gt;12.0 / &gt;5.0」）。
 * 本类取向是「归入高分档」，理由见 {@link #liver} 与 {@link #creatinineScore}。
 */
public final class SofaCalculator {

    /**
     * 生理量单位。
     * <p>
     * 国内 LIS 与本项目实测 {@code oi_fio2} 的 {@code item_unit} 均为 {@code %}，
     * 而 SOFA 原始公式要求小数形式（0.21–1.0）。单位不显式声明就会算错一个数量级。
     */
    public enum Unit {
        /** 分压 mmHg（PaO2）、肌酐 µmol/L、胆红素 µmol/L —— 国内常用单位 */
        SI,
        /** 肌酐 mg/dL、胆红素 mg/dL —— SOFA 原文单位 */
        CONVENTIONAL
    }

    /**
     * 血管活性药（循环项的升档依据，方案 §5.1「去甲肾/肾上腺素/多巴胺速率」）。
     *
     * @param drug 药物
     * @param doseUgPerKgPerMin 归一剂量，单位 µg·kg⁻¹·min⁻¹；多巴酚丁胺不分剂量
     */
    public record Vasopressor(Drug drug, Double doseUgPerKgPerMin) {
        public Vasopressor {
            if (drug == null) {
                throw new IllegalArgumentException("drug 不能为 null；未用升压药请传 null 而非空对象");
            }
        }
    }

    public enum Drug {
        DOPAMINE,
        DOBUTAMINE,
        EPINEPHRINE,
        NOREPINEPHRINE
    }

    /**
     * 呼吸项：PaO2/FiO2。
     * <p>
     * <b>3 分与 4 分要求「有呼吸支持」。</b>SOFA 原表把「&lt;200 且需呼吸支持」「&lt;100 且需呼吸支持」
     * 作为 3/4 分的条件。无呼吸支持时即使 P/F 很低，最高只到 2 分——
     * 这一条常被实现忽略，忽略后未插管患者的呼吸项会系统性偏高。
     *
     * @param pao2MmHg     动脉氧分压 mmHg
     * @param fio2Fraction 吸入氧浓度的小数形式（0.21–1.0），不是百分数
     * @param respiratorySupport 是否有呼吸支持（机械通气 / 无创 / 高流量）
     * @return 0–4，任一输入为 null 时返回 null（缺项）
     */
    public static Integer resp(Double pao2MmHg, Double fio2Fraction, Boolean respiratorySupport) {
        if (pao2MmHg == null || fio2Fraction == null || respiratorySupport == null) {
            return null;
        }
        double pf = pao2MmHg / fio2Fraction;
        if (pf < 100 && respiratorySupport) {
            return 4;
        }
        if (pf < 200 && respiratorySupport) {
            return 3;
        }
        if (pf < 300) {
            return 2;
        }
        if (pf < 400) {
            return 1;
        }
        return 0;
    }

    /** 把百分数形式的 FiO2（如 40 表示 40%）转成小数。已是小数的值原样返回。 */
    public static Double fio2Fraction(Double fio2) {
        if (fio2 == null) {
            return null;
        }
        // 实测单位是 %，取值域 21–100；≤1 视为已是小数形式
        return fio2 > 1.0 ? fio2 / 100.0 : fio2;
    }

    /**
     * 凝血项：血小板计数。
     *
     * @param platelets 单位 ×10³/µL（即 10⁹/L），如 150
     */
    public static Integer coag(Double platelets) {
        if (platelets == null) {
            return null;
        }
        if (platelets < 20) {
            return 4;
        }
        if (platelets < 50) {
            return 3;
        }
        if (platelets < 100) {
            return 2;
        }
        if (platelets < 150) {
            return 1;
        }
        return 0;
    }

    /**
     * 肝项：总胆红素。
     * <p>
     * <b>原表在 12.0 mg/dL 处有表述空档</b>（3 分写「6.0–11.9」，4 分写「&gt;12.0」），
     * 恰好 12.0 不属于任何一档。这里取「≥12.0 归 4 分」——临床意义上是重度黄疸，
     * 归低分会低估病情；且与肌酐项 {@code >5.0} 的处理保持同一取向。
     * 换算按 1 mg/dL = 17.1 µmol/L。
     *
     * @param bilirubin 总胆红素，单位由 {@code unit} 指定
     */
    public static Integer liver(Double bilirubin, Unit unit) {
        if (bilirubin == null || unit == null) {
            return null;
        }
        double mgdl = unit == Unit.SI ? toMgDl(bilirubin, 17.1) : bilirubin;
        if (mgdl >= 12.0) {
            return 4;
        }
        if (mgdl >= 6.0) {
            return 3;
        }
        if (mgdl >= 2.0) {
            return 2;
        }
        if (mgdl >= 1.2) {
            return 1;
        }
        return 0;
    }

    /**
     * 循环项：MAP 与升压药。
     * <p>
     * 有升压药时按剂量升档，MAP 不再参与判定（临床实际：用了升压药 MAP 可能被维持在 70 以上，
     * 只按 MAP 判分会把最重的病人算成 0 分）。无升压药时才看 MAP。
     *
     * @param mapMmHg    平均动脉压 mmHg，可为 null（无创血压未采集）
     * @param vaso       血管活性药，未用时传 null
     */
    public static Integer cardio(Double mapMmHg, Vasopressor vaso) {
        if (vaso != null) {
            Drug d = vaso.drug();
            Double dose = vaso.doseUgPerKgPerMin();
            if (d == Drug.DOBUTAMINE) {
                // 多巴酚丁胺任何剂量都是 2 分
                return 2;
            }
            if (dose == null) {
                // 有药无剂量：无法归到 3 分还是 4 分，按缺项处理而不是猜
                return null;
            }
            if (d == Drug.DOPAMINE) {
                if (dose > 15) {
                    return 4;
                }
                if (dose > 5) {
                    return 3;
                }
                return 2;
            }
            // 肾上腺素 / 去甲肾上腺素：>0.1 为 4 分，恰好 0.1 归 3 分
            return dose > 0.1 ? 4 : 3;
        }
        if (mapMmHg == null) {
            return null;
        }
        return mapMmHg < 70 ? 1 : 0;
    }

    /**
     * 神经项：GCS 总分。
     *
     * @param gcs GCS 总分 3–15
     */
    public static Integer cns(Integer gcs) {
        if (gcs == null) {
            return null;
        }
        if (gcs < 6) {
            return 4;
        }
        if (gcs <= 9) {
            return 3;
        }
        if (gcs <= 12) {
            return 2;
        }
        if (gcs <= 14) {
            return 1;
        }
        return 0;
    }

    /**
     * 肾项：肌酐或尿量，取两者中<b>得分高</b>的一项。
     * <p>
     * 原表写「肌酐 3.5–4.9 <b>或</b> 尿量 &lt;500」，是并集语义——
     * 少尿但肌酐正常的患者，肾功能同样是差的，取较低分会低估。
     * 因此这里取两者的较大值；两者都缺失时才算缺项。
     * <p>
     * <b>{@code urineMlPerDay} 必须是 24 小时合计，不能传单次尿量。</b>
     * 实测 A 院尿量编码 {@code ii_nl} 是<b>单次值</b>（315,765 条，取值 0–5000 ml），
     * 必须先用 {@link #sumUrine24h} 求和。直接传单条值会让几乎所有患者判成 3 分。
     *
     * @param creatinine 血肌酐，单位由 {@code unit} 指定
     * @param urineMlPerDay 24 小时尿量合计 mL，可为 null
     */
    public static Integer renal(Double creatinine, Double urineMlPerDay, Unit unit) {
        Integer byCreatinine = creatinineScore(creatinine, unit);
        Integer byUrine = urineScore(urineMlPerDay);
        if (byCreatinine == null) {
            return byUrine;
        }
        if (byUrine == null) {
            return byCreatinine;
        }
        return Math.max(byCreatinine, byUrine);
    }

    /**
     * 把单次尿量记录汇总成 24 小时总量。
     * <p>
     * <b>为什么必须有这一步：</b>实测 A 院尿量编码 {@code ii_nl} 是单次值
     * （315,765 条，单条最大 5000 ml、大量落在 0–500 ml），
     * 不是日总量。SOFA 肾项的阈值是「24 小时尿量 &lt;500 / &lt;200 ml」，
     * 拿单条值去比会让每次排尿都判成少尿。
     * <p>
     * <b>窗口必须写进 {@code window_rule} 留痕。</b>「入 ICU 后首个 24h」与
     * 「任意滚动 24h」在学术上不等价，同一份数据能算出不同的肾项分值。
     *
     * @param mlValues 窗口内的各次尿量 mL，可含 null（该次未记录）
     * @return 合计 mL；全部为 null 时返回 null（缺项），不是 0
     */
    public static Double sumUrine24h(java.util.List<Double> mlValues) {
        if (mlValues == null || mlValues.isEmpty()) {
            return null;
        }
        double sum = 0;
        boolean any = false;
        for (Double v : mlValues) {
            if (v != null) {
                sum += v;
                any = true;
            }
        }
        // 全部为 null 说明该窗口没有任何有效记录。返回 0 会被判成「无尿」，
        // 那是 4 分——把一个未测量的窗口算成最重，方向完全错了。
        return any ? sum : null;
    }

    /**
     * 临床阈值比较用的换算：把 µmol/L 之类的 SI 单位折成原文的 mg/dL。
     * <p>
     * <b>必须消除浮点误差，否则边界值会系统性落错档。</b>
     * 这不是理论问题：{@code 205.2 / 17.1} 在 IEEE 754 下得 {@code 11.999999999999998}，
     * 而 205.2 µmol/L 在临床上就是恰好 12.0 mg/dL，应当归 4 分——
     * 不消除误差就会落到 3 分。肌酐 {@code 309.4 / 88.4} 得 {@code 3.4999999999999996}，
     * 同样从 3 分掉到 2 分。
     * <p>
     * 做法是把结果保留到 6 位小数。检验值的临床精度远低于此（µmol/L 通常整数），
     * 这个量级既足以吃掉浮点噪声，又不会把真实的临界差异抹平。
     *
     * @param value SI 单位的原始值
     * @param divisor 换算系数（胆红素 17.1、肌酐 88.4）
     */
    private static double toMgDl(double value, double divisor) {
        return Math.round(value / divisor * 1_000_000.0) / 1_000_000.0;
    }

    /**
     * 肌酐分档。
     * <p>
     * <b>原表在 5.0 mg/dL 处有表述空档</b>（3 分「3.5–4.9」，4 分「&gt;5.0」）。
     * 这里取「≥5.0 归 4 分」：与肝项 12.0 的处理一致，避免恰好落在空档的值无处可归。
     * 换算按 1 mg/dL = 88.4 µmol/L。
     */
    private static Integer creatinineScore(Double creatinine, Unit unit) {
        if (creatinine == null || unit == null) {
            return null;
        }
        double mgdl = unit == Unit.SI ? toMgDl(creatinine, 88.4) : creatinine;
        if (mgdl >= 5.0) {
            return 4;
        }
        if (mgdl >= 3.5) {
            return 3;
        }
        if (mgdl >= 2.0) {
            return 2;
        }
        if (mgdl >= 1.2) {
            return 1;
        }
        return 0;
    }

    private static Integer urineScore(Double urineMlPerDay) {
        if (urineMlPerDay == null) {
            return null;
        }
        if (urineMlPerDay < 200) {
            return 4;
        }
        if (urineMlPerDay < 500) {
            return 3;
        }
        return 0;
    }

    private SofaCalculator() {
    }
}

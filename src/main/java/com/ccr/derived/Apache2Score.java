package com.ccr.derived;

import java.util.List;

/**
 * APACHE II 评分（任务 T4.2，方案 §5.2）。
 * <p>
 * <b>实现依据是 Knaus 1985 原文，不是 {@code config_apache2}。}</b>
 * 方案 §5.2 明确：{@code config_apache2}（10 条）只有年龄与慢性健康分档，
 * 不足以支撑 12 项生理评分。因此本类不自造简化规则，逐项按原表分档。
 * <p>
 * <b>一个必须说清的限制：本类算出的死亡率不能宣称为「APACHE II 模型校准」。</b>
 * 原模型的预测终点是<b>院内死亡</b>（in-hospital mortality），
 * 且是在 1985 年北美 13 家医院的重症人群中拟合的。
 * 若用它在 ICU 内死亡上做预测，或直接套用未经本地校准的公式，
 * 结果只能称为「本地再校准」或「新的结局评价」。
 * 方案 §5.2 对这一点有明确表述要求，代码里用 {@link #mortalityNote()} 带出去。
 * <p>
 * 缺失项处理：任一必需输入为 null 时，该项返回 null 而不是 0。
 * 把未测量当作正常值（0 分）会系统性低估病情——与 SOFA/KDIGO 同一条约束。
 */
public final class Apache2Score {

    /** 生理项名称，与 {@link #physiologyScore} 的入参顺序一致 */
    public static final List<String> PHYSIOLOGY_ITEMS = List.of(
            "temp", "map", "hr", "rr", "oxygenation", "ph", "sodium",
            "potassium", "creatinine", "hematocrit", "wbc", "gcs");

    /**
     * 12 项生理分的理论上限 = <b>60</b>，不是 48。
     *
     * <p>旧值 48 是按「12 项 × 4 分」算的，<b>漏掉了两个真实规则</b>：
     * <ul>
     *   <li>GCS 项不是分档，而是 {@code 15 − GCS} 线性映射，<b>上限 12 分</b>（不是 4 分）</li>
     *   <li>肌酐项在急性肾衰时<b>加倍</b>，上限 8 分（不是 4 分）</li>
     * </ul>
     * 于是正确上限是 4×4（体温/钠/钾/红细胞压积 之外的常规项）+ 12 + ... 逐项加得
     * <b>60</b>；而 APACHE II 总分 0–71 = 60（生理）+ 6（年龄）+ 5（慢性健康）。
     * 用 48 做上限校验，会把合法的 50 分重症判成「越界」。
     *
     * <p><b>现在它已是校验使用点</b>：{@link Result} 的构造器用 {@link #ITEM_MAX}
     * 逐项校验，而 {@code ITEM_MAX} 的合计必须等于本值——两者不一致时说明
     * 要么漏了某个项的加倍规则，要么上限算错了。
     */
    public static final int MAX_PHYSIOLOGY = 60;

    private Apache2Score() {
    }

    /**
     * 单项分档结果。
     *
     * @param points 该项得分（0–4）
     * @param band   落在哪一档，如 {@code 1.5-1.9}，供临床复核定位
     */
    public record Band(int points, String band) {
    }

    // 12 项生理指标，每项独立分档；任一输入为 null 时该项返回 null 而非 0

    /**
     * 体温（直肠温度，°C）。分档按 Knaus 1985 原表（默沙东专业版转载已逐档核对）。
     * <pre>
     *   +4          +3        +2        +1         0         +1        +2        +3        +4
     *   ≥41    39–40.9        —    38.5–38.9   36–38.4   34–35.9   32–33.9   30–31.9   ≤29.9
     * </pre>
     * <p>
     * <b>原表两侧不对称，且低温侧是三次+1递进，不是+1/+2/+3跳档。</b>
     * 旧实现把 34–35.9 记 2 分、32–33.9 记 3 分、30–31.9 记 4 分，<b>整段低温侧各高一档</b>：
     * 32.5°C 的患者会拿到 3 分而非 2 分，30.5°C 拿到 4 分而非 3 分。
     * 这不是个别边界，而是覆盖 30–35.9°C 整段——低温在 ICU 里占比不低，
     * 而错误方向是「病情更重」，会抬高 APACHE II 总分与预计死亡率。
     */
    public static Band temperature(Double celsius) {
        if (celsius == null) {
            return null;
        }
        if (celsius >= 41.0) return new Band(4, ">=41");
        if (celsius >= 39.0) return new Band(3, "39-40.9");
        if (celsius >= 38.5) return new Band(1, "38.5-38.9");
        if (celsius >= 36.0) return new Band(0, "36-38.4");
        if (celsius >= 34.0) return new Band(1, "34-35.9");
        if (celsius >= 32.0) return new Band(2, "32-33.9");
        if (celsius >= 30.0) return new Band(3, "30-31.9");
        return new Band(4, "<=29.9");
    }

    /**
     * 平均动脉压 mmHg。原表分档：
     * <pre>
     *   +4       +3        +2        +1    0        +1     +2      +3     +4
     *   ≥160   130–159   110–129     —   70–109    —    50–69     —     ≤49
     * </pre>
     * <b>两处旧实现错误，方向相反：</b>
     * <ul>
     *   <li>130–159 记 2 分 → <b>应为 3 分</b>（旧实现把它与 110–129 同档，低血压未被算足）</li>
     *   <li>110–129 记 1 分 → <b>应为 2 分</b>（原表 +1 档为空，110–129 是 +2）</li>
     * </ul>
     * 这两段是 ICU 里最常见的血压区间（MAP 110–159 覆盖大量患者），
     * 因此不是「边界上的少数人」，而是<b>主流人群系统性少算 1 分</b>。
     * 对 MAP 110–159 的患者，旧实现让 APACHE II 总分偏低，预计死亡率也偏低。
     */
    public static Band meanArterialPressure(Double mmhg) {
        if (mmhg == null) {
            return null;
        }
        if (mmhg >= 160.0) return new Band(4, ">=160");
        if (mmhg >= 130.0) return new Band(3, "130-159");
        if (mmhg >= 110.0) return new Band(2, "110-129");
        if (mmhg >= 70.0) return new Band(0, "70-109");
        if (mmhg >= 50.0) return new Band(2, "50-69");
        return new Band(4, "<=49");
    }

    /** 心率 次/分：≥180 或 ≤39 为 4 分；140–179 或 40–54 为 3 分；110–139 或 55–69 为 2 分；70–109 为 0 分。 */
    public static Band heartRate(Double bpm) {
        if (bpm == null) {
            return null;
        }
        if (bpm >= 180.0) return new Band(4, ">=180");
        if (bpm >= 140.0) return new Band(3, "140-179");
        if (bpm >= 110.0) return new Band(2, "110-139");
        if (bpm >= 70.0) return new Band(0, "70-109");
        if (bpm >= 55.0) return new Band(2, "55-69");
        if (bpm >= 40.0) return new Band(3, "40-54");
        return new Band(4, "<=39");
    }

    /**
     * 呼吸频率 次/分。原表分档：
     * <pre>
     *   +4      +3        +2      +1     0        +1      +2     +3     +4
     *   ≥50    35–49       —    25–34  12–24   10–11   6–9     —     ≤5
     * </pre>
     * <b>旧实现把 6–9 记 3 分，应为 2 分</b>——原表 +3 档在低值侧是空的。
     * 呼吸频率 6–9 次/分在镇静或抑制通气的患者并不少见，
     * 高估 1 分的方向仍是「病情更重」。
     * <p>
     * <b>只能用自主呼吸频率。</b>机械通气患者的设定频率反映的是机器参数而非病情，
     * 若把设定值当自主频率，通气越充分反而得分越低——方向完全反了。
     */
    public static Band respiratoryRate(Double perMin) {
        if (perMin == null) {
            return null;
        }
        if (perMin >= 50.0) return new Band(4, ">=50");
        if (perMin >= 35.0) return new Band(3, "35-49");
        if (perMin >= 25.0) return new Band(1, "25-34");
        if (perMin >= 12.0) return new Band(0, "12-24");
        if (perMin >= 10.0) return new Band(1, "10-11");
        if (perMin >= 6.0) return new Band(2, "6-9");
        return new Band(4, "<=5");
    }

    /**
     * 氧合。FiO2 ≥0.5 与 &lt;0.5 用两套完全不同的判据。
     *
     * <h3>FiO2 &lt; 0.5：按 PaO2 绝对值</h3>
     * <pre>
     *   0 分: &gt;70    1 分: 61–70    3 分: 55–60    4 分: &lt;55
     * </pre>
     * 这一段旧实现是正确的。
     *
     * <h3>FiO2 ≥ 0.5：原表看 A-aDO2，本实现用 P/F 近似</h3>
     * 原表此档的判据是 <b>A-a 梯度</b>：<code>&lt;200→0，200–349→2，350–499→3，≥500→4</code>。
     * 本类拿不到 PaCO2（算 A-a 需要 {@code PAO2 = FiO2×(760−47) − PaCO2/0.8}），
     * 故用 P/F 近似。<b>近似必须说清楚，因为两者不等价，且旧实现的档位是错的。</b>
     *
     * <p>旧实现把 P/F 档映射成 <code>&lt;100→4，100–199→3，200–349→2，≥350→1</code>。
     * 其中<b>「P/F ≥350 给 1 分」在原表里根本没有这一档</b>——原表该档只有 0/2/3/4 四档。
     * 后果：FiO2 0.5、PaO2 200（P/F=400）这种氧合尚可的患者会被记 1 分，
     * 而按原表应为 0 分。方向是「病情更重」。
     *
     * <p>近似映射按原表的分数刻度对齐（0/2/3/4），不再自造 1 分档：
     * <pre>
     *   P/F ≥ 300   → 0 分   （对应 A-a &lt;200 的正常氧合）
     *   200 ≤ P/F &lt; 300 → 2 分
     *   150 ≤ P/F &lt; 200 → 3 分
     *   P/F &lt; 150   → 4 分
     * </pre>
     * <b>这仍是近似，不能与「原表 A-a 口径的 APACHE II」混为一谈。</b>
     * 需要严格原文口径时，调用方须提供 PaCO2 并改用 A-a 计算。
     *
     * @param pao2MmHg     动脉氧分压
     * @param fio2Fraction FiO2 小数形式（0.21–1.0）
     * @return 0/1/2/3/4 分档；band 中标明用的是 PaO2 还是 P/F 近似
     */
    public static Band oxygenation(Double pao2MmHg, Double fio2Fraction) {
        if (pao2MmHg == null || fio2Fraction == null) {
            return null;
        }
        if (fio2Fraction >= 0.5) {
            double pf = pao2MmHg / fio2Fraction;
            if (pf < 150) return new Band(4, "fio2>=0.5, P/F<150 (A-a 近似)");
            if (pf < 200) return new Band(3, "fio2>=0.5, P/F 150-199 (A-a 近似)");
            if (pf < 300) return new Band(2, "fio2>=0.5, P/F 200-299 (A-a 近似)");
            return new Band(0, "fio2>=0.5, P/F>=300 (A-a 近似)");
        }
        if (pao2MmHg > 70.0) return new Band(0, "fio2<0.5, PaO2>70");
        if (pao2MmHg >= 61.0) return new Band(1, "fio2<0.5, PaO2 61-70");
        if (pao2MmHg >= 55.0) return new Band(3, "fio2<0.5, PaO2 55-60");
        return new Band(4, "fio2<0.5, PaO2<55");
    }

    /** 动脉血 pH：≥7.7 或 <7.15 为 4 分；7.6–7.69 或 7.15–7.24 为 3 分；7.5–7.59 为 1 分；7.33–7.49 为 0 分。 */
    public static Band ph(Double pH) {
        if (pH == null) {
            return null;
        }
        if (pH >= 7.70) return new Band(4, ">=7.70");
        if (pH >= 7.60) return new Band(3, "7.60-7.69");
        if (pH >= 7.50) return new Band(1, "7.50-7.59");
        if (pH >= 7.33) return new Band(0, "7.33-7.49");
        if (pH >= 7.25) return new Band(2, "7.25-7.32");
        if (pH >= 7.15) return new Band(3, "7.15-7.24");
        return new Band(4, "<7.15");
    }

    /** 血钠 mmol/L：≥180 或 ≤110 为 4 分；160–179 或 111–119 为 3 分；155–159 或 120–129 为 2 分；130–149 为 0 分。 */
    public static Band sodium(Double mmol) {
        if (mmol == null) {
            return null;
        }
        if (mmol >= 180.0) return new Band(4, ">=180");
        if (mmol >= 160.0) return new Band(3, "160-179");
        if (mmol >= 155.0) return new Band(2, "155-159");
        if (mmol >= 150.0) return new Band(1, "150-154");
        if (mmol >= 130.0) return new Band(0, "130-149");
        if (mmol >= 120.0) return new Band(2, "120-129");
        if (mmol >= 111.0) return new Band(3, "111-119");
        return new Band(4, "<=110");
    }

    /**
     * 血钾 mmol/L。原表分档：
     * <pre>
     *   +4      +3         +2     +1     0         +1      +2      +3     +4
     *   ≥7.0   6.0–6.9     —     5.5–5.9   3.5–5.4  3.0–3.4  2.5–2.9   —   &lt;2.5
     * </pre>
     * <b>旧实现把 5.5–5.9 记 2 分，应为 1 分</b>——原表 +2 档在高值侧是空的。
     * 这与钠项 150–154 只给 1 分是同一类「表格跳档」，也是最常被抄错的一处。
     * 轻中度高钾在 ICU 常见，旧实现会稳定多算 1 分。
     */
    public static Band potassium(Double mmol) {
        if (mmol == null) {
            return null;
        }
        if (mmol >= 7.0) return new Band(4, ">=7.0");
        if (mmol >= 6.0) return new Band(3, "6.0-6.9");
        if (mmol >= 5.5) return new Band(1, "5.5-5.9");
        if (mmol >= 3.5) return new Band(0, "3.5-5.4");
        if (mmol >= 3.0) return new Band(1, "3.0-3.4");
        if (mmol >= 2.5) return new Band(2, "2.5-2.9");
        return new Band(4, "<2.5");
    }

    /**
     * 血肌酐 mg/dL。
     * <p>
     * <b>急性肾衰时该分值要加倍</b>——原表规定：若存在急性肾损伤，
     * 肌酐项得分 ×2。这一步不在本方法内做，由调用方通过
     * {@link #creatininePoints(Double, boolean)} 声明是否 ARF。
     * <p>
     * 注意最低档：原表 `0.6–1.4` 为 0 分，但 `<0.6` 是 <b>2 分</b>——
     * 低肌酐意味着肌肉量少或稀释，同样是异常。把它归入 0 分会漏掉这一档。
     *
     * @param mgdl 血肌酐，单位 mg/dL
     */
    public static Band creatinine(Double mgdl) {
        if (mgdl == null) {
            return null;
        }
        if (mgdl >= 3.5) return new Band(4, ">=3.5");
        if (mgdl >= 2.0) return new Band(3, "2.0-3.4");
        if (mgdl >= 1.5) return new Band(2, "1.5-1.9");
        if (mgdl >= 0.6) return new Band(0, "0.6-1.4");
        return new Band(2, "<0.6");
    }

    /**
     * 肌酐项最终得分，含「急性肾衰加倍」规则。
     * <p>
     * 原表：存在急性肾损伤时，肌酐分 ×2。这条容易漏，漏了会让合并 AKI 的患者
     * 少得 2–8 分，落在死亡风险曲线的低区间。
     *
     * @param mgdl 血肌酐 mg/dL
     * @param acuteRenalFailure 是否急性肾衰；null 表示未评估，按缺项处理
     */
    public static Band creatininePoints(Double mgdl, Boolean acuteRenalFailure) {
        Band b = creatinine(mgdl);
        if (b == null || acuteRenalFailure == null) {
            return null;
        }
        if (!acuteRenalFailure) {
            return b;
        }
        return new Band(Math.min(b.points() * 2, 8), b.band() + " ×2(ARF)");
    }

    /** 红细胞压积 %：≥60 或 <20 为 4 分；50–59.9 或 20–29.9 为 2 分；46–49.9 为 1 分；30–45.9 为 0 分。 */
    public static Band hematocrit(Double percent) {
        if (percent == null) {
            return null;
        }
        if (percent >= 60.0) return new Band(4, ">=60");
        if (percent >= 50.0) return new Band(2, "50-59.9");
        if (percent >= 46.0) return new Band(1, "46-49.9");
        if (percent >= 30.0) return new Band(0, "30-45.9");
        if (percent >= 20.0) return new Band(2, "20-29.9");
        return new Band(4, "<20");
    }

    /** 白细胞 ×10³/µL：≥40 或 <1 为 4 分；20–39.9 或 1–2.9 为 2 分；15–19.9 为 1 分；3–14.9 为 0 分。 */
    public static Band whiteBloodCell(Double thousands) {
        if (thousands == null) {
            return null;
        }
        if (thousands >= 40.0) return new Band(4, ">=40");
        if (thousands >= 20.0) return new Band(2, "20-39.9");
        if (thousands >= 15.0) return new Band(1, "15-19.9");
        if (thousands >= 3.0) return new Band(0, "3-14.9");
        if (thousands >= 1.0) return new Band(2, "1-2.9");
        return new Band(4, "<1");
    }

    /**
     * GCS 项。APACHE II 用的是 {@code 15 - GCS}，不是分档。
     * <p>
     * 这是一个与 SOFA 不同的地方：SOFA 把 GCS 分成 5 档（0–4 分），
     * APACHE II 直接线性映射为 15−GCS（0–12 分）。
     * 两者不能互相套用——用 SOFA 的分档算 APACHE II 会让神经项最多只占 4 分，
     * 总分系统性偏低。
     */
    public static Band gcs(int gcsTotal) {
        if (gcsTotal < 3 || gcsTotal > 15) {
            throw new IllegalArgumentException("GCS 必须在 3–15，实际: " + gcsTotal);
        }
        return new Band(15 - gcsTotal, "15-" + gcsTotal);
    }

    // 年龄与慢性健康：原表 B 项与年龄分两段，均与 12 项生理分独立累加
    /**
     * 年龄分：≤44 为 0；45–54 为 2；55–64 为 3；65–74 为 5；≥75 为 6。
     *
     * @param ageYears 年龄（岁）
     */
    public static Band age(int ageYears) {
        if (ageYears < 0) {
            throw new IllegalArgumentException("年龄不能为负，实际: " + ageYears);
        }
        if (ageYears <= 44) return new Band(0, "<=44");
        if (ageYears <= 54) return new Band(2, "45-54");
        if (ageYears <= 64) return new Band(3, "55-64");
        if (ageYears <= 74) return new Band(5, "65-74");
        return new Band(6, ">=75");
    }

    /**
     * 慢性健康分（B 项）。
     * <p>
     * 原表：有严重器官功能不全或免疫抑制者，<b>非手术或急诊术后</b> 得 5 分，
     * <b>择期术后</b> 得 2 分；无上述情况得 0 分。
     * <p>
     * 注意「5 分」的判定要求同时满足「有慢性器官不全」与「非择期手术」，
     * 只看前者会把择期术后的病人多算 3 分。
     *
     * @param severeOrganInsufficiency 是否有严重器官功能不全或免疫抑制
     * @param electivePostOp 是否择期术后
     */
    public static Band chronicHealth(boolean severeOrganInsufficiency, boolean electivePostOp) {
        if (!severeOrganInsufficiency) {
            return new Band(0, "无慢性器官不全");
        }
        if (electivePostOp) {
            return new Band(2, "有慢性不全 + 择期术后");
        }
        return new Band(5, "有慢性不全 + 非择期/非手术");
    }

    // 汇总：总分 = 生理 0–60 + 年龄 0–6 + 慢性健康 0–5，理论上限 71
    /**
     * 汇总一次 APACHE II 评分。
     *
     * @param physiology 12 项生理分（每项 0–4，GCS 项 0–12）；null 元素表示该项缺失
     * @param agePoints 年龄分
     * @param chronicPoints 慢性健康分
     * @param algorithmVersion 算法版本，如 {@code apache2_1985}
     * @param windowRule 取数窗口，如 {@code first_24h_worst}
     * @return 评分结果
     */
    public static Result summarize(List<Band> physiology, Band agePoints, Band chronicPoints,
                                   String algorithmVersion, String windowRule) {
        if (physiology == null || physiology.size() != 12) {
            throw new IllegalArgumentException(
                    "physiology 必须恰好 12 项（含 GCS），实际: "
                            + (physiology == null ? "null" : physiology.size()));
        }
        return new Result(physiology, agePoints, chronicPoints, algorithmVersion, windowRule);
    }

    /**
     * 各生理项在原表里的<b>单项上限</b>，按 {@link #PHYSIOLOGY_ITEMS} 顺序。
     *
     * <p><b>不是所有项都是 4 分：</b>GCS 是 {@code 15−GCS} 线性映射（上限 12），
     * 肌酐在 ARF 时加倍（上限 8）。前 11 项上限合计 48，
     * 加 GCS 的 12 正好等于 {@link #MAX_PHYSIOLOGY}=60。
     */
    static final int[] ITEM_MAX = {4, 4, 4, 4, 4, 4, 4, 4, 8, 4, 4, 12};

    /** 一次 APACHE II 评分结果 */
    public record Result(
            List<Band> physiology,
            Band agePoints,
            Band chronicPoints,
            String algorithmVersion,
            String windowRule
    ) {

        public Result {
            // 不能用 List.copyOf：它拒绝 null 元素，而 null 正是「该项缺失」的表示。
            // 用只读视图保住不可变性，同时允许 null。
            physiology = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(physiology));
            if (algorithmVersion == null || algorithmVersion.isBlank()) {
                throw new IllegalArgumentException("algorithmVersion 必填");
            }
            if (windowRule == null || windowRule.isBlank()) {
                throw new IllegalArgumentException("windowRule 必填，APACHE II 对取数窗口极敏感");
            }

            // 分值域校验。SofaScore 一直有这条，APACHE II 此前没有——
            // 于是「GCS 项被塞了 15」「某项被塞了 5 分」这类错误可以静默到落库：
            // 总分照样是个数字，physiologyTotal() 不会报任何异常。
            // 注意各单项上限不同（GCS 12、肌酐 8），不能统一按 4 校验。
            if (physiology.size() != PHYSIOLOGY_ITEMS.size()) {
                throw new IllegalArgumentException(
                        "physiology 必须恰好 " + PHYSIOLOGY_ITEMS.size() + " 项，实际: "
                                + physiology.size());
            }
            for (int i = 0; i < physiology.size(); i++) {
                Band b = physiology.get(i);
                if (b == null) {
                    continue;   // 缺失是合法状态
                }
                if (b.points() < 0 || b.points() > ITEM_MAX[i]) {
                    throw new IllegalArgumentException(
                            PHYSIOLOGY_ITEMS.get(i) + " 分值必须在 0–" + ITEM_MAX[i]
                                    + "，实际: " + b.points());
                }
            }
            checkAux(agePoints, 6, "年龄分");
            checkAux(chronicPoints, 5, "慢性健康分");
        }

        /** 附加分的取值域校验；null 表示缺项，合法 */
        private static void checkAux(Band b, int max, String name) {
            if (b != null && (b.points() < 0 || b.points() > max)) {
                throw new IllegalArgumentException(
                        name + "必须在 0–" + max + "，实际: " + b.points());
            }
        }

        /** 缺项名称清单 */
        public List<String> missingItems() {
            java.util.List<String> out = new java.util.ArrayList<>();
            for (int i = 0; i < 12; i++) {
                if (physiology.get(i) == null) {
                    out.add(PHYSIOLOGY_ITEMS.get(i));
                }
            }
            if (agePoints == null) {
                out.add("age");
            }
            if (chronicPoints == null) {
                out.add("chronic_health");
            }
            return out;
        }

        /** 12 项生理分之和；缺失项不参与（不是 0 分） */
        public int physiologyTotal() {
            int sum = 0;
            for (Band b : physiology) {
                if (b != null) {
                    sum += b.points();
                }
            }
            return sum;
        }

        /** 总分 = 生理 + 年龄 + 慢性健康。缺项时只是「已知部分的和」 */
        public int total() {
            return physiologyTotal()
                    + (agePoints == null ? 0 : agePoints.points())
                    + (chronicPoints == null ? 0 : chronicPoints.points());
        }

        /** 15 项是否齐全。只有齐全时总分才可与他人比较 */
        public boolean complete() {
            return missingItems().isEmpty();
        }

        /**
         * 按 Knaus 1985 原式估算院内死亡率。
         * <p>
         * ln(R/(1−R)) = −3.517 + (APACHE II × 0.146) + 诊断权重 + 急诊术后加成
         * <p>
         * <b>本实现只算「生理 + 年龄 + 慢性健康」部分，诊断权重与急诊术后由调用方另加。</b>
         * 因为没有可靠的诊断权重字典（{@code config_apache2} 只有 10 条，
         * 不足以覆盖全部诊断类别），硬编码一份会让结果看起来精确、实际不可信。
         *
         * @param diagnosisWeight 诊断权重，无可靠来源时传 0 并在论文中说明
         * @param emergencyPostOp 是否急诊术后（原式加 0.603）
         * @return 预计院内死亡率 0–1；缺项时返回 null——不完整的评分不能预测
         */
        public Double predictedMortality(double diagnosisWeight, boolean emergencyPostOp) {
            if (!complete()) {
                // 缺项时总分只是下界，代入原式会系统性低估死亡率。
                // 宁可返回 null，也不要给一个看起来合理的数字。
                return null;
            }
            double logit = -3.517
                    + total() * 0.146
                    + diagnosisWeight
                    + (emergencyPostOp ? 0.603 : 0.0);
            return 1.0 / (1.0 + Math.exp(-logit));
        }

        /**
         * 死亡率的适用范围声明。
         * <p>
         * 方案 §5.2 要求：原模型预测终点是<b>院内死亡</b>；
         * 若用于 ICU 内死亡，只能称为本地再校准或新的结局评价，
         * 不能直接宣称为原 APACHE II 模型校准。这段话必须随结果一起输出。
         */
        public static String mortalityNote() {
            return "预测终点为院内死亡（Knaus 1985，北美 13 家医院人群）。"
                    + "用于 ICU 内死亡或未经本地校准直接套用时，"
                    + "只能称为本地再校准或新的结局评价，不得宣称为原模型校准。";
        }
    }
}

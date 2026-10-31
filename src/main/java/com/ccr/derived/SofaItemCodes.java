package com.ccr.derived;

import java.util.List;

/**
 * SOFA 取数映射的<b>实测编码</b>（A 院 MariaDB 10.5.6，2026-10-31 勘查）。
 * <p>
 * 本类不是算法，是「哪个 item_code 对应哪个 SOFA 子项」的事实来源。
 * 抽成常量而非写死在 SQL 里，是为了让取数层随勘查结论更新时
 * <b>不动已验证的评分逻辑</b>。
 * <p>
 * 详见 {@code docs/SOFA取数勘查结论.md}。
 * <p>
 * <b>最重要的一条：本院库有三套编码体系并存，不能用同一套规则拼。</b>
 * 方案 §5.1 写的 {@code param_IBPm} / {@code param_set_FiO2} 在本院库
 * <b>一条都查不到</b>（{@code config_observe_item} 里 param_ 前缀为 0 条）——
 * 那是另一套系统的命名。按它写 SQL 不会报错，只会让六项全变成「缺项」。
 */
public final class SofaItemCodes {

    // ---------- 呼吸项：PaO2 ----------

    /**
     * 血气模块 PaO2（{@code PO2ct}），实测 104,879 条。
     * <p>
     * <b>与 {@link #FIO2_BLOODGAS} 同源配对。</b>两者同属血气面板，
     * 记录数几乎相同（10.4879 万 vs 10.4886 万），符合同一次检测出全套。
     * 用血气的 PaO2 配呼吸机的设定 FiO2，等于把两个不同时刻的数相除。
     */
    public static final String PAO2 = "502842";

    /** 观测模块 PaO2，字典存在但明细未验证；带括号的编码名需注意转义 */
    public static final String PAO2_OBSERVE = "oi_PaO2(mmHg)";

    /**
     * 血气模块 FiO2（%），实测 104,886 条。与 {@link #PAO2} 同一次检测。
     * <p>单位是百分数（如 40 表示 40%），送进 {@code SofaCalculator.fio2Fraction()} 转小数。
     */
    public static final String FIO2_BLOODGAS = "11010272";

    /** 呼吸机设定 FiO2（%），与血气 PaO2 不同源，不可混配 */
    public static final String FIO2_SETTING = "oi_FiO2(设定值)";

    /**
     * 系统已算好的氧合指数（P/F），实测 66,523 条。
     * <p>
     * 保留它作<b>对账信号</b>：自己用 PaO2/FiO2 算出的 P/F 若与它差异大，
     * 说明单位换算或配对逻辑有问题。这是整个勘查里最有价值的自校验。
     */
    public static final String OXYGENATION_INDEX = "5573054738863254638";

    // ---------- 循环项 ----------

    /** 无创平均压 mmHg，A 院实测 633,985 条 */
    public static final String MAP_NONINVASIVE = "oi_pjy";

    /** 有创平均压 mmHg，A 院实测 626,928 条 */
    public static final String MAP_INVASIVE = "oi_ycpjy";

    /** 升压药泵速单位实测为 ml/h，需按浓度与体重折算成 µg/kg/min */
    public static final String VASO_SPEED_UNIT = "ml/h";

    // ---------- 肾项 ----------

    /**
     * 单次尿量（出入量模块），A 院实测 315,765 条，取值 0–5000 ml。
     * <p>
     * <b>这是单次值，不是 24 小时总量。</b>派生层必须先按 24h 窗口求和，
     * 才能送进 {@code SofaCalculator.renal()} 的 &lt;500 / &lt;200 阈值。
     * 直接用单条值会让几乎所有患者都判成 3 分。
     * <p>
     * 注意编码前缀是 {@code ii_}（出入量模块），不是观测模块的 {@code oi_}。
     */
    public static final String URINE_PER_EVENT = "ii_nl";

    /** 观测模块的「24小时尿量」，A 院实测 0 条——字典有、数据无 */
    public static final String URINE_24H_OBSERVE = "oi_yll";

    // ---------- 神经项 ----------

    /**
     * 观测模块的 GCS 编码。B 院（达梦）实测 50,978 条，A 院明细 0 条。
     * <p>
     * <b>这不是 A 院能用的 GCS 来源。</b>A 院的 GCS 记在文书评分里，
     * 见 {@link #GCS_DOC_CODE}——两个库的采集途径不同，用错会得到「A 院没有 GCS」的结论。
     */
    public static final String GCS = "oi_GCSpf";

    /** 观测模块 GCS 另一编码，与主编码同名，需确认哪个是总分 */
    public static final String GCS_ALTERNATE = "oi_gcs_nicu";

    /**
     * <b>A 院 GCS 的真实来源：文书评分表的 doc_code。</b>
     * <p>
     * 实测 229,093 条（{@code patient_doc_record.doc_code='Z_ICU_GCS'}），
     * 占全部评分的绝大多数。取值形态是分项编码串 {@code E4V5M6} / {@code E4VTM3}，
     * <b>不是总分</b>，必须经 {@link ScoreValueParser#gcsTotal(String)} 解析后才能
     * 喂给 {@link SofaCalculator#cns(Integer)} 或 {@link Apache2Score#gcs(int)}。
     * <p>
     * 实测纯数值形态只有 31 条（占 0.014%），且源库出现过总分 16 的越界记录。
     */
    public static final String GCS_DOC_CODE = "Z_ICU_GCS";

    // ---------- 凝血 / 肝项 ----------

    /** 血小板与胆红素在 LIS，按 {@code lis_item_name} 中文名过滤（无稳定编码） */
    public static final String LIS_PLATELET_NAME_PATTERN = "%血小板%";

    /** 总胆红素，LIS 中文名过滤 */
    public static final String LIS_BILIRUBIN_NAME_PATTERN = "%胆红素%";

    /** 肌酐，LIS 中文名过滤 */
    public static final String LIS_CREATININE_NAME_PATTERN = "%肌酐%";

    // ---------- 体重 ----------

    /**
     * 实际体重，A 院实测 6,561 / 6,622（99.1%）有值。
     * <p>
     * <b>升压药折算必须用这个，不能用 {@code standard_weight}。</b>
     * 后者实测 0 / 6,622，全为空。
     */
    public static final String WEIGHT_ACTUAL = "weight";

    /** 标准体重，A 院实测全为空（0 / 6,622），不可用于折算 */
    public static final String WEIGHT_STANDARD = "standard_weight";

    /**
     * 血气面板编码清单。实测 14 项记录数均在 10.48–10.49 万，
     * 说明是一次检测出全套——这是判断「哪些编码同源」的依据。
     */
    public static final List<String> BLOODGAS_PANEL = List.of(
            "502842",   // PO2ct  氧分压
            "502843",   // PCO2ct 二氧化碳分压
            "502844",   // PH
            "502847",   // K+
            "502848",   // Na+
            "502849",   // Ca++
            "505468",   // TEMP
            "505845",   // LA     乳酸
            "505848",   // HCO3-
            "505849",   // TCO2
            "505850",   // BE     碱剩余
            "505851",   // Sao2   动脉血氧饱和度
            "506228",   // Cl-
            "11010272"  // FiO2
    );

    private SofaItemCodes() {
    }
}

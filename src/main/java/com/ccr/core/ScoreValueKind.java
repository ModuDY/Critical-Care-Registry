package com.ccr.core;

/**
 * 评分源值的形态分类，决定 {@code fact_score} 三列（value/text/status）各填什么。
 *
 * <p><b>为什么需要按评分类型分派：</b>同样是 {@code patient_doc_record_score.score_value}，
 * 六种评分的取值形态完全不同，用一套解析逻辑硬套必然丢数据：
 * <pre>
 *   Z_ICU_GCS          229,479 条 99.80% 是编码串 E4VTM3（不是总分）
 *   Z_ICU_SCORE_CPOT   203,049 条 99.76% 是纯整数 0-7
 *   Z_ICU_ZWPF_CAM      69,312 条 97.00% 是中文文本「无谵妄」「谵妄」
 *   Z_ICU_RASS          63,943 条 99.83% 是纯整数 -5~+4（负数！）
 *   Z_ICU_SCORE_APACHE   7,512 条 纯整数总分
 *   Z_ICU_SCORE_SOFA     1,615 条 纯整数总分
 * </pre>
 *
 * <p><b>CAM 若强行转数值会丢掉 67,237 条</b>（「无谵妄」无法 cast），
 * 报表会表现为"该院没有谵妄评估"——这正是 {@code score_text} 列存在的原因。
 */
public enum ScoreValueKind {

    /** 编码串，需 {@link com.ccr.derived.ScoreValueParser} 解析（仅 GCS） */
    CODED,

    /** 纯数值总分，可直接存 {@code score_value} */
    NUMERIC,

    /** 文本结论，只存 {@code score_text}，{@code score_value} 为 NULL */
    TEXT,

    /** 有理范围的纯数值（RASS 可为负、CPOT 可为 0） */
    NUMERIC_SIGNED;

    /**
     * 按源 {@code doc_code} 判定形态。
     *
     * <p><b>未知 doc_code 一律返回 {@code null}，由调用方过滤掉。</b>
     * 用"默认当 NUMERIC"会把新出现的文本型评分静默存成 NULL，
     * 表现为"有记录但没有值"，比直接不入仓更难排查。
     *
     * @param docCode 源文书编码
     * @return 形态；非白名单评分返回 {@code null}
     */
    public static ScoreValueKind of(String docCode) {
        if (docCode == null) {
            return null;
        }
        return switch (docCode) {
            case "Z_ICU_GCS" -> CODED;
            // RASS 取值 -5~+4，负号必须保留：-4 是深镇静，+4 是躁动攻击性，
            // 符号丢了就变成"4 分躁动"和"4 分深镇静"混为一谈
            case "Z_ICU_RASS" -> NUMERIC_SIGNED;
            // CPOT 0-7，0 是完全无痛表情，是合法值而非缺失
            case "Z_ICU_SCORE_CPOT" -> NUMERIC_SIGNED;
            case "Z_ICU_SCORE_APACHE", "Z_ICU_SCORE_SOFA" -> NUMERIC;
            // CAM-ICU 存「无谵妄」「谵妄」中文结论
            // CAM-ICU 存「无谵妄」「谵妄」中文结论，不是数值
        case "Z_ICU_ZWPF_CAM" -> TEXT;
            default -> null;
        };
    }
}

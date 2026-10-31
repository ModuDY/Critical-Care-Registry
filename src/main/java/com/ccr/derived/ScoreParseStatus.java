package com.ccr.derived;

/**
 * 评分原始值的解析结果分类（对应 {@code fact_score.parse_status}）。
 *
 * <p><b>这张枚举存在的唯一理由，与 {@code LabParseStatus} 相同：让"解析失败"无法伪装成"数值正常"。</b>
 * 若只存 {@code score_value = NULL} 而不标记原因，下游拿到 NULL 无从判断是
 * 「源里没有」「是文本评分」「是编码串解析失败」还是「缺项」，而这四种的处理方式完全不同。
 *
 * <p><b>为什么不能用一个 TEXT 打天下：</b>实测 {@code Z_ICU_GCS} 下同时存在
 * <ul>
 *   <li>{@code E4V5M6} —— 正常编码串，可算总分（{@link #CODED}）</li>
 *   <li>{@code E4V5}、{@code E4VT} —— 缺运动项，能算部分但算不出总分（{@link #CODED_PARTIAL}）</li>
 *   <li>{@code EundefinedMundefined} —— 程序把变量名当字面量写进去了（{@link #MALFORMED}）</li>
 *   <li>{@code 镇静} —— 整条未填写（{@link #TEXT}）</li>
 *   <li>{@code 16} —— 纯数值但越界（4+6+6，语言项被录成 6）（{@link #OUT_OF_RANGE}）</li>
 * </ul>
 * 这五类混在一起标成 TEXT，就等于放弃了区分能力。
 */
public enum ScoreParseStatus {

    /** 纯数值，且在理论范围内（RASS −5..4、CPOT 0..7 等） */
    NUMERIC("numeric"),

    /** 编码串完整解析（GCS 三元组齐全，总分可算） */
    CODED("coded"),

    /** 编码串可解析但缺项（如 {@code E4V5} 缺运动项），总分不可用 */
    CODED_PARTIAL("coded_partial"),

    /** 编码串形态不合规范（如 {@code EundefinedMundefined}），连分项都不可信 */
    MALFORMED("malformed"),

    /** 能解析出数值，但超出理论范围（GCS 的 16、CPOT 的 8） */
    OUT_OF_RANGE("out_of_range"),

    /** 文本结果（{@code 无谵妄} / {@code 谵妄} / {@code 镇静}），无对应数值 */
    TEXT("text"),

    /** 源值为空或仅空白 */
    EMPTY("empty"),

    /** 无法归类：出现了未预期的形态。宁可显式报出，也不静默塞进 TEXT */
    UNKNOWN("unknown");

    private final String code;

    ScoreParseStatus(String code) {
        this.code = code;
    }

    /** 写入数据库的取值，与 {@code fact_score.parse_status} 的 CHECK 约束逐字一致 */
    public String code() {
        return code;
    }

    /**
     * 是否产出了可用的数值。
     *
     * <p>{@link #CODED} 与 {@link #NUMERIC} 为真；{@link #OUT_OF_RANGE} 虽然也算出了数，
     * 但那个数本身是错的（超出定义域），不算可用。
     */
    public boolean usable() {
        return this == NUMERIC || this == CODED;
    }

    /**
     * 是否需要在 DQ 报告里单独点出来。
     *
     * <p>{@link #MALFORMED}、{@link #OUT_OF_RANGE}、{@link #CODED_PARTIAL} 属于源数据缺陷或录入问题，
     * 应当被统计并反馈，而不是当作正常空值吞掉。
     */
    public boolean needsDataQualityFlag() {
        return this == MALFORMED || this == OUT_OF_RANGE || this == CODED_PARTIAL;
    }
}

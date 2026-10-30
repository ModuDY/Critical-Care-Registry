package com.ccr.core;

/**
 * 检验原始值的解析结果分类（对应 {@code fact_lab.parse_status}，方案 §4.4 规则 2/3）。
 * <p>
 * <b>这张枚举存在的唯一理由：让"解析失败"无法伪装成"数值正常"。</b>
 * 方案 §4.4 规则 3 要求「无法解析时保留原值并标记，不在源侧丢弃」——
 * 隐含的风险是：如果只存 {@code item_value = NULL} 而不标记原因，
 * 下游拿到 NULL 无从判断是「源里没有」「是文本结果」还是「格式坏了」，
 * 而这三者的处理方式完全不同。
 * <p>
 * 特别地，{@link #OVERFLOW_SCALE} 与 {@link #OVERFLOW_RANGE} 单列出来，
 * 是因为它们最容易被静默吞掉：解析器本身成功拿到了一个数，
 * 但目标列 {@code DECIMAL(12,4)} 装不下它。若此时仍标 {@link #NUMERIC}，
 * 入库时会被数据库静默截断（{@code 0.123456} → {@code 0.1235}），
 * 数值被改了却没有任何痕迹——这正是本项目反复出现的失效模式。
 */
public enum LabParseStatus {

    /** 纯数值，可精确入库，方向与精度都确定 */
    NUMERIC("numeric"),

    /** 带 {@code <} / {@code <=}，数值是边界值而非精确测量值 */
    BELOW_LIMIT("below_limit"),

    /** 带 {@code >} / {@code >=}，数值是边界值而非精确测量值 */
    ABOVE_LIMIT("above_limit"),

    /** 文本结果（阳性/阴性/颜色/描述），原值保留在 {@code raw_value} */
    TEXT("text"),

    /** 源值为空或仅空白 */
    EMPTY("empty"),

    /** 小数位超出 {@code DECIMAL(12,4)} 的 4 位，无法无损存储 */
    OVERFLOW_SCALE("overflow_scale"),

    /** 整数位超出 {@code DECIMAL(12,4)} 的 8 位，装不下 */
    OVERFLOW_RANGE("overflow_range");

    private final String code;

    LabParseStatus(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /**
     * 数值是否可<b>无损</b>写入 {@code DECIMAL(12,4)} 列。
     * <p>
     * 只有 {@link #NUMERIC}、{@link #BELOW_LIMIT}、{@link #ABOVE_LIMIT} 为真：
     * 三者都已通过精度与范围检查。文本与空值没有数值可写。
     */
    public boolean storable() {
        return this == NUMERIC || this == BELOW_LIMIT || this == ABOVE_LIMIT;
    }

    /**
     * 数值是否代表一次<b>精确测量</b>。
     * <p>
     * 仅有界值（{@code <0.01}）不算。用它做精确比较（如"PCT 是否 &gt; 0.5"）
     * 得到的结论方向可能是对的，但把边界值当精确值计算会引入系统性偏差。
     */
    public boolean exact() {
        return this == NUMERIC;
    }
}

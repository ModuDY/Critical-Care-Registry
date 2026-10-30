package com.ccr.core;

/**
 * 检验结果的关系符（对应 {@code fact_lab.comparator}，方案 §4.4 规则 2）。
 * <p>
 * <b>为什么要有单独的列而不是把符号塞进字符串：</b>
 * 检验报告里 {@code <0.01}、{@code >100} 表示「低于/高于仪器可报告下限」，
 * 真实值落在区间内而<b>不是一个确定数</b>。若把 {@code <0.01} 整个当文本丢掉，
 * 降钙素原这类关键指标就只剩"不可用"；若只存 {@code 0.01} 当数值，
 * 等于宣称精确测量到 0.01，系统性高估真实值（真实值可能远小于它）。
 * <p>
 * 拆成「关系符 + 边界值」两列后，两种错误都能避免：
 * <ul>
 *   <li>数值可参与计算（用边界值代替，并知悉方向）</li>
 *   <li>调用方通过 {@link com.ccr.core.LabParseStatus} 得知它不是精确值</li>
 * </ul>
 * <p>
 * 取值域只保留四种方向符。{@code =} 归入 {@link #NONE}：
 * 等号不改变数值含义，单独保留只会让下游多一个分支。
 */
public enum LabComparator {

    /** 小于（{@code <}）：真实值低于给定边界 */
    LT("<"),
    /** 小于等于（{@code <=}） */
    LTE("<="),
    /** 大于（{@code >}）：真实值高于给定边界 */
    GT(">"),
    /** 大于等于（{@code >=}） */
    GTE(">=");

    private final String code;

    LabComparator(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /**
     * 该关系符是否表示"值有界但不确定"。
     * <p>
     * 四种都算：无论大于还是小于，边界值都不是精确测量结果。
     */
    public boolean isBounded() {
        return true;
    }
}

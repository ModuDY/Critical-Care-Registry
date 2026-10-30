package com.ccr.core;

/**
 * crosswalk 匹配结论（对应 {@code map_stay.match_status}）。
 * <p>
 * 只有 {@link #MATCHED} 允许进入停留级事实表；其余两类必须留痕但不参与分析。
 * 这条规则的依据是方案 §4.7 的 P1 通过条件：
 * 「任意一次停留可追溯到<b>唯一</b>住院和患者；<b>未匹配及一对多不进入停留事实</b>」。
 */
public enum MatchStatus {

    /** 患者、住院、停留三级都能唯一确定 */
    MATCHED("matched"),

    /** 缺少必要的源标识，无法建立映射 */
    UNMATCHED("unmatched"),

    /**
     * 源数据本身存在歧义，无法唯一确定上级实体。
     * <p>
     * 与 {@code UNMATCHED} 的区别：{@code UNMATCHED} 是"缺数据"，
     * {@code AMBIGUOUS} 是"有数据但冲突"——后者往往意味着源系统有问题，
     * 需要找信息科核实，而不是靠算法猜。
     */
    AMBIGUOUS("ambiguous");

    private final String code;

    MatchStatus(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 是否允许进入停留级事实 */
    public boolean entersFact() {
        return this == MATCHED;
    }

    public static MatchStatus from(String code) {
        for (MatchStatus s : values()) {
            if (s.code.equals(code)) {
                return s;
            }
        }
        throw new IllegalArgumentException("未知的匹配状态: " + code);
    }
}

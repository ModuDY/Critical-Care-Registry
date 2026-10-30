package com.ccr.dq;

/**
 * DQ 检查的拦截级别（方案 §6.1）。
 * <p>
 * 方案把拦截分成两级，这不是分类偏好，而是两条处理路线的分界：
 * <ul>
 *   <li>{@link #BLOCKING}（结构级）：主键重复、孤儿 {@code stay_id}、时间倒挂、类型无法转换。
 *       <b>入仓即拦截，不进事实表。</b> 这类错误一旦入库，下游每条统计都会被污染，
 *       且无法事后区分"真实值"与"脏数据"。</li>
 *   <li>{@link #WARNING}（临床合理性）：生理值越界、单位异常、设备值与护理值背离。
 *       <b>打标不拦截</b>，交给 DQ 汇总。因为"越界"本身可能是真实的极端病例——
 *       把 pH 6.8 的病人拦掉，等于把最重的那批病人排除在研究之外。</li>
 * </ul>
 * 方案 §6.1 的原话是「防御逻辑放 DQ 测试，不写进 ETL SQL」，且明确不做多层防御表。
 */
public enum CheckLevel {

    /** 结构级：入仓即拦截 */
    BLOCKING("blocking"),

    /** 临床合理性：打标不拦截 */
    WARNING("warning");

    private final String code;

    CheckLevel(String code) {
        this.code = code;
    }

    /** 对应 {@code check_name} 输出里的 level 字段 */
    public String code() {
        return code;
    }

    /** 是否阻断入仓 */
    public boolean blocksIngest() {
        return this == BLOCKING;
    }

    public static CheckLevel from(String code) {
        for (CheckLevel l : values()) {
            if (l.code.equalsIgnoreCase(code)) {
                return l;
            }
        }
        throw new IllegalArgumentException("未知的检查级别: " + code);
    }
}

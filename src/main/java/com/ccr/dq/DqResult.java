package com.ccr.dq;

/**
 * 单项 DQ 检查的执行结果。
 *
 * @param check   检查项
 * @param count   命中行数；{@code null} 表示该检查未能执行
 * @param error   执行失败原因；成功时为 null
 * @param elapsedMs 耗时，用于发现某条检查拖垮整批
 */
public record DqResult(DqCheck check, Long count, String error, long elapsedMs) {

    public static DqResult ok(DqCheck check, long count, long elapsedMs) {
        return new DqResult(check, count, null, elapsedMs);
    }

    public static DqResult failed(DqCheck check, String error, long elapsedMs) {
        return new DqResult(check, null, error, elapsedMs);
    }

    /** 是否执行成功（不代表命中 0 行） */
    public boolean executed() {
        return error == null && count != null;
    }

    /** 是否命中问题（blocking 且 count>0） */
    public boolean blockingViolation() {
        return executed() && check.level().blocksIngest() && count > 0;
    }

    /** 是否命中告警 */
    public boolean warningHit() {
        return executed() && check.level() == CheckLevel.WARNING && count > 0;
    }
}

package com.ccr.etl;

/**
 * ETL 任务状态。
 * <p>
 * 取值用小写，与既有 {@code map_patient.match_status='matched'} 保持同一风格。
 * <p>
 * 状态转移是单向的，只允许：
 * <pre>
 *   ready --claim--&gt; running --&gt; success
 *     |                  |  \--&gt; failed
 *     |                  \--租约过期--&gt; ready（由回收器执行）
 *     \--批号过期--&gt; skipped（由调度器执行，带明确原因）
 * </pre>
 * 不允许从 success / failed 直接回到 running：重跑必须先显式重置为 ready，
 * 否则「任务失败后又被谁改回成功」这类问题无法从状态看出。
 */
public enum EtlTaskStatus {

    READY("ready"),
    RUNNING("running"),
    SUCCESS("success"),
    FAILED("failed"),
    /**
     * 批号已过期，未执行。
     *
     * <p><b>为什么需要这个状态，而不是继续留着 ready：</b>
     * 留着 ready 的旧批任务不会自己消失——当天批次跑完后，
     * 「只领最新批」的条件自然回落到前一天的批次，它们仍会被领取并执行。
     * 也就是说「只领当前批」只能保证当天优先，<b>不能阻止旧批在某天被补齐</b>。
     * 而补齐用的是旧批号，事实层会写入 {@code load_batch=旧批号} 的行，
     * 面板按批号统计时会把它们算成「当天数据」。
     *
     * <p>用独立状态而非 failed：{@code failed} 会被前置闸门当作「已尝试但没成功」，
     * 每天重复告警；{@code skipped} 明确表达「这不是失败，是主动不跑」，
     * 且原因写在 {@code last_error}，运维一眼可查。
     */
    SKIPPED("skipped");

    private final String code;

    EtlTaskStatus(String code) {
        this.code = code;
    }

    /** 落库取值 */
    public String code() {
        return code;
    }

    /** 是否可被领取 */
    public boolean claimable() {
        return this == READY;
    }

    /** 是否处于可被租约回收的状态 */
    public boolean reclaimable() {
        return this == RUNNING;
    }

    /**
     * 解析落库值。
     *
     * @throws IllegalArgumentException 遇到未知取值时明确报错，而不是静默当成 READY
     */
    public static EtlTaskStatus from(String code) {
        if (code != null) {
            for (EtlTaskStatus s : values()) {
                if (s.code.equals(code)) {
                    return s;
                }
            }
        }
        throw new IllegalArgumentException("未知的 ETL 任务状态: " + code);
    }
}

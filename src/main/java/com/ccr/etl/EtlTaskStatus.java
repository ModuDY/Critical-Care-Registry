package com.ccr.etl;

/**
 * ETL 任务状态。
 * <p>
 * 取值用小写，与既有 {@code map_patient.match_status='matched'} 保持同一风格。
 * <p>
 * 状态转移是单向的，只允许：
 * <pre>
 *   ready --claim--&gt; running --&gt; success
 *                        |  \--&gt; failed
 *                        \--租约过期--&gt; ready（由回收器执行）
 * </pre>
 * 不允许从 success / failed 直接回到 running：重跑必须先显式重置为 ready，
 * 否则「任务失败后又被谁改回成功」这类问题无法从状态看出。
 */
public enum EtlTaskStatus {

    READY("ready"),
    RUNNING("running"),
    SUCCESS("success"),
    FAILED("failed");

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

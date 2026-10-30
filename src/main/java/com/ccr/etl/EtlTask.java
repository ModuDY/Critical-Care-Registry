package com.ccr.etl;

import java.time.Instant;

/**
 * 一条 ETL 任务（job_etl_task 的读模型）。
 *
 * @param id              主键
 * @param taskCode        通道标识，如 {@code stg_observation}
 * @param loadBatch       批次标识，如 {@code 20261030}
 * @param runStatus       运行状态
 * @param leaseOwner      当前抢占者；为 null 表示无人持有
 * @param leaseExpireTime 租约到期时刻；到期后可被回收
 * @param attemptCount    已尝试次数
 * @param lastError       最近一次失败原因
 */
public record EtlTask(
        long id,
        String taskCode,
        String loadBatch,
        EtlTaskStatus runStatus,
        String leaseOwner,
        Instant leaseExpireTime,
        int attemptCount,
        String lastError
) {

    /** 租约是否已过期（无人持有也视为可回收） */
    public boolean leaseExpiredAt(Instant now) {
        if (runStatus != EtlTaskStatus.RUNNING) {
            return false;
        }
        return leaseExpireTime == null || !leaseExpireTime.isAfter(now);
    }

    /** 是否由指定 worker 持有（用于阻止僵尸进程回写结果） */
    public boolean heldBy(String worker) {
        return worker != null && worker.equals(leaseOwner);
    }
}

package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** 任务状态枚举与读模型的纯逻辑。 */
class EtlTaskTest {

    private final Instant now = Instant.parse("2026-10-30T02:00:00Z");

    @Test
    @DisplayName("落库取值小写，与既有 match_status='matched' 风格一致")
    void codesAreLowercase() {
        assertEquals("ready", EtlTaskStatus.READY.code());
        assertEquals("running", EtlTaskStatus.RUNNING.code());
    }

    @Test
    @DisplayName("未知状态明确报错，不静默当成 ready")
    void rejectsUnknownStatus() {
        assertThrows(IllegalArgumentException.class, () -> EtlTaskStatus.from("DONE"));
        assertThrows(IllegalArgumentException.class, () -> EtlTaskStatus.from(null));
    }

    @Test
    @DisplayName("只有 running 状态会被租约回收——success/failed 不该被复活")
    void onlyRunningIsReclaimable() {
        assertTrue(EtlTaskStatus.RUNNING.reclaimable());
        assertFalse(EtlTaskStatus.SUCCESS.reclaimable());
        assertFalse(EtlTaskStatus.FAILED.reclaimable());
        assertFalse(EtlTaskStatus.READY.reclaimable());
    }

    @Test
    @DisplayName("租约到期判定：到期可回收，未到期不可")
    void leaseExpiry() {
        EtlTask expired = task(EtlTaskStatus.RUNNING, now.minusSeconds(1));
        EtlTask alive = task(EtlTaskStatus.RUNNING, now.plusSeconds(60));

        assertTrue(expired.leaseExpiredAt(now));
        assertFalse(alive.leaseExpiredAt(now), "租约未到期时回收会造成同一任务被两个进程同时执行");
    }

    @Test
    @DisplayName("非 running 状态不参与租约判定，即使时间字段为空")
    void nonRunningNeverExpires() {
        assertFalse(task(EtlTaskStatus.SUCCESS, null).leaseExpiredAt(now));
        assertFalse(task(EtlTaskStatus.READY, null).leaseExpiredAt(now));
    }

    @Test
    @DisplayName("僵尸进程判定：租约被回收后原持有者不再算持有")
    void heldBy() {
        EtlTask t = task(EtlTaskStatus.RUNNING, now.plusSeconds(60));

        assertTrue(t.heldBy("host-a#1"));
        assertFalse(t.heldBy("host-b#1"));
        assertFalse(t.heldBy(null));
    }

    private EtlTask task(EtlTaskStatus status, Instant expire) {
        return new EtlTask(1L, "stg_observation", "20261030", status, "host-a#1", expire, 1, null);
    }
}

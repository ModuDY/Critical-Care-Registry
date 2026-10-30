package com.ccr.etl;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 测试替身：按 {@link EtlTaskStore} 的契约在内存里实现同样的语义。
 * <p>
 * 存在理由：T1.1 未完成，目标 schema 尚未创建，无法连真库跑仓储测试。
 * 它验证的是<b>契约语义</b>（同一任务只能被领取一次、僵尸进程不能回写），
 * 而真实 SQL 的守卫条件由 {@link JdbcEtlTaskStoreTest} 单独守住。
 */
class InMemoryEtlTaskStore implements EtlTaskStore {

    private static class Row {
        long id;
        String taskCode;
        String loadBatch;
        EtlTaskStatus status = EtlTaskStatus.READY;
        String owner;
        Instant expire;
        int attempts;
        String lastError;
    }

    private final Map<Long, Row> rows = new LinkedHashMap<>();
    private long seq = 1;

    /** 记录 execute 调用次数，用于断言"没有被执行两次" */
    int claimCount;

    @Override
    public synchronized boolean enqueue(String taskCode, String loadBatch,
                                        Instant windowStart, Instant windowEnd, Instant now) {
        for (Row r : rows.values()) {
            if (r.taskCode.equals(taskCode) && r.loadBatch.equals(loadBatch)) {
                return false;
            }
        }
        Row r = new Row();
        r.id = seq++;
        r.taskCode = taskCode;
        r.loadBatch = loadBatch;
        rows.put(r.id, r);
        return true;
    }

    @Override
    public synchronized Optional<EtlTask> claim(String worker, Duration lease, Instant now) {
        for (Row r : rows.values()) {
            if (r.status == EtlTaskStatus.READY) {
                // 等价于 UPDATE ... WHERE id=? AND run_status='ready'
                r.status = EtlTaskStatus.RUNNING;
                r.owner = worker;
                r.expire = now.plus(lease);
                r.attempts++;
                claimCount++;
                return Optional.of(toTask(r));
            }
        }
        return Optional.empty();
    }

    @Override
    public synchronized int reclaimExpired(Instant now) {
        int n = 0;
        for (Row r : rows.values()) {
            if (r.status == EtlTaskStatus.RUNNING && r.expire != null && r.expire.isBefore(now)) {
                r.status = EtlTaskStatus.READY;
                r.owner = null;
                r.expire = null;
                n++;
            }
        }
        return n;
    }

    @Override
    public synchronized boolean markSuccess(long id, String worker, Instant now) {
        return finish(id, worker, EtlTaskStatus.SUCCESS, null);
    }

    @Override
    public synchronized boolean markFailed(long id, String worker, String error, Instant now) {
        return finish(id, worker, EtlTaskStatus.FAILED, error);
    }

    private boolean finish(long id, String worker, EtlTaskStatus to, String error) {
        Row r = rows.get(id);
        // 等价于 ... WHERE id=? AND run_status='running' AND lease_owner=?
        if (r == null || r.status != EtlTaskStatus.RUNNING || !worker.equals(r.owner)) {
            return false;
        }
        r.status = to;
        r.owner = null;
        r.expire = null;
        r.lastError = error;
        return true;
    }

    EtlTaskStatus statusOf(String taskCode) {
        return rows.values().stream()
                .filter(r -> r.taskCode.equals(taskCode))
                .findFirst()
                .map(r -> r.status)
                .orElseThrow();
    }

    String batchOf(String taskCode) {
        return rows.values().stream()
                .filter(r -> r.taskCode.equals(taskCode))
                .findFirst()
                .map(r -> r.loadBatch)
                .orElseThrow();
    }

    String lastErrorOf(String taskCode) {
        return rows.values().stream()
                .filter(r -> r.taskCode.equals(taskCode))
                .findFirst()
                .map(r -> r.lastError)
                .orElseThrow();
    }

    int rowCount() {
        return rows.size();
    }

    private EtlTask toTask(Row r) {
        return new EtlTask(r.id, r.taskCode, r.loadBatch, r.status, r.owner, r.expire,
                r.attempts, r.lastError);
    }
}

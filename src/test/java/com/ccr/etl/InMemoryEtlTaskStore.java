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

    /**
     * 等价于
     * {@code SELECT MIN(id) ... WHERE ready AND load_batch = (SELECT MAX(load_batch) ...)}。
     *
     * <p><b>必须按「最新批」过滤，不能领任意 ready 行。</b>
     * 早先这里只挑第一条 ready，与真 SQL 的「限定最新批」不一致——
     * 结果是：真实现里旧批会被挡住，替身里却照领不误，
     * <b>测试与生产给出相反结论</b>，比没有测试更危险。
     * 已实测踩到：断言「旧批任务不得被领取执行」在替身下为 false 而失败。
     */
    @Override
    public synchronized Optional<EtlTask> claim(String worker, Duration lease, Instant now) {
        String latestBatch = null;
        for (Row r : rows.values()) {
            if (r.status == EtlTaskStatus.READY
                    && (latestBatch == null || r.loadBatch.compareTo(latestBatch) > 0)) {
                latestBatch = r.loadBatch;
            }
        }
        if (latestBatch == null) {
            return Optional.empty();
        }
        final String target = latestBatch;
        for (Row r : rows.values()) {
            if (r.status == EtlTaskStatus.READY && r.loadBatch.equals(target)) {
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

    /**
     * 等价于 {@code SELECT COUNT(*) ... WHERE load_batch=? AND run_status=? AND task_code IN (...)}。
     * <p>
     * 与真实现的语义保持一致：只统计该批次内、状态相符、且限定通道内的行。
     * 这里刻意不做「简化成只看有没有失败」——替身与真实现语义不同，
     * 测试就会给出与生产相反的结果，那比没有测试更糟。
     */
    @Override
    public synchronized int countByStatus(String loadBatch, EtlTaskStatus status,
                                          java.util.Collection<String> taskCodes) {
        int n = 0;
        for (Row r : rows.values()) {
            if (!r.loadBatch.equals(loadBatch) || r.status != status) {
                continue;
            }
            if (taskCodes != null && !taskCodes.isEmpty() && !taskCodes.contains(r.taskCode)) {
                continue;
            }
            n++;
        }
        return n;
    }

    /**
     * 等价于 {@code UPDATE ... SET run_status='skipped' WHERE run_status='ready' AND load_batch < ?}。
     * <p>
     * 语义严格对齐 SQL：只动 <b>ready</b> 的行（running/success/failed 一律不碰），
     * 只动严格早于当前批的批次。这两条少一条，替身就会把不该跳的任务跳掉，
     * 测试反而掩盖生产问题。
     */
    @Override
    public synchronized int skipStaleBatch(String currentBatch, String reason, Instant now) {
        int n = 0;
        for (Row r : rows.values()) {
            if (r.status != EtlTaskStatus.READY) {
                continue;
            }
            // load_batch 是 VARCHAR，判据与 SQL 同为字符串比较
            if (r.loadBatch.compareTo(currentBatch) >= 0) {
                continue;
            }
            r.status = EtlTaskStatus.SKIPPED;
            r.lastError = reason;
            n++;
        }
        return n;
    }

    /** 把某条任务直接置为成功，用于构造「前置已满足」的初始状态 */
    synchronized void forceSuccess(String taskCode) {
        for (Row r : rows.values()) {
            if (r.taskCode.equals(taskCode)) {
                r.status = EtlTaskStatus.SUCCESS;
                return;
            }
        }
        throw new IllegalArgumentException("没有该任务: " + taskCode);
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

package com.ccr.etl;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * ETL 任务队列的存取契约。
 * <p>
 * 所有方法都显式接收 {@code now}，不内部调用 {@code Instant.now()}：
 * 时间相关逻辑（租约到期、僵尸回收）必须能在测试里控制时间，否则只能靠 sleep 等。
 */
public interface EtlTaskStore {

    /**
     * 登记一条任务。已存在同 (taskCode, loadBatch) 时返回 false，不产生第二行。
     *
     * @return true 表示本次新建
     */
    boolean enqueue(String taskCode, String loadBatch,
                    Instant windowStart, Instant windowEnd, Instant now);

    /**
     * 抢占一条 ready 任务。
     * <p>
     * <b>必须是 CAS</b>：{@code UPDATE ... WHERE id=? AND run_status='ready'}。
     * 若改成"先查出来再改"，两个线程会同时认为自己拿到了任务（方案 §660 明令禁止）。
     *
     * @return 抢到返回任务，无可用任务返回 empty
     */
    Optional<EtlTask> claim(String worker, Duration lease, Instant now);

    /**
     * 回收租约过期的 running 任务，重置为 ready。
     *
     * @return 被回收的条数
     */
    int reclaimExpired(Instant now);

    /**
     * 标记成功。
     * <p>
     * 带 {@code lease_owner} 条件：租约被回收后，原僵尸进程不许再回写结果。
     *
     * @return false 表示已不归该 worker 持有（或状态已变）
     */
    boolean markSuccess(long id, String worker, Instant now);

    /** 标记失败，语义同 {@link #markSuccess} */
    boolean markFailed(long id, String worker, String error, Instant now);

    /**
     * 统计同批次内指定状态的通道数。
     * <p>
     * <b>为什么需要这个：</b>调度器按 id 顺序单条领取，只能保证「先后」，
     * 不能保证「前置通道全部成功」。下游通道（如 CORE 维表依赖全部 STG）若不加闸门，
     * 某个 STG 通道失败时下游照样执行，并且用它看到的那部分数据算出「对账平衡」——
     * 因为源少了，目标也少了，等式两边同时变小，差额仍为 0。
     * 这类错误不会留下任何痕迹，只会让样本量悄悄变小。
     *
     * @param loadBatch 批次
     * @param status    目标状态
     * @param taskCodes 只统计这些通道；为空表示不限
     * @return 满足条件的通道数
     */
    int countByStatus(String loadBatch, EtlTaskStatus status, java.util.Collection<String> taskCodes);

    /**
     * 把比 {@code currentBatch} 更旧的 {@code ready} 任务显式置为
     * {@link EtlTaskStatus#SKIPPED}，原因写入 {@code last_error}。
     *
     * <p><b>为什么需要它：</b>「只领最新批」只保证当天批次优先，
     * 当天跑完后领取条件会回落到旧批，旧批仍会被执行并写入旧批号数据。
     * 这个操作把旧批明确关门，让「哪些批被系统放弃」在库里可查，
     * 不再依赖运维事后翻日志推断。
     *
     * <p>判据是「早于当前批」，手工全量批（{@code full-*}/{@code prod-*}）
     * 字典序更大、不会被误跳。
     *
     * @return 被跳过的条数
     */
    int skipStaleBatch(String currentBatch, String reason, Instant now);
}

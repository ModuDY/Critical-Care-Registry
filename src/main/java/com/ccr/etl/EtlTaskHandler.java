package com.ccr.etl;

/**
 * 单个抽取通道的执行体。
 * <p>
 * 每个通道（如观测、检验、医嘱）实现一个本接口并注册为 Spring Bean，
 * 调度器按 {@link #taskCode()} 与任务记录匹配。
 * <p>
 * 实现必须<b>幂等</b>：任务被重复执行时不应该写出重复数据。
 * 虽然租约机制尽量避免重复，但进程在「执行完、尚未回写成功」时被 kill，
 * 重启后这条任务仍会被回收再跑一次——这是租约模式固有的代价，不靠调度器兜底。
 */
public interface EtlTaskHandler {

    /** 通道标识，须与任务表中的 task_code 一致 */
    String taskCode();

    /**
     * 执行该任务。
     * <p>
     * 抛出异常即视为失败，调度器会记录 last_error 并把任务置为 failed。
     *
     * @param task 已抢占的任务
     */
    void execute(EtlTask task) throws Exception;

    /**
     * 该通道本批的对账结果（任务 T2.5，方案 §6.1）。
     * <p>
     * 用默认方法而不是强制返回值，是为了不破坏已有的实现与测试：
     * 现在还没有任何真实通道落地，强行改签名会让所有占位实现失去编译期意义。
     * <p>
     * <b>但默认实现返回 {@code null} 是一个必须交代清楚的取舍</b>：
     * 它意味着「本通道未提供对账」。调度器拿到 null 时<b>不能</b>当作对账通过——
     * 否则所有没写对账的通道都会静默地"对账成功"，而方案 §6.1 的原话是
     * 「无法解释的差异不得通过」。缺对账是一种待补齐的状态，不是通过。
     * <p>
     * 因此这里的约定是：只要通道真有数据流入事实表，就必须实现本方法并返回
     * 一个 {@link Reconciliation}；返回 null 只允许出现在「本通道尚未接通」的阶段。
     *
     * @return 对账结果；尚未实现时返回 null
     */
    default Reconciliation reconcile(EtlTask task) {
        return null;
    }

    /**
     * 本通道执行前必须已成功的同批次通道。
     * <p>
     * <b>为什么需要这个：</b>调度器按 id 顺序单条领取，只保证「先后」，
     * 不保证「前置通道全部成功」。以 CORE 维表为例，它读的是十张 STG 表的产物；
     * 若某张 STG 失败，CORE 照样会跑，并且拿它看得见的那部分数据算出
     * 「对账平衡」——源少了、目标也少了，等式两边同时变小，差额仍为 0。
     * 这类错误不留任何痕迹，只让样本量悄悄变小。
     * <p>
     * 返回空表示无前置依赖（多数通道如此）。
     *
     * @return 前置通道标识集合
     */
    default java.util.Set<String> requiredPredecessors() {
        return java.util.Set.of();
    }
}

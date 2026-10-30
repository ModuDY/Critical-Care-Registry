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
}

package com.ccr.extract;

/**
 * 抽取通道模式（任务 T2.1）。
 * <p>
 * <b>先说明一处文档缺口</b>：《工程方案》§9 的 P1 交付项写了「只读接入、抽取通道、四模式」，
 * 但全文没有给出这四模式的名称与判定条件。这里按其可追溯的约束推导，
 * 每条都能指回原文，不是凭印象编的：
 * <ul>
 *   <li>{@link #FULL_SNAPSHOT}：字典配置表小且无业务时间语义
 *       （《表分类自动归类实测报告》§3：126 张 {@code config_*} 100% 自动归类）。</li>
 *   <li>{@link #INCREMENTAL_TIME}：事实表以业务时间列做高水位
 *       （方案 §6.1「增量任务记录高水位与重跑区间」）。</li>
 *   <li>{@link #INCREMENTAL_ID}：无业务时间列，用自增 {@code id} 做高水位
 *       （规范 §1 实测：源表主键统一 {@code id BIGINT 自增}）。</li>
 *   <li>{@link #EXCLUDED}：结构表 / 垃圾表 / 冗余副本 / 系统管理表
 *       （报告 §4、§4.1、§6.2，方案 §1.1「{@code sys_log} 分析时直接排除」）。</li>
 * </ul>
 * <b>这套模式命名需院方/项目负责人确认后才能对外表述为「方案的四模式」。</b>
 */
public enum ExtractionMode {

    /** 全量快照：每次整表覆盖，适用于字典配置等小表 */
    FULL_SNAPSHOT("full", "全量快照"),

    /** 按业务时间增量：以 item_time / check_time / execute_time 做高水位 */
    INCREMENTAL_TIME("incr_time", "按业务时间增量"),

    /** 按主键增量：无业务时间列时退回自增 id 高水位 */
    INCREMENTAL_ID("incr_id", "按主键增量"),

    /** 不抽取：进了数据集只会污染统计或造成重复计数 */
    EXCLUDED("excluded", "不抽取");

    private final String code;
    private final String label;

    ExtractionMode(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public boolean excluded() {
        return this == EXCLUDED;
    }
}

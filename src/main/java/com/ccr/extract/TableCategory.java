package com.ccr.extract;

/**
 * 源表分类。取值对齐《表分类自动归类实测报告》§3 的分类口径，
 * 只保留会改变抽取行为的类别——报告里「观测记录 / 科室业务 / 操作治疗」等
 * 业务域划分不影响通道选择，故不在此重复建模。
 */
public enum TableCategory {

    /** 字典配置：{@code config_*}，报告 §3 共 126 张，100% 自动归类 */
    DICT_CONFIG,

    /** 系统管理：{@code sys_*} / {@code *_log} / QRTZ 调度表 */
    SYS_MANAGE,

    /** 结构表：{@code _scale} 刻度线，报告 §4（203.5 万行） */
    STRUCT_SCALE,

    /** 垃圾表：表名 ≤2 字符，报告 §4.1（如 {@code c}） */
    JUNK,

    /** 冗余/派生副本：{@code *_copy}，报告 §6.2（90 张，34 张有数据） */
    REDUNDANT_COPY,

    /** 事实类：需要接入的数据表 */
    FACT
}

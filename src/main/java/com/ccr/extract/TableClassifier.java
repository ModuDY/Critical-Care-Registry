package com.ccr.extract;

import org.springframework.stereotype.Component;

/**
 * 源表 → 抽取通道的分类器（任务 T2.1）。
 * <p>
 * <b>只实现文档中明确写出、且不需要院方确认的规则。</b>
 * 实测报告里 v1–v5 迭代出的医学词表（SOFA/血气/脓毒症等）未随方案入库，
 * 这里不重新发明一套出来——那会让「自动归类 87%」这个指标失去可比性。
 * <p>
 * 因此本分类器是<b>保守的</b>：只有能明确排除的表才排除，其余一律进事实通道，
 * 由人工在 §5「待确认队列」里收敛。多于 842 张表时宁可多抽，也不静默丢表。
 * <p>
 * 规则顺序即优先级，<b>排除规则优先</b>：把刻度表当观测数据接入会让 DQ 指标失真
 * （报告 §4），代价高于多抽一张表。
 */
@Component
public class TableClassifier {

    /** 业务时间列：只有这三类能代表"事件发生时间"，可做增量高水位 */
    static final String[] BUSINESS_TIME_COLUMNS = {"item_time", "check_time", "execute_time"};

    /** 结构表名词：字段结构与观测表高度相似，只能靠后缀与注释区分（报告 §4） */
    static final String[] SCALE_HINTS = {"刻度线", "坐标轴", "时间轴"};

    /**
     * 分类单张表。
     *
     * <p>注意：<b>不判断空表</b>。空表占比 61.4%，但"目前为空"不代表"永远为空"，
     * 是否跳过应在抽取时按实时行数决定，固化进分类规则会让新启用的模块永远不被接入。
     */
    public Classification classify(TableMeta meta) {
        String n = meta.lowerName();

        // 1 垃圾表：表名 ≤2 字符（报告 §4.1，实测如 'c'）
        if (n.length() <= 2) {
            return new Classification(meta.name(), TableCategory.JUNK, ExtractionMode.EXCLUDED,
                    "表名仅 " + n.length() + " 个字符，按报告 §4.1 判定为测试脚本残留");
        }

        // 2 结构表：_scale 后缀或注释指明刻度线（报告 §4，合计 203.5 万行）
        if (n.endsWith("_scale") || meta.commentContains(SCALE_HINTS)) {
            return new Classification(meta.name(), TableCategory.STRUCT_SCALE,
                    ExtractionMode.EXCLUDED,
                    "刻度线/时间轴排版表，非临床观测值，接入会使记录密度类 DQ 指标失真（报告 §4）");
        }

        // 3 冗余副本：*_copy / *_copy1 / *_copy2（报告 §6.2，34 张有数据）
        if (n.matches(".*_copy\\d*$")) {
            return new Classification(meta.name(), TableCategory.REDUNDANT_COPY,
                    ExtractionMode.EXCLUDED,
                    "主表副本，全量接入会与原表重复计数（报告 §6.2）");
        }

        // 4 字典配置：config_ 短路（报告 §2 v4：config_ 短路后准确率提升到 94.9%）
        if (n.startsWith("config_")) {
            return new Classification(meta.name(), TableCategory.DICT_CONFIG,
                    ExtractionMode.FULL_SNAPSHOT,
                    "字典配置表，量小且无业务时间语义，整表覆盖即可（报告 §3，126 张）");
        }

        // 5 系统管理：sys_ / *_log / QRTZ 调度表（方案 §1.1：sys_log 分析时直接排除）
        if (n.startsWith("sys_") || n.endsWith("_log") || n.startsWith("qrtz")) {
            return new Classification(meta.name(), TableCategory.SYS_MANAGE,
                    ExtractionMode.EXCLUDED,
                    "系统管理/日志表，不含临床数据（方案 §1.1）");
        }

        // 6 事实类：有业务时间列走时间增量，否则退回主键增量
        for (String col : BUSINESS_TIME_COLUMNS) {
            if (meta.hasAnyColumn(col)) {
                return new Classification(meta.name(), TableCategory.FACT,
                        ExtractionMode.INCREMENTAL_TIME,
                        "含业务时间列 " + col + "，按高水位增量抽取（方案 §6.1）");
            }
        }
        // 没有任何业务时间列时退回自增 id 高水位（规范 §1 实测：主键统一 id BIGINT 自增）
        return new Classification(meta.name(), TableCategory.FACT,
                ExtractionMode.INCREMENTAL_ID,
                "无业务时间列（item_time/check_time/execute_time），按 id 高水位增量");
    }
}

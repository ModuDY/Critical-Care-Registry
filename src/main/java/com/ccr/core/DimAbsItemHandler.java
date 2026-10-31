package com.ccr.core;

/**
 * 血气科研白名单通道（标识 {@code etl_dim_abs_items}）。
 *
 * <p>供 {@code fact_bloodgas} 声明前置依赖：血气事实的 {@code item_id}
 * 只能来自 {@code dim_item(source_module='abs')}，字典缺项时把整批血气
 * 记成「非白名单」会让样本量静默归零。
 */
public class DimAbsItemHandler extends DimItemDictionaryHandler {

    public static final String TASK_CODE = DimItemEtlConfig.ABS_TASK_CODE;

    public DimAbsItemHandler(DimAbsItemLoader loader) {
        super(loader, TASK_CODE);
    }
}

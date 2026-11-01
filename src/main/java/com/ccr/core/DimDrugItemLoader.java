package com.ccr.core;

import javax.sql.DataSource;
import java.util.function.Supplier;

/**
 * 药品字典同步（{@code config_drug} → {@code dim_item(source_module='drug')}）。
 *
 * <p>共享逻辑全部在 {@link DimItemDictionaryLoader}；本类只声明模块名，
 * 与 {@link DimIoItemLoader} 同一形态。
 *
 * <p><b>与检验/血气/观测字典的结构差异（均已实测）：</b>
 * <ol>
 *   <li>没有 {@code min_value / max_value}——药品没有「正常区间」，
 *       它按剂量与浓度管理。已登记在
 *       {@code MODULES_WITHOUT_VALUE_RANGE}，不登记会 {@code Unknown column}；</li>
 *   <li>没有 {@code io_type}（出入量专用），故不做方向过滤；</li>
 *   <li>有 {@code is_liquid} 但本层不用：事实层的「溶媒/主药」区分靠
 *       {@code is_master}，不靠 {@code is_liquid}——实测后者 1,838,678 行
 *       全为 1，恒真，无法区分。</li>
 * </ol>
 *
 * <p><b>字典缺失不阻塞事实装载。</b>{@code drug_code} 实测行级命中 97%，
 * 未命中的 3% 是配方串（如「{@code NS48ml+多巴胺2mg}」），
 * 本来就不该有字典行。故 {@code fact_medication.item_id} 允许 NULL，
 * 本通道失败或未跑不会让药品事实整表为空——这与出入量字典
 * 「白名单为空就抛异常」是刻意的差异。
 */
public class DimDrugItemLoader extends DimItemDictionaryLoader {

    public static final String SOURCE_MODULE = "drug";

    public DimDrugItemLoader(Supplier<DataSource> icuProvider,
                             Supplier<DataSource> researchProvider,
                             String sourceDb, String targetDb) {
        super(icuProvider, researchProvider, sourceDb, targetDb, SOURCE_MODULE);
    }
}

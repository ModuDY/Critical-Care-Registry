package com.ccr.core;

import javax.sql.DataSource;
import java.util.function.Supplier;

/**
 * 观测科研白名单同步（{@code config_observe_item} → {@code dim_item(source_module='observe')}）。
 *
 * <p><b>为什么需要它：</b>{@code fact_observation} 的 {@code item_id} 必须指向
 * {@code dim_item} 代理键。实测 A 院 {@code config_observe_item} 有 180 项
 * （有效 175 项，如 {@code oi_abp}、{@code oi_cvp}、{@code oi_GCSpf}），
 * 而 {@code dim_item(source_module='observe')} 当时为 0 行——不先同步字典，
 * 观测事实只能把所有行记成「非白名单」或直接失败。
 *
 * <p><b>与检验/血气字典的实质差异：</b>{@code config_observe_item} 的
 * {@code min_value}/{@code max_value} 实测几乎全为 null，而 {@code is_number}
 * 是判断「能否比较数值区间」的唯一依据（{@code obs_out_of_range} 依赖它）。
 * 因此本模块必须把 {@code is_number} 如实带进 {@code dim_item}，
 * 不能像另两个字典那样留空。
 */
public class DimObserveItemLoader extends DimItemDictionaryLoader {

    public static final String SOURCE_MODULE = "observe";

    public DimObserveItemLoader(Supplier<DataSource> icuProvider,
                                Supplier<DataSource> researchProvider,
                                String sourceDb, String targetDb) {
        super(icuProvider, researchProvider, sourceDb, targetDb, SOURCE_MODULE);
    }
}

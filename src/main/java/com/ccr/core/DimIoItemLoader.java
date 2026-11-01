package com.ccr.core;

import javax.sql.DataSource;
import java.util.function.Supplier;

/**
 * 出入量科研白名单同步（{@code config_io_item} → {@code dim_item(source_module='io')}）。
 *
 * <p><b>为什么需要它：</b>{@code fact_input}/{@code fact_output} 的 {@code item_id}
 * 必须指向 {@code dim_item} 代理键，且方向（入/出）由 {@code dim_item.io_type} 决定。
 * 实测 A 院 {@code config_io_item} 有 753 项（{@code io_type}：i=253 / o=593 / d=11），
 * 不先同步字典，出入量事实只能把所有行记成「非白名单」或直接失败。
 *
 * <p><b>与观测字典的实质差异：</b>{@code config_io_item} 没有
 * {@code min_value}/{@code max_value}/{@code is_number}（出入量按「量」管理，无区间概念），
 * 但多出 {@code io_type}——这是唯一可靠的方向来源（前缀不可靠：
 * 出量项 {@code ii_nl} 尿量仍以 {@code ii_} 开头）。{@code io_type='d'} 的 11 个
 * 描述项无出入量含义，不进维度。详见 {@link DimItemDictionaryLoader} 的模块差异说明。
 */
public class DimIoItemLoader extends DimItemDictionaryLoader {

    public static final String SOURCE_MODULE = "io";

    public DimIoItemLoader(Supplier<DataSource> icuProvider,
                           Supplier<DataSource> researchProvider,
                           String sourceDb, String targetDb) {
        super(icuProvider, researchProvider, sourceDb, targetDb, SOURCE_MODULE);
    }
}

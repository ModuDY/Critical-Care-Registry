package com.ccr.core;

import javax.sql.DataSource;
import java.util.function.Supplier;

/**
 * 血气科研白名单同步（{@code config_abs_item} → {@code dim_item(source_module='abs')}）。
 *
 * <p><b>为什么需要它：</b>{@code fact_bloodgas} 的 {@code item_id} 必须指向
 * {@code dim_item} 代理键。实测 A 院 {@code config_abs_item} 有 15 项
 * （PaO2=502842 / FiO2=11010272 / Lac=505845 等），而
 * {@code dim_item(source_module='abs')} 当时为 0 行——不先同步字典，
 * 血气事实只能把所有行记成「非白名单」或直接失败。
 *
 * <p>字段结构与检验字典一致（仅多出本层用不到的 {@code is_print_show}/
 * {@code depart_code}），故复用同一装载实现。
 */
public class DimAbsItemLoader extends DimItemDictionaryLoader {

    public static final String SOURCE_MODULE = "abs";

    public DimAbsItemLoader(Supplier<DataSource> icuProvider, Supplier<DataSource> researchProvider,
                            String sourceDb, String targetDb) {
        super(icuProvider, researchProvider, sourceDb, targetDb, SOURCE_MODULE);
    }
}

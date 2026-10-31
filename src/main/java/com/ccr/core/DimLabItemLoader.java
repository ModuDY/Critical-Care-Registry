package com.ccr.core;

import javax.sql.DataSource;
import java.util.function.Supplier;

/**
 * 检验科研白名单同步（{@code config_lis_item} → {@code dim_item(source_module='lab')}）。
 *
 * <p>本类只固定模块，装载逻辑在 {@link DimItemDictionaryLoader}：
 * 血气字典与检验字典的字段结构实测一致，复制第二份实现会让
 * 「校验列宽、去空格查重、软删项目保留」这些口径出现分叉。
 */
public class DimLabItemLoader extends DimItemDictionaryLoader {

    public static final String SOURCE_MODULE = "lab";

    public DimLabItemLoader(Supplier<DataSource> icuProvider, Supplier<DataSource> researchProvider,
                            String sourceDb, String targetDb) {
        super(icuProvider, researchProvider, sourceDb, targetDb, SOURCE_MODULE);
    }
}

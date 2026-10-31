package com.ccr.core;

import com.ccr.etl.EtlTaskHandler;

/**
 * 检验科研白名单通道（标识 {@code etl_dim_lab_items}）。
 *
 * <p>标识取自 {@link DimItemEtlConfig#LAB_TASK_CODE} 而不是在这里再拼一次字符串：
 * {@code FactLabHandler} 的同一个值就是前置依赖，两处各写一次必然漂。
 */
public class DimLabItemHandler extends DimItemDictionaryHandler {

    public static final String TASK_CODE = DimItemEtlConfig.LAB_TASK_CODE;

    public DimLabItemHandler(DimLabItemLoader loader) {
        super(loader, TASK_CODE);
    }

    /** 保留旧工厂签名，供既有测试与探针按原方式构造。 */
    public static EtlTaskHandler of(DimLabItemLoader loader) {
        return new DimLabItemHandler(loader);
    }
}

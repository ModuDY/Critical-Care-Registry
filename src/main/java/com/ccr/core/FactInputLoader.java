package com.ccr.core;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 入量事实装载（{@code fact_input}）。
 *
 * <p>共享逻辑全部在 {@link FactIoLoader}；本类只声明「入量」这一方向的
 * 三件事：任务标识、目标表、白名单方向（{@code io_type='i'}）。
 */
public class FactInputLoader extends FactIoLoader {

    public static final String TASK_CODE = "etl_fact_input";

    public FactInputLoader(Supplier<DataSource> researchProvider, String db,
                           boolean mysqlDialect) {
        super(researchProvider, db, mysqlDialect);
    }

    @Override
    String taskCode() {
        return TASK_CODE;
    }

    @Override
    String factTable() {
        return "fact_input";
    }

    @Override
    String ioType() {
        return "i";
    }

    @Override
    FactIoMapper newMapper(Map<Long, List<FactScoreMapper.StayWindow>> stays,
                           Map<String, Long> items, String loadBatch) {
        return new FactInputMapper(stays, items, loadBatch);
    }
}

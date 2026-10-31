package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 检验事实通道；只有同批 CORE 维表成功后才能执行。 */
public class FactLabHandler implements EtlTaskHandler {

    /** 前置：CORE 维表（提供住院白名单）。 */
    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";
    /** 前置：检验科研白名单字典；与 {@link DimLabItemHandler#TASK_CODE} 同一来源。 */
    public static final String PREDECESSOR_LAB_DICT = DimItemEtlConfig.LAB_TASK_CODE;

    private static final Logger log = LoggerFactory.getLogger(FactLabHandler.class);
    private final FactLabLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactLabHandler(FactLabLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactLabLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_LAB_DICT);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_lab 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

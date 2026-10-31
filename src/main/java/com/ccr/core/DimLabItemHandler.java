package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** LIS 科研白名单通道，无前置任务，可供检验事实通道复用对账结果。 */
public class DimLabItemHandler implements EtlTaskHandler {

    public static final String TASK_CODE = "etl_dim_lab_items";
    private static final Logger log = LoggerFactory.getLogger(DimLabItemHandler.class);
    private final DimLabItemLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DimLabItemHandler(DimLabItemLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return TASK_CODE;
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        DimLabItemLoader.Result result = loader.load();
        Reconciliation rec = new Reconciliation(TASK_CODE, task.loadBatch(), result.sourceCount(),
                result.processedCount(), 0, 0, List.of());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("LIS 白名单对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

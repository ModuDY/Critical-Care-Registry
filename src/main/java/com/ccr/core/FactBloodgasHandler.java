package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 血气事实通道。
 *
 * <p><b>前置两项都要，缺一必失败：</b>
 * {@code etl_core_dims} 提供停留窗口（归属靠它），
 * {@code etl_dim_abs_items} 提供血气项目代理键（{@code item_id} 靠它）。
 * 少第二项时装载器会直接抛异常而不是写进空维度——
 * 写进去的话事实表有一半行挂着不存在的气血指标，报表查不出来。
 */
public class FactBloodgasHandler implements EtlTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(FactBloodgasHandler.class);
    private final FactBloodgasLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactBloodgasHandler(FactBloodgasLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactBloodgasLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of("etl_core_dims", DimItemEtlConfig.ABS_TASK_CODE);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_bloodgas 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

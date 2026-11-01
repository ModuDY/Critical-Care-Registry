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
 * 观测事实通道。
 *
 * <p><b>前置两项都要，缺一必失败：</b>
 * {@code etl_core_dims} 提供停留窗口（归属靠它），
 * {@code etl_dim_observe_items} 提供观测项目代理键（{@code item_id} 靠它）。
 * 少第二项时装载器会直接抛异常而不是写进空维度——
 * 写进去的话事实表会把大量观测记成「非白名单」过滤掉，
 * 报表只看到观测数据莫名变少，看不出是字典没同步。
 */
public class FactObservationHandler implements EtlTaskHandler {

    /** 前置：CORE 维表（提供停留窗口）。 */
    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";
    /** 前置：观测科研白名单字典；与 {@link DimItemEtlConfig#OBSERVE_TASK_CODE} 同一来源。 */
    public static final String PREDECESSOR_OBSERVE_DICT = DimItemEtlConfig.OBSERVE_TASK_CODE;

    private static final Logger log = LoggerFactory.getLogger(FactObservationHandler.class);
    private final FactObservationLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactObservationHandler(FactObservationLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactObservationLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_OBSERVE_DICT);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_observation 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

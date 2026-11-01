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
 * 入量事实通道。
 *
 * <p><b>前置两项都要，缺一必失败：</b>
 * {@code etl_core_dims} 提供停留窗口（归属靠它），
 * {@code etl_dim_io_items} 提供入量项目代理键与方向（{@code item_id} 靠它）。
 * 少第二项时装载器会直接抛异常而不是写进空维度——
 * 写进去会把大量入量记成「非白名单」过滤掉，报表只看到入量数据莫名变少。
 */
public class FactInputHandler implements EtlTaskHandler {

    /** 前置：CORE 维表（提供停留窗口）。 */
    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";
    /** 前置：出入量科研白名单字典；与 {@link DimItemEtlConfig#IO_TASK_CODE} 同一来源。 */
    public static final String PREDECESSOR_IO_DICT = DimItemEtlConfig.IO_TASK_CODE;

    private static final Logger log = LoggerFactory.getLogger(FactInputHandler.class);
    private final FactInputLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactInputHandler(FactInputLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactInputLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_IO_DICT);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_input 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

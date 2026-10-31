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
 * 评分事实通道；只有同批 CORE 维表成功后才能执行。
 *
 * <p><b>前置只依赖 {@code etl_core_dims}，不依赖 {@code etl_dim_lab_items}：</b>
 * 评分归属靠 {@code dim_stay} 的停留窗口（CORE 层产出），与检验白名单无关。
 * 把 LIS 白名单写成前置会让评分装载白等一个不相干的步骤。
 */
public class FactScoreHandler implements EtlTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(FactScoreHandler.class);
    private final FactScoreLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactScoreHandler(FactScoreLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactScoreLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of("etl_core_dims");
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_score 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

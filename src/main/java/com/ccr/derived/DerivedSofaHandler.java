package com.ccr.derived;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import com.ccr.core.FactBloodgasLoader;
import com.ccr.core.FactScoreLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SOFA 派生通道；前置是两张事实表都成功。
 *
 * <p><b>为什么前置必须包含 fact_bloodgas 与 fact_score：</b>
 * SOFA 六项里呼吸项来自血气、神经项来自评分。任一事实表没跑，
 * 派生层会用「上一批的旧数据 + 这一批的新评分」混算出评分——
 * 对账等式仍然平衡（停留数没变），但每个停留下挂的是不同批次的数。
 * 这种错不会报任何异常，只能在分析时发现时间轴对不上。
 *
 * <p><b>不含 fact_lab 前置：</b>凝血/肝/肾三项来自 LIS，但事实层当前未装载。
 * 若把它写成硬前置，SOFA 会因一个「还没实现的可选数据源」而完全不跑，
 * 连现有的两项（呼吸、神经）都产不出来。缺项由 {@code missing_item_codes} 如实表达。
 */
public class DerivedSofaHandler implements EtlTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(DerivedSofaHandler.class);

    private final DerivedSofaLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DerivedSofaHandler(DerivedSofaLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return DerivedSofaLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(FactScoreLoader.TASK_CODE, FactBloodgasLoader.TASK_CODE);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("derived_sofa 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

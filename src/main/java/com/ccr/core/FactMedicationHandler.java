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
 * 用药事实通道。
 *
 * <p><b>两项前置都要，缺一必失败：</b>
 * <ul>
 *   <li>{@code etl_core_dims}：提供停留窗口（给药时点归属靠它）；</li>
 *   <li>{@code etl_stg_advice_execute}：提供给药时点与泵速。
 *       药品明细表<b>自己没有时间列</b>，缺这一步全部明细会被判隔离。</li>
 * </ul>
 *
 * <p><b>药品字典不是前置：</b>{@code etl_dim_drug_items} 缺失只会让
 * {@code item_id} 全为 NULL、名称显示不出来，但 {@code drug_code}
 * 与剂量泵速照常可用。把它设为前置会让「字典没同步」阻塞整张药品事实表，
 * 而实测 3% 的药名本来就不是规范编码、永远对不上字典。
 */
public class FactMedicationHandler implements EtlTaskHandler {

    /** 前置：CORE 维表（提供停留窗口）。 */
    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";

    /** 前置：医嘱执行 STG（提供给药时点与泵速）。 */
    public static final String PREDECESSOR_STG_ADVICE = "etl_stg_advice_execute";

    private static final Logger log = LoggerFactory.getLogger(FactMedicationHandler.class);
    private final FactMedicationLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactMedicationHandler(FactMedicationLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactMedicationLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_STG_ADVICE);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_medication 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

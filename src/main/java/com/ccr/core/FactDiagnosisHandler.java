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
 * 诊断事实通道。
 *
 * <p><b>两项前置都要，缺一必失败：</b>
 * <ul>
 *   <li>{@code etl_core_dims}：提供 {@code dim_stay}——由源 {@code patient_info.id}
 *       反查 {@code encounter_id} 的<b>唯一</b>入口。缺它 {@code encounter_id}
 *       （NOT NULL）无从取值，全部行只能判隔离。</li>
 *   <li>{@code etl_stg_diagnosis}：提供源诊断行。缺它就是「没有源」，
 *       本批源数为 0，装载器会直接返回「源批次为空」而不是报错——
 *       那种「成功但装了 0 行」的结果最容易被误读成「这批病人没有诊断」。</li>
 * </ul>
 *
 * <p><b>不把 {@code etl_dim_patient} 单独列为前置：</b>它已经在
 * {@code etl_core_dims} 里面完成，而且 {@code patient_id} 是随 {@code dim_stay}
 * 一起带出来的，重复声明只会让调度器多等一个已完成的任务。
 */
public class FactDiagnosisHandler implements EtlTaskHandler {

    /** 前置：CORE 维表（提供 dim_stay，把建档停留解析成住院）。 */
    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";

    /** 前置：诊断 STG（提供源诊断行）。 */
    public static final String PREDECESSOR_STG_DIAGNOSIS = "etl_stg_diagnosis";

    private static final Logger log = LoggerFactory.getLogger(FactDiagnosisHandler.class);
    private final FactDiagnosisLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactDiagnosisHandler(FactDiagnosisLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactDiagnosisLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_STG_DIAGNOSIS);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_diagnosis 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

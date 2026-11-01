package com.ccr.derived;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * KDIGO 分期通道（任务 T4.3 接入调度）。
 *
 * <p><b>前置声明要精确：</b>
 * <ul>
 *   <li>{@code etl_core_dims}：停留窗口，归属全靠它；</li>
 *   <li>{@code etl_fact_lab}：肌酐来源，缺了它肌酐标准整项算不出；</li>
 *   <li>{@code etl_fact_output}：尿量来源（{@code ii_nl}，io_type='o'}）。</li>
 * </ul>
 * 若漏声明 {@code etl_fact_output}，尿量那一路会静默变成「无数据」，
 * 而 KDIGO 仍会产出一行（只有肌酐标准的那个分期），
 * 从结果上看不出「另一半标准根本没跑」。
 */
public class DerivedKdigoHandler implements EtlTaskHandler {

    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";
    public static final String PREDECESSOR_FACT_LAB = "etl_fact_lab";
    public static final String PREDECESSOR_FACT_OUTPUT = "etl_fact_output";

    private static final Logger log = LoggerFactory.getLogger(DerivedKdigoHandler.class);

    private final DerivedKdigoLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DerivedKdigoHandler(DerivedKdigoLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return DerivedKdigoLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_FACT_LAB, PREDECESSOR_FACT_OUTPUT);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("derived_kdigo 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

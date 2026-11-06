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
 * 液体平衡派生通道（课题 2 接入调度）。
 *
 * <p><b>前置必须同时声明四张事实表与维表。</b>液体平衡依赖：
 * <ul>
 *   <li>{@code etl_core_dims}：停留窗口（入科时间决定日桶起点，缺它整个算法无从谈起）；</li>
 *   <li>{@code etl_fact_input}：入量来源；</li>
 *   <li>{@code etl_fact_output}：出量来源（尿量、引流、超滤）。</li>
 * </ul>
 * 若漏声明 {@code etl_fact_output}，净平衡会变成「只有入量」的正数，
 * 而算式照样跑得通、对账照样平衡——因为每个停留确实都产出了一行。
 * 这类错误的唯一痕迹是「净平衡全都是正的」，而那看起来像是临床事实。
 */
public class DerivedFluidHandler implements EtlTaskHandler {

    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";
    public static final String PREDECESSOR_FACT_INPUT = "etl_fact_input";
    public static final String PREDECESSOR_FACT_OUTPUT = "etl_fact_output";

    private static final Logger log = LoggerFactory.getLogger(DerivedFluidHandler.class);

    private final DerivedFluidLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DerivedFluidHandler(DerivedFluidLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return DerivedFluidLoader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_FACT_INPUT, PREDECESSOR_FACT_OUTPUT);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("derived_fluid 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

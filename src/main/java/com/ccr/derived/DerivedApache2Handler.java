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
 * APACHE II 通道（任务 T4.2 接入调度）。
 *
 * <p><b>前置声明要覆盖全部四类事实源：</b>
 * <ul>
 *   <li>{@code etl_core_dims}：停留窗口与患者年龄；</li>
 *   <li>{@code etl_fact_observation}：体温 / 平均动脉压 / 心率 / 呼吸频率；</li>
 *   <li>{@code etl_fact_lab}：肌酐；</li>
 *   <li>{@code etl_fact_score}：GCS。</li>
 * </ul>
 * 漏声明任何一个，对应那几项会静默变成缺项，而装载器仍会为每个停留写一行——
 * 从结果上看不出「是源头没跑」还是「这项本来就没有」。
 *
 * <p>血气不列前置：B 院血气源表本身 0 行，把它列为前置会让 B 院的
 * APACHE II 永远无法执行；而缺血气只影响「氧合」一项，如实标缺即可。
 */
public class DerivedApache2Handler implements EtlTaskHandler {

    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";
    public static final String PREDECESSOR_FACT_OBS = "etl_fact_observation";
    public static final String PREDECESSOR_FACT_LAB = "etl_fact_lab";
    public static final String PREDECESSOR_FACT_SCORE = "etl_fact_score";

    private static final Logger log = LoggerFactory.getLogger(DerivedApache2Handler.class);

    private final DerivedApache2Loader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DerivedApache2Handler(DerivedApache2Loader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return DerivedApache2Loader.TASK_CODE;
    }

    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS, PREDECESSOR_FACT_OBS,
                PREDECESSOR_FACT_LAB, PREDECESSOR_FACT_SCORE);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("derived_apache2 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

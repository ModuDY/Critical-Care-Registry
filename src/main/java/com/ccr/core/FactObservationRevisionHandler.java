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
 * 观测修订层通道。
 *
 * <p><b>前置两项都要，缺一必失败：</b>
 * {@code etl_core_dims} 提供停留窗口（归属与事实层同一口径），
 * 四个观测/出入量字典通道提供 {@code item_id}。
 *
 * <p><b>为什么它的前置里没有 fact_observation：</b>
 * 两者数据不重叠——本层只存「被改写掉的旧版本」，事实层存当前值。
 * 把它们串成依赖会让「修订层失败」阻塞事实层，而事实层是统计的唯一来源，
 * 优先级更高。反过来也不应该：修订层可以晚几天再补。
 *
 * <p><b>对账未通过不抛异常：</b>与其余通道一致，由调度器通过
 * {@code reconcile} 判定并把原因写进 {@code last_error}，
 * 这样运维看到的是「哪类行没能入仓」，而不是一句 SQLException。
 */
public class FactObservationRevisionHandler implements EtlTaskHandler {

    /** 前置：CORE 维表（提供停留窗口） */
    public static final String PREDECESSOR_CORE_DIMS = "etl_core_dims";

    private static final Logger log =
            LoggerFactory.getLogger(FactObservationRevisionHandler.class);

    private final FactObservationRevisionLoader loader;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public FactObservationRevisionHandler(FactObservationRevisionLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return FactObservationRevisionLoader.TASK_CODE;
    }

    /**
     * 前置：CORE 维表 + 两个模块的字典。
     *
     * <p>字典必须显式列出：装载器按 {@code dim_item.source_module} 取
     * {@code item_code -> item_id}，字典缺失时对应模块会被跳过并记原因——
     * 但那是「跑起来了却什么都没装」的形态，不如在调度层就挡住。
     *
     * <p>只有 observe / io 两个字典，与 {@link FactObservationRevisionLoader#MODULES}
     * 严格对应。这里不列 crrt / ecmo 的字典——它们根本不存在，列上去会让调度器
     * 找一条永远不会注册的通道，启动期直接报错。
     */
    @Override
    public Set<String> requiredPredecessors() {
        return Set.of(PREDECESSOR_CORE_DIMS,
                DimItemEtlConfig.OBSERVE_TASK_CODE,
                DimItemEtlConfig.IO_TASK_CODE);
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = loader.load(task.loadBatch());
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("fact_observation_revision 对账未通过：{}", rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

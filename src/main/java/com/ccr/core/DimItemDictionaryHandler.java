package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 字典通道的通用实现：把某个模块的科研白名单同步到 {@code dim_item}。
 *
 * <p><b>为什么大部分字典没有前置依赖：</b>字典只读源库配置表，不依赖任何 STG 抽取结果。
 * 若给它加上前置，某一批 STG 失败会连带字典不同步，事实层随后因缺字典
 * 把所有行记成「非白名单」——一条本来能跑的链路被无关的失败拖死。
 *
 * <p><b>【但 lab 是例外，而且必须显式声明——这是一处真实踩过的坑】</b>
 * {@link DimItemDictionaryLoader} 对 lab 有一条补丁路径：取数白名单里、
 * 源字典 {@code config_lis_item} 没有的编码，去 STG 里读真实名称补进字典
 * （两院 {@code config_lis_item} 都不完整，A 院缺 502330/502338，
 * B 院缺 100010）。这意味着<b>它读 STG</b>——与「字典不依赖 STG」这句话直接矛盾。
 *
 * <p>实测后果（B 院 2026-11-25 首轮 app-console.log）：
 * <pre>
 *   15:04:09.096  任务 6  etl_stg_patient_info_lis_item 完成（0 行）
 *   15:04:09.527  任务 15 etl_dim_lab_items 失败：
 *                 「取数白名单里的 lab 编码 100010 既不在源字典
 *                   config_lis_item，也不在 STG 里找到名称」
 *   15:04:10.049  任务 25 etl_fact_lab 前置未成功，跳过
 *   15:04:10.122  任务 30 etl_derived_kdigo 前置未成功，跳过
 *   15:04:10.144  任务 31 etl_derived_apache2 前置未成功，跳过
 * </pre>
 * 一个字典编码解析不出来，打断了整条 lab → KDIGO → APACHE II 链路。
 * 而按注册顺序，lab 字典原本可能先于 LIS 抽取执行——那时 STG 里必然没有名称，
 * 失败是<b>必然</b>的，与数据质量无关。
 *
 * <p>故这里把「实际存在的依赖」补成显式声明，由调度器的拓扑排序保证顺序。
 * 依赖声明错了会每轮都失败；不声明则顺序随机、靠运气——后者更难查。
 *
 * <p><b>为什么把对账缓存按批次分开：</b>同一通道会被连续多批调用，
 * 只留最后一次结果会让「上一批是否平衡」无从查证。
 */
public class DimItemDictionaryHandler implements EtlTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(DimItemDictionaryHandler.class);

    private final DimItemDictionaryLoader loader;
    private final String taskCode;
    /**
     * 本通道真正依赖的前置通道。
     *
     * <p>只有 lab 会用到（它要读 {@code stg_patient_info_lis_item} 补名称），
     * 其余字典传空集，行为与改动前完全一致。
     */
    private final java.util.Set<String> predecessors;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DimItemDictionaryHandler(DimItemDictionaryLoader loader, String taskCode) {
        this(loader, taskCode, java.util.Set.of());
    }

    /**
     * @param predecessors 真实依赖的通道（如 lab 需要 LIS 的 STG 通道先完成）；
     *                     必须如实填写，声明错了会让调度顺序错乱
     */
    public DimItemDictionaryHandler(DimItemDictionaryLoader loader, String taskCode,
                                    java.util.Set<String> predecessors) {
        if (loader == null) {
            throw new IllegalArgumentException("字典装载器不能为空");
        }
        if (taskCode == null || taskCode.isBlank()) {
            throw new IllegalArgumentException("通道标识不能为空");
        }
        this.loader = loader;
        this.taskCode = taskCode;
        this.predecessors = predecessors == null ? java.util.Set.of() : java.util.Set.copyOf(predecessors);
    }

    /** 本通道同步的字典模块，用于日志与对账归因。 */
    public String sourceModule() {
        return loader.sourceModule();
    }

    @Override
    public String taskCode() {
        return taskCode;
    }

    @Override
    public java.util.Set<String> requiredPredecessors() {
        return predecessors;
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        DimItemDictionaryLoader.Result result = loader.load();
        // 【未解析的白名单编码必须进对账原因】
        //
        // 它们不会进 dim_item，对应事实行会被判「非白名单」过滤。
        // 若只打一行 ERROR 就完事，等运维事后查 job_etl_task.last_error 时
        // 什么线索都没有——而那正是现场唯一长期可查的凭据。
        // 放进 reasons 让它随 describeImbalance() 一起落库。
        java.util.List<String> reasons = new java.util.ArrayList<>();
        if (!result.unresolvedCodes().isEmpty()) {
            reasons.add("白名单编码 " + result.unresolvedCodes()
                    + " 在源字典与 STG 中都查不到名称：这些项在 dim_item 中缺失，"
                    + "对应 facts 行会被判为非白名单过滤");
        }
        Reconciliation rec = new Reconciliation(taskCode, task.loadBatch(), result.sourceCount(),
                result.processedCount(), 0, 0, reasons);
        lastResults.put(task.loadBatch(), rec);
        if (!rec.balanced()) {
            log.error("{} 白名单对账未通过：{}", loader.sourceModule(), rec.describeImbalance());
        }
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        return lastResults.get(task.loadBatch());
    }
}

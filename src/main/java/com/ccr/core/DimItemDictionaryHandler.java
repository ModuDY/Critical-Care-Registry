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
 * <p><b>为什么无前置依赖：</b>字典只读源库配置表，不依赖任何 STG 抽取结果。
 * 若给它加上前置，某一批 STG 失败会连带字典不同步，事实层随后因缺字典
 * 把所有行记成「非白名单」——一条本来能跑的链路被无关的失败拖死。
 *
 * <p><b>为什么把对账缓存按批次分开：</b>同一通道会被连续多批调用，
 * 只留最后一次结果会让「上一批是否平衡」无从查证。
 */
public class DimItemDictionaryHandler implements EtlTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(DimItemDictionaryHandler.class);

    private final DimItemDictionaryLoader loader;
    private final String taskCode;
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public DimItemDictionaryHandler(DimItemDictionaryLoader loader, String taskCode) {
        if (loader == null) {
            throw new IllegalArgumentException("字典装载器不能为空");
        }
        if (taskCode == null || taskCode.isBlank()) {
            throw new IllegalArgumentException("通道标识不能为空");
        }
        this.loader = loader;
        this.taskCode = taskCode;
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
    public void execute(EtlTask task) throws Exception {
        DimItemDictionaryLoader.Result result = loader.load();
        Reconciliation rec = new Reconciliation(taskCode, task.loadBatch(), result.sourceCount(),
                result.processedCount(), 0, 0, List.of());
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

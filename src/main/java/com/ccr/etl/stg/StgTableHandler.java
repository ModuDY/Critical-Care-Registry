package com.ccr.etl.stg;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单张 STG 表的抽取通道（任务 T2.5）。
 * <p>
 * 每张 STG 表注册一个独立通道（{@code taskCode} = {@code stg_<表名>}），
 * 而不是一个「搬全部」的大通道。理由：
 * <ul>
 *   <li>队列的 lease 与失败隔离按任务粒度生效——一张表失败不该拖住其余九张；</li>
 *   <li>重跑可以只重跑出错的那张，观测表 1810 万行重跑一次代价太大；</li>
 *   <li>对账按表进行，哪张表的差额无法解释就一眼看得出来。</li>
 * </ul>
 *
 * <p><b>为什么对账结果要缓存：</b>调度器先调 {@link #execute}、再调 {@link #reconcile}，
 * 而计数必须在抽取的<b>同一事务语义</b>下取——抽取之后再单独 COUNT 一次，
 * 中间若有别的事务写入，源侧与目标侧就对不上了。
 * 因此在 execute 里一次算完并存起来，reconcile 直接取。
 * 缓存按 taskCode+loadBatch 做键，重跑时被覆盖，不会串批次。
 */
public class StgTableHandler implements EtlTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(StgTableHandler.class);

    private final StgMapping mapping;
    private final StgExtractor extractor;

    /**
     * 最近一次抽取的对账结果。
     * <p>
     * 键是 {@code taskCode@loadBatch}：同一通道不同批次互不干扰；
     * 同一批次重跑会覆盖旧值——这正是需要的语义，重跑后的对账才代表当前状态。
     */
    private final Map<String, Reconciliation> lastResults = new ConcurrentHashMap<>();

    public StgTableHandler(StgMapping mapping, StgExtractor extractor) {
        this.mapping = mapping;
        this.extractor = extractor;
    }

    /**
     * 为十张 STG 表各建一个通道。
     * <p>
     * 用静态工厂而不是每个表写一个 {@code @Component} 子类：
     * 十个几乎相同的类除了表名没有区别，写十个类只会增加维护面。
     * 这里在配置类里统一注册为 Bean。
     */
    public static StgTableHandler forTable(StgMapping mapping, StgExtractor extractor) {
        return new StgTableHandler(mapping, extractor);
    }

    @Override
    public String taskCode() {
        // 与 DDL 表名一致，便于从任务表反查是哪张 STG 表
        return "etl_" + mapping.stgTable();
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        Reconciliation rec = extract(task);
        lastResults.put(key(task), rec);

        if (!rec.balanced()) {
            // 不在这里抛异常：对账未通过由调度器通过 reconcile 判定，
            // 这样失败原因能写进 last_error，而不是被包成一句 SQLException。
            log.error("{} 对账未通过: {}", mapping.stgTable(), rec.describeImbalance());
        }
    }

    protected Reconciliation extract(EtlTask task) throws Exception {
        return extractor.extract(task, mapping);
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        Reconciliation rec = lastResults.get(key(task));
        if (rec == null) {
            // 返回 null 表示「本通道未提供对账」。绝不能返回一个 balanced=true 的假结果——
            // 那会让没跑过的批次显示为对账通过（见 EtlTaskHandler.reconcile 的注释）。
            return null;
        }
        return rec;
    }

    private static String key(EtlTask task) {
        return task.taskCode() + "@" + task.loadBatch();
    }

    /** 该通道对应的 STG 表名，供测试与日志使用 */
    public String stgTable() {
        return mapping.stgTable();
    }
}

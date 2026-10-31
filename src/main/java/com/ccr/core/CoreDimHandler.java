package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgMappings;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * CORE 维表通道（任务 T2.3 / T2.4 接入调度）。
 *
 * <p>本类很薄：真正的工作在 {@link CoreDimLoader}，它已经通过真库端到端验证。
 * 这里只负责把加载器接到调度器的契约上，并声明它对 STG 的依赖。
 *
 * <p><b>为什么依赖必须显式声明：</b>{@link CoreDimLoader} 读的是
 * {@code stg_patient_info}。调度器按 id 顺序领取，能让 STG 排在 CORE 前面，
 * 但「排在前面」不等于「跑成功了」。若某张 STG 失败而 CORE 照跑，
 * CORE 会拿它看得见的那部分数据算出「对账平衡」——
 * 源少了、目标也少了，等式两边同时变小，差额仍是 0。
 * 这种错误不留痕迹，只会让 dim_patient 的样本量悄悄变小，
 * 而所有以它为分母的指标都会跟着偏。
 *
 * <p>依赖范围是<b>十张 STG 全部</b>，不是只有 {@code stg_patient_info}：
 * 维表的行数虽然只来自那一张，但「这批数据是否完整」由全部十个通道共同定义。
 * 只有患者表成功、其余九张失败，说明这一批的抽取整体不可信，
 * 此时建出来的维表会被后续事实层引用，错得更隐蔽。
 */
public class CoreDimHandler implements EtlTaskHandler {

    /** 与 {@link StgMappings#all()} 一一对应；用工厂方法取，避免手抄表名 */
    private static final Set<String> STG_CHANNELS = stgChannelCodes();

    private final CoreDimLoader loader;
    private Reconciliation last;

    public CoreDimHandler(CoreDimLoader loader) {
        this.loader = loader;
    }

    @Override
    public String taskCode() {
        return "etl_core_dims";
    }

    @Override
    public Set<String> requiredPredecessors() {
        return STG_CHANNELS;
    }

    @Override
    public void execute(EtlTask task) throws Exception {
        last = loader.load(task.loadBatch());
    }

    @Override
    public Reconciliation reconcile(EtlTask task) {
        // 返回 null 表示「本次未提供对账」。不能返回 balanced=true 的假结果——
        // 那会让没跑过的批次显示为对账通过（见 EtlTaskHandler.reconcile 的注释）。
        return last;
    }

    private static Set<String> stgChannelCodes() {
        Set<String> codes = new LinkedHashSet<>();
        for (var m : StgMappings.all()) {
            // 与 StgTableHandler.taskCode() 保持同一规则：
            // 前缀 + 表名。这种「两处拼同一个字符串」是最容易漂的地方，
            // 所以 CoreDimHandlerTest 会直接比对两边的产物。
            codes.add("etl_" + m.stgTable());
        }
        return Set.copyOf(codes);
    }

    /** 供测试断言依赖集合 */
    static Set<String> stgChannels() {
        return STG_CHANNELS;
    }

    /** 供测试观察最近一次加载结果 */
    Reconciliation lastReconciliation() {
        return last;
    }
}

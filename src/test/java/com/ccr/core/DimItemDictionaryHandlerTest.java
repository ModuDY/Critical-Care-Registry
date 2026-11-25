package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 字典通道：标识稳定性、前置依赖、按批次对账。
 *
 * <p><b>关于前置依赖：多数字典没有，但 lab 必须有</b>
 *
 * <p>字典通常只读源库配置表，不依赖任何 STG 结果。若给它们都挂上前置，
 * 某批 STG 失败会连带字典不同步，事实层随后把所有行记成「非白名单」，
 * 样本量静默归零——比直接报错更难发现。故 abs/observe/io/drug 一律无前置。
 *
 * <p><b>lab 是例外，且这个例外是踩出来的：</b>
 * {@link DimItemDictionaryLoader} 对 lab 有补丁路径——取数白名单里源字典缺的编码
 * 要去 {@code stg_patient_info_lis_item} 读真实名称（两院 {@code config_lis_item}
 * 都不完整）。即它<b>确实读 STG</b>。不声明依赖时它可能先于 LIS 抽取执行，
 * 那时 STG 必然为空，失败是必然的。
 *
 * <p>实测（B 院 2026-11-25 首轮 app-console.log）：
 * <pre>
 *   任务 15 etl_dim_lab_items 失败：100010 既不在源字典也不在 STG
 *   任务 25 etl_fact_lab        前置未成功，跳过
 *   任务 30 etl_derived_kdigo   前置未成功，跳过
 *   任务 31 etl_derived_apache2 前置未成功，跳过
 * </pre>
 * 一条字典报错打断了整条实验室链。故 lab 的前置必须显式声明，
 * 由调度器拓扑排序保证顺序——靠注册顺序碰运气是不可接受的。
 */
class DimItemDictionaryHandlerTest {

    @Test
    @DisplayName("血气字典通道标识固定为 etl_dim_abs_items，且无前置依赖")
    void absChannelIsStable() {
        DimAbsItemHandler handler = new DimAbsItemHandler(mock(DimAbsItemLoader.class));

        assertEquals("etl_dim_abs_items", handler.taskCode());
        assertTrue(handler.requiredPredecessors().isEmpty(),
                "字典通道不应等待任何 STG 或事实通道");
        assertNull(handler.reconcile(task("etl_dim_abs_items", "20261101")),
                "未执行不能伪造对账通过");
    }

    @Test
    @DisplayName("检验字典通道标识与事实层前置一致，不能改名")
    void labChannelMatchesFactDependency() {
        DimLabItemHandler handler = new DimLabItemHandler(mock(DimLabItemLoader.class));

        assertEquals(FactLabHandler.PREDECESSOR_LAB_DICT, handler.taskCode(),
                "任务标识与 fact_lab 的前置声明必须是同一个值");
    }

    @Test
    @DisplayName("【关键】实际注册的 lab 字典通道必须依赖 LIS 的 STG 通道")
    void registeredLabChannelDependsOnLisStg() {
        // 【这条守的是「修复能不能被回归」】
        //
        // 反证过：把 DimItemEtlConfig 里那句 Set.of("etl_stg_patient_info_lis_item")
        // 改回 Set.of()，全套 1912 项测试<b>一个都不红</b>——依赖声明没有任何测试覆盖。
        // 而它缺失的后果是：lab 字典先跑、STG 为空、字典失败，
        // 然后 fact_lab / kdigo / apache2 三个下游连带跳过。
        //
        // 断言对象必须是「配置类真正注册出来的那个 handler」，
        // 不是 legacy 的 DimLabItemHandler（它已不在生产装配路径上）。
        DimItemDictionaryLoader loader = mock(DimItemDictionaryLoader.class);
        com.ccr.etl.EtlTaskHandler registered = new DimItemEtlConfig().etlDimLabItems(loader);

        assertEquals(DimItemEtlConfig.LAB_TASK_CODE, registered.taskCode());
        assertTrue(registered.requiredPredecessors().contains("etl_stg_patient_info_lis_item"),
                "lab 字典必须等 LIS 的 STG 抽取成功——它要从 STG 里读白名单编码的真实名称，"
                        + "不声明依赖时顺序随注册顺序而定，STG 为空则必然失败并连累整条实验室链");
    }

    @Test
    @DisplayName("未解析的白名单编码必须写进对账原因，不能只在日志里留一行")
    void unresolvedCodesReachReconciliation() throws Exception {
        DimItemDictionaryLoader loader = mock(DimItemDictionaryLoader.class);
        when(loader.load()).thenReturn(new DimItemDictionaryLoader.Result(1, 1, 0,
                java.util.List.of("502338")));
        when(loader.sourceModule()).thenReturn("lab");
        DimItemDictionaryHandler handler =
                new DimItemDictionaryHandler(loader, DimItemEtlConfig.LAB_TASK_CODE);
        EtlTask task = task(DimItemEtlConfig.LAB_TASK_CODE, "20261125");

        handler.execute(task);

        Reconciliation rec = handler.reconcile(task);
        assertNotNull(rec);
        // 对账本身仍平衡（能解析的都落库了），但未解析项必须出现在原因里：
        // job_etl_task.last_error 是现场唯一长期可查的凭据，
        // 只在跑批那一刻的 stdout 出现过一次等于没有。
        assertTrue(String.join(" ", rec.reasons()).contains("502338"),
                "未解析编码必须随对账原因落库，否则事后无从知道缺的是哪一项。实际: "
                        + rec.reasons());
    }

    @Test
    @DisplayName("两个字典通道标识互不相同，不能合并成一个")
    void channelCodesAreDistinct() {
        assertEquals("etl_dim_lab_items", DimItemEtlConfig.LAB_TASK_CODE);
        assertEquals("etl_dim_abs_items", DimItemEtlConfig.ABS_TASK_CODE);
    }

    @Test
    @DisplayName("执行后按批次提供对账，且不跨批次串用")
    void exposesBatchReconciliation() throws Exception {
        DimAbsItemLoader loader = mock(DimAbsItemLoader.class);
        when(loader.load()).thenReturn(new DimItemDictionaryLoader.Result(15, 15, 0));
        when(loader.sourceModule()).thenReturn("abs");
        DimAbsItemHandler handler = new DimAbsItemHandler(loader);
        EtlTask task = task("etl_dim_abs_items", "20261101");

        handler.execute(task);

        Reconciliation rec = handler.reconcile(task);
        assertNotNull(rec);
        assertTrue(rec.balanced());
        assertEquals(15, rec.sourceValidCount());
        assertEquals(15, rec.loadedCount());
        assertNull(handler.reconcile(task("etl_dim_abs_items", "20261102")));
        verify(loader).load();
    }

    private static EtlTask task(String code, String batch) {
        return new EtlTask(1L, code, batch, EtlTaskStatus.RUNNING, "worker", null, 1, null);
    }
}

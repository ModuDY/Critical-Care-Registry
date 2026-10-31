package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 字典通道：标识稳定性、无前置依赖、按批次对账。
 *
 * <p><b>为什么断言「无前置」：</b>字典只读源库配置表。若给它挂上前置，
 * 某批 STG 失败会连带字典不同步，事实层随后把所有行记成「非白名单」，
 * 样本量静默归零——比直接报错更难发现。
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
        assertTrue(handler.requiredPredecessors().isEmpty());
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

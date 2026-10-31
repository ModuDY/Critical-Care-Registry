package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FactLabHandlerTest {

    @Test
    @DisplayName("检验事实必须等待同批 CORE 维表与 LIS 白名单成功")
    void declaresCoreDependency() {
        FactLabHandler handler = new FactLabHandler(mock(FactLabLoader.class));

        assertEquals("etl_fact_lab", handler.taskCode());
        assertEquals(Set.of("etl_core_dims", "etl_dim_lab_items"), handler.requiredPredecessors());
        assertNull(handler.reconcile(task("20261101")), "未执行不能伪造对账通过");
    }

    @Test
    @DisplayName("执行后按批次提供实际对账结果")
    void exposesBatchReconciliation() throws Exception {
        FactLabLoader loader = mock(FactLabLoader.class);
        Reconciliation expected = new Reconciliation("etl_fact_lab", "20261101",
                3, 2, 1, 0, List.of());
        when(loader.load("20261101")).thenReturn(expected);
        FactLabHandler handler = new FactLabHandler(loader);

        EtlTask task = task("20261101");
        handler.execute(task);

        assertSame(expected, handler.reconcile(task));
        assertNull(handler.reconcile(task("20261102")), "不同批次不能串用旧对账");
        verify(loader).load("20261101");
    }

    private static EtlTask task(String batch) {
        return new EtlTask(1L, "etl_fact_lab", batch, EtlTaskStatus.RUNNING,
                "worker", null, 1, null);
    }
}

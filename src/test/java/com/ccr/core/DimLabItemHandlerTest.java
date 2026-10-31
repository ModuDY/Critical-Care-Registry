package com.ccr.core;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 检验字典通道：无前置、按批次对账。 */
class DimLabItemHandlerTest {

    @Test
    @DisplayName("LIS 白名单无前置任务，并按批次提供源到维度对账")
    void exposesDictionaryReconciliation() throws Exception {
        DimLabItemLoader loader = mock(DimLabItemLoader.class);
        when(loader.load()).thenReturn(new DimItemDictionaryLoader.Result(2, 1, 1));
        when(loader.sourceModule()).thenReturn("lab");
        DimLabItemHandler handler = new DimLabItemHandler(loader);
        EtlTask task = new EtlTask(1L, "etl_dim_lab_items", "20261101",
                EtlTaskStatus.RUNNING, "worker", null, 1, null);

        assertTrue(handler.requiredPredecessors().isEmpty());
        assertNull(handler.reconcile(task));
        handler.execute(task);

        Reconciliation rec = handler.reconcile(task);
        assertNotNull(rec);
        assertTrue(rec.balanced());
        assertEquals(2, rec.sourceValidCount());
        assertEquals(2, rec.loadedCount());
        verify(loader).load();
    }
}

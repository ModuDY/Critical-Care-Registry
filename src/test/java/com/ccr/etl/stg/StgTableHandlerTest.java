package com.ccr.etl.stg;

import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * STG 通道的注册与对账语义（任务 T2.5）。
 * <p>
 * 这组用例守的是<b>调度器与 handler 之间的契约</b>，
 * 不是抽取算法本身（那在 StgMappingTest 与真机探针里）。
 * 契约错了两者都"看起来在正常工作"，只是数据静默不对。
 */
class StgTableHandlerTest {

    private static EtlTask task(String code, String batch) {
        return new EtlTask(1L, code, batch, EtlTaskStatus.RUNNING, "w1", null, 1, null);
    }

    /**
     * 可注入固定对账结果的假抽取器。
     * <p>
     * 不连数据库：这里要验的是「结果怎样传给调度器」，不是 SQL 是否正确。
     */
    private static StgExtractor fakeExtractor(Reconciliation result) {
        return new StgExtractor(() -> null, "zing_ccr_db_prod", "zing_icu_db_prod", true) {
            @Override
            public Reconciliation extract(EtlTask task, StgMapping mapping) {
                return result;
            }
        };
    }

    @Test
    @DisplayName("taskCode 必须与表名对应，便于从任务表反查是哪张 STG 表")
    void taskCodeMatchesTableName() {
        for (StgMapping m : StgMappings.all()) {
            StgTableHandler h = StgTableHandler.forTable(m, fakeExtractor(null));
            assertEquals("etl_" + m.stgTable(), h.taskCode());
        }
    }

    @Test
    @DisplayName("十个通道的 taskCode 必须互不相同——重复会让调度器启动即抛错")
    void taskCodesAreUnique() {
        List<StgMapping> all = StgMappings.all();
        long distinct = all.stream()
                .map(m -> "etl_" + m.stgTable())
                .distinct().count();
        assertEquals(all.size(), distinct,
                "存在重复 taskCode。调度器构造时会抛 IllegalStateException，"
                        + "因为同名通道会互相覆盖、其中一个永远不执行");
    }

    @Test
    @DisplayName("未执行过抽取时 reconcile 返回 null，不能返回 balanced=true 的假结果")
    void reconcileIsNullBeforeExecute() {
        StgTableHandler h = StgTableHandler.forTable(
                StgMappings.patientInfo(), fakeExtractor(null));

        assertNull(h.reconcile(task("etl_stg_patient_info", "20261031")),
                "返回 null 表示「本通道未提供对账」；若返回一个 balanced 的假结果，"
                        + "没跑过的批次会在任务表上显示为对账通过，差额永远不会有人去追");
    }

    @Test
    @DisplayName("execute 之后 reconcile 返回同一批次的真实结果")
    void reconcileReturnsResultAfterExecute() throws Exception {
        Reconciliation rec = new Reconciliation(
                "etl_stg_patient_info", "20261031", 100, 98, 2, 0, List.of());
        StgTableHandler h = StgTableHandler.forTable(
                StgMappings.patientInfo(), fakeExtractor(rec));

        h.execute(task("etl_stg_patient_info", "20261031"));

        Reconciliation got = h.reconcile(task("etl_stg_patient_info", "20261031"));
        assertNotNull(got);
        assertTrue(got.balanced(), "98 入仓 + 2 过滤 = 100 源有效，应通过");
        assertEquals(100, got.sourceValidCount());
    }

    @Test
    @DisplayName("不同批次的对账结果不能互相覆盖——否则重跑旧批次会读到新批次的结论")
    void resultsAreKeyedByBatch() throws Exception {
        Reconciliation day1 = new Reconciliation(
                "etl_stg_patient_info", "20261030", 10, 10, 0, 0, List.of());
        StgTableHandler h = StgTableHandler.forTable(
                StgMappings.patientInfo(), fakeExtractor(day1));

        h.execute(task("etl_stg_patient_info", "20261030"));

        // 换一个批次，此时缓存里没有它
        assertNull(h.reconcile(task("etl_stg_patient_info", "20261031")),
                "缓存键必须含 loadBatch。只按 taskCode 缓存的话，"
                        + "查一个没跑过的批次会拿到另一批的结论");
        assertNotNull(h.reconcile(task("etl_stg_patient_info", "20261030")),
                "原批次的结果应仍然在");
    }

    @Test
    @DisplayName("对账未通过时 execute 不抛异常——失败要由调度器记进 last_error")
    void unbalancedDoesNotThrow() {
        Reconciliation bad = new Reconciliation(
                "etl_stg_patient_info", "20261031", 100, 90, 0, 0, List.of());
        StgTableHandler h = StgTableHandler.forTable(
                StgMappings.patientInfo(), fakeExtractor(bad));

        assertDoesNotThrow(() -> h.execute(task("etl_stg_patient_info", "20261031")),
                "对账未通过若抛异常，调度器只会记下一句 SQLException，"
                        + "而真正的差额说明（多少行去向不明）就丢了");

        Reconciliation got = h.reconcile(task("etl_stg_patient_info", "20261031"));
        assertFalse(got.balanced(), "10 行既未入仓也无过滤原因，必须判为未通过");
        assertTrue(got.describeImbalance().contains("去向不明"));
    }

    @Test
    @DisplayName("stgTable() 暴露表名，供日志与排障对齐 DDL")
    void exposesTableName() {
        StgTableHandler h = StgTableHandler.forTable(
                StgMappings.observe(), fakeExtractor(null));
        assertEquals("stg_observe_module_item_record", h.stgTable());
    }
}

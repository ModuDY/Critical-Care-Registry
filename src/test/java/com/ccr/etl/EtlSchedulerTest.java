package com.ccr.etl;

import com.ccr.config.DeploymentProperties;
import com.ccr.config.EtlProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 调度器单轮逻辑。
 * <p>
 * 全部直接调用 {@link EtlScheduler#runOnce(Instant)}，不起线程、不 sleep：
 * 靠等待时间推进的测试既慢又不稳定。
 */
class EtlSchedulerTest {

    private static final ZoneId UTC = ZoneId.of("UTC");
    /** 默认窗口 01:00–06:00 之内 */
    private static final Instant IN_WINDOW = Instant.parse("2026-10-30T02:00:00Z");
    /** 窗口之外 */
    private static final Instant OUT_WINDOW = Instant.parse("2026-10-30T12:00:00Z");

    private final InMemoryEtlTaskStore store = new InMemoryEtlTaskStore();

    private EtlScheduler scheduler(EtlProperties etl, DeploymentProperties deploy, EtlTaskHandler... hs) {
        EtlScheduler s = new EtlScheduler(etl, deploy, store, List.of(hs));
        s.setZone(UTC);
        return s;
    }

    @Test
    @DisplayName("窗口外不做事——夜间窗口是硬约束，不是建议")
    void skipsOutsideWindow() {
        EtlProperties etl = new EtlProperties();
        EtlScheduler s = scheduler(etl, new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        EtlScheduler.RunResult r = s.runOnce(OUT_WINDOW);

        assertTrue(r.skipped());
        assertTrue(r.skipReason().contains("窗口"), r.skipReason());
        assertEquals(0, store.rowCount(), "窗口外不该登记任务");
    }

    @Test
    @DisplayName("跳过库检查的开发模式不调度，否则会去连一个不存在的库")
    void skipsWhenDbChecksDisabled() {
        DeploymentProperties deploy = new DeploymentProperties();
        deploy.setSkipDbChecks(true);

        EtlScheduler s = scheduler(new EtlProperties(), deploy,
                handler("stg_observation", () -> { }));

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertTrue(r.skipped());
        assertEquals("skip-db-checks", r.skipReason());
        assertEquals(0, store.rowCount());
    }

    @Test
    @DisplayName("没有注册任何通道时不产生任务，也不报错")
    void noHandlersMeansNoWork() {
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties());

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertFalse(r.skipped());
        assertEquals(0, r.enqueued());
        assertEquals(0, r.claimed());
        assertEquals(0, store.rowCount());
    }

    @Test
    @DisplayName("窗口内登记并执行，批次号按当天日期生成")
    void enqueuesAndRuns() {
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.enqueued());
        assertEquals(1, r.claimed());
        assertEquals(1, r.succeeded());
        assertEquals(0, r.failed());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_observation"));
        assertEquals("20261030", store.batchOf("stg_observation"));
    }

    @Test
    @DisplayName("已成功的任务不会被第二轮再次执行")
    void doesNotExecuteTwice() {
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        s.runOnce(IN_WINDOW);
        EtlScheduler.RunResult second = s.runOnce(IN_WINDOW.plusSeconds(60));

        assertEquals(0, second.enqueued(), "同批次重复登记应被唯一键挡掉");
        assertEquals(0, second.claimed(), "已成功的任务不该再次被领取");
        assertEquals(1, store.claimCount, "执行次数必须仍为 1");
    }

    @Test
    @DisplayName("处理器抛异常时任务置 failed 并留下原因，调度本身不中断")
    void marksFailedWhenHandlerThrows() {
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_lab", () -> {
                    throw new IllegalStateException("源表不存在");
                }));

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.failed());
        assertEquals(0, r.succeeded());
        assertEquals(EtlTaskStatus.FAILED, store.statusOf("stg_lab"));
        assertTrue(store.lastErrorOf("stg_lab").contains("源表不存在"),
                "失败原因要落到 last_error，否则事后无法判断是哪类错误");
    }

    @Test
    @DisplayName("对账有未解释差异时不得标记成功——否则少掉的行再也没人追")
    void rejectsBatchWhenReconciliationHasUnexplainedRows() {
        // 数据已写进事实表，但对不上账。这是最危险的一类：任务表显示绿色，
        // 而事实表少了几行，下游统计分母偏小且事后无法还原。
        EtlTaskHandler h = handlerWithReconcile("stg_observation",
                // 源有效 100，入仓 90，过滤 6 —— 还差 4 行没有解释
                new Reconciliation("stg_observation", "20261030", 100, 90, 6, 0, List.of()));

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(), h);
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.failed(), "对账未通过应计为失败");
        assertEquals(0, r.succeeded());
        assertEquals(EtlTaskStatus.FAILED, store.statusOf("stg_observation"));
        assertTrue(store.lastErrorOf("stg_observation").contains("去向不明"),
                "未解释差额的原因要落到 last_error：" + store.lastErrorOf("stg_observation"));
    }

    @Test
    @DisplayName("对账平衡时正常标记成功")
    void succeedsWhenReconciliationBalances() {
        EtlTaskHandler h = handlerWithReconcile("stg_observation",
                new Reconciliation("stg_observation", "20261030", 100, 90, 10, 0, List.of()));

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(), h);
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.succeeded());
        assertEquals(0, r.failed());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_observation"));
    }

    @Test
    @DisplayName("通道未提供对账（返回 null）时沿用原有成功判定，不误判为失败")
    void nullReconciliationDoesNotFailTask() {
        // 现在还没有任何真实通道落地，reconcile 默认返回 null。
        // 若把 null 当作"对账失败"，所有占位通道都会失败，调度器日志全是假告警，
        // 真正的对账问题反而被淹没。缺对账是"待补齐"，不是"不平衡"。
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.succeeded());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_observation"));
    }

    @Test
    @DisplayName("队列里有任务但没有对应处理器时置 failed，而不是留在 running 等租约")
    void failsTaskWithoutHandler() {
        store.enqueue("ghost_channel", "20261030", IN_WINDOW, IN_WINDOW, IN_WINDOW);

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties());

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.failed());
        assertEquals(EtlTaskStatus.FAILED, store.statusOf("ghost_channel"));
        assertTrue(store.lastErrorOf("ghost_channel").contains("未注册"),
                store.lastErrorOf("ghost_channel"));
    }

    @Test
    @DisplayName("跨零点窗口 23:00–02:00 内应正常执行")
    void honorsCrossMidnightWindow() {
        EtlProperties etl = new EtlProperties();
        etl.getWindow().setStart("23:00");
        etl.getWindow().setEnd("02:00");

        EtlScheduler s = scheduler(etl, new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        // UTC 01:30 —— 跨零点窗口的后半段
        EtlScheduler.RunResult r = s.runOnce(Instant.parse("2026-10-30T01:30:00Z"));

        assertFalse(r.skipped(), "跨零点窗口的后半段应视为窗口内");
        assertEquals(1, r.succeeded());
    }

    @Test
    @DisplayName("租约过期的任务被回收后重新执行——进程被 kill 的恢复路径")
    void reclaimsExpiredLeaseAndReruns() {
        EtlProperties etl = new EtlProperties();
        etl.setLeaseSeconds(60);
        EtlScheduler s = scheduler(etl, new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        // 模拟：某进程抢到任务后被 kill，租约已过期
        store.enqueue("stg_observation", "20261030", IN_WINDOW, IN_WINDOW, IN_WINDOW);
        store.claim("dead-worker", Duration.ofSeconds(60), IN_WINDOW);

        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW.plusSeconds(3600));

        assertEquals(1, r.reclaimed(), "过期租约必须被回收");
        assertEquals(1, r.succeeded(), "回收后应重新执行并成功");
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_observation"));
    }

    @Test
    @DisplayName("通道标识重复时构造即失败——否则其中一个通道永远不执行且无报错")
    void rejectsDuplicateTaskCode() {
        EtlProperties etl = new EtlProperties();

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> scheduler(etl, new DeploymentProperties(),
                        handler("stg_lab", () -> { }),
                        handler("stg_lab", () -> { })));

        assertTrue(ex.getMessage().contains("stg_lab"), ex.getMessage());
    }

    // ---------- 辅助 ----------

    private interface Body {
        void run() throws Exception;
    }

    private EtlTaskHandler handler(String code, Body body) {
        return new EtlTaskHandler() {
            @Override
            public String taskCode() {
                return code;
            }

            @Override
            public void execute(EtlTask task) throws Exception {
                body.run();
            }
        };
    }

    /** 带对账结果的通道：用来验证 §6.1 的对账门禁是否真的生效 */
    private EtlTaskHandler handlerWithReconcile(String code, Reconciliation rec) {
        return new EtlTaskHandler() {
            @Override
            public String taskCode() {
                return code;
            }

            @Override
            public void execute(EtlTask task) {
                // 执行本身成功，问题只出在对账
            }

            @Override
            public Reconciliation reconcile(EtlTask task) {
                return rec;
            }
        };
    }
}

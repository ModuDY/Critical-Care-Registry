package com.ccr.etl;

import com.ccr.config.DeploymentProperties;
import com.ccr.config.EtlProperties;
import com.ccr.etl.control.EtlControlService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
    void globalPauseBlocksScheduledAndManualRounds() {
        EtlScheduler scheduler = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> fail("全局暂停期间不应执行")));
        EtlControlService control = mock(EtlControlService.class);
        when(control.pausedCodes()).thenReturn(Set.of(EtlControlService.GLOBAL_CODE));
        scheduler.setControl(control);

        assertTrue(scheduler.runOnce(IN_WINDOW).skipped());
        assertTrue(scheduler.runNow(OUT_WINDOW).skipped());
        assertEquals(0, store.rowCount());
    }

    @Test
    void pauseBetweenClaimsLetsInFlightTaskFinishAndResumeClaimsNextTask() {
        AtomicBoolean paused = new AtomicBoolean();
        EtlControlService control = mock(EtlControlService.class);
        when(control.pausedCodes()).thenAnswer(call -> paused.get() ? Set.of(EtlControlService.GLOBAL_CODE) : Set.of());
        EtlScheduler scheduler = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_first", () -> paused.set(true)), handler("stg_next", () -> { }));
        scheduler.setControl(control);

        assertEquals(1, scheduler.runOnce(IN_WINDOW).succeeded());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_first"));
        assertEquals(EtlTaskStatus.READY, store.statusOf("stg_next"));

        paused.set(false);
        assertEquals(1, scheduler.runOnce(IN_WINDOW).succeeded());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_next"));
    }

    @Test
    @DisplayName("手动执行绕过时间窗口——否则白天永远无法验证 ETL")
    void runNowBypassesWindow() {
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> { }));

        // 先确认窗口外 runOnce 确实什么都不做（这是既有硬约束，不能被本改动破坏）
        EtlScheduler.RunResult normal = s.runOnce(OUT_WINDOW);
        assertTrue(normal.skipped());

        // 手动执行同一时刻必须能跑。否则「立即执行」按钮点下去毫无反应
        EtlScheduler.RunResult manual = s.runNow(OUT_WINDOW);

        assertFalse(manual.skipped(), "手动执行不该被窗口拦住");
        assertEquals(1, manual.enqueued());
        assertEquals(1, manual.claimed());
        assertEquals(1, manual.succeeded());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_observation"));
    }

    @Test
    @DisplayName("手动执行仍受 skip-db-checks 约束——开发模式不该去连库")
    void runNowHonoursSkipDbChecks() {
        DeploymentProperties deploy = new DeploymentProperties();
        deploy.setSkipDbChecks(true);
        EtlScheduler s = scheduler(new EtlProperties(), deploy,
                handler("stg_observation", () -> { }));

        EtlScheduler.RunResult r = s.runNow(IN_WINDOW);

        assertTrue(r.skipped());
        assertEquals("skip-db-checks", r.skipReason());
        assertEquals(0, store.rowCount());
    }

    @Test
    @DisplayName("手动执行前置闸门照常生效——绕窗口不等于绕依赖")
    void runNowStillEnforcesPredecessors() {
        // 这是本改动最容易出错的地方：如果为了「立即执行」把闸门一起绕掉，
        // 下游会拿残缺数据算出「对账平衡」（源少了目标也少了），
        // 差额仍为 0，错误不留任何痕迹，只让样本量悄悄变小。
        // 前置通道必须注册 —— 构造函数会做拓扑排序，依赖未注册的通道直接抛错。
        // 让它执行时抛异常，模拟「前置跑失败了」，再看下游是否被拦住。
        EtlTaskHandler badStg = new EtlTaskHandler() {
            @Override public String taskCode() { return "stg_broken"; }
            @Override public void execute(EtlTask t) {
                throw new IllegalStateException("源表不存在");
            }
        };
        EtlTaskHandler core = new EtlTaskHandler() {
            @Override public String taskCode() { return "etl_core_dims"; }
            @Override public void execute(EtlTask t) { executed++; }
            @Override public java.util.Set<String> requiredPredecessors() {
                return java.util.Set.of("stg_broken");
            }
        };

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(), core, badStg);
        EtlScheduler.RunResult r = s.runNow(OUT_WINDOW);

        // 2 条：前置通道自己执行失败（1）+ 下游因前置未成功被闸门拦下（1）。
        // 下游被拦不是「额外的问题」，它正是闸门在起作用。
        assertEquals(2, r.failed(), "前置失败 1 条 + 下游被拦 1 条");
        assertEquals(0, r.succeeded());
        assertEquals(0, executed, "前置未成功时下游绝不能被执行");
        assertEquals(EtlTaskStatus.FAILED, store.statusOf("etl_core_dims"),
                "下游应因前置未成功而置为 failed，而不是留 ready 等到下一轮又重复失败");
        assertTrue(store.lastErrorOf("etl_core_dims").contains("前置通道未成功"),
                store.lastErrorOf("etl_core_dims"));
    }

    @Test
    void dependencyErrorIdentifiesOnlyUnsuccessfulPrerequisitesInSameBatch() {
        EtlTaskHandler good = handler("stg_good", () -> { });
        EtlTaskHandler broken = handler("stg_broken", () -> {
            throw new IllegalStateException("源表不存在");
        });
        EtlTaskHandler missing = handler("stg_disabled", () -> fail("停用的通道不应执行"));
        EtlTaskHandler core = handlerDependingOn("etl_core_dims", () -> fail("下游不能在前置未就绪时执行"),
                "stg_good", "stg_broken", "stg_disabled");
        EtlScheduler scheduler = scheduler(new EtlProperties(), new DeploymentProperties(), good, broken, missing, core);
        EtlControlService control = mock(EtlControlService.class);
        when(control.disabledCodes()).thenReturn(Set.of("stg_disabled"));
        scheduler.setControl(control);

        scheduler.runOnce(IN_WINDOW);

        String error = store.lastErrorOf("etl_core_dims");
        assertTrue(error.contains("20261030"), error);
        assertTrue(error.contains("stg_broken（失败）"), error);
        assertTrue(error.contains("stg_disabled（无同批次任务）"), error);
        assertFalse(error.contains("stg_good"), error);
        assertEquals(EtlTaskStatus.FAILED, store.statusOf("etl_core_dims"));
    }

    /** 记录 execute 是否真被调用，用来断言「闸门拦住时没有写入动作」 */
    private int executed = 0;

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

    @Test
    @DisplayName("前置通道未成功时下游不执行——否则会拿不完整数据算出「对账平衡」")
    void downstreamNotExecutedWhenPredecessorFailed() {
        boolean[] downstreamRan = {false};

        EtlTaskHandler upstream = handler("stg_patient_info", () -> {
            throw new IllegalStateException("源表打不开");
        });
        EtlTaskHandler downstream = handlerDependingOn("etl_core_dims",
                () -> downstreamRan[0] = true, "stg_patient_info");

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                upstream, downstream);
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertFalse(downstreamRan[0],
                "上游失败后下游仍执行，会用残缺数据建出「看起来正常」的维表，"
                        + "而这份维表会被后续事实层引用，错得更隐蔽");
        assertEquals(EtlTaskStatus.FAILED, store.statusOf("etl_core_dims"),
                "闸门拦住的任务要落 failed 并写明原因，不能留 running 等租约");
        assertTrue(store.lastErrorOf("etl_core_dims").contains("前置"),
                store.lastErrorOf("etl_core_dims"));
    }

    @Test
    @DisplayName("前置通道全部成功后下游才执行")
    void downstreamRunsAfterPredecessorsSucceed() {
        boolean[] downstreamRan = {false};

        EtlTaskHandler a = handler("stg_a", () -> { });
        EtlTaskHandler b = handler("stg_b", () -> { });
        EtlTaskHandler downstream = handlerDependingOn("etl_core_dims",
                () -> downstreamRan[0] = true, "stg_a", "stg_b");

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                downstream, a, b);
        // 传入顺序故意把 downstream 放最前：调度器应自行排序
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertTrue(downstreamRan[0], "前置都成功后下游必须执行");
        assertEquals(3, r.succeeded());
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("etl_core_dims"));
    }

    @Test
    @DisplayName("前置通道尚未执行（仍在队列 ready）时下游也不执行——「没跑」不等于「跑成功」")
    void downstreamWaitsWhenPredecessorStillPending() {
        boolean[] downstreamRan = {false};

        // 上游已注册、任务也已登记，但把它的执行体做成「什么都不做的空跑」不够——
        // 这里要让上游在本轮里没机会跑完：直接在登记后把它抢走（模拟另一个 worker 正持有），
        // 于是本轮结束时它仍是 running，下游必须判前置不满足。
        EtlTaskHandler upstream = handler("stg_slow", () -> { });
        EtlTaskHandler downstream = handlerDependingOn("etl_core_dims",
                () -> downstreamRan[0] = true, "stg_slow");

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                upstream, downstream);

        // 先登记并抢走上游，制造「上游在跑、还没成功」的状态
        store.enqueue("stg_slow", "20261030", IN_WINDOW, IN_WINDOW, IN_WINDOW);
        store.claim("other-worker", Duration.ofSeconds(3600), IN_WINDOW);

        s.runOnce(IN_WINDOW);

        assertFalse(downstreamRan[0],
                "上游还在 running（另一个 worker 持有）时，下游不能当成前置已满足。"
                        + "只看「有没有 failed」会漏掉这种状态，而它和「还没开始」一样不可信");
    }

    // ---------- 辅助 ----------

    @Test
    @DisplayName("早于当前批的 ready 任务被置 skipped，且原因写明——旧批不再被悄悄执行")
    void staleBatchIsSkippedNotRun() {
        // 【真实现场】2026-11-06 开工前队列里积着 19 个 ready，全部是 11-05 的批号。
        // 「只领最新批」只保证当天优先；当天批次跑完后，MAX(load_batch)
        // 会回落到旧批，于是旧批在次日被补齐执行，写入旧批号数据。
        // 注意批号要与 IN_WINDOW（2026-10-30）比较：这里取 20261029 确保它严格更旧，
        // 否则用例本身就证明不了「旧批被跳」这件事。
        store.enqueue("old_channel", "20261029", IN_WINDOW, IN_WINDOW, IN_WINDOW);

        // 「旧批没被执行」不能靠 handler 是否被调用来判断：
        // 同一个 taskCode 在当前批也会被登记并正常执行。
        // 只能看那条旧任务自己的状态——它必须是 skipped，而不是 success/failed/running。
        boolean[] ran = {false};
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> ran[0] = true));
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(1, r.skippedStale(), "11-05 的 ready 任务应被跳过 1 条");
        assertEquals(1, r.claimed(), "本轮只该领取当前批那 1 条");
        assertTrue(ran[0], "当前批的通道应当正常执行（跳旧批不能误伤当天）");
        assertEquals(EtlTaskStatus.SKIPPED, store.statusOf("old_channel"),
                "跳过必须是独立状态 skipped，不能留 ready（留着下次还会被领），"
                        + "也不能记 failed（失败会被前置闸门当告警每天重报）");
        assertTrue(store.lastErrorOf("old_channel").contains("早于当前批"),
                "必须写明为什么没跑，否则运维只能翻日志猜：" + store.lastErrorOf("old_channel"));
    }

    @Test
    @DisplayName("当前批不会被跳过——跳旧批不能误伤当天任务")
    void currentBatchIsNotSkipped() {
        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> { }));
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(0, r.skippedStale(), "当天批次是 20261030，不该有任何任务被跳过");
        assertEquals(EtlTaskStatus.SUCCESS, store.statusOf("stg_observation"),
                "当天通道必须正常执行完成");
    }

    /**
     * 【2026-12-09 现场事故的直接回归】旧批被跳过时，STG 与下游必须拿到<b>不同</b>的原因。
     *
     * <p>事故现场：12-08 批 32 个任务，8 成功、24 skipped。其中 5 条是 STG 通道
     * （跳过安全：水位线不前进，下次重捞），19 条是下游通道
     * （跳过<b>危险</b>：那 4,197 行患者 STG 数据永久搁浅，dim_patient 只剩 8 行）。
     *
     * <p>但库里 24 条 last_error 写的是同一句话
     * 「批号早于当前批 20261209，按「只领当前批」策略不执行」——
     * 于是 19 条真问题与 5 条正常现象看起来毫无区别，没有任何人警觉。
     *
     * <p>本用例锁定的就是这个区分：若有人把两类原因改回同一句（或替身忘了 CASE 分支），
     * 断言立刻失败。判据必须能<b>在修复被回退时失败</b>，否则等于没测。
     */
    @Test
    @DisplayName("旧批跳过时 STG 与下游必须拿到不同原因——否则危险的那一半被藏起来")
    void skippedReasonMustDistinguishStgFromDownstream() {
        // 同一旧批次下各放一个 STG 通道与一个下游通道
        store.enqueue("etl_stg_observe_module_item_record", "20261029",
                IN_WINDOW, IN_WINDOW, IN_WINDOW);
        store.enqueue("etl_core_dims", "20261029", IN_WINDOW, IN_WINDOW, IN_WINDOW);

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties());
        s.runOnce(IN_WINDOW);

        String stgReason = store.lastErrorOf("etl_stg_observe_module_item_record");
        String downReason = store.lastErrorOf("etl_core_dims");

        assertEquals(EtlTaskStatus.SKIPPED, store.statusOf("etl_stg_observe_module_item_record"),
                "STG 通道的旧批任务应被跳过：" + stgReason);
        assertEquals(EtlTaskStatus.SKIPPED, store.statusOf("etl_core_dims"),
                "下游通道的旧批任务应被跳过：" + downReason);

        assertTrue(stgReason.contains("【安全】"),
                "STG 跳过必须标为安全：水位线不前进、下次抽取会重捞，数据不会丢。"
                        + "不标出来，运维会把安全的跳过也当事故排查，"
                        + "久而久之对告警脱敏，真出问题时也不看了：" + stgReason);
        assertTrue(downReason.contains("【搁浅风险】"),
                "下游跳过必须标出搁浅风险：下游只读本批（load_batch = ?）且历史批次不清理，"
                        + "这批 STG 行不会再有任务消费。现场就是因此丢了 4,197 个患者，"
                        + "而两侧对账全部通过、零告警：" + downReason);

        assertNotEquals(stgReason, downReason,
                "两类跳过绝不能共用一句话 —— 这正是 2026-12-09 事故里 24 条 skipped "
                        + "看起来全都一样、没人警觉的原因");
    }

    @Test
    @DisplayName("手工全量批字典序更大，属于人工显式发起，绝不能被「跳旧批」误跳")
    void manualFullBatchNotSkipped() {
        // full-*/prod-*/lis-verify-* 字典序排在纯数字批号之后（更大），
        // 判据用 load_batch < 当前批 才安全。若写成「非当前批一律跳」，
        // 这些人工发起的批次会被静默取消。
        store.enqueue("manual_channel", "full-20261029", IN_WINDOW, IN_WINDOW, IN_WINDOW);

        EtlScheduler s = scheduler(new EtlProperties(), new DeploymentProperties(),
                handler("stg_observation", () -> { }));
        EtlScheduler.RunResult r = s.runOnce(IN_WINDOW);

        assertEquals(0, r.skippedStale(), "full- 批号比当前批字典序大，不该被跳过");
    }

    private interface Body {
        void run() throws Exception;
    }

    /** 带前置依赖的通道 */
    private EtlTaskHandler handlerDependingOn(String code, Body body, String... predecessors) {
        return new EtlTaskHandler() {
            @Override
            public String taskCode() {
                return code;
            }

            @Override
            public void execute(EtlTask task) throws Exception {
                body.run();
            }

            @Override
            public java.util.Set<String> requiredPredecessors() {
                return java.util.Set.of(predecessors);
            }
        };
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

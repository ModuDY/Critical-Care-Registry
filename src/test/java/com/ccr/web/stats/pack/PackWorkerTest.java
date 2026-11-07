package com.ccr.web.stats.pack;

import com.ccr.config.DeploymentProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出包线程池的生命周期（T7.2a）。
 *
 * <p><b>这组用例守的是「界面显示生成中而实际没在跑」的第三道防线：</b>
 * {@code workerAlive = PackWorker.isRunning()}。它必须满足两条看似对立的性质：
 * <ul>
 *   <li>开机后为 true——否则页面永远提示「生成服务未启动」，功能整个不可用；</li>
 *   <li>{@code @PreDestroy} 之后立刻为 false——否则线程池被关掉以后，
 *       页面还会显示「生成中」，而实际上没有任何线程会推进那些任务。</li>
 * </ul>
 *
 * <p><b>为什么不 sleep 等线程跑完：</b>靠等待的测试既慢又不稳。这里用
 * {@code CountDownLatch} 让被测代码自己通知「我跑到了这一步」。
 */
class PackWorkerTest {

    @Test
    @DisplayName("无库模式（skip-db-checks）不起线程池，也不声称自己在跑")
    void skipDbChecksDoesNotStart() {
        FakePackDb db = new FakePackDb();
        DeploymentProperties deploy = new DeploymentProperties();
        deploy.setSkipDbChecks(true);

        PackWorker worker = new PackWorker(new PackTaskStore(db.registry(), props()), deploy);
        worker.start();

        assertAll(
                () -> assertFalse(worker.isRunning(),
                        "无库模式下必须说「没在跑」：否则用户会以为任务在等一个真实执行体"),
                () -> assertEquals(0, db.executed.size(),
                        "无库模式不得触库（连 recoverZombies 也不该跑）"));
        worker.stop();
    }

    @Test
    @DisplayName("启动即起线程池并回收僵尸；停止后 isRunning() 立即为 false")
    void startThenStop() {
        FakePackDb db = new FakePackDb();
        long building = db.seed("building", null, "alice");

        PackWorker worker = new PackWorker(new PackTaskStore(db.registry(), props()),
                new DeploymentProperties());
        worker.start();

        assertAll(
                () -> assertTrue(worker.isRunning(), "@PreDestroy 之前必须是运行态"),
                () -> assertEquals(1, worker.lastRecovered(), "启动时必须回收上次残留的死行"),
                () -> assertEquals("failed", db.row(building).str("run_status"),
                        "回收必须真的落库：留在库里就是「永远生成中」"));

        worker.stop();

        assertFalse(worker.isRunning(),
                "stop 之后必须立刻为 false：否则页面在服务已停时仍显示「生成中」");
    }

    @Test
    @DisplayName("重复 start 不会起第二个线程池——否则同一个任务可能被两边各推一次")
    void startIsIdempotent() {
        FakePackDb db = new FakePackDb();
        PackWorker worker = new PackWorker(new PackTaskStore(db.registry(), props()),
                new DeploymentProperties());

        worker.start();
        int recoveredAfterFirst = db.executed.size();
        worker.start();

        // 第二次 start 只应看到「已启动」并直接返回：再跑一次 recoverZombies
        // 会重新查一遍库，且若中途有任务恰好被推进，它会被误判成死行
        assertEquals(recoveredAfterFirst, db.executed.size(),
                "第二次 start 必须直接返回，不得重复清理");
        worker.stop();
    }

    @Test
    @DisplayName("线程名固定 ccr-pack，且是 daemon——转储里能分辨、停机不被拖住")
    void workerThreadIsNamedAndDaemon() throws Exception {
        FakePackDb db = new FakePackDb();
        PackWorker worker = new PackWorker(new PackTaskStore(db.registry(), props()),
                new DeploymentProperties());
        worker.start();

        CountDownLatch done = new CountDownLatch(1);
        String[] threadName = {null};
        boolean[] daemon = {false};

        assertTrue(worker.submit(1L, id -> {
            Thread t = Thread.currentThread();
            threadName[0] = t.getName();
            daemon[0] = t.isDaemon();
            done.countDown();
        }), "提交应被受理");

        assertTrue(done.await(5, TimeUnit.SECONDS), "执行体应在池线程里被调用");
        assertAll(
                () -> assertEquals("ccr-pack", threadName[0],
                        "线程名必须固定：运维在线程转储里靠它分辨「出包在吃 CPU」还是「ETL 在吃」"),
                () -> assertTrue(daemon[0],
                        "必须是 daemon：否则一个卡住的出包会拖住 JVM 退出"));
        worker.stop();
    }

    @Test
    @DisplayName("同一时刻只跑一个任务：第二个必须排队，不能并行")
    void tasksAreSerialised() throws Exception {
        // 一次出包会读 10,672 项字典、算 5 万行表 1、渲染 12 张图。两个并行会让
        // 内存峰值与科研库连接数同时翻倍，而这类库通常只有个位数连接。
        // 「排队」是正确行为，而把它做成并发是一种看起来更快、实际会拖垮全站的做法。
        FakePackDb db = new FakePackDb();
        PackWorker worker = new PackWorker(new PackTaskStore(db.registry(), props()),
                new DeploymentProperties());
        worker.start();

        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch bothStarted = new CountDownLatch(1);

        PackWorker.Body body = id -> {
            peak.set(Math.max(peak.get(), concurrent.incrementAndGet()));
            try {
                if (id == 1L) {
                    bothStarted.countDown();
                    // 第一个任务不放行，第二个若并行就会同时进入临界区
                    release.await(3, TimeUnit.SECONDS);
                }
            } finally {
                concurrent.decrementAndGet();
            }
        };

        assertTrue(worker.submit(1L, body), "第一个任务应被受理");
        assertTrue(worker.submit(2L, body), "第二个任务应被受理（排队）");
        bothStarted.await(3, TimeUnit.SECONDS);
        release.countDown();

        // 给第二个任务一点时间被调度（这里必须等，等的是「线程池把队列排空」，
        // 而不是「时间过去了一会儿」——故用 5 秒上限而不是固定 sleep）
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (peak.get() < 1 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        worker.stop();

        assertEquals(1, peak.get(), "同时进入执行体的任务数必须恒为 1（单线程池）");
    }

    @Test
    @DisplayName("执行体抛业务拒绝时落 failed 并带原因，线程继续可用")
    void businessRefusalMarksFailed() throws Exception {
        FakePackDb db = new FakePackDb();
        PackTaskStore store = new PackTaskStore(db.registry(), props());
        PackWorker worker = new PackWorker(store, new DeploymentProperties());
        // 先启动再置行：启动时 recoverZombies 会把活动态行一律标 failed，
        // 先置行会让本用例的 queued 行被自己的启动清理吃掉
        worker.start();
        long id = db.seed("queued", null, "alice");
        assertTrue(store.claim(id), "领取应成功（queued → checking）");
        assertTrue(worker.submit(id, tid -> {
            throw new PackRefused("本次只能生成 19 / 24 个文件",
                    java.util.List.of("figures/los.png 缺失"),
                    java.util.List.of("figures/los.png"));
        }));
        awaitStatus(db, id, "failed");

        String why = db.row(id).str("last_error");
        assertAll(
                () -> assertTrue(why.contains("19 / 24"), "拒绝理由要原样保留：" + why),
                () -> assertTrue(why.contains("figures/los.png"),
                        "必须列出缺哪几个具体路径，否则用户只能猜：" + why),
                () -> assertTrue(worker.isRunning(), "一次业务拒绝不该让线程池停掉"));
        worker.stop();
    }

    @Test
    @DisplayName("执行体抛受检异常时也落 failed——不让任务停在 building")
    void checkedExceptionMarksFailed() throws Exception {
        FakePackDb db = new FakePackDb();
        PackTaskStore store = new PackTaskStore(db.registry(), props());
        PackWorker worker = new PackWorker(store, new DeploymentProperties());
        worker.start();
        long id = db.seed("building", null, "alice");

        assertTrue(worker.submit(id, tid -> {
            throw new java.io.IOException("磁盘写满");
        }));
        awaitStatus(db, id, "failed");

        assertAll(
                () -> assertTrue(db.row(id).str("last_error").contains("磁盘写满")),
                () -> assertTrue(worker.isRunning()));
        worker.stop();
    }

    @Test
    @DisplayName("线程池停止后 submit 返回 false，而不是静默受理")
    void submitAfterStopReturnsFalse() {
        FakePackDb db = new FakePackDb();
        PackWorker worker = new PackWorker(new PackTaskStore(db.registry(), props()),
                new DeploymentProperties());
        worker.start();
        worker.stop();

        // 静默受理会让用户拿到 202 和一个永远 queued 的任务——
        // 而 202 的语义是「已受理」。返回 false 才能让调用方回 503。
        assertFalse(worker.submit(1L, id -> { }),
                "停止后不得声称已受理");
    }

    @Test
    @DisplayName("空执行体直接拒绝——它会让任务永远停在 queued")
    void nullBodyIsRejected() {
        PackWorker worker = new PackWorker(
                new PackTaskStore(new FakePackDb().registry(), props()),
                new DeploymentProperties());
        worker.start();
        assertThrows(IllegalArgumentException.class, () -> worker.submit(1L, null));
        worker.stop();
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * 等某个任务落到目标状态。
     *
     * <p>轮询而不是固定 sleep：固定 sleep 要么慢、要么在慢机器上不稳。
     * 这里是「等一个必然发生的状态变化」，超时即视为失败（而不是静默跳过）——
     * 静默跳过会让一个根本没生效的改动看起来通过了。
     */
    private static void awaitStatus(FakePackDb db, long id, String status) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (status.equals(db.row(id).str("run_status")) && db.row(id).str("last_error") != null) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("任务 " + id + " 未在 5 秒内落到 " + status
                + "，实际 " + db.row(id).str("run_status")
                + "（原因：" + db.row(id).str("last_error") + "）");
    }

    private static com.ccr.config.DataSourceProperties props() {
        com.ccr.config.DataSourceProperties p = new com.ccr.config.DataSourceProperties();
        p.getResearch().getSchemas().setResearch("zing_ccr_db_prod");
        return p;
    }
}

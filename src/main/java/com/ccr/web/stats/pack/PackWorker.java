package com.ccr.web.stats.pack;

import com.ccr.config.DeploymentProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 研究包构建线程（T7.2a）。
 *
 * <p><b>为什么是单线程池，而不是裸 {@code new Thread()}：</b>单线程池给的是
 * 「排队 + 关机可停 + 可观测」三件事，裸线程一件都得不到——
 * 在 {@code @PreDestroy} 里既停不掉也数不清有几个在跑。
 * 而本包第三道防线（{@code workerAlive = isRunning()}）恰恰依赖「可观测」：
 * 线程池关机后 {@code isRunning()} 必须立刻变 false，页面才能显示
 * 「生成服务未启动，请联系管理员」而不是让用户对着 queued 干等。
 *
 * <p><b>为什么必须单线程：</b>一次出包会读 10,672 项字典、算 5 万行表 1、
 * 渲染 12 张图。两个任务并行会让内存峰值与科研库连接数同时翻倍，
 * 而这类库通常只有个位数连接。排队是正确行为——用户看到「排队中」
 * 总比「两个任务都慢了 3 倍、还占住了页面查询的连接」好。
 *
 * <p><b>为什么线程名固定 {@code ccr-pack}：</b>线程转储与日志里必须能一眼
 * 分辨「这是出包在吃 CPU」还是「ETL 在吃」。既有 {@code EtlScheduler} 已用
 * {@code ccr-etl}，本包沿用同一前缀规则。
 *
 * <p><b>为什么启动时先起线程池、再调 {@code recoverZombies()}：</b>顺序反了
 * 会出现一段窗口：库里死行已清、线程池还没起来，此时用户点「生成」，
 * 任务被登记成 queued 却无人可执行——虽概率小，但它的表现形式
 * （任务永远 queued）与「线程池根本没起」完全一样，事后无从区分。
 *
 * <p><b>为什么本类不直接持有 {@code PackService}：</b>{@code PackService} 属
 * T7.2d，本段（a）必须能独立编译、独立验证「线程池与僵尸清理成立」。
 * 因此提交入口接收一个执行体（{@link Body}），由调用方传入
 * {@code () -> packService.runTask(taskId)}。等 d 段接上时，改动只在
 * 控制器一行，而不是在两个类之间来回搬依赖；也不会出现
 * {@code PackService → PackWorker → PackService} 的构造环。
 */
@Component
public class PackWorker {

    private static final Logger log = LoggerFactory.getLogger(PackWorker.class);

    /** 线程名前缀。写常量而不是散在 lambda 里：它是运维在转储里检索的唯一线索 */
    static final String THREAD_NAME = "ccr-pack";

    private final PackTaskStore store;
    private final DeploymentProperties deploy;

    /**
     * 是否已进入运行态。
     *
     * <p>用 {@code AtomicBoolean} 而不是普通字段：{@code isRunning()} 会被
     * Web 线程高频调用（每次列表/详情查询都读一次），而 {@code start()} /
     * {@code stop()} 在容器生命周期线程里写。普通字段在 x86 上大概率也能读到，
     * 但「大概率」在关机瞬间不是可接受的标准——读到旧值会让页面在已停止之后
     * 仍显示「生成中」，而这正是硬约束要消灭的形态。
     */
    private final AtomicBoolean started = new AtomicBoolean(false);

    private volatile ExecutorService executor;

    /** 上次 {@code recoverZombies()} 回收的条数，供健康检查与日志回看 */
    private volatile int lastRecovered;

    public PackWorker(PackTaskStore store, DeploymentProperties deploy) {
        this.store = store;
        this.deploy = deploy;
    }

    /**
     * 容器就绪：起线程池并清理上次进程留下的死行。
     *
     * <p>挂在 {@code ApplicationReadyEvent} 而不是 {@code @PostConstruct}：
     * 后者在容器刷新阶段执行，此时数据源自检可能还没跑完，连库会以
     * 「表不存在」失败——而那个失败的后果是本该被清掉的死行全部留在库里，
     * 界面永远显示上一轮重启前的「生成中」。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (deploy.isSkipDbChecks()) {
            // 无库模式下不连库。此时 workerAlive 为 false 是**正确**的表达：
            // 界面应当说「生成服务未启动」，而不是让用户以为自己在等一个真实任务
            started.set(false);
            log.warn("deployment.skip-db-checks=true，出包线程不启动（无库可用）");
            return;
        }

        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, THREAD_NAME);
            // daemon：容器停机时不至于因为一个卡住的出包任务拖住 JVM 退出。
            // 用户侧代价是「关机时正在生成的那个包会中断」——而这可接受：
            // 它会被下一次启动的 recoverZombies 正确标成 failed 并给出重新生成入口
            t.setDaemon(true);
            return t;
        });

        // 先起池，再清死行（顺序理由见类注释）
        try {
            lastRecovered = store.recoverZombies();
        } catch (RuntimeException e) {
            // 清理失败不阻断启动：库暂时连不上不该让整个服务起不来——
            // 那会把「历史任务列表不好看」升级成「所有人都用不了系统」
            log.error("出包任务僵尸清理失败（线程池仍已启动，下次启动会再试）: {}",
                    e.toString(), e);
        }

        log.info("出包线程已启动（线程名 {}），回收残留任务 {} 条", THREAD_NAME, lastRecovered);
    }

    @PreDestroy
    public void stop() {
        started.set(false);
        ExecutorService ex = executor;
        if (ex != null) {
            // shutdownNow 而不是 shutdown：shutdown 会等队列里排着的任务跑完，
            // 而停机窗口通常只有数十秒，等待只会让容器被强杀——强杀的后果是
            // 处于 building 的任务没机会写 last_error，下次启动仍靠僵尸清理兜底。
            // 换句话说：这里省下的几行日志，正是僵尸清理存在的理由。
            ex.shutdownNow();
            log.info("出包线程已停止");
        }
    }

    /**
     * 出包线程是否在运行。供任务列表/详情响应的 {@code workerAlive} 字段使用。
     *
     * <p><b>为什么需要这个访问器：</b>「界面显示生成中而实际什么都没在跑」
     * 是本包的头号硬约束。{@code started} 只说明启动时起过，
     * 线程池还可能被别处 shutdown（运维误操作、框架重启）；
     * 因此必须同时看 {@code isShutdown()}，两者都为真才算活着。
     */
    public boolean isRunning() {
        ExecutorService ex = executor;
        return started.get() && ex != null && !ex.isShutdown();
    }

    /** 本进程启动时回收的残留任务条数（0 表示上次是干净退出） */
    public int lastRecovered() {
        return lastRecovered;
    }

    /**
     * 提交一个已登记的任务。
     *
     * <p><b>为什么要返回值而不是 void：</b>调用方（创建接口）必须能区分
     * 「已入队」与「线程池已关闭」。后者若静默吞掉，用户会拿到 202
     * 和一个永远 queued 的任务——而 202 的语义是「已受理」。
     * 返回 false 时调用方应把任务立即标 failed 并回 503，而不是让用户等。
     *
     * @param taskId 已落库的任务主键
     * @param body   出包执行体，通常传入 {@code () -> packService.runTask(taskId)}
     * @return true 已受理；false 线程池不可用
     */
    public boolean submit(long taskId, Body body) {
        if (body == null) {
            throw new IllegalArgumentException("出包执行体不能为空：空执行体会让任务永远停在 queued");
        }
        ExecutorService ex = executor;
        if (!isRunning() || ex == null) {
            log.warn("出包线程未运行，任务 {} 无法提交（界面应提示「生成服务未启动」）", taskId);
            return false;
        }
        try {
            ex.execute(() -> runQuietly(taskId, body));
            return true;
        } catch (RejectedExecutionException e) {
            // 与 isRunning 检查之间可能被 shutdown（TOCTOU）。此处兜住，
            // 让调用方拿到明确的 false 而不是一个 500
            log.warn("任务 {} 提交被拒绝（线程池已关闭）: {}", taskId, e.toString());
            return false;
        }
    }

    /**
     * 出包执行体。
     *
     * <p><b>为什么声明 {@code throws Exception}：</b>出包要写 ZIP、读字典、
     * 触库，每一步都抛受检异常。若签名只允许 RuntimeException，
     * 实现端只能到处包 try/catch 并包成运行时异常——那会让「哪一步失败」
     * 的信息在包装过程中丢失，而页面只显示这一句原因。
     */
    @FunctionalInterface
    public interface Body {
        void run(long taskId) throws Exception;
    }

    /**
     * 在池线程里执行，兜住一切异常并落到 {@code last_error}。
     *
     * <p><b>为什么在这里做异常到状态的翻译，而不是让执行体自己写：</b>
     * 三个任务（创建、重生成、重启后提示）都会走这条路径，各自写一份
     * 「catch 后 markFailed」必然有一处漏掉某个异常类型——漏掉的那条
     * 会让任务停在 building，界面显示「已生成 18 / 24」，直到下次重启。
     *
     * <p><b>为什么 catch Throwable：</b>单线程池里跑出未捕获 Error 只是
     * 结束该次任务，但任务会停在 building 且没有任何原因。
     * 这里至少让界面能说出原因。
     */
    private void runQuietly(long taskId, Body body) {
        try {
            body.run(taskId);
        } catch (PackRefused refused) {
            // 业务拒绝不是故障：诊断信息要原样落到 last_error，页面逐条渲染
            store.markFailed(taskId, refused.summary());
            log.info("任务 {} 因业务规则拒绝出包: {}", taskId, refused.summary());
        } catch (PackBuildException e) {
            // 技术失败（IO/渲染）：页面显原因、不显栈
            store.markFailed(taskId, e.getMessage());
            log.warn("任务 {} 出包失败: {}", taskId, e.getMessage(), e);
        } catch (Exception e) {
            store.markFailed(taskId, "出包异常终止：" + e);
            log.error("任务 {} 出包异常终止", taskId, e);
        } catch (Throwable t) {
            // Error 级：不重新抛出——抛出去会污染线程池的未捕获异常处理器，
            // 而它对本次任务已经没有任何补救价值。写清原因后结束
            store.markFailed(taskId, "出包异常终止：" + t);
            log.error("任务 {} 出包抛出 Error", taskId, t);
        }
    }
}

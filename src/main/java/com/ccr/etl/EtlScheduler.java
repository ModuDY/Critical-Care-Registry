package com.ccr.etl;

import com.ccr.config.DeploymentProperties;
import com.ccr.config.EtlProperties;
import com.ccr.etl.control.EtlControlService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 进程内 ETL 调度（任务 T1.5）。
 * <p>
 * 不引入 Quartz：方案 §636 允许「进程内调度（Quartz / {@code @Scheduled}）」，
 * 而单容器场景下 Quartz 的 JDBC JobStore 会多一套表、多一层事务边界，
 * 换来的收益（集群调度）在本项目里用不上——本来就只能单实例。
 * <p>
 * 真正的并发保护靠 {@link EtlTaskStore#claim} 的 CAS，不靠"只有一个线程"这个假定：
 * 将来若真的起了两个实例，队列语义仍然成立。
 */
@Component
public class EtlScheduler {

    private static final Logger log = LoggerFactory.getLogger(EtlScheduler.class);

    /** 单轮最多处理的任务数，防止一个 tick 内无限循环占据调度线程 */
    static final int MAX_TASKS_PER_TICK = 50;

    private static final DateTimeFormatter BATCH_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;

    private final EtlProperties etl;
    private final DeploymentProperties deploy;
    private final EtlTaskStore store;
    private final Map<String, EtlTaskHandler> handlers;

    /**
     * 通知引擎。可空 —— setter 注入而不是构造参数，因为既有
     * {@code EtlSchedulerTest} 用四参构造器造替身，加参数会连带改测试；
     * 而没有通知引擎时抽取必须照常跑。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    /**
     * 运行控制（暂停 / 停用）。可空 —— setter 注入，理由同 {@link #notifyEngine}：
     * 既有 {@code EtlSchedulerTest} 用四参构造器造替身，加构造参数会连带改测试。
     *
     * <p><b>为什么用 setter 而不是构造参数</b>：这不是「调度器需要控制服务才能工作」，
     * 而是「控制服务在场时，调度器要多尊重一件事（暂停）」。缺省为 null 时
     * 调度行为与批次 1 完全一致，这一条是可验证的向后兼容。
     */
    private EtlControlService control;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setControl(EtlControlService control) {
        this.control = control;
    }

    /** 测试可替换：窗口判定依赖时区，用 UTC 断言比依赖机器时区可靠 */
    private ZoneId zone = ZoneId.systemDefault();

    private final String workerId = ManagementFactory.getRuntimeMXBean().getName();

    private ScheduledExecutorService executor;
    private volatile boolean started;

    public EtlScheduler(EtlProperties etl, DeploymentProperties deploy,
                        EtlTaskStore store, List<EtlTaskHandler> handlers) {
        this.etl = etl;
        this.deploy = deploy;
        this.store = store;

        // 【为什么要在这里排序，而不是靠 @Order】
        // 实测：@Order 标在 @Bean 方法上对「注入 List 的顺序」不生效，
        // 容器返回的就是 Bean 定义的注册顺序，而注册顺序又随 @Configuration
        // 的扫描顺序（类名）而变。把 @Order 从 200 改成 -200，顺序一点没变；
        // 把两个配置类的注册顺序对调，CORE 立刻从第 11 位跳到第 1 位。
        //
        // 后果很具体：登记顺序决定 job_etl_task 的 id 顺序，也就是领取顺序。
        // CORE 若排在 STG 前面，同一轮里它先被领取，本批 STG 还没跑，
        // 于是每轮都因前置依赖不满足而失败，而任务表只显示「前置未成功」。
        //
        // 因此按依赖关系做一次拓扑序：被依赖的先登记。
        // 环或未知依赖直接抛错——这类配置错误在启动期暴露，比运行时每轮失败好查得多。
        this.handlers = new LinkedHashMap<>();
        Map<String, EtlTaskHandler> byCode = new LinkedHashMap<>();
        for (EtlTaskHandler h : handlers) {
            EtlTaskHandler prev = byCode.put(h.taskCode(), h);
            if (prev != null) {
                // 同名通道会互相覆盖，导致其中一个永远不执行且无任何报错
                throw new IllegalStateException(
                        "ETL 通道标识重复: " + h.taskCode() + "，必须唯一");
            }
        }
        for (String code : topologicalOrder(byCode)) {
            this.handlers.put(code, byCode.get(code));
        }
    }

    /**
     * 按 {@code requiredPredecessors} 做拓扑排序，被依赖者在前。
     * <p>
     * 用稳定的深度优先遍历而不是一般拓扑排序：同一层级内保持原有的 Bean 顺序，
     * 这样日志与任务表里的通道次序在多次启动之间一致，便于人工比对。
     *
     * @throws IllegalStateException 存在环或依赖了未注册的通道
     */
    public static List<String> topologicalOrder(Map<String, ? extends EtlTaskHandler> byCode) {
        List<String> ordered = new ArrayList<>();
        java.util.Set<String> visiting = new java.util.LinkedHashSet<>();
        java.util.Set<String> done = new java.util.LinkedHashSet<>();

        for (String code : byCode.keySet()) {
            visit(code, byCode, visiting, done, ordered);
        }
        return ordered;
    }

    private static void visit(String code, Map<String, ? extends EtlTaskHandler> byCode,
                              java.util.Set<String> visiting, java.util.Set<String> done,
                              List<String> ordered) {
        if (done.contains(code)) {
            return;
        }
        if (!visiting.add(code)) {
            throw new IllegalStateException(
                    "ETL 通道存在循环依赖，无法确定执行顺序: " + visiting + " -> " + code);
        }
        EtlTaskHandler h = byCode.get(code);
        if (h == null) {
            throw new IllegalStateException("依赖了未注册的 ETL 通道: " + code
                    + "。依赖写错时下游将永远不会执行，且任务表只显示「前置未成功」");
        }
        for (String dep : h.requiredPredecessors()) {
            if (!byCode.containsKey(dep)) {
                throw new IllegalStateException(
                        "通道 " + code + " 依赖了未注册的通道: " + dep
                                + "。这会让它每轮都判前置不满足，而真实原因从任务表看不出来");
            }
            visit(dep, byCode, visiting, done, ordered);
        }
        visiting.remove(code);
        done.add(code);
        ordered.add(code);
    }

    void setZone(ZoneId zone) {
        this.zone = zone;
    }

    /** 单轮执行结果，供日志与测试断言 */
    public record RunResult(int reclaimed, int enqueued, int skippedStale,
                            int claimed, int succeeded, int failed,
                            String skipReason) {

        /** 本轮是否被跳过 */
        public boolean skipped() {
            return skipReason != null;
        }
    }

    // 生命周期：启动即注册定时轮询，关闭时停调度
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (started) {
            return;
        }
        if (deploy.isSkipDbChecks()) {
            log.warn("deployment.skip-db-checks=true，ETL 调度不启动（无库可用）");
            return;
        }
        started = true;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ccr-etl");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::tick, 5, etl.getTickSeconds(), TimeUnit.SECONDS);

        EtlProperties.Window w = etl.getWindow();
        log.info("ETL 调度已启动：窗口 {}–{}，轮询 {}s，租约 {}s，已注册通道 {} 个",
                w.getStart(), w.getEnd(), etl.getTickSeconds(), etl.getLeaseSeconds(), handlers.size());
    }

    @PreDestroy
    public void stop() {
        if (executor != null) {
            executor.shutdownNow();
            log.info("ETL 调度已停止");
        }
    }

    /**
     * 调度线程是否在运行（供健康检查使用）。
     * <p>
     * <b>为什么需要这个访问器：</b>容器 HEALTHCHECK 若只看「Web 端口通」，
     * 调度线程死了容器仍显示健康——数据停止更新而无人知晓。
     * 夜间 ETL 是这套系统唯一的数据更新途径，它不跑等于系统在空转。
     */
    public boolean isRunning() {
        return started && executor != null && !executor.isShutdown();
    }

    private void tick() {
        try {
            RunResult r = runOnce(Instant.now());
            if (!r.skipped() && (r.claimed() > 0 || r.reclaimed() > 0
                    || r.failed() > 0 || r.skippedStale() > 0)) {
                log.info("ETL 轮次完成：回收 {}，登记 {}，跳旧批 {}，领取 {}，成功 {}，失败 {}",
                        r.reclaimed(), r.enqueued(), r.skippedStale(),
                        r.claimed(), r.succeeded(), r.failed());
            }
        } catch (RuntimeException e) {
            // scheduleWithFixedDelay 在任务抛出异常后会永久停止后续执行。
            // 不在这里兜住，一次数据库抖动就会让 ETL 静默停摆到下次重启。
            log.error("ETL 轮询失败（调度继续）: {}", e.toString(), e);
        }
    }

    /** 单轮逻辑，可直接测试，不依赖线程与计时 */
    public RunResult runOnce(Instant now) {
        if (deploy.isSkipDbChecks()) {
            return skip("skip-db-checks");
        }

        LocalTime localTime = LocalTime.ofInstant(now, zone);
        if (!etl.getWindow().contains(localTime)) {
            return skip("窗口外 " + localTime.withNano(0));
        }

        return executeRound(now);
    }

    /**
     * 手动触发一轮，<b>绕过时间窗口</b>。
     *
     * <p><b>为什么需要它：</b>ETL 只在 01:00–06:00 跑，而部署验证、改完装载逻辑
     * 想看一眼结果，都得等到凌晨。反馈周期一天一次，任何数据侧问题都只能
     * 靠「第二天早上看日志」来发现 —— 这会让所有排查变成隔夜猜谜。
     *
     * <p><b>为什么绕过窗口是安全的：</b>窗口的作用是「避免白天跑批压生产库」，
     * 不是数据正确性的前提。装载器的幂等性由 {@code EtlTaskHandler} 契约保证
     * （重复执行不写出重复数据），前置闸门与对账在手动路径上同样生效。
     * 真正需要防的是「白天跑了影响源库业务」，故本入口限 ADMIN 且做并发互斥。
     *
     * <p><b>为什么不做「只跑指定通道」：</b>下游通道的前置闸门要求同批次前置全部成功，
     * 单跑一个下游必然因「前置未成功」而失败 —— 那个失败是正确行为，
     * 但如果界面允许这样选，用户会以为系统坏了。想跑单个通道，
     * 应当先让它能跑（把前置跑成功），而不是绕过闸门让它读残缺数据。
     *
     * @return 本轮结果；并发已有手动轮在跑时返回 skipped
     */
    public RunResult runNow(Instant now) {
        if (deploy.isSkipDbChecks()) {
            return skip("skip-db-checks");
        }
        // 互斥：手动轮与定时轮、两次手动点击都可能同时进来。
        // 不加锁会让同一批任务被两个线程各自 claim（claim 是 CAS，不会重复执行，
        // 但第二个线程会空转拿到 0 条并报「本轮无任务」，让界面显示成「没跑」）。
        if (!manualRunning.compareAndSet(false, true)) {
            return skip("已有手动执行在进行中");
        }
        try {
            return executeRound(now);
        } finally {
            manualRunning.set(false);
        }
    }

    /** 手动执行的互斥标志。false=空闲，true=有一轮手动执行在进行 */
    private final java.util.concurrent.atomic.AtomicBoolean manualRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 手动执行是否正在进行（供界面显示「执行中」） */
    public boolean isManualRunning() {
        return manualRunning.get();
    }

    /** 实际的一轮：回收租约 → 登记本批 → 逐条领取执行。窗口判定不在这里 */
    private RunResult executeRound(Instant now) {
        if (control != null && control.pausedCodes().contains(EtlControlService.GLOBAL_CODE)) {
            return skip("ETL 调度已全局暂停");
        }
        int reclaimed = store.reclaimExpired(now);
        int enqueued = enqueueBatch(now);

        // 【先登记本批，再把更旧的 ready 任务关门】
        // 顺序不能反：若先跳旧批、后登记本批，则本批尚未 ready 时
        // 「旧于当前批」集合是完整的，跳得没错；但一旦登记失败（如库抖动），
        // 旧批已被跳过、本批也没登记，这一刻队列里什么都没有，调度器会空转一轮。
        // 先登记保证「至少有一批能跑」，再清理更旧的，语义更稳。
        //
        // 【两类跳过必须给不同原因，不能共用一句话】
        // STG 层跳过是安全的：表级水位线（EtlWatermark，键 task_code+src_table，
        // 不含批号）不前进，下次抽取从同一位置重捞。
        // 下游层跳过会让数据永久搁浅：CORE/FACT 装载器读 STG 用 load_batch = ?，
        // 只读本批；而 deleteBatch 只删本批、历史批次不清理。于是这批 STG 行
        // 留在表里、永远没有任务会来消费它 —— 2026-12-09 现场 4,197 行患者
        // 就是这样丢的，dim_patient 只剩 8 行，页面显示「7 个患者」，
        // 而两侧对账都显示通过、无任何告警。
        // 以前两类写同一句"批号早于当前批，按只领当前批策略不执行"，
        // 24 条 skipped 里 19 条是危险的下游跳过，看起来与安全的 5 条毫无区别。
        String currentBatch = LocalDate.ofInstant(now, zone).format(BATCH_FORMAT);
        int skippedStale = store.skipStaleBatch(currentBatch,
                JdbcEtlTaskStore.defaultStgReason(currentBatch),
                JdbcEtlTaskStore.defaultDownstreamReason(currentBatch),
                now);

        int claimed = 0;
        int succeeded = 0;
        int failed = 0;
        int pausedSkipped = 0;

        while (claimed < MAX_TASKS_PER_TICK) {
            // 一轮可能持续数分钟。任务边界重读控制状态，让暂停对当前轮也生效。
            java.util.Set<String> paused = control == null ? java.util.Set.of() : control.pausedCodes();
            if (paused.contains(EtlControlService.GLOBAL_CODE)) {
                break;
            }
            // 【每个任务各自取时刻，不能整轮共用一个 now】
            // 早先整轮只取一次 now 并传给 claim/markFailed/markSuccess，
            // 于是同一轮里 29 个任务的 start_time 与 end_time 完全相同、
            // 耗时恒为 0 —— 任务面板「耗时」列整列是 0，
            // 「哪个通道最慢、某通道是否超时」全部无从判断。
            // 实测后果：20261106 批次 29 个任务全部落在 01:00:14 这一秒，
            // 而其中一条失败原因是「入仓比源多 543 行」——
            // 那个判断必须扫 1,825 万行才对得出，不可能在 0 秒内完成。
            // 数据本身没错，是计时字段把真相抹掉了，导致后续无法评估耗时上限。
            Instant taskNow = Instant.now();
            Optional<EtlTask> next = store.claim(workerId,
                    Duration.ofSeconds(etl.getLeaseSeconds()), taskNow);
            if (next.isEmpty()) {
                break;
            }
            EtlTask task = next.get();
            claimed++;

            // 【暂停要和「失败」分开】暂停是运维主动的决定，不是数据问题：
            // 计入 failed 会让界面红一片，掩盖真正的失败；不计入任何计数又会
            // 让「本轮领了 1 条、却什么都没发生」看起来像丢了任务。
            // 故单独计数并在日志里说明。置 paused 后 CAS 只认 ready，
            // 下一轮不会再领到它，不会死循环。
            if (control != null && paused.contains(task.taskCode())) {
                String reason = "通道已暂停（" + task.taskCode() + "），本批不执行；"
                        + "恢复后该任务回到 ready";
                if (control.markPaused(task.id(), task.taskCode(), workerId, reason)) {
                    pausedSkipped++;
                    log.info("任务 {}（{}）因通道暂停跳过执行", task.id(), task.taskCode());
                    continue;
                }
            }

            EtlTaskHandler handler = handlers.get(task.taskCode());
            if (handler == null) {
                // 队列里有任务但没有对应处理器：多为配置/部署不一致。
                // 置为 failed 而不是留 running，否则要等租约到期才会重试，且日志上看不出原因。
                String reason = "未注册该通道的处理器: " + task.taskCode();
                store.markFailed(task.id(), workerId, reason, Instant.now());
                emitFailed(task, reason);
                failed++;
                log.warn("任务 {} 的通道 {} 没有对应处理器", task.id(), task.taskCode());
                continue;
            }

            try {
                // 前置闸门：依赖的通道没全部成功就不执行。
                // 这里必须在 execute 之前判断——如果等跑完再检查，
                // 下游已经用不完整的数据写进去了，回滚也回不到「没写过」的状态。
                List<String> missing = unmetPredecessors(handler, task);
                if (!missing.isEmpty()) {
                    String reason = "前置通道未成功，跳过执行（批次 " + task.loadBatch() + "）："
                            + String.join("、", missing);
                    store.markFailed(task.id(), workerId, reason, Instant.now());
                    emitFailed(task, reason);
                    failed++;
                    log.error("任务 {}（{}）{}", task.id(), task.taskCode(), reason);
                    continue;
                }

                long t0 = System.currentTimeMillis();
                handler.execute(task);

                // 对账是入仓之后的第二道关：数据已经写进去了，但差额无法解释时
                // 这一批不能算成功。方案 §6.1「无法解释的差异不得通过」——
                // 若这里仍 markSuccess，任务表会显示绿色，而事实表里少掉的行
                // 永远不会再有人去追。对账失败按失败处理，让批次可重跑。
                Reconciliation rec = handler.reconcile(task);
                if (rec != null && !rec.balanced()) {
                    String reason = rec.describeImbalance();
                    store.markFailed(task.id(), workerId, reason, Instant.now());
                    emitFailed(task, reason);
                    failed++;
                    log.error("任务 {}（{}）对账未通过: {}（本通道耗时 {} 秒）",
                            task.id(), task.taskCode(), reason,
                            (System.currentTimeMillis() - t0) / 1000);
                    continue;
                }

                if (store.markSuccess(task.id(), workerId, Instant.now())) {
                    succeeded++;
                    // 抽取完成 → 通知。放在 markSuccess 返回 true 之后：CAS 失败的
                    // 那一次（别人已写成功）不该再发一条，否则同一任务会通知两次
                    emitDone(task);
                    log.info("任务 {}（{}，批次 {}）执行完成，耗时 {} 秒",
                            task.id(), task.taskCode(), task.loadBatch(),
                            (System.currentTimeMillis() - t0) / 1000);
                }
            } catch (Exception e) {
                store.markFailed(task.id(), workerId, e.toString(), Instant.now());
                emitFailed(task, e.toString());
                failed++;
                log.error("任务 {}（{}）执行失败: {}", task.id(), task.taskCode(), e.toString());
            }
        }

        if (pausedSkipped > 0) {
            // 不塞进 RunResult：那个 record 是批次 1 的公开契约（测试按字段断言），
            // 为一个日志用途加一个 component 会让所有构造点跟着改。
            // 暂停条数只在日志里体现——它本来也只对排障有意义。
            log.info("本轮因通道暂停跳过 {} 条任务", pausedSkipped);
        }
        return new RunResult(reclaimed, enqueued, skippedStale,
                claimed, succeeded, failed, null);
    }

    /**
     * 抽取失败 → 通知。
     *
     * <p><b>为什么收成一个私有方法</b>：本轮有四个失败分支（无处理器 / 前置未成功 /
     * 对账不平 / 执行抛异常），正文完全相同。抄四遍之后一定会有一条被漏改，
     * 症状是"某些失败能通知、某些不能"。
     *
     * <p><b>{@code bizCode} 用 taskCode 而不是 id</b>：同一通道同一批失败会每分钟
     * 重试并重复触发，去重窗口（030 种子里是 30 分钟）要按"哪条通道"算，
     * 用自增 id 每次重试都是新行，去重会完全失效。
     *
     * <p>整块 try/catch：通知失败不许拖垮抽取（这是全系统最敏感的路径，
     * 夜间唯一的更新途径）。NotifyEngine 内部已全包，这里是第二道防线。
     */
    private void emitFailed(EtlTask task, String reason) {
        try {
            if (notifyEngine != null) {
                java.util.Map<String, Object> ctx = new java.util.LinkedHashMap<>();
                ctx.put("bizType", "ETL");
                ctx.put("bizCode", task.taskCode());
                ctx.put("taskCode", task.taskCode());
                ctx.put("actor", "system");
                java.util.Map<String, Object> vars = new java.util.LinkedHashMap<>();
                vars.put("taskCode", task.taskCode());
                // 任务表里只有编码没有中文名：把编码同时当作 #taskName# 填进去，
                // 否则规则模板里的 #taskName# 会原样显示成占位符
                vars.put("taskName", task.taskCode());
                vars.put("batchNo", task.loadBatch());
                vars.put("errorMsg", reason);
                ctx.put("vars", vars);
                notifyEngine.emit("ETL_FAILED", ctx);
            }
        } catch (Exception ignored) {
            log.warn("抽取失败通知未发出（任务状态已落库，不受影响）: taskCode={}", task.taskCode());
        }
    }

    /**
     * 抽取完成 → 通知。
     *
     * <p><b>只在这条通道成功时发</b>：030 没有为此事件种规则（默认不发），
     * 需要"跑完告诉我一声"的院方在页面上加一条规则即可，不必改代码。
     */
    private void emitDone(EtlTask task) {
        try {
            if (notifyEngine != null) {
                java.util.Map<String, Object> ctx = new java.util.LinkedHashMap<>();
                ctx.put("bizType", "ETL");
                ctx.put("bizCode", task.taskCode());
                ctx.put("taskCode", task.taskCode());
                ctx.put("actor", "system");
                java.util.Map<String, Object> vars = new java.util.LinkedHashMap<>();
                vars.put("taskCode", task.taskCode());
                vars.put("taskName", task.taskCode());
                vars.put("batchNo", task.loadBatch());
                ctx.put("vars", vars);
                notifyEngine.emit("ETL_DONE", ctx);
            }
        } catch (Exception ignored) {
            log.warn("抽取完成通知未发出（任务状态已落库，不受影响）: taskCode={}", task.taskCode());
        }
    }

    /** 同批次每个前置都成功后才能执行。记录实际阻塞的通道和状态。 */
    private List<String> unmetPredecessors(EtlTaskHandler handler, EtlTask task) {
        java.util.Set<String> required = handler.requiredPredecessors();
        if (required.isEmpty()) {
            return List.of();
        }
        Map<String, String> statuses = store.statusesForBatch(task.loadBatch(), required);
        return required.stream().sorted()
                .filter(code -> !EtlTaskStatus.SUCCESS.code().equals(statuses.get(code)))
                .map(code -> {
                    String state = switch (statuses.get(code)) {
                        case null -> "无同批次任务";
                        case "failed" -> "失败";
                        case "ready" -> "待执行";
                        case "running" -> "执行中";
                        case "paused" -> "已暂停";
                        case "skipped" -> "已跳过";
                        default -> "状态未知";
                    };
                    return code + "（" + state + "）";
                })
                .toList();
    }

    /** 为每个已注册通道登记本批次任务；已存在的不重复登记 */
    private int enqueueBatch(Instant now) {
        if (handlers.isEmpty()) {
            return 0;
        }
        String batch = LocalDate.ofInstant(now, zone).format(BATCH_FORMAT);
        Instant start = windowStartOf(now);
        Instant end = windowEndOf(now);

        // 停用的通道「不再登记新批次」，但历史与统计全留（见 036 文件头的两个概念）。
        // 注意：这里跳过的是「登记」，不是「执行」——已经在队列里的行不受影响，
        // 因为它们代表「上一次已经决定要跑」这个事实。要立刻停住当前批用暂停。
        java.util.Set<String> disabled = control == null ? java.util.Set.of() : control.disabledCodes();

        int n = 0;
        for (String code : handlers.keySet()) {
            if (disabled.contains(code)) {
                continue;
            }
            if (store.enqueue(code, batch, start, end, now)) {
                n++;
            }
        }
        return n;
    }

    private Instant windowStartOf(Instant now) {
        LocalDate d = LocalDate.ofInstant(now, zone);
        return d.atTime(etl.getWindow().startTime()).atZone(zone).toInstant();
    }

    private Instant windowEndOf(Instant now) {
        LocalDate d = LocalDate.ofInstant(now, zone);
        EtlProperties.Window w = etl.getWindow();
        // 跨零点窗口（23:00–02:00）的终点落在次日
        if (!w.startTime().isBefore(w.endTime())) {
            d = d.plusDays(1);
        }
        return d.atTime(w.endTime()).atZone(zone).toInstant();
    }

    private RunResult skip(String reason) {
        // reclaimed, enqueued, skippedStale, claimed, succeeded, failed, skipReason
        return new RunResult(0, 0, 0, 0, 0, 0, reason);
    }
}

package com.ccr.etl;

import com.ccr.config.DeploymentProperties;
import com.ccr.config.EtlProperties;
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
        this.handlers = new LinkedHashMap<>();
        for (EtlTaskHandler h : handlers) {
            EtlTaskHandler prev = this.handlers.put(h.taskCode(), h);
            if (prev != null) {
                // 同名通道会互相覆盖，导致其中一个永远不执行且无任何报错
                throw new IllegalStateException(
                        "ETL 通道标识重复: " + h.taskCode() + "，必须唯一");
            }
        }
    }

    void setZone(ZoneId zone) {
        this.zone = zone;
    }

    /** 单轮执行结果，供日志与测试断言 */
    public record RunResult(int reclaimed, int enqueued, int claimed, int succeeded, int failed,
                            String skipReason) {

        /** 本轮是否被跳过 */
        public boolean skipped() {
            return skipReason != null;
        }
    }

    // ---------- 生命周期 ----------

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

    private void tick() {
        try {
            RunResult r = runOnce(Instant.now());
            if (!r.skipped() && (r.claimed() > 0 || r.reclaimed() > 0 || r.failed() > 0)) {
                log.info("ETL 轮次完成：回收 {}，登记 {}，领取 {}，成功 {}，失败 {}",
                        r.reclaimed(), r.enqueued(), r.claimed(), r.succeeded(), r.failed());
            }
        } catch (RuntimeException e) {
            // scheduleWithFixedDelay 在任务抛出异常后会永久停止后续执行。
            // 不在这里兜住，一次数据库抖动就会让 ETL 静默停摆到下次重启。
            log.error("ETL 轮询失败（调度继续）: {}", e.toString(), e);
        }
    }

    // ---------- 单轮逻辑（可直接测试，不依赖线程与计时） ----------

    public RunResult runOnce(Instant now) {
        if (deploy.isSkipDbChecks()) {
            return skip("skip-db-checks");
        }

        LocalTime localTime = LocalTime.ofInstant(now, zone);
        if (!etl.getWindow().contains(localTime)) {
            return skip("窗口外 " + localTime.withNano(0));
        }

        int reclaimed = store.reclaimExpired(now);
        int enqueued = enqueueBatch(now);

        int claimed = 0;
        int succeeded = 0;
        int failed = 0;

        while (claimed < MAX_TASKS_PER_TICK) {
            Optional<EtlTask> next = store.claim(workerId,
                    Duration.ofSeconds(etl.getLeaseSeconds()), now);
            if (next.isEmpty()) {
                break;
            }
            EtlTask task = next.get();
            claimed++;

            EtlTaskHandler handler = handlers.get(task.taskCode());
            if (handler == null) {
                // 队列里有任务但没有对应处理器：多为配置/部署不一致。
                // 置为 failed 而不是留 running，否则要等租约到期才会重试，且日志上看不出原因。
                store.markFailed(task.id(), workerId,
                        "未注册该通道的处理器: " + task.taskCode(), now);
                failed++;
                log.warn("任务 {} 的通道 {} 没有对应处理器", task.id(), task.taskCode());
                continue;
            }

            try {
                handler.execute(task);

                // 对账是入仓之后的第二道关：数据已经写进去了，但差额无法解释时
                // 这一批不能算成功。方案 §6.1「无法解释的差异不得通过」——
                // 若这里仍 markSuccess，任务表会显示绿色，而事实表里少掉的行
                // 永远不会再有人去追。对账失败按失败处理，让批次可重跑。
                Reconciliation rec = handler.reconcile(task);
                if (rec != null && !rec.balanced()) {
                    String reason = rec.describeImbalance();
                    store.markFailed(task.id(), workerId, reason, now);
                    failed++;
                    log.error("任务 {}（{}）对账未通过: {}",
                            task.id(), task.taskCode(), reason);
                    continue;
                }

                if (store.markSuccess(task.id(), workerId, now)) {
                    succeeded++;
                }
            } catch (Exception e) {
                store.markFailed(task.id(), workerId, e.toString(), now);
                failed++;
                log.error("任务 {}（{}）执行失败: {}", task.id(), task.taskCode(), e.toString());
            }
        }

        return new RunResult(reclaimed, enqueued, claimed, succeeded, failed, null);
    }

    /** 为每个已注册通道登记本批次任务；已存在的不重复登记 */
    private int enqueueBatch(Instant now) {
        if (handlers.isEmpty()) {
            return 0;
        }
        String batch = LocalDate.ofInstant(now, zone).format(BATCH_FORMAT);
        Instant start = windowStartOf(now);
        Instant end = windowEndOf(now);

        int n = 0;
        for (String code : handlers.keySet()) {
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
        return new RunResult(0, 0, 0, 0, 0, reason);
    }
}

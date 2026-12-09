package com.ccr.schedule;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.db.DataSourceRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 课题步骤里程碑扫描：临近到期提醒 + 逾期提醒。
 *
 * <p><b>为什么不塞进 {@code EtlScheduler}</b>：后者的 {@code runOnce} 受
 * {@code etl.window}（01:00–06:00）门禁，而里程碑要在早上 08:00 上班时看到。
 * 塞进去要么被窗口挡掉，要么得再造一个 {@code runNow} 式旁路 ——
 * 而「窗口只保护批处理」这条设计意图会被搅浑（见 {@code EtlScheduler} 类注释）。
 * 故独立一个 {@code ScheduledExecutorService}，线程名 {@code ccr-milestone}。
 *
 * <p><b>{@link #runOnce(LocalDate)} 是纯方法</b>（{@code today} 显式传参）：
 * 时间是这类逻辑唯一的输入变量，藏在方法里调 {@code LocalDate.now()}
 * 就只能靠改系统时钟来测。显式传参后，
 * {@code POST /api/projects/steps/milestone-scan} 也能直接调它 ——
 * 验收不必等到第二天 08:00。
 *
 * <p><b>未完成的判据</b>：{@code del_flag='0' AND done_time IS NULL}。
 * 029 里「步骤完成」就是 {@code done_time} 非空，没有独立的 done_flag。
 *
 * <p><b>{@code plan_date IS NULL} 不等于逾期</b>：NULL 的含义是「还没排期」，
 * 不是「排了但没做」。SQL 里必须显式写 {@code plan_date IS NOT NULL} ——
 * 漏掉会把所有没排期的步骤算成逾期，第一天就发出一屏假告警，
 * 之后所有人都会忽略这个提醒（告警疲劳的起点）。
 */
@Component
public class MilestoneScanner {

    private static final Logger log = LoggerFactory.getLogger(MilestoneScanner.class);

    /**
     * 「即将到期」的窗口（天）。
     *
     * <p>7 天是「下周一要做的事，这周一就该看到」与「提前两周天天提醒会被无视」
     * 之间的折中。写死常量而不是配置项：它是产品判断，不是环境差异，
     * 做成配置只会让两个院的提醒行为不同却没人知道。
     */
    static final int DUE_WINDOW_DAYS = 7;

    /**
     * 「本周内要做」的上界（天）。
     *
     * <p>{@code daysLeft ≤ 3} 归 {@link #EVENT_DUE_SOON}（WARN），
     * 其上归 {@link #EVENT_DUE}（INFO）。3 天的含义是「这周内」——
     * 一周以上的事用 WARN 天天提醒，两周后没人再看。
     */
    static final int SOON_THRESHOLD_DAYS = 3;

    /** 临期提醒（4-7 天）：INFO 级，不兜底收件人 */
    static final String EVENT_DUE = "MILESTONE_DUE";

    /** 临期提醒（1-3 天）：WARN 级，不兜底收件人 */
    static final String EVENT_DUE_SOON = "MILESTONE_DUE_SOON";

    /** 今天到期：WARN 级 + 兜底收件人 —— 「今天不做」明天就是逾期 */
    static final String EVENT_DUE_TODAY = "MILESTONE_DUE_TODAY";

    /** 逾期：URGENT 级 + 兜底收件人（既有行为，不变） */
    static final String EVENT_OVERDUE = "MILESTONE_OVERDUE";

    /** 每日扫描时刻（本地时区） */
    static final LocalTime SCAN_AT = LocalTime.of(8, 0);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /**
     * 步骤键 → 中文名。
     *
     * <p>与 {@code ProjectService.STEP_KEYS}
     * （literature/pico/cohort/vars/table/fig/pack）一一对应。
     * <b>这里有一份副本是刻意的</b>：那个常量是包内可见的
     * （{@code com.ccr.web}），为了一句通知正文去放宽它的可见性，
     * 会让「步骤键的真相源」从一个类扩散到两个包。
     * 代价是加步骤时要改两处 —— 已在 029 的步骤契约里注明，
     * 并由 {@code StepCaliberConsistencyTest} 守着两处不得分叉。
     *
     * <p>文案用「做了什么事」而不是步骤短名（「队列快照」而非「定队列」）：
     * 通知正文是「…的队列快照计划完成日期…」，短名读起来会变成
     * 「…的定队列计划完成日期…」。
     */
    private static final Map<String, String> STEP_NAMES = new LinkedHashMap<>();

    static {
        STEP_NAMES.put("literature", "文献检索与差异对照");
        STEP_NAMES.put("pico", "立题三项");
        STEP_NAMES.put("cohort", "队列快照");
        STEP_NAMES.put("vars", "变量与口径");
        STEP_NAMES.put("table", "表 1 与基线");
        STEP_NAMES.put("fig", "论文图件");
        STEP_NAMES.put("pack", "研究包");
    }

    private final DataSourceRegistry registry;
    private final String db;
    private final DeploymentProperties deploy;

    /** 通知引擎。可空 setter 注入：没有它时扫描照常，只是不发通知 */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    private ScheduledExecutorService executor;

    public MilestoneScanner(DataSourceRegistry registry, DataSourceProperties props,
                           DeploymentProperties deploy) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.deploy = deploy;
    }

    // ================================================================
    // 生命周期
    // ================================================================

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (deploy.isSkipDbChecks()) {
            log.warn("deployment.skip-db-checks=true，里程碑扫描不启动（无库可用）");
            return;
        }
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ccr-milestone");
            t.setDaemon(true);
            return t;
        });
        long delay = secondsUntilNextScan(LocalDateTime.now());
        executor.scheduleWithFixedDelay(this::tick, delay, TimeUnit.DAYS.toSeconds(1), TimeUnit.SECONDS);
        log.info("里程碑扫描已启动：每日 {} 扫描，即将到期窗口 {} 天，首次执行在 {} 秒后",
                SCAN_AT, DUE_WINDOW_DAYS, delay);
    }

    @PreDestroy
    public void stop() {
        if (executor != null) {
            executor.shutdownNow();
            log.info("里程碑扫描已停止");
        }
    }

    private void tick() {
        try {
            runOnce(LocalDate.now());
        } catch (RuntimeException e) {
            // scheduleWithFixedDelay 在任务抛出异常后会永久停止后续执行。
            // 不兜住，一次数据库抖动就让提醒静默停摆到下次重启 ——
            // 而「提醒不再来」是没人会主动发现的那类故障。
            log.error("里程碑扫描失败（调度继续）: {}", e.toString(), e);
        }
    }

    /** 距下一次 {@link #SCAN_AT} 的秒数；今天已过则算到明天 */
    static long secondsUntilNextScan(LocalDateTime now) {
        LocalDateTime next = now.toLocalDate().atTime(SCAN_AT);
        if (!next.isAfter(now)) {
            next = next.plusDays(1);
        }
        return Math.max(1L, Duration.between(now, next).getSeconds());
    }

    // ================================================================
    // 扫描主体
    // ================================================================

    /**
     * 扫描一次。
     *
     * @param today 「今天」，显式传参以便单测与手工触发
     * @return {@code {due,overdue,emitted,unroutable,scannedAt}}；表缺失时附 {@code degraded/note}
     */
    public Map<String, Object> runOnce(LocalDate today) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate day = today == null ? LocalDate.now() : today;
        List<Map<String, Object>> due = new ArrayList<>();
        List<Map<String, Object>> overdue = new ArrayList<>();
        int emitted = 0;
        int unroutable = 0;
        try {
            // 逾期 = plan_date < 今天。传 day 而不是 day.minusDays(1)：
            // 后者会让「逾期 1 天」（昨天到期）落进 11-19 < 11-19 = false 的缝里，
            // 既不算逾期也不算即将到期 —— 现场表现就是"最该催的那一批人不发通知"。
            // 今天到期归 DUE 窗口（daysLeft=0），不算逾期。
            overdue = scan(day, null, true);
            due = scan(day, day.plusDays(DUE_WINDOW_DAYS), false);
            for (Map<String, Object> row : overdue) {
                EmitOutcome o = emit(EVENT_OVERDUE, row, day);
                if (o.delivered()) {
                    emitted++;
                }
                unroutable += o.unroutable();
            }
            for (Map<String, Object> row : due) {
                // 【为什么按 daysLeft 分档 emit 不同 eventType】
                // 分档前「还有 7 天」与「明天到期」都是 MILESTONE_DUE + WARN，
                // 紧迫度没有梯度 —— 用户对前者不会动作，对后者必须动作。
                // 用不同 eventType 而不是同 eventType 配不同 dedup：
                // 去重键是 eventType + bizCode（NotifyEngine:363-385），
                // 换 eventType 天然互相隔离，不会被 1440 分钟窗口互相吞掉；
                // 而「用去重窗口表达提醒频率」是概念混用，后患无穷。
                EmitOutcome o = emit(tierOf(row, day), row, day);
                if (o.delivered()) {
                    emitted++;
                }
                unroutable += o.unroutable();
            }
            out.put("degraded", false);
        } catch (Exception e) {
            if (missingTable(e)) {
                log.warn("里程碑扫描跳过：{}（请确认 029_project_step.sql 与 036_etl_ctrl.sql 已执行）",
                        e.getMessage());
                out.put("degraded", true);
                out.put("note", "步骤表或 plan_date 列不可读：" + e.getMessage()
                        + "（请确认 029_project_step.sql 与 036_etl_ctrl.sql 已执行）");
            } else {
                log.error("里程碑扫描失败", e);
                out.put("degraded", true);
                out.put("note", "扫描失败：" + e.getMessage());
            }
            out.put("due", 0);
            out.put("overdue", 0);
            out.put("emitted", 0);
            // 降级时也必须给这个键：页面对着 undefined 做 >0 判断会静默不提示，
            // 而"没有提示"与"提示了 0 条"在验收时是两件事
            out.put("unroutable", 0);
            out.put("rowsDue", List.of());
            out.put("rowsOverdue", List.of());
            return out;
        }
        out.put("due", due.size());
        out.put("overdue", overdue.size());
        out.put("emitted", emitted);
        // 「有人该收到但一个人都没解析出来」的条数。与 emitted 分开报，
        // 否则「0 条通知」既可能是「没有到期步骤」也可能是「有步骤但没人收」，
        // 而前者正常、后者是配置缺了。页面按它 >0 提示管理员。
        out.put("unroutable", unroutable);
        out.put("scannedAt", LocalDateTime.now().withNano(0).toString());
        out.put("windowDays", DUE_WINDOW_DAYS);
        out.put("rowsDue", due);
        out.put("rowsOverdue", overdue);
        return out;
    }

    /**
     * 取未完成且已排期的步骤。
     *
     * @param from           下界（含）
     * @param to             上界（含）；{@code null} 表示只要「早于 from」
     * @param overdueInstead true = 逾期区间（{@code plan_date < from}）
     */
    private List<Map<String, Object>> scan(LocalDate from, LocalDate to, boolean overdueInstead)
            throws java.sql.SQLException {
        // EXISTS 兜底：ProjectService.delete 会连带软删步骤，但直连改库、
        // 历史数据、旧版本删除都可能留下「步骤活着、课题已删」的孤儿行。
        // 那种行每扫描一次就发一条指向不存在课题的催办，收件人解析失败
        // 时还会退化成「发给管理员」的噪音，所以这里按存在性过滤。
        // 用 EXISTS 而非 JOIN：步骤表别名 s 后列标签仍是 project_code，
        // 下方 rs.getString("project_code") 不用改；JOIN 一旦漏行会直接改
        // 列名/行数语义，而这里要的只是「筛掉」。
        String base = "SELECT s.project_code, s.step_key, s.plan_date"
                + " FROM " + db + ".research_project_step s"
                + " WHERE s.del_flag = '0' AND s.done_time IS NULL"
                + " AND s.plan_date IS NOT NULL"
                + " AND EXISTS (SELECT 1 FROM " + db + ".research_project p"
                + " WHERE p.project_code = s.project_code AND p.del_flag = '0')";
        String sql = overdueInstead
                ? base + " AND s.plan_date < ?"
                  + " ORDER BY s.plan_date, s.project_code, s.step_key"
                : base + " AND s.plan_date >= ? AND s.plan_date <= ?"
                  + " ORDER BY s.plan_date, s.project_code, s.step_key";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setDate(1, Date.valueOf(from));
            if (!overdueInstead) {
                ps.setDate(2, Date.valueOf(to));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("projectCode", rs.getString("project_code"));
                    m.put("stepKey", rs.getString("step_key"));
                    Date plan = rs.getDate("plan_date");
                    m.put("planDate", plan == null ? null : plan.toLocalDate().format(DAY));
                    rows.add(m);
                }
            }
        }
        return rows;
    }

    /**
     * 按剩余天数决定临期提醒的档位。
     *
     * <p><b>三档而不是一档</b>：分档前「还有 7 天」与「明天到期」是同一个事件同一级别，
     * 紧迫度没有梯度 —— 用户对前者不会动作，对后者必须动作，却看不出区别。
     *
     * <p><b>档位边界为什么是 3 和 0</b>：
     * <ul>
     *   <li>{@code > 3} 天：还有一周以上，INFO 就够 —— 天天 WARN 会被无视；</li>
     *   <li>{@code 1..3} 天：本周内要做，WARN；</li>
     *   <li>{@code 0} 天：今天到期，WARN + 兜底收件人（与逾期同级对待，
     *       因为「今天不做」明天就是逾期）。</li>
     * </ul>
     *
     * <p><b>日期解析不出来归哪一档</b>：归 DUE（最弱档）。解析失败时 daysLeft 会是 0
     * 的反面 —— 这里显式按「解析失败」处理而不是让异常冒出去，
     * 与 {@link #emit} 里「解析失败不影响发提醒」的既有判断保持一致。
     *
     * @return 事件类型：{@code MILESTONE_DUE} / {@code MILESTONE_DUE_SOON} / {@code MILESTONE_DUE_TODAY}
     */
    static String tierOf(Map<String, Object> row, LocalDate today) {
        Object planDateObj = row == null ? null : row.get("planDate");
        String planDate = planDateObj == null ? "" : String.valueOf(planDateObj);
        long daysLeft;
        try {
            daysLeft = ChronoUnit.DAYS.between(today, LocalDate.parse(planDate));
        } catch (Exception e) {
            log.warn("里程碑分档：planDate 解析失败，按最弱档处理 planDate={}", planDate);
            return EVENT_DUE;
        }
        if (daysLeft <= 0) {
            return EVENT_DUE_TODAY;
        }
        if (daysLeft <= SOON_THRESHOLD_DAYS) {
            return EVENT_DUE_SOON;
        }
        return EVENT_DUE;
    }

    /**
     * 发一条里程碑提醒。
     *
     * <p>整块 try/catch：通知失败不许让扫描变成失败。与 ETL/成果登记处的处理一致 ——
     * 提醒是辅助信息，扫描本身（把「哪些步骤快到期」数出来）才是主产品。
     *
     * <p><b>为什么把「兜底收件人」放在这里而不是通知引擎里</b>：
     * 「逾期没人管会一直烂下去、临期没提醒到最多晚一天」是<b>里程碑的业务判断</b>，
     * 通知引擎不知道 MILESTONE_OVERDUE 与 MILESTONE_DUE 的区别。
     * 引擎只提供机制（{@code receiverFallback}），策略由这里给：
     * <b>只有逾期与今天到期退到 {@code @admins}，还有 1 天以上的临期不退</b>。
     * 临期也退的话，一个没配成员的课题每周都会给全体管理员发一轮临期提醒 ——
     * 两周之后管理员就不再点开这个通知了，那才是真正的失效。
     * 而「今天到期」要退：今天不做明天就是逾期，等于已经进入「没人管会烂下去」的区间。
     *
     * @return 「有没有人真的收到」+「有几条 @owner 解析为空」两件事。
     *         退回 {@code boolean} 会丢掉后半段，而验收要看那个数。
     */
    private EmitOutcome emit(String eventType, Map<String, Object> row, LocalDate today) {
        if (notifyEngine == null) {
            return new EmitOutcome(false, 0);
        }
        String projectCode = String.valueOf(row.get("projectCode"));
        String stepKey = String.valueOf(row.get("stepKey"));
        String planDate = String.valueOf(row.get("planDate"));
        long days = 0;
        try {
            LocalDate plan = LocalDate.parse(planDate);
            days = EVENT_OVERDUE.equals(eventType)
                    ? ChronoUnit.DAYS.between(plan, today)
                    : ChronoUnit.DAYS.between(today, plan);
        } catch (Exception ignored) {
            // 日期解析不出来不影响发提醒：daysLeft 会是 0，正文里的数字不准但没有副作用
            log.warn("里程碑日期解析失败 project={} step={} planDate={}", projectCode, stepKey, planDate);
        }
        try {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("bizType", "MILESTONE");
            // bizCode 必须「一步骤一天一条」地去重：用 project+step 而不是 project，
            // 否则同一课题的七步里只有第一步会真正发出去（后六步被当成重复触发）
            ctx.put("bizCode", projectCode + ":" + stepKey);
            ctx.put("projectCode", projectCode);
            ctx.put("actor", "system");
            if (EVENT_OVERDUE.equals(eventType) || EVENT_DUE_TODAY.equals(eventType)) {
                // 只对逾期与今天到期兜底。还有 1 天以上的临期不放这个键：
                // 临期是提醒，发不出去不该升级成全员打扰（否则两周后没人再点开）。
                // 今天到期要放：「今天不做」明天就是逾期，已进入「没人管会烂下去」的区间。
                ctx.put("receiverFallback", "@admins");
            }
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("stepName", STEP_NAMES.getOrDefault(stepKey, stepKey));
            vars.put("stepKey", stepKey);
            vars.put("projectCode", projectCode);
            vars.put("planDate", planDate);
            vars.put("daysLeft", days);
            ctx.put("vars", vars);
            Map<String, Object> r = notifyEngine.emit(eventType, ctx);
            if (r == null) {
                return new EmitOutcome(false, 0);
            }
            boolean delivered = num(r.get("site")) + num(r.get("sms")) + num(r.get("email")) > 0;
            return new EmitOutcome(delivered, num(r.get("unroutable")));
        } catch (Exception e) {
            log.warn("里程碑提醒未发出（扫描结果不受影响）project={} step={}：{}",
                    projectCode, stepKey, e.getMessage());
            return new EmitOutcome(false, 0);
        }
    }

    /**
     * 一条提醒的结果。
     *
     * @param delivered  是否至少送达一个渠道（站内/短信/邮件任一 SENT）
     * @param unroutable 本条里 {@code @owner} 解析为空的次数
     */
    private record EmitOutcome(boolean delivered, int unroutable) {
    }

    // ================================================================
    // 工具
    // ================================================================

    private static int num(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? 0 : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** MySQL 42S02/1146、DM8 42000/-2101；{@code plan_date} 缺列时也会走到这里 */
    private static boolean missingTable(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.sql.SQLException se) {
                String state = se.getSQLState();
                int code = se.getErrorCode();
                // 1054 = Unknown column（036 的 ALTER 未执行时读 plan_date 会这样）
                if ("42S02".equals(state) || "42S22".equals(state)
                        || code == 1146 || code == 1054 || code == -2101 || code == -2116) {
                    return true;
                }
            }
            String msg = t.getMessage();
            if (msg != null) {
                String m = msg.toLowerCase(java.util.Locale.ROOT);
                if (m.contains("doesn't exist") || m.contains("表或视图不存在")
                        || m.contains("invalid object name") || m.contains("无效的列名")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /** 供测试断言「下一次扫描时刻」计算正确 */
    static ZoneId zone() {
        return ZoneId.systemDefault();
    }
}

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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 课题伦理批件到期扫描：临期提醒 + 已过期告警。
 *
 * <p><b>为什么不并进 {@link MilestoneScanner}</b>：三件事都不同 ——
 * <ul>
 *   <li>扫描的表不同（{@code research_project} vs {@code research_project_step}）；</li>
 *   <li>窗口不同（本类 30 天，里程碑 7 天）：伦理续批要走伦理委员会，流程以周计，
 *       7 天窗口来不及走完流程，等于「临期提醒」在流程上不可执行；</li>
 *   <li>失效后果不同：步骤逾期是进度问题，批件过期是<b>合规红线</b>——
 *       过期后继续用该批件做研究属于违规。故两者不该共用一个去重体系。</li>
 * </ul>
 *
 * <p><b>{@link #runOnce(LocalDate)} 是纯方法</b>（{@code today} 显式传参）：
 * 与 {@code MilestoneScanner} 同理，时间是唯一输入变量，藏在方法里就只能靠改系统时钟来测。
 *
 * <p><b>只扫 {@code ethic_status = 'approved'}</b>：该列默认 {@code 'not_submitted'}，
 * 未提交/驳回的课题即使 {@code ethic_expire_date} 有值（脏数据或历史遗留）也不该催办 ——
 * 催一个「本来就没批件」的课题，只会让人以为系统出了 bug。
 *
 * <p><b>{@code ethic_expire_date IS NULL} 不催办</b>：NULL 的含义是「没填到期日」，
 * 不是「已过期」。漏掉这个条件会把所有没填的课题算成过期，
 * 部署第一天就发出一屏假告警（告警疲劳的起点）。
 */
@Component
public class EthicScanner {

    private static final Logger log = LoggerFactory.getLogger(EthicScanner.class);

    /**
     * 「即将到期」的窗口（天）。
     *
     * <p>30 天而非里程碑的 7 天：伦理续批要排伦理委员会会议，材料准备 + 会议周期以周计。
     * 7 天窗口下「临期提醒」在流程上根本来不及处理，等于没有提醒。
     */
    static final int DUE_WINDOW_DAYS = 30;

    /** 每日扫描时刻（本地时区）。与里程碑同为 08:00：上班时能看到。 */
    static final LocalTime SCAN_AT = LocalTime.of(8, 0);

    /** 扫描线程名。与 {@code ccr-milestone} 分开，便于现场看线程栈定位。 */
    private static final String THREAD_NAME = "ccr-ethic";

    private final DataSourceRegistry registry;
    private final String db;
    private final DeploymentProperties deploy;

    /**
     * 通知引擎。可空 —— 与 {@code MilestoneScanner} 同理用 setter 注入：
     * 没有通知引擎时扫描照常可用（照常产出统计），而不是启动失败。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    private ScheduledExecutorService executor;

    public EthicScanner(DataSourceRegistry registry, DataSourceProperties props,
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
            log.warn("deployment.skip-db-checks=true，伦理到期扫描不启动（无库可用）");
            return;
        }
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, THREAD_NAME);
            t.setDaemon(true);
            return t;
        });
        long delay = secondsUntilNextScan(LocalDateTime.now());
        executor.scheduleWithFixedDelay(this::tick, delay, TimeUnit.DAYS.toSeconds(1), TimeUnit.SECONDS);
        log.info("伦理到期扫描已启动：每日 {} 扫描，即将到期窗口 {} 天，首次执行在 {} 秒后",
                SCAN_AT, DUE_WINDOW_DAYS, delay);
    }

    @PreDestroy
    public void stop() {
        if (executor != null) {
            executor.shutdownNow();
            log.info("伦理到期扫描已停止");
        }
    }

    private void tick() {
        try {
            runOnce(LocalDate.now());
        } catch (RuntimeException e) {
            // scheduleWithFixedDelay 在任务抛异常后会永久停止后续执行。
            // 不兜住，一次数据库抖动就让伦理提醒静默停摆到下次重启 ——
            // 而「提醒不再来」是没人会主动发现的那类故障，伦理过期尤其不能这样。
            log.error("伦理到期扫描失败（调度继续）: {}", e.toString(), e);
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
     * @return {@code {due,overdue,emitted,unroutable,scannedAt,windowDays}}；
     *         表或列缺失时附 {@code degraded/note}
     */
    public Map<String, Object> runOnce(LocalDate today) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate day = today == null ? LocalDate.now() : today;
        List<Map<String, Object>> due = new ArrayList<>();
        List<Map<String, Object>> overdue = new ArrayList<>();
        int emitted = 0;
        int unroutable = 0;
        try {
            // 逾期 = ethic_expire_date < 今天。今天到期归 DUE 窗口（daysLeft=0），不算逾期。
            // 与 MilestoneScanner 同理传 day 而不是 day.minusDays(1)：
            // 后者会让「逾期 1 天」落进比较的缝里，既不算逾期也不算临期 ——
            // 现场表现就是"最该催的那一批人不发通知"。
            overdue = scan(day, null, true);
            due = scan(day, day.plusDays(DUE_WINDOW_DAYS), false);
            for (Map<String, Object> row : overdue) {
                EmitOutcome o = emit("ETHIC_OVERDUE", row, day);
                if (o.delivered()) {
                    emitted++;
                }
                unroutable += o.unroutable();
            }
            for (Map<String, Object> row : due) {
                EmitOutcome o = emit("ETHIC_DUE", row, day);
                if (o.delivered()) {
                    emitted++;
                }
                unroutable += o.unroutable();
            }
            out.put("degraded", false);
        } catch (Exception e) {
            if (missingTable(e)) {
                log.warn("伦理到期扫描跳过：{}（请确认 042_project_ethics.sql 已执行）", e.getMessage());
                out.put("degraded", true);
                out.put("note", "伦理字段不可读：" + e.getMessage()
                        + "（请确认 042_project_ethics.sql 已执行）");
            } else {
                log.error("伦理到期扫描失败", e);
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
        // 否则「0 条通知」既可能是「没有到期批件」也可能是「有但没人收」。
        out.put("unroutable", unroutable);
        out.put("scannedAt", LocalDateTime.now().withNano(0).toString());
        out.put("windowDays", DUE_WINDOW_DAYS);
        out.put("rowsDue", due);
        out.put("rowsOverdue", overdue);
        return out;
    }

    /**
     * 取伦理批件到期日落在区间内的课题。
     *
     * @param from           下界（含）
     * @param to             上界（含）；{@code null} 表示只要「早于 from」
     * @param overdueInstead true = 逾期区间（{@code ethic_expire_date < from}）
     */
    private List<Map<String, Object>> scan(LocalDate from, LocalDate to, boolean overdueInstead)
            throws java.sql.SQLException {
        // 与 MilestoneScanner 不同：课题表自身就是主体，不需要 EXISTS 兜底筛孤儿行。
        // 但 del_flag='0' 必须写 —— 软删的课题不该再催办。
        String base = "SELECT project_code, project_name, ethic_no, ethic_pi,"
                + " ethic_status, ethic_expire_date"
                + " FROM " + db + ".research_project"
                + " WHERE del_flag = '0'"
                + " AND ethic_expire_date IS NOT NULL"
                + " AND ethic_status = 'approved'";
        String sql = overdueInstead
                ? base + " AND ethic_expire_date < ?"
                  + " ORDER BY ethic_expire_date, project_code"
                : base + " AND ethic_expire_date >= ? AND ethic_expire_date <= ?"
                  + " ORDER BY ethic_expire_date, project_code";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setDate(1, Date.valueOf(from));
            if (!overdueInstead) {
                ps.setDate(2, Date.valueOf(to));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("projectCode", rs.getString("project_code"));
                    r.put("projectName", rs.getString("project_name"));
                    r.put("ethicNo", rs.getString("ethic_no"));
                    r.put("ethicPi", rs.getString("ethic_pi"));
                    r.put("ethicStatus", rs.getString("ethic_status"));
                    Date d = rs.getDate("ethic_expire_date");
                    r.put("ethicExpireDate", d == null ? null : d.toLocalDate().toString());
                    rows.add(r);
                }
            }
        }
        return rows;
    }

    /**
     * 发一条伦理到期提醒。
     *
     * <p><b>为什么两个事件都挂 {@code receiverFallback}</b>（里程碑只有逾期挂）：
     * 伦理过期是合规红线，「一个该收到的人都没有」不能就这么静默算了。
     * 里程碑临期不挂是怕「没配成员的课题每周给全体管理员发一轮」造成告警疲劳，
     * 而伦理提醒一天最多一条、且只在批件到期前 30 天内发，量级远小于里程碑，不存在刷屏风险。
     *
     * @return 「有没有人真的收到」+「有几条 @owner 解析为空」两件事
     */
    private EmitOutcome emit(String eventType, Map<String, Object> row, LocalDate today) {
        if (notifyEngine == null) {
            return new EmitOutcome(false, 0);
        }
        String projectCode = row.get("projectCode") == null ? "" : String.valueOf(row.get("projectCode"));
        String expireDate = row.get("ethicExpireDate") == null ? "" : String.valueOf(row.get("ethicExpireDate"));
        long days = 0;
        try {
            LocalDate exp = LocalDate.parse(expireDate);
            days = "ETHIC_OVERDUE".equals(eventType)
                    ? ChronoUnit.DAYS.between(exp, today)
                    : ChronoUnit.DAYS.between(today, exp);
        } catch (Exception ignored) {
            // 日期解析不出来不影响发提醒：daysLeft 会是 0，正文里的数字不准但没有副作用
            log.warn("伦理到期日解析失败 project={} expireDate={}", projectCode, expireDate);
        }
        try {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("bizType", "ETHIC");
            // bizCode 带到期日：同一课题的批件续期后到期日会变，
            // 不带的话续期后的新一轮提醒会被当成重复触发吞掉
            ctx.put("bizCode", projectCode + ":" + expireDate);
            // ★ projectCode 必须在 ctx 顶层：NotifyEngine.resolveReceivers(:451) 只从顶层取，
            //   放进 vars 里等于没放 —— 会解析为空、unroutable++、通知静默全部丢弃。
            //   RULE-PACK-FAILED（种子注释自述）与 RULE-PACK-DONE（8e0a61d 修复）都栽在这里。
            ctx.put("projectCode", projectCode);
            ctx.put("actor", "system");
            ctx.put("receiverFallback", "@admins");
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("projectCode", projectCode);
            vars.put("projectName", row.get("projectName"));
            vars.put("ethicNo", row.get("ethicNo"));
            vars.put("ethicPi", row.get("ethicPi"));
            vars.put("expireDate", expireDate);
            vars.put("daysLeft", days);
            ctx.put("vars", vars);
            Map<String, Object> r = notifyEngine.emit(eventType, ctx);
            if (r == null) {
                return new EmitOutcome(false, 0);
            }
            boolean delivered = num(r.get("site")) + num(r.get("sms")) + num(r.get("email")) > 0;
            return new EmitOutcome(delivered, num(r.get("unroutable")));
        } catch (Exception e) {
            log.warn("伦理到期提醒未发出（扫描结果不受影响）project={}：{}", projectCode, e.getMessage());
            return new EmitOutcome(false, 0);
        }
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    /** 一条提醒的结果。 */
    private record EmitOutcome(boolean delivered, int unroutable) {
    }

    /**
     * 判「表或列不存在」。
     *
     * <p>042 未执行时读 {@code ethic_expire_date} 会报 Unknown column；
     * 与 MilestoneScanner 同一套判据（SQLState 42S02/42S22 + 各家错误码）。
     */
    private static boolean missingTable(Throwable e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.sql.SQLException se) {
                String state = se.getSQLState();
                int code = se.getErrorCode();
                if ("42S02".equals(state) || "42S22".equals(state)
                        || code == 1146 || code == 1054 || code == -2101 || code == -2116) {
                    return true;
                }
            }
            String msg = t.getMessage();
            if (msg != null && (msg.contains("doesn't exist") || msg.contains("does not exist")
                    || msg.contains("Unknown column") || msg.contains("无效的列名")
                    || msg.contains("对象") && msg.contains("不存在"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }
}

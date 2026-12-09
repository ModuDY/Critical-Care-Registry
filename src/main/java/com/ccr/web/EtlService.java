package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlScheduler;
import com.ccr.etl.control.EtlControlService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * ETL 运维：任务队列视图 + 手动立即执行。
 *
 * <p><b>为什么必须有「立即执行」：</b>ETL 只在 01:00–06:00 跑。
 * 部署完、改完装载器想看结果，只能等到凌晨 —— 反馈周期一天一次，
 * 任何数据侧问题都变成隔夜猜谜。A 院部署那天，18 个任务全部
 * {@code ready}、{@code attempt_count=0}，界面上完全看不出
 * 「是没到点」还是「挂掉了」。
 *
 * <p><b>为什么不做「单独执行某个通道」：</b>下游通道的前置闸门要求
 * 同批次前置全部成功。单跑一个下游必然失败，那是<b>正确行为</b>，
 * 但界面允许这样选会让人以为系统坏了。要跑下游，先让前置跑成功。
 */
@Service
public class EtlService {

    private static final Logger log = LoggerFactory.getLogger(EtlService.class);

    private final DataSourceRegistry registry;
    private final EtlScheduler scheduler;
    private final String db;

    public EtlService(DataSourceRegistry registry, EtlScheduler scheduler,
                      DataSourceProperties props) {
        this.registry = registry;
        this.scheduler = scheduler;
        this.db = props.getResearch().getSchemas().getStg();
    }

    /**
     * 任务队列总览。
     *
     * <p>返回最近若干条任务 + 按状态计数。字段包含 {@code lastError}：
     * 没有它，界面只能显示「失败」，用户还得去服务器 grep 日志才知道为什么失败。
     */
    public Map<String, Object> taskList(int limitDays) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        m.put("schedulerAlive", scheduler.isRunning());
        m.put("manualRunning", scheduler.isManualRunning());

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        // paused 是批次 2 新增的状态（通道暂停后本批被置为 paused）。
        // 预置这一项而不是让它「有才出现」：页面顶部的计数条按固定分组渲染，
        // 少一个键会让那一条时有时无，看起来像布局在跳
        for (String s : List.of("ready", "running", "success", "failed", "skipped", "paused")) {
            byStatus.put(s, 0);
        }

        try (Connection c = registry.getResearch().getConnection()) {
            // 交错展示「最近的批次」而不是全部历史：任务表会一直增长，
            // 一次拉全量会让页面在跑过几十批之后变慢。
            String sql = "SELECT id, task_code, load_batch, run_status, attempt_count, "
                    + "last_error, start_time, end_time, lease_owner, lease_expire_time "
                    + "FROM " + db + ".job_etl_task WHERE del_flag = '0' "
                    + "ORDER BY load_batch DESC, id ASC";
            try (Statement st = c.createStatement()) {
                st.setMaxRows(400);
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next() && rows.size() < 400) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("id", rs.getLong("id"));
                        r.put("taskCode", rs.getString("task_code"));
                        r.put("loadBatch", rs.getString("load_batch"));
                        String status = rs.getString("run_status");
                        r.put("runStatus", status);
                        r.put("attemptCount", rs.getInt("attempt_count"));
                        r.put("lastError", rs.getString("last_error"));
                        java.sql.Timestamp st1 = rs.getTimestamp("start_time");
                        java.sql.Timestamp et = rs.getTimestamp("end_time");
                        r.put("startTime", st1 == null ? null : st1.toLocalDateTime().toString());
                        r.put("endTime", et == null ? null : et.toLocalDateTime().toString());
                        r.put("leaseOwner", rs.getString("lease_owner"));
                        java.sql.Timestamp lex = rs.getTimestamp("lease_expire_time");
                        r.put("leaseExpireTime", lex == null ? null : lex.toLocalDateTime().toString());

                        // 计耗时：成功/失败任务有 end_time 才有意义，running 显示已跑多久
                        long costSec = -1;
                        if (st1 != null && et != null) {
                            costSec = (et.getTime() - st1.getTime()) / 1000;
                        } else if (st1 != null && "running".equals(status)) {
                            costSec = (System.currentTimeMillis() - st1.getTime()) / 1000;
                        }
                        r.put("costSeconds", costSec);

                        rows.add(r);
                        if (status != null) {
                            byStatus.merge(status, 1, Integer::sum);
                        }
                    }
                }
            }
            // 【批次 2】把控制状态并到每一行上。
            // 不 JOIN：控制表是新表（036），漏执行时 JOIN 会让整个任务列表查不出来 ——
            // 页面会从「队列正常但少了暂停标记」退化成「队列打不开」。
            // 独立读取；控制表异常时，队列仍可查，调度停止领取新任务。
            Map<String, Map<String, String>> ctrl = new LinkedHashMap<>();
            try (Statement cst = c.createStatement();
                 ResultSet crs = cst.executeQuery("SELECT task_code, enabled, paused, pause_by,"
                         + " pause_time FROM " + db + ".job_etl_task_ctrl WHERE del_flag = '0'")) {
                while (crs.next()) {
                    Map<String, String> cell = new LinkedHashMap<>();
                    cell.put("enabled", crs.getString("enabled"));
                    cell.put("paused", crs.getString("paused"));
                    cell.put("pauseBy", crs.getString("pause_by"));
                    java.sql.Timestamp pt = crs.getTimestamp("pause_time");
                    cell.put("pauseTime", pt == null ? null : pt.toLocalDateTime().toString());
                    ctrl.put(crs.getString("task_code"), cell);
                }
            } catch (SQLException e) {
                log.warn("ETL 控制表不可读（请确认 036_etl_ctrl.sql 已执行）：{}", e.getMessage());
                m.put("controlDegraded", true);
                m.put("controlNote", "ETL 控制表不可读，调度器无法确认暂停状态（请确认 036_etl_ctrl.sql 已执行）");
            }
            Map<String, String> global = ctrl.get(EtlControlService.GLOBAL_CODE);
            m.put("globalPaused", global != null && "1".equals(global.get("paused")));
            for (Map<String, Object> r : rows) {
                Map<String, String> cell = ctrl.get(String.valueOf(r.get("taskCode")));
                r.put("enabled", cell == null || cell.get("enabled") == null ? "1" : cell.get("enabled"));
                r.put("paused", cell == null || cell.get("paused") == null ? "0" : cell.get("paused"));
                r.put("pauseBy", cell == null ? null : cell.get("pauseBy"));
                r.put("pauseTime", cell == null ? null : cell.get("pauseTime"));
            }

            m.put("rows", rows);
            m.put("byStatus", byStatus);
            m.put("total", rows.size());

            // 批次汇总：界面按批次分组显示比一长串平铺好读得多
            Map<String, Map<String, Integer>> byBatch = new TreeMap<>(java.util.Comparator.reverseOrder());
            for (Map<String, Object> r : rows) {
                String b = String.valueOf(r.get("loadBatch"));
                Map<String, Integer> cell = byBatch.computeIfAbsent(b, k -> {
                    Map<String, Integer> init = new LinkedHashMap<>();
                    for (String s : List.of("ready", "running", "success", "failed")) {
                        init.put(s, 0);
                    }
                    return init;
                });
                cell.merge(String.valueOf(r.get("runStatus")), 1, Integer::sum);
            }
            m.put("byBatch", byBatch);
        } catch (SQLException e) {
            if (ProjectService.isMissingTable(e)) {
                m.put("degraded", true);
                m.put("note", "ETL 任务表尚未创建（003_etl_queue.sql）。在此之前无法查看队列。");
            } else {
                log.error("ETL 任务查询失败", e);
                m.put("error", "查询失败：" + e.getMessage());
            }
            m.put("rows", List.of());
        }
        return m;
    }

    /**
     * 立即执行一轮，绕过时间窗口。
     *
     * <p>同步执行并返回结果：ETL 一轮最多处理 50 个任务，大多数通道几十秒内结束。
     * 若改成异步提交再轮询，用户点完按钮看到的是「已提交」，还得手动刷新才知道
     * 成没成 —— 而这个入口存在的意义正是「立刻看到结果」。
     *
     * <p><b>风险提示要带上：</b>白天跑批会读生产源库。返回体里带
     * {@code warning}，界面必须显示出来，不能让人以为它和夜间跑完全等价。
     */
    public Map<String, Object> runNow() {
        Map<String, Object> m = new LinkedHashMap<>();
        Instant now = Instant.now();
        try {
            EtlScheduler.RunResult r = scheduler.runNow(now);
            m.put("skipped", r.skipped());
            m.put("skipReason", r.skipReason());
            m.put("reclaimed", r.reclaimed());
            m.put("skippedStale", r.skippedStale());
            m.put("enqueued", r.enqueued());
            m.put("claimed", r.claimed());
            m.put("succeeded", r.succeeded());
            m.put("failed", r.failed());
            m.put("warning", "手动执行会立即读取生产源库，可能对业务系统造成压力。"
                    + "仅在验证与排障时使用，日常数据更新仍由夜间窗口完成。");
            if (r.claimed() == 0 && !r.skipped()) {
                m.put("note", "本轮没有执行抽取。当天批次已成功时不会再次领取；"
                        + "如需更新最新数据，请在下一批次启动抽取。旧批次需单独核对后补跑。");
            }
        } catch (RuntimeException e) {
            log.error("手动执行 ETL 失败", e);
            m.put("error", "执行失败：" + e.getMessage());
        }
        return m;
    }

    /**
     * 重置指定任务为 ready，使其可被再次领取。
     *
     * <p><b>为什么允许重置：</b>装载器改完后需要重跑，而 success 状态的任务
     * 不会被 claim 到。没有重置入口，唯一办法是登服务器 UPDATE 表 ——
     * 那是最容易改错的运维动作之一（漏掉 lease_owner 清空会让 CAS 永远不生效）。
     *
     * <p>只允许重置 failed、skipped 或成功的非 STG 任务。不允许把 running 改回 ready：
     * 后者会让正在跑的进程与重置后的领取者同时写同一批数据。
     * 卡住的 running 由租约回收处理，不由人工绕过。
     */
    public Map<String, Object> resetTask(long id) {
        Map<String, Object> m = new LinkedHashMap<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE " + db + ".job_etl_task "
                     + "SET run_status = 'ready', lease_owner = NULL, lease_expire_time = NULL, "
                     + "    last_error = NULL, start_time = NULL, end_time = NULL, "
                     // 【人工补跑标记】重置一个旧批任务，必须同时给它一个豁免，
                     // 否则下一次 tick 的 skipStaleBatch 会立刻把它重新置 skipped ——
                     // 「点重跑，状态又变回 skipped」就是这么来的。
                     // 豁免只在补跑完成前有效：markSuccess / markFailed 会清掉它。
                     + "    status = ?, "
                     + "    attempt_count = 0, update_by = ?, update_time = ? "
                    + "WHERE id = ? AND run_status IN ('success', 'failed', 'skipped')"
                     + " AND del_flag = '0'"
                     // 成功的 STG 已推进通道水位线；从新水位线重抽同批会先清掉原 STG 行。
                     + " AND NOT (run_status = 'success' AND task_code LIKE ? ESCAPE '!')")) {
            ps.setString(1, com.ccr.etl.JdbcEtlTaskStore.MANUAL_RERUN_MARK);
            ps.setString(2, "web");
            ps.setTimestamp(3, java.sql.Timestamp.from(Instant.now()));
            ps.setLong(4, id);
            ps.setString(5, "etl!_stg!_%");
            int n = ps.executeUpdate();
            if (n == 0) {
                m.put("error", "任务 " + id + " 未能重置。请刷新确认当前状态。"
                        + "已成功的 STG 抽取、执行中和待执行的任务不支持直接重置。");
                return m;
            }
            m.put("id", id);
            m.put("reset", n);
        } catch (SQLException e) {
            log.error("重置 ETL 任务失败", e);
            m.put("error", "重置失败：" + e.getMessage());
        }
        return m;
    }
}

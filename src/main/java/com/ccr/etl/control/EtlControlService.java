package com.ccr.etl.control;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * ETL 运行控制：任务级启停 + 批次级暂停。
 *
 * <p><b>两个概念，两个落点，刻意不合并</b>：
 * <ul>
 *   <li><b>停用</b>（配置）= {@code job_etl_task_ctrl.enabled='0'} ——
 *       不再登记新批次，历史与统计全留。适合「这条通道源系统还没接好」；</li>
 *   <li><b>暂停</b>（运行时）= {@code job_etl_task.run_status='paused'} ——
 *       本批不执行、不算失败。适合「源库今晚在归档，明早恢复」。</li>
 * </ul>
 * 合成一个字段会立刻遇到语义冲突：「停用了但正在跑的那一批算什么」、
 * 「恢复时要不要把停用期间漏掉的批次补跑」。两个问题答案不同，就不能共用一个字段。
 *
 * <p><b>真相源在库，不用内存标志</b>：内存标志在重启或双实例后会与库不一致，
 * 而「暂停了却还在跑」是运维最不能接受的错——它比「没暂停成功」更糟，
 * 因为人会据此以为数据已经停住，然后去做别的操作（比如在源库上做 DDL）。
 * 调度器每轮读取停用设置，并在领取任务前读取暂停设置。
 *
 * <p><b>表无行 = 默认启用未暂停</b>：任务清单来自代码里的
 * {@link EtlTaskHandler} 注册表，不是数据库。给每个任务预先插一行反而制造
 * 第二份清单：代码加了新通道而库里没插，就会出现「这个任务在控制页看不到」。
 */
@Service
public class EtlControlService {

    public static final String GLOBAL_CODE = "__GLOBAL__";
    private static final Logger log = LoggerFactory.getLogger(EtlControlService.class);

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final DataSourceRegistry registry;
    private final String db;

    /**
     * 已注册的 ETL 通道（来自 Spring 注入的全部 {@link EtlTaskHandler}）。
     *
     * <p>直接注入处理器列表而不是问 {@code EtlScheduler} 要：
     * 后者只暴露「要跑什么」，不该因为控制页要显示清单而多开一个访问器 ——
     * 那会让「调度器」与「控制台」之间产生一条本不必存在的依赖。
     */
    private final Map<String, EtlTaskHandler> handlers;

    public EtlControlService(DataSourceRegistry registry, DataSourceProperties props,
                            List<EtlTaskHandler> handlers) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getStg();
        this.handlers = new LinkedHashMap<>();
        if (handlers != null) {
            for (EtlTaskHandler h : handlers) {
                if (h != null && h.taskCode() != null) {
                    this.handlers.put(h.taskCode(), h);
                }
            }
        }
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 查询（调度器每个 tick 调一次）
    // ================================================================

    /**
     * 已暂停的通道编码。读取失败时由调度器结束本轮，下次轮询重新读取。
     */
    public Set<String> pausedCodes() {
        return codesWhere("paused");
    }

    /** 已停用的通道编码。语义同 {@link #pausedCodes()} */
    public Set<String> disabledCodes() {
        return codesWhere("enabled");
    }

    private Set<String> codesWhere(String column) {
        Set<String> out = new LinkedHashSet<>();
        String sql = "SELECT task_code FROM " + db + ".job_etl_task_ctrl"
                + " WHERE del_flag = '0' AND " + column + " = ?";
        // column 只取常量 'paused'/'enabled'，不来自外部输入，故可直接拼接；
        // 值仍然走 ? 位置参数
        for (Map<String, Object> r : jdbc().queryForList(sql, "paused".equals(column) ? "1" : "0")) {
            Object v = r.get("task_code");
            if (v != null) {
                out.add(String.valueOf(v));
            }
        }
        return out;
    }

    /**
     * 控制页清单：代码里的通道 ∪ 库里的配置行。
     *
     * <p>并集而不是只取库里：新通道第一次出现时库里没有行，只查库会让它
     * 在控制页消失——而「配置页看不到某个任务」比「看到它但显示默认值」危险得多。
     */
    public Map<String, Object> listTasks() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Map<String, Object>> byCode = new LinkedHashMap<>();
        try {
            for (Map<String, Object> r : jdbc().queryForList("SELECT task_code, task_name, enabled,"
                    + " paused, batch_strategy, pause_by, pause_time, remark"
                    + " FROM " + db + ".job_etl_task_ctrl WHERE del_flag = '0'"
                    + " ORDER BY task_code")) {
                byCode.put(String.valueOf(r.get("task_code")), r);
            }
            out.put("degraded", false);
        } catch (Exception e) {
            log.warn("ETL 控制表不可读：{}", e.getMessage());
            out.put("degraded", true);
            out.put("note", "ETL 控制表不可读（请确认 036_etl_ctrl.sql 已执行）：" + e.getMessage());
        }
        Map<String, Object> global = byCode.remove(GLOBAL_CODE);
        out.put("globalPaused", global != null && "1".equals(String.valueOf(global.get("paused"))));
        // 先按代码注册顺序列出，再把库里多出来的（历史通道）追加在后面
        Set<String> codes = new LinkedHashSet<>(handlers.keySet());
        codes.addAll(byCode.keySet());
        for (String code : codes) {
            Map<String, Object> dbRow = byCode.get(code);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskCode", code);
            m.put("taskName", dbRow == null || dbRow.get("task_name") == null
                    ? code : dbRow.get("task_name"));
            m.put("enabled", dbRow != null && "0".equals(String.valueOf(dbRow.get("enabled"))) ? "0" : "1");
            m.put("paused", dbRow != null && "1".equals(String.valueOf(dbRow.get("paused"))) ? "1" : "0");
            m.put("batchStrategy", dbRow == null || dbRow.get("batch_strategy") == null
                    ? "DAILY" : dbRow.get("batch_strategy"));
            m.put("pauseBy", dbRow == null ? null : dbRow.get("pause_by"));
            m.put("pauseTime", dbRow == null ? null : stamp(dbRow.get("pause_time")));
            m.put("remark", dbRow == null ? null : dbRow.get("remark"));
            m.put("registered", handlers.containsKey(code));
            rows.add(m);
        }
        out.put("rows", rows);
        out.put("total", rows.size());
        return out;
    }

    /**
     * 通道依赖图：节点 = 代码里注册的全部通道，边 = {@code requiredPredecessors()}。
     *
     * <p><b>为什么由后端给图，而不是前端画死：</b>前端写死拓扑是第二份真相 ——
     * 代码里改了依赖（比如某个 fact 新增前置），页面不会跟着变，图就开始骗人。
     * 这里直接吐处理器声明的依赖，图永远和闸门判定用的事实同源。
     * 本接口不查库：拓扑是部署物的一部分，库挂了图也应当能画。
     */
    public Map<String, Object> graph() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Map.Entry<String, EtlTaskHandler> e : handlers.entrySet()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("taskCode", e.getKey());
            // 排序后输出：Set.of 的迭代顺序不稳定，同一张图两次刷新边序不同，
            // 前端按顺序算布局时节点会轻微跳动，看起来像"数据在变"。
            List<String> deps = new ArrayList<>(e.getValue().requiredPredecessors());
            Collections.sort(deps);
            n.put("predecessors", deps);
            nodes.add(n);
        }
        out.put("nodes", nodes);
        out.put("total", nodes.size());
        return out;
    }

    // ================================================================
    // 写：暂停 / 恢复 / 启停
    // ================================================================

    /** 暂停通道的待执行任务。已领取并执行中的任务保留租约，正常结束。 */
    public Map<String, Object> pause(String taskCode, String reason, String actor) {
        String code = trim(taskCode);
        if (code == null || GLOBAL_CODE.equalsIgnoreCase(code)) {
            return fail("请指定通道编码");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        String note = "暂停于 " + LocalDateTime.now().format(STAMP) + "，操作人 " + actor
                + (reason == null || reason.isBlank() ? "" : "；原因：" + reason.trim());
        try {
            ensureCtrlRow(code, actor, now);
            int n = inTransaction(() -> {
                jdbc().update("UPDATE " + db + ".job_etl_task_ctrl SET paused = '1', pause_by = ?,"
                                + " pause_time = ?, remark = ?, update_by = ?, update_time = ?"
                                + " WHERE task_code = ?", actor, now,
                        reason == null || reason.isBlank() ? null : reason.trim(), actor, now, code);
                return jdbc().update("UPDATE " + db + ".job_etl_task SET run_status = 'paused',"
                                + " last_error = ?, update_by = ?, update_time = ?"
                                + " WHERE task_code = ? AND del_flag = '0' AND run_status = 'ready'",
                        note, actor, now, code);
            });
            Map<String, Object> ok = ok("通道已暂停：" + code + "（" + n + " 条待执行任务已暂停，执行中的任务会继续完成）");
            ok.put("pausedRows", n);
            ok.put("taskCode", code);
            return ok;
        } catch (Exception e) {
            log.error("暂停 ETL 任务失败 taskCode={}", code, e);
            Map<String, Object> m = fail("暂停失败：" + e.getMessage());
            m.put("degraded", true);
            m.put("note", "ETL 控制表不可读（请确认 036_etl_ctrl.sql 已执行）");
            return m;
        }
    }

    /**
     * 恢复一个通道。
     *
     * <p>不重置 {@code job_etl_watermark}、不清 {@code attempt_count}：
     * 恢复只是「允许继续」，不是「重跑」。把水位线回退会让已经入仓的行
     * 再入一次，而 ET-01 的「重复行数为 0」判据正是靠水位线。
     *
     * <p>被暂停的任务回到 {@code ready} 并清掉租约 —— 否则 CAS 只认
     * {@code ready AND lease 未过期}，暂停期间被回收器留下的租约会让它永远领不到。
     */
    public Map<String, Object> resume(String taskCode, String actor) {
        String code = trim(taskCode);
        if (code == null || GLOBAL_CODE.equalsIgnoreCase(code)) {
            return fail("请指定通道编码");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            ensureCtrlRow(code, actor, now);
            int n = inTransaction(() -> {
                jdbc().update("UPDATE " + db + ".job_etl_task_ctrl SET paused = '0', pause_by = NULL,"
                                + " pause_time = NULL, update_by = ?, update_time = ? WHERE task_code = ?",
                        actor, now, code);
                return jdbc().update("UPDATE " + db + ".job_etl_task SET run_status = 'ready',"
                                + " lease_owner = NULL, lease_expire_time = NULL, last_error = NULL,"
                                + " update_by = ?, update_time = ?"
                                + " WHERE task_code = ? AND del_flag = '0' AND run_status = 'paused'",
                        actor, now, code);
            });
            Map<String, Object> ok = ok("已恢复任务 " + code + "（" + n + " 条回到 ready）");
            ok.put("resumedRows", n);
            ok.put("taskCode", code);
            return ok;
        } catch (Exception e) {
            log.error("恢复 ETL 任务失败 taskCode={}", code, e);
            Map<String, Object> m = fail("恢复失败：" + e.getMessage());
            m.put("degraded", true);
            m.put("note", "ETL 控制表不可读（请确认 036_etl_ctrl.sql 已执行）");
            return m;
        }
    }

    /** 全局暂停独立于通道开关，且不改写已领取任务的状态或租约。 */
    public Map<String, Object> setGlobalPaused(boolean paused, String actor) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            ensureCtrlRow(GLOBAL_CODE, actor, now);
            jdbc().update("UPDATE " + db + ".job_etl_task_ctrl SET paused = ?, pause_by = ?,"
                            + " pause_time = ?, update_by = ?, update_time = ? WHERE task_code = ?",
                    paused ? "1" : "0", paused ? actor : null, paused ? now : null, actor, now, GLOBAL_CODE);
            return ok(paused ? "已暂停领取新任务，已领取的任务会继续完成" : "已恢复 ETL 调度，各通道按原有设置运行");
        } catch (Exception e) {
            log.error("更新 ETL 全局暂停状态失败", e);
            return fail("更新全局暂停状态失败，请查看服务日志");
        }
    }

    private int inTransaction(IntSupplier update) {
        return new TransactionTemplate(new DataSourceTransactionManager(registry.getResearch()))
                .execute(status -> update.getAsInt());
    }

    /**
     * 任务级启停。
     *
     * <p>停用只影响「以后还登记不登记新批次」，<b>不动已经在队列里的行</b>：
     * 那些行是「上一次已经决定要跑」的事实，把它们的状态改掉会让
     * 「这批到底跑没跑」变得不可查。要立刻停住当前批，用 {@link #pause}。
     */
    public Map<String, Object> toggle(String taskCode, String enabled, String actor) {
        String code = trim(taskCode);
        if (code == null || GLOBAL_CODE.equalsIgnoreCase(code)) {
            return fail("请指定通道编码");
        }
        String flag = "0".equals(trim(enabled)) ? "0" : "1";
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        try {
            ensureCtrlRow(code, actor, now);
            jdbc().update("UPDATE " + db + ".job_etl_task_ctrl SET enabled = ?, update_by = ?,"
                    + " update_time = ? WHERE task_code = ?", flag, actor, now, code);
            Map<String, Object> ok = ok("0".equals(flag)
                    ? "已停用任务 " + code + "（不再登记新批次，历史保留）"
                    : "已启用任务 " + code);
            ok.put("taskCode", code);
            ok.put("enabled", flag);
            return ok;
        } catch (Exception e) {
            log.error("切换 ETL 任务启停失败 taskCode={}", code, e);
            Map<String, Object> m = fail("切换失败：" + e.getMessage());
            m.put("degraded", true);
            m.put("note", "ETL 控制表不可读（请确认 036_etl_ctrl.sql 已执行）");
            return m;
        }
    }

    /**
     * 把一条刚被领取的任务置为 paused（调度器在 claim 后发现该通道已暂停时调用）。
     *
     * <p><b>为什么不禁用 claim 而是「先领再退回」</b>：{@code EtlTaskStore} 是既有接口，
     * 加一个「排除某些 taskCode」的参数要改实现与全部测试；而「领到后立刻退回」
     * 的副作用只是多一次 UPDATE。且这条路只在「暂停」这个非常态下走到。
     *
     * @return true 表示通道仍暂停，而且已释放本次领取的租约
     */
    public boolean markPaused(long taskId, String taskCode, String workerId, String reason) {
        int n = jdbc().update("UPDATE " + db + ".job_etl_task SET run_status = 'paused',"
                        + " last_error = ?, update_time = ?, lease_owner = NULL, lease_expire_time = NULL,"
                        + " start_time = NULL, attempt_count = attempt_count - 1"
                        + " WHERE id = ? AND del_flag = '0' AND run_status = 'running' AND lease_owner = ?"
                        + " AND EXISTS (SELECT 1 FROM " + db + ".job_etl_task_ctrl"
                        + " WHERE task_code = ? AND paused = '1' AND del_flag = '0')",
                reason, Timestamp.valueOf(LocalDateTime.now()), taskId, workerId, taskCode);
        return n > 0;
    }

    /**
     * 保证控制行存在（无则插一行默认值）。
     *
     * <p>「先复活再插入」而不是 `INSERT ... ON DUPLICATE KEY UPDATE`：
     * 后者是 MySQL 专有语法，DM8 报 -2007，两版脚本/代码就分叉了。
     */
    private void ensureCtrlRow(String taskCode, String actor, Timestamp now) {
        int revived = jdbc().update("UPDATE " + db + ".job_etl_task_ctrl"
                + " SET del_flag = '0', del_time = NULL, update_time = ?"
                + " WHERE task_code = ? AND del_flag = '1'", now, taskCode);
        if (revived > 0) {
            return;
        }
        Integer exists = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".job_etl_task_ctrl"
                + " WHERE task_code = ?", Integer.class, taskCode);
        if (exists != null && exists > 0) {
            return;
        }
        EtlTaskHandler h = handlers.get(taskCode);
        try {
            jdbc().update("INSERT INTO " + db + ".job_etl_task_ctrl"
                + " (task_code, task_name, enabled, paused, batch_strategy, create_by, create_time)"
                + " VALUES (?,?, '1', '0', 'DAILY', ?, ?)",
                taskCode, h == null ? taskCode : h.taskCode(), actor, now);
        } catch (DuplicateKeyException e) {
            // 另一请求已创建控制行，调用方仍会更新状态。
        }
    }

    // ================================================================
    // 工具
    // ================================================================

    private static String stamp(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp t) {
            return t.toLocalDateTime().format(STAMP);
        }
        String s = String.valueOf(v);
        return s.length() >= 16 ? s.substring(0, 16).replace('T', ' ') : s;
    }

    private static String trim(String s) {
        if (s == null) {
            return null;
        }
        String v = s.trim();
        return v.isEmpty() ? null : v;
    }

    private static Map<String, Object> ok(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("message", msg);
        return m;
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("message", msg);
        return m;
    }
}

package com.ccr.dq;

import com.ccr.dialect.Dialect;
import com.ccr.dialect.SqlTemplate;
import com.ccr.dialect.SqlTemplateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 6 项 DQ 检查的执行器（任务 T3.3，方案 §6.2）。
 * <p>
 * <b>最重要的行为：单条检查失败不得中断整批，且必须让失败可见。</b>
 * <p>
 * 这里有一个很容易写错的地方：如果某条检查因为列名不存在而抛异常，
 * 而调用方只捕获异常并记一行日志，那么 DQ 报告会显示其余 5 项「0 行」——
 * 运维看到的是"全部通过"。方案 §13「质控引擎 73% 指标 ERROR」正是这么发生的：
 * 106/145 条指标因 {@code Unknown column} 失败，但报表上看起来只是"没有异常"。
 * <p>
 * 因此本类对每条检查独立捕获异常并写入 {@link DqResult#error()}，
 * 让"没能执行"与"执行了且命中 0 行"在结果里截然不同。
 */
@Component
public class DqRunner {

    private static final Logger log = LoggerFactory.getLogger(DqRunner.class);

    private final SqlTemplateRepository templates;
    private final DqProperties props;
    private final com.ccr.config.DataSourceProperties ds;

    /**
     * 通知引擎。可空（setter 注入）：既有 {@code DqRunnerTest} 用三参构造器
     * 造执行器，加参数会连带改测试；而没有通知引擎时质控必须照常出结果。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    public DqRunner(SqlTemplateRepository templates, DqProperties props,
                    com.ccr.config.DataSourceProperties ds) {
        this.templates = templates;
        this.props = props;
        this.ds = ds;
    }

    /**
     * 生产调用入口：schema 与参数全部从配置来，代码里不出现 schema 名。
     * <p>
     * 目标 schema 是配置项，写死在模板里会让换医院改名后整批 DQ 报
     * 「表不存在」，又一次「未执行」伪装成「无异常」。
     */
    public List<DqResult> runAll(Connection conn, Dialect dialect) {
        return runAll(conn, dialect,
                DqTemplateVars.build(props, ds.getResearch().getSchemas()));
    }

    /**
     * 执行全部 6 项检查。
     * <p>
     * 连接由调用方提供：DQ 结果既可能来自 CORE（事实层），也可能来自 DERIVED（派生层），
     * 而完成度取决于哪一层已落地，所以不在这里固定数据源。
     *
     * @param conn      目标库连接（{@code research} 数据源）
     * @param dialect   方言
     * @param tolerateHours 时间窗容忍小时数（入科前 / 出科后），见 {@code dq.obs-before-hours}
     */
    public List<DqResult> runAll(Connection conn, Dialect dialect, Map<String, String> vars) {
        List<DqResult> results = new ArrayList<>(DqCheck.values().length);
        for (DqCheck check : DqCheck.values()) {
            results.add(run(conn, dialect, check, vars));
        }
        // 一批检查跑完且存在阻断项 → 发一次告警。
        //
        // 【为什么只在"有阻断项"时发】质控每天跑，全绿时也发一条，
        // 两周之后没人再看这个通知 —— 而告警的价值全在"它响的时候有事"。
        // 【为什么 bizCode 按天】同一天多次跑质控（手工重跑）不该重复告警；
        // 逐条检查各发一条则会让一次质控产生 6 条通知。
        emitAlert(results);
        return results;
    }

    /**
     * 质控告警投递。
     *
     * <p>整块 try/catch：通知失败不许让一次质控跑失败 ——
     * 质控结果本身就是给运维看的证据，丢掉它比少一条通知严重得多。
     */
    private void emitAlert(List<DqResult> results) {
        try {
            String blocking = blockingReason(results);
            if (blocking == null || notifyEngine == null) {
                return;
            }
            long hit = 0;
            for (DqResult r : results) {
                if (r.blockingViolation()) {
                    hit += r.count();
                }
            }
            java.util.Map<String, Object> ctx = new java.util.LinkedHashMap<>();
            ctx.put("bizType", "DQ");
            ctx.put("bizCode", "DQ-" + java.time.LocalDate.now());
            ctx.put("actor", "system");
            java.util.Map<String, Object> vars = new java.util.LinkedHashMap<>();
            vars.put("ruleCode", "ALL");
            vars.put("ruleName", "全部 " + results.size() + " 项质控检查");
            vars.put("hitCount", hit);
            vars.put("threshold", 0);
            vars.put("errorMsg", blocking);
            ctx.put("vars", vars);
            notifyEngine.emit("DQ_ALERT", ctx);
        } catch (Exception ignored) {
            // 记录在案即可：质控结果已经算出来了，不能因为通知把结果丢掉
            log.warn("质控告警未发出（不影响质控结果）");
        }
    }

    /**
     * 执行单项检查。
     * <p>
     * 任何异常都被转成 {@link DqResult#failed}，<b>不向上抛</b>——这是刻意的：
     * 一条检查因缺列失败，不该让另外 5 条也不出结果。
     */
    public DqResult run(Connection conn, Dialect dialect, DqCheck check, Map<String, String> vars) {
        long start = System.nanoTime();
        String sql = null;
        try {
            SqlTemplate t = templates.get(dialect, "dq_" + check.checkName());
            sql = t.render(vars);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (!rs.next()) {
                    // 聚合查询必然返回一行；没有行说明 SQL 被改成了非聚合形式
                    return DqResult.failed(check, "检查无返回行，SQL 可能非聚合形式", elapsed(start));
                }
                long cnt = rs.getLong("cnt");
                return DqResult.ok(check, cnt, elapsed(start));
            }
        } catch (IllegalStateException e) {
            // 模板缺失：方言目录里没有这条检查
            return DqResult.failed(check, "模板缺失: " + e.getMessage(), elapsed(start));
        } catch (SQLException e) {
            log.warn("DQ 检查 {} 执行失败: {}", check.checkName(), e.getMessage());
            return DqResult.failed(check, sqlStateMessage(e), elapsed(start));
        } catch (RuntimeException e) {
            return DqResult.failed(check, "渲染失败: " + e.getMessage(), elapsed(start));
        }
    }

    /**
     * 把 SQLException 转成可操作的信息。
     * <p>
     * 方案 §6.3 记录的实际故障是 {@code Unknown column}：这类错误在裸 JDBC 里
     * 只给一句英文，运维看不出是哪一层缺了哪一列。这里补上检查名与 SQLState。
     */
    private static String sqlStateMessage(SQLException e) {
        String state = e.getSQLState() == null ? "-" : e.getSQLState();
        // 42S22 = MySQL 列不存在；DM 用 42000 系列，统一按前缀判断
        String hint = "";
        if (state.startsWith("42")) {
            hint = "（SQL 语法/对象不存在：检查该层表或列是否已建）";
        }
        return "SQLState=" + state + " " + e.getMessage() + hint;
    }

    private static long elapsed(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /**
     * 汇总判定：是否允许该批数据通过。
     *
     * @return 阻断原因；{@code null} 表示无阻断项
     */
    public static String blockingReason(List<DqResult> results) {
        List<String> reasons = new ArrayList<>();
        for (DqResult r : results) {
            if (r.blockingViolation()) {
                reasons.add(r.check().checkName() + "=" + r.count());
            }
            if (!r.executed()) {
                // 检查没跑成，不能当作通过——这正是"73% 指标 ERROR 却显示正常"的成因
                reasons.add(r.check().checkName() + "未执行(" + r.error() + ")");
            }
        }
        return reasons.isEmpty() ? null : String.join("; ", reasons);
    }
}

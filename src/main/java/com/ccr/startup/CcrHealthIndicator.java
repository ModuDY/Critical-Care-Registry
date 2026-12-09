package com.ccr.startup;

import com.ccr.config.DeploymentProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlScheduler;
import com.ccr.etl.JdbcEtlTaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 运行期健康检查：数据库可达 + ETL 调度存活。
 *
 * <p><b>为什么不能只依赖默认的 {@code /actuator/health}：</b>
 * Spring 默认只报「应用上下文起来了」，而容器 HEALTHCHECK 用它判定存活。
 * 后果是：目标库挂了、或 ETL 调度线程死掉，容器仍然报 {@code UP}，
 * 编排层不会重启它，运维也看不出异常——数据停更几天都没人知道。
 * 这套系统的全部价值在夜间 ETL，它不跑等于系统在空转。
 *
 * <p><b>检查项与判定口径：</b>
 * <ul>
 *   <li>{@code researchDb}：目标库能否执行一条最轻的语句。
 *       用 {@code SELECT 1} 而不是查业务表——健康检查必须廉价，
 *       且不能因为「某张表还没建」就报 DOWN（那是数据问题，不是可用性问题）。</li>
 *   <li>{@code etlScheduler}：调度线程是否存活。
 *       <b>开发模式（{@code skip-db-checks}）下不参与判定</b>，
 *       因为那种模式本就声明「无库运行」，把它算 DOWN 会让开发环境永远不健康。</li>
 * </ul>
 *
 * <p><b>不在这里做只读校验或 schema 校验：</b>那些是启动自检（{@link StartupVerifier}）
 * 的职责，一次性、失败即拒绝启动。健康检查是高频轮询，必须轻量。
 *
 * <p><b>【2026-12-09 事故后】新增 {@code strandedBatches}：</b>
 * 现场出现「7 个患者」时，容器的健康状态是 <b>UP</b> —— 库可达、调度在跑、
 * 所有 32 个任务都有终态（8 成功 + 24 skipped），从可用性角度看一切正常。
 * 但 4,197 行患者数据正躺在 STG 里无人消费，下游永远读不到。
 * 这是「系统健康但数据不对」的典型：只看 UP/DOWN 的探针永远发现不了，
 * 而它造成的后果（研究样本量从 4,205 掉到 7）比宕机更隐蔽。
 *
 * <p><b>为什么它<b>不</b>参与 UP/DOWN 判定：</b>
 * 搁浅是<b>数据问题</b>，不是<b>可用性问题</b>。把它算成 DOWN 会让容器被反复重启，
 * 而重启不会让搁浅的数据自己跑起来 —— 只会让调度多跑几轮空转，
 * 期间还在写库。所以这里只把它作为明细暴露出去（{@code /actuator/health} 可读），
 * 并打 WARN 日志，由运维或外部告警按明细判定。
 *
 * <p><b>查询失败也不判 DOWN：</b>与上面同理，且这一项是"附加信息"。
 * 若因为它把整体拉成 DOWN，就变成了「多了一个观测手段反而更容易误报宕机」。
 */
@Component("ccrHealth")
public class CcrHealthIndicator implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(CcrHealthIndicator.class);

    /** 健康检查的超时上限：超过就算不健康，不能让它自己把探针拖死 */
    private static final int TIMEOUT_SECONDS = 3;

    private final DataSourceRegistry registry;
    private final EtlScheduler scheduler;
    private final DeploymentProperties deploy;
    private final JdbcEtlTaskStore taskStore;

    public CcrHealthIndicator(DataSourceRegistry registry, EtlScheduler scheduler,
                              DeploymentProperties deploy, JdbcEtlTaskStore taskStore) {
        this.registry = registry;
        this.scheduler = scheduler;
        this.deploy = deploy;
        this.taskStore = taskStore;
    }

    @Override
    public Health health() {
        // 开发模式：明确标注「未连接数据库」，状态仍为 UP。
        // 若这里报 DOWN，开发环境会永远显示不健康，等于让仪表盘失去意义。
        if (deploy.isSkipDbChecks()) {
            return Health.up()
                    .withDetail("mode", "skip-db-checks")
                    .withDetail("note", "开发模式：数据库自检已跳过，此状态不代表生产可用性")
                    .build();
        }

        Health.Builder b = Health.up();
        boolean dbOk = checkDb(b);
        boolean etlOk = checkScheduler(b);
        // 搁浅检查只写明细，不参与 UP/DOWN —— 理由见类注释
        if (dbOk) {
            checkStranded(b);
        }
        if (!dbOk || !etlOk) {
            b.down();
        }
        return b.build();
    }

    /**
     * 把「下游被跳过」的批次作为明细暴露出来。不参与 UP/DOWN 判定。
     *
     * <p>只在库可达时调用（{@code dbOk}）：库不可达时这一段必然失败，
     * 再试一次没有意义，且会让 unreachable 的日志翻倍。
     */
    private void checkStranded(Health.Builder b) {
        try {
            var stranded = taskStore.strandedBatches();
            if (stranded.isEmpty()) {
                b.withDetail("strandedBatches", 0);
                return;
            }
            int total = stranded.values().stream().mapToInt(Integer::intValue).sum();
            b.withDetail("strandedBatches", total);
            b.withDetail("strandedDetail", stranded);
            // 只打一次摘要，不打全量 —— 容器日志被高频轮询刷满就没人看了
            log.warn("健康检查：{} 个批次存在「下游被跳过」通道（共 {} 条），"
                            + "这些批次的 STG 数据正在搁浅，下游不会消费。"
                            + "明细 {}。核对方式：deploy/sql/*/050_stranded_check.sql 判据 4",
                    stranded.size(), total, stranded);
        } catch (RuntimeException e) {
            // 附加信息查不到不该影响可用性判定；但要留下痕迹，否则"没报"会被当成"没问题"
            log.warn("健康检查：搁浅批次查询失败（不影响 UP/DOWN）：{}", one(e));
            b.withDetail("strandedBatches", "unknown: " + one(e));
        }
    }

    /** 目标库能否执行一条最轻的语句 */
    private boolean checkDb(Health.Builder b) {
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement()) {
            st.setQueryTimeout(TIMEOUT_SECONDS);
            st.execute("SELECT 1");
            b.withDetail("researchDb", "reachable");
            return true;
        } catch (SQLException | RuntimeException e) {
            log.warn("健康检查：目标库不可达 - {}", e.toString());
            b.withDetail("researchDb", "unreachable: " + one(e));
            return false;
        }
    }

    /** ETL 调度线程是否存活 */
    private boolean checkScheduler(Health.Builder b) {
        if (scheduler.isRunning()) {
            b.withDetail("etlScheduler", "running");
            return true;
        }
        // 未运行不一定是故障：可能是「应用已启动但尚未触发 start()」的短暂窗口。
        // 但持久未运行就意味着数据不会更新，必须让编排层看到。
        log.warn("健康检查：ETL 调度未在运行");
        b.withDetail("etlScheduler", "not running");
        return false;
    }

    private static String one(Throwable e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}

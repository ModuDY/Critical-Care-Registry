package com.ccr.startup;

import com.ccr.config.DeploymentProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlScheduler;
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
 */
@Component("ccrHealth")
public class CcrHealthIndicator implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(CcrHealthIndicator.class);

    /** 健康检查的超时上限：超过就算不健康，不能让它自己把探针拖死 */
    private static final int TIMEOUT_SECONDS = 3;

    private final DataSourceRegistry registry;
    private final EtlScheduler scheduler;
    private final DeploymentProperties deploy;

    public CcrHealthIndicator(DataSourceRegistry registry, EtlScheduler scheduler,
                              DeploymentProperties deploy) {
        this.registry = registry;
        this.scheduler = scheduler;
        this.deploy = deploy;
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
        if (!dbOk || !etlOk) {
            b.down();
        }
        return b.build();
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

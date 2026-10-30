package com.ccr.db;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.PoolConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 三个数据源的连接池持有者（任务 T1.3）。
 * <p>
 * 为什么不用 Spring 的 {@code DataSourceAutoConfiguration}：本项目是配置驱动的多数据源，
 * 且<b>允许无库启动</b>（{@code deployment.skip-db-checks=true} 的开发模式）。
 * 自动配置会在启动时就建池，开发模式下会直接失败。
 * <p>
 * 因此这里采用<b>惰性建池</b>：只有真正取连接时才创建，跳过自检的开发模式全程不碰数据库。
 */
@Component
public class DataSourceRegistry {

    private static final Logger log = LoggerFactory.getLogger(DataSourceRegistry.class);

    /** 与配置文件中的键一致，勿随意改名 */
    public static final String ICU = "icu";
    public static final String DOCTOR = "doctor";
    public static final String RESEARCH = "research";

    private final DataSourceProperties props;
    private final Map<String, HikariDataSource> pools = new ConcurrentHashMap<>();

    public DataSourceRegistry(DataSourceProperties props) {
        this.props = props;
    }

    /**
     * 取名对应的数据源。首次调用时才建池并启动。
     *
     * @throws IllegalStateException url 未配置时快速失败，而不是让 Hikari 抛出难以定位的异常
     */
    public DataSource get(String name) {
        return pools.computeIfAbsent(name, this::build);
    }

    public DataSource getIcu() { return get(ICU); }

    public DataSource getDoctor() { return get(DOCTOR); }

    public DataSource getResearch() { return get(RESEARCH); }

    /** 已创建的池数量，供测试断言「惰性」确实生效 */
    public int poolCount() {
        return pools.size();
    }

    private HikariDataSource build(String name) {
        String url;
        String user;
        String pwd;
        PoolConfig pool;
        boolean readOnly;

        switch (name) {
            case ICU -> {
                url = props.getIcu().getUrl();
                user = props.getIcu().getUsername();
                pwd = props.getIcu().getPassword();
                pool = props.getIcu().getPool();
                // 源库只读必须在连接层强制，不能只靠「代码里没人写」这种约定
                readOnly = true;
            }
            case DOCTOR -> {
                url = props.getDoctor().getUrl();
                user = props.getDoctor().getUsername();
                pwd = props.getDoctor().getPassword();
                pool = props.getDoctor().getPool();
                readOnly = true;
            }
            case RESEARCH -> {
                url = props.getResearch().getUrl();
                user = props.getResearch().getUsername();
                pwd = props.getResearch().getPassword();
                pool = props.getResearch().getPool();
                readOnly = false;
            }
            default -> throw new IllegalArgumentException("未知数据源: " + name);
        }

        // 明确报错，而不是把空 URL 交给驱动去抛一句看不懂的话
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("数据源 " + name + " 的 url 未配置，无法建立连接池");
        }

        HikariConfig hc = new HikariConfig();
        hc.setPoolName("ccr-" + name);
        hc.setJdbcUrl(url);
        hc.setUsername(user);
        hc.setPassword(pwd);
        hc.setReadOnly(readOnly);
        hc.setMaximumPoolSize(pool.getMaxSize());
        hc.setMinimumIdle(Math.min(pool.getMinIdle(), pool.getMaxSize()));
        hc.setConnectionTimeout(pool.getConnectionTimeoutMs());

        log.info("建立连接池 {}: max={} minIdle={} readOnly={}",
                hc.getPoolName(), hc.getMaximumPoolSize(), hc.getMinimumIdle(), readOnly);

        // 构造即启动：库不可达时在这里快速失败，而不是等到第一次业务查询
        return new HikariDataSource(hc);
    }

    @PreDestroy
    public void close() {
        pools.forEach((name, ds) -> {
            try {
                ds.close();
                log.info("已关闭连接池 ccr-{}", name);
            } catch (RuntimeException e) {
                log.warn("关闭连接池 ccr-{} 失败: {}", name, e.getMessage());
            }
        });
        pools.clear();
    }
}

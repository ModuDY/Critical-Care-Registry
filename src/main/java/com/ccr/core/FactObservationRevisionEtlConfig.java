package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 观测修订层通道注册；数据库连接保持惰性，支持无库演示启动。
 *
 * <p>与 {@link FactObservationEtlConfig} 分开成两个配置类而不是塞进同一个：
 * 两者生命周期独立——修订层失败不该影响事实层（事实层是统计的唯一来源），
 * 分开后「哪一层没跑」从任务表就能直接看出来，
 * 不必去读同一条通道的日志才知道失败发生在哪一段。
 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class FactObservationRevisionEtlConfig {

    @Bean
    public FactObservationRevisionLoader factObservationRevisionLoader(
            DataSourceProperties props, DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        String src = props.getIcu().getSchema();
        boolean mysql = isMysql(props.getIcu().getUrl());
        // 用 ETL 池而不是 research 池：research 的 socketTimeout 是站点给的 15 秒，
        // 按「页面查询要快速失败」定的。按患者读 history 的查询形状不受此约束，
        // 但同一条链路上不应出现两套超时语义。
        return new FactObservationRevisionLoader(registry::getEtl, db, src, mysql);
    }

    @Bean
    public EtlTaskHandler etlFactObservationRevision(FactObservationRevisionLoader loader) {
        return new FactObservationRevisionHandler(loader);
    }

    private static boolean isMysql(String url) {
        return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
    }
}

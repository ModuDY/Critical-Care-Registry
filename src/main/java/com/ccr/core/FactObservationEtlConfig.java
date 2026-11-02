package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 观测事实通道注册；数据库连接保持惰性，支持无库演示启动。 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class FactObservationEtlConfig {

    @Bean
    public FactObservationLoader factObservationLoader(DataSourceProperties props,
                                                       DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        // 用 ETL 池而不是 research 池：research 的 socketTimeout 是站点给的 15 秒，
        // 这是按「页面查询要快速失败」定的。装载 2 万行一批在负载下会超过 15 秒，
        // 用 research 池会导致「装到一半 Socket error」——已在 obs3.log 里真实发生。
        return new FactObservationLoader(registry::getEtl, db, mysql);
    }

    @Bean
    public EtlTaskHandler etlFactObservation(FactObservationLoader loader) {
        return new FactObservationHandler(loader);
    }

    private static boolean isMysql(String url) {
        return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
    }
}

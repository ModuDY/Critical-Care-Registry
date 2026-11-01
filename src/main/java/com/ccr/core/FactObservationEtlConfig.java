package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 观测事实通道注册；数据库连接保持惰性，支持无库演示启动。 */
@Configuration
public class FactObservationEtlConfig {

    @Bean
    public FactObservationLoader factObservationLoader(DataSourceProperties props,
                                                       DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        return new FactObservationLoader(registry::getResearch, db, mysql);
    }

    @Bean
    public EtlTaskHandler etlFactObservation(FactObservationLoader loader) {
        return new FactObservationHandler(loader);
    }

    private static boolean isMysql(String url) {
        return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
    }
}

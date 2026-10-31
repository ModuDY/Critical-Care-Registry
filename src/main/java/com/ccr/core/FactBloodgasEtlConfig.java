package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 血气事实通道注册；数据库连接保持惰性，支持无库演示启动。 */
@Configuration
public class FactBloodgasEtlConfig {

    @Bean
    public FactBloodgasLoader factBloodgasLoader(DataSourceProperties props,
                                                 DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        return new FactBloodgasLoader(registry::getResearch, db, mysql);
    }

    @Bean
    public EtlTaskHandler etlFactBloodgas(FactBloodgasLoader loader) {
        return new FactBloodgasHandler(loader);
    }

    private static boolean isMysql(String url) {
        return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
    }
}

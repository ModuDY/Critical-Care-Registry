package com.ccr.derived;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 派生层通道注册；连接保持惰性，支持无库演示启动。 */
@Configuration
public class DerivedEtlConfig {

    @Bean
    public DerivedSofaLoader derivedSofaLoader(DataSourceProperties props,
                                               DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        // 派生层要扫 fact_score / fact_bloodgas 全量，单条语句可能远超 15 秒，
        // 必须走 socketTimeout 放宽到 10 分钟的 ETL 池（同 FactObservationLoader）
        return new DerivedSofaLoader(registry::getEtl, db);
    }

    @Bean
    public EtlTaskHandler etlDerivedSofa(DerivedSofaLoader loader) {
        return new DerivedSofaHandler(loader);
    }
}

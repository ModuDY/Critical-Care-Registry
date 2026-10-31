package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** LIS 白名单通道注册；源库只读，目标库只在任务执行时连接。 */
@Configuration
public class DimLabItemEtlConfig {

    @Bean
    public DimLabItemLoader dimLabItemLoader(DataSourceProperties props, DataSourceRegistry registry) {
        return new DimLabItemLoader(registry::getIcu, registry::getResearch,
                props.getIcu().getSchema(), props.getResearch().getSchemas().getCore());
    }

    @Bean
    public EtlTaskHandler etlDimLabItems(DimLabItemLoader loader) {
        return new DimLabItemHandler(loader);
    }
}

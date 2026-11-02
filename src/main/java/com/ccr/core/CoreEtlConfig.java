package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * CORE 维表通道的注册（任务 T2.3 / T2.4 接入调度）。
 *
 * <p><b>执行顺序不在这里控制，也不要加 {@code @Order}：</b>
 * 实测 {@code @Order} 标在 {@code @Bean} 方法上对「注入 {@code List} 的顺序」不生效——
 * 把它从 200 改成 -200，顺序一点没变；而把两个配置类的注册顺序对调，
 * CORE 会立刻从第 11 位跳到第 1 位。也就是说顺序完全取决于
 * {@code @Configuration} 的扫描顺序（类名），在生产环境里
 * {@code com.ccr.core.CoreEtlConfig} 恰好排在 {@code com.ccr.etl.stg.StgEtlConfig} 前面，
 * 反而是 CORE 先跑。
 *
 * <p>真正的顺序保证在 {@code EtlScheduler} 构造时按
 * {@code EtlTaskHandler.requiredPredecessors()} 做拓扑排序。
 * 那样即使 Bean 顺序变了、即使将来换容器，顺序都是确定的。
 * 这里的 {@code @Bean} 只负责「注册」，不承担「排序」。
 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class CoreEtlConfig {

    @Bean
    public CoreDimLoader coreDimLoader(DataSourceProperties props, DataSourceRegistry registry,
                                       HmacHasher hasher) {
        String db = props.getResearch().getSchemas().getCore();
        // 传 Supplier 而不是 registry.getEtl()：后者构造即建池连库，
        // 会让 skip-db-checks 的开发模式直接启动失败。
        // 用 ETL 池（socketTimeout 10 分钟）而不是 research 池（站点给的 15 秒）：
        // CORE 要从 STG 扫住批患者与停留，长语句会超过 15 秒。
        return new CoreDimLoader(registry::getEtl, db, hasher);
    }

    @Bean
    public EtlTaskHandler etlCoreDims(CoreDimLoader loader) {
        return new CoreDimHandler(loader);
    }
}

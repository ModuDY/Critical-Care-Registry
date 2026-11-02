package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 出入量事实通道注册（入量 / 出量）。
 *
 * <p><b>两条通道独立，不合并：</b>调度器按 {@code taskCode} 领取任务，
 * 入量与出量各自声明前置、各自对账。合成一个「出入量」通道会让入量事实
 * 被迫等待出量（或反之），一侧装载失败拖死另一侧本来无关的链路。
 * 数据库连接保持惰性，支持无库演示启动。
 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class FactIoEtlConfig {

    @Bean
    public FactInputLoader factInputLoader(DataSourceProperties props,
                                           DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        // 走 ETL 池：出入量源 1,260 万行、逐块提交，长语句会超过 15 秒 socketTimeout
        return new FactInputLoader(registry::getEtl, db, mysql);
    }

    @Bean
    public FactOutputLoader factOutputLoader(DataSourceProperties props,
                                             DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        // 走 ETL 池：理由同 fact_input
        return new FactOutputLoader(registry::getEtl, db, mysql);
    }

    @Bean
    public EtlTaskHandler etlFactInput(FactInputLoader loader) {
        return new FactInputHandler(loader);
    }

    @Bean
    public EtlTaskHandler etlFactOutput(FactOutputLoader loader) {
        return new FactOutputHandler(loader);
    }

    /**
     * 用药事实（T3.2 的第三张表）。
     *
     * <p>单独一个装载器而不是并入出入量：药品读的是
     * {@code stg_advice_execute_drug} + {@code stg_advice_execute} 两表拼接，
     * 与出入量的「一表搬运」毫无共用逻辑（详见 {@code FactMedicationLoader} 类注释）。
     */
    @Bean
    public FactMedicationLoader factMedicationLoader(DataSourceProperties props,
                                                     DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        // 走 ETL 池：药品明细 184 万行、逐块提交，长语句会超过 15 秒 socketTimeout
        return new FactMedicationLoader(registry::getEtl, db, mysql);
    }

    @Bean
    public EtlTaskHandler etlFactMedication(FactMedicationLoader loader) {
        return new FactMedicationHandler(loader);
    }

    private static boolean isMysql(String url) {
        return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
    }
}

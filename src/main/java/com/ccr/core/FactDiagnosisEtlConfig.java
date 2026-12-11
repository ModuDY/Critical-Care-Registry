package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DiagnosisProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 诊断事实通道注册（{@code etl_fact_diagnosis}）。
 *
 * <p><b>为什么单独开一个配置类，而不并进 {@link FactIoEtlConfig}：</b>
 * 那个类名叫 Io，实际已经塞过用药（{@code fact_medication}），再加诊断会让
 * 「按类名找通道」彻底失效。改它的名字会牵动别人的引用，新开一个类更干净，
 * 也让 {@code etl_fact_diagnosis} 的 Bean 归属一眼可查。
 *
 * <p>数据库连接保持惰性（{@code registry::getEtl}），支持无库演示启动。
 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class FactDiagnosisEtlConfig {

    @Bean
    public FactDiagnosisLoader factDiagnosisLoader(DataSourceProperties props,
                                                   DataSourceRegistry registry,
                                                   DiagnosisProperties diagnosis) {
        String db = props.getResearch().getSchemas().getCore();
        boolean mysql = isMysql(props.getResearch().getUrl());
        // 走 ETL 池：诊断本批 7 万级行、逐块提交，
        // 且装载期要全表读 dim_stay 与主要诊断候选，用业务池会撞 15 秒 socketTimeout
        //
        // 【diagnosis 必填，不做成 setter 或可选参数】可选就意味着有一条路径会用
        // 「没有配置」的状态跑，而那个状态正是 is_primary 全 '0' 的 bug 形态
        // （2026-12 队列页主要诊断覆盖 0/148 就是这么来的）。
        return new FactDiagnosisLoader(registry::getEtl, db, mysql, diagnosis);
    }

    @Bean
    public EtlTaskHandler etlFactDiagnosis(FactDiagnosisLoader loader) {
        return new FactDiagnosisHandler(loader);
    }

    private static boolean isMysql(String url) {
        return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
    }
}

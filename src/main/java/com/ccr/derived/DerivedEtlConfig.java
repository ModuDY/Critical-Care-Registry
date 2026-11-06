package com.ccr.derived;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 派生层通道注册；连接保持惰性，支持无库演示启动。 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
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

    /**
     * KDIGO 分期：肌酐来自 fact_lab、尿量来自 fact_output、体重来自 fact_observation。
     *
     * <p>算法（{@link KdigoStage}）早已实现且有 20+ 用例，但一直没有装载器，
     * 因此 {@code derived_kdigo} 一直是 0 行——清单上打着 ✅ 却产不出任何结果。
     * 本轮把取数与装载补上，让这条链路真正可用。
     */
    @Bean
    public DerivedKdigoLoader derivedKdigoLoader(DataSourceProperties props,
                                                 DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        // 肌酐编码按站点取：两院 LIS 编码体系完全不同（A 院 502338、B 院 100210），
        // 取数范围配置 lisSofaCodes 的第二项之外，肌酐固定是三片里的最后一项。
        // 写死会让另一个院一条都取不到，而结果只显示「缺项」。
        java.util.List<String> codes = props.getIcu().getLisSofaCodes();
        String creatinineCode = codes.size() >= 3 ? codes.get(2) : null;
        return new DerivedKdigoLoader(registry::getEtl, db, creatinineCode);
    }

    @Bean
    public EtlTaskHandler etlDerivedKdigo(DerivedKdigoLoader loader) {
        return new DerivedKdigoHandler(loader);
    }

    /**
     * APACHE II：12 项生理分来自观测/血气/检验/评分四处。
     *
     * <p>与 KDIGO 同理，算法（{@link Apache2Score}）早已实现且有完整用例，
     * 但一直没有装载器，{@code derived_apache2} 两侧都是 0 行。
     * 本轮把取数补上，并如实标出无数据来源的 4–5 项。
     */
    @Bean
    public DerivedApache2Loader derivedApache2Loader(DataSourceProperties props,
                                                     DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        java.util.List<String> codes = props.getIcu().getLisSofaCodes();
        String creatinineCode = codes.size() >= 3 ? codes.get(2) : null;
        return new DerivedApache2Loader(registry::getEtl, db, creatinineCode);
    }

    @Bean
    public EtlTaskHandler etlDerivedApache2(DerivedApache2Loader loader) {
        return new DerivedApache2Handler(loader);
    }

    /**
     * 液体平衡（课题 2）：入量取 fact_input、出量取 fact_output。
     *
     * <p>与前三张派生表不同，本表<b>不需要站点编码配置</b>：
     * 出入量的方向由 {@code dim_item.io_type} 决定，已在事实层分流，
     * 派生层直接读两张事实表即可。这也是它最先接通的原因——零新增外部依赖。
     */
    @Bean
    public DerivedFluidLoader derivedFluidLoader(DataSourceProperties props,
                                                 DataSourceRegistry registry) {
        String db = props.getResearch().getSchemas().getCore();
        // 出入量合计 127 万行，与 SOFA 扫 fact_score 全量同理，
        // 必须走 socketTimeout 放宽到 10 分钟的 ETL 池
        return new DerivedFluidLoader(registry::getEtl, db);
    }

    @Bean
    public EtlTaskHandler etlDerivedFluid(DerivedFluidLoader loader) {
        return new DerivedFluidHandler(loader);
    }
}

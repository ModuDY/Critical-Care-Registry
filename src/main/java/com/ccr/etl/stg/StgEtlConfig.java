package com.ccr.etl.stg;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.gateway.ObservationGateway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * STG 抽取通道的注册（任务 T2.5）。
 * <p>
 * <b>为什么用配置类集中声明，而不是给十三张表各写一个 {@code @Component}：</b>
 * 十三个 handler 之间除了映射对象没有任何区别，写成十三个类会让「新增一张 STG 表」
 * 变成「建类 + 改注册」两步，都可能漏。这里每个通道仍是一个独立 {@code @Bean}，
 * 但由 {@link StgMappings} 的工厂方法产出，新增表只需改映射与 DDL。
 *
 * <p><b>为什么还原成逐个 @Bean 而不是返回 List：</b>
 * Spring 注入 {@code List<EtlTaskHandler>} 时只收集「本身类型可赋给 EtlTaskHandler」
 * 的 Bean。一个 {@code List<StgTableHandler>} 类型的 Bean 不会被自动展开成元素，
 * 调度器会收到空列表——所有通道静默不执行，且启动不报错。
 * 这是最容易在「看起来更简洁」的重构里踩的坑。
 *
 * <p><b>抽取器共享一个实例：</b>它只持有库名与方言标志，无状态；
 * 对账缓存放在各自 handler 里，互不干扰。
 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class StgEtlConfig {

    /**
     * 十三个通道共用一个无状态抽取器。
     * <p>
     * 传 registry 而不是 {@code registry.getResearch()}：后者在 Bean 构造时就会建池连库，
     * 让「无库可连」的开发模式直接启动失败。抽取器内部转成 Supplier，取连接时才求值。
     */
    @Bean
    public StgExtractor stgExtractor(DataSourceProperties props, DataSourceRegistry registry,
                                     com.ccr.config.EtlProperties etlProps) {
        // 带上 etl.batch-size：它此前对 STG 抽取完全不生效（只有校验在读），
        // 运维把 50000 改成 5000 想减轻源库压力时，实际上一点没变。
        return StgExtractor.from(props, registry, etlProps);
    }

    // 以下十三个通道各一个 Bean。taskCode 形如 etl_stg_observe_module_item_record，
    // 与表名一致，便于从任务表反查。
    @Bean
    public EtlTaskHandler etlStgObserve(StgExtractor ex, ObjectProvider<ObservationGateway> gateway) {
        return new StgTableHandler(StgMappings.observe(), ex) {
            @Override
            protected Reconciliation extract(EtlTask task) throws Exception {
                ObservationGateway configured = gateway.getIfAvailable();
                return configured != null && configured.enabled() ? configured.execute(task) : super.extract(task);
            }
        };
    }

    @Bean
    public EtlTaskHandler etlStgIo(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.io(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgMeasure(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.measure(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgCrrt(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.crrt(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgEcmo(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.ecmo(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgAbs(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.abs(), ex);
    }

    /**
     * LIS 通道，项目编码按站点配置。
     * <p>
     * <b>为什么这里必须注入配置而不是直接调 {@code StgMappings.lis()}：</b>
     * 两院的 LIS 项目编码体系完全不同，实测 A 院是 502227/502330/502338，
     * B 院是 200050/100010/100210，两者毫无交集也无法互推。
     * 写死 A 院编码的后果不是报错，而是 B 院<b>一行都取不到</b>——
     * scope 机制会让对账报「通过 0 = 0」（范围外 2,282 万行如实报告，等式确实闭合），
     * fact_lab 从此永久为空，SOFA 的凝血/肝/肾三项全部缺失且不报警。
     * 这类「静默地什么都没取」比丢数据更难发现，所以编码必须由部署方显式给出。
     */
    @Bean
    public EtlTaskHandler etlStgLis(StgExtractor ex, DataSourceProperties props) {
        return StgTableHandler.forTable(
                StgMappings.lis(props.getIcu().getLisSofaCodes()), ex);
    }

    @Bean
    public EtlTaskHandler etlStgPatientInfo(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.patientInfo(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgAdvice(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.advice(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgAdviceDrug(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.adviceDrug(), ex);
    }

    @Bean
    public EtlTaskHandler etlStgTube(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.tube(), ex);
    }

    /**
     * 文书评分（第 11 张 STG 表）。
     * <p>
     * 不能漏：{@link com.ccr.core.CoreDimHandler} 的前置依赖由
     * {@link StgMappings#all()} 派生，少注册这一个，CORE 会因「依赖未注册的通道」
     * 在启动期直接抛异常；即便闸门放宽，GCS/RASS 一类评分也会整批缺失。
     */
    @Bean
    public EtlTaskHandler etlStgDocScore(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.docScore(), ex);
    }

    /**
     * 诊断（第 13 张 STG 表，源 {@code patient_info_diagnosis}）。
     * <p>
     * 方法名 {@code etlStgDiagnosis} 就是任务号 {@code etl_stg_diagnosis}
     * （{@link StgTableHandler#taskCode()} 按「前缀 + 表名」拼），
     * 与其余通道同一规律，便于从任务表反查是哪张 STG 表。
     * <p>
     * 不能漏：{@link com.ccr.core.CoreDimHandler} 的前置依赖由
     * {@link StgMappings#all()} 派生，少注册这一个，CORE 会因「依赖未注册的通道」
     * 在启动期直接抛异常。反过来说，注册了但映射没进 {@code all()}，
     * CORE 就会在诊断还没搬的情况下开跑——那时诊断列为空但没人报错。
     */
    @Bean
    public EtlTaskHandler etlStgDiagnosis(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.diagnosis(), ex);
    }
}

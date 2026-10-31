package com.ccr.etl.stg;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * STG 抽取通道的注册（任务 T2.5）。
 * <p>
 * <b>为什么用配置类集中声明，而不是给十张表各写一个 {@code @Component}：</b>
 * 十个 handler 之间除了映射对象没有任何区别，写成十个类会让「新增一张 STG 表」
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
public class StgEtlConfig {

    /**
     * 十个通道共用一个无状态抽取器。
     * <p>
     * 传 registry 而不是 {@code registry.getResearch()}：后者在 Bean 构造时就会建池连库，
     * 让「无库可连」的开发模式直接启动失败。抽取器内部转成 Supplier，取连接时才求值。
     */
    @Bean
    public StgExtractor stgExtractor(DataSourceProperties props, DataSourceRegistry registry) {
        return StgExtractor.from(props, registry);
    }

    // ---------- 十张 STG 表各一个通道 ----------
    // taskCode 形如 etl_stg_observe_module_item_record，与表名一致，便于从任务表反查

    @Bean
    public EtlTaskHandler etlStgObserve(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.observe(), ex);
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

    @Bean
    public EtlTaskHandler etlStgLis(StgExtractor ex) {
        return StgTableHandler.forTable(StgMappings.lis(), ex);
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
}

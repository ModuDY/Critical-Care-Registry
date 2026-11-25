package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 字典同步通道注册（检验 / 血气 / 观测）。
 *
 * <p><b>通道各自独立，不合并成一个 Bean：</b>
 * 调度器按 {@code taskCode} 领取任务，事实层也要按标识声明前置。
 * 合成一个「字典同步」通道看似省事，但会让检验事实被迫等待血气字典成功
 * （或反之），一侧字典读取失败就拖死另一条本来完全无关的事实链路。
 *
 * <p><b>任务标识沿用 {@code etl_dim_lab_items}：</b>它已经写在
 * {@code FactLabHandler.requiredPredecessors()} 与历史任务表里，
 * 改名会让已有批次的前置判定全部失效。
 */
@Configuration
@com.ccr.config.DbBoundEtlConfig
public class DimItemEtlConfig {

    public static final String LAB_TASK_CODE = "etl_dim_lab_items";
    public static final String ABS_TASK_CODE = "etl_dim_abs_items";
    public static final String OBSERVE_TASK_CODE = "etl_dim_observe_items";
    public static final String IO_TASK_CODE = "etl_dim_io_items";
    /**
     * 药品字典通道。
     *
     * <p>源 {@code config_drug} 有 14,983 行（实测 A 院存在）。
     * {@code fact_medication} 用它把 {@code drug_code} 补成可读名称与 {@code item_id}；
     * 但<b>不是前置阻塞项</b>：{@code drug_code} 行级命中 97%，
     * 剩下 3% 是「{@code NS48ml+多巴胺2mg}」这类配方串，永远对不上字典。
     * 因此事实层允许 {@code item_id} 为空，字典缺失只影响名称显示，不影响装载。
     */
    public static final String DRUG_TASK_CODE = "etl_dim_drug_items";

    @Bean
    public DimItemDictionaryLoader dimLabItemLoader(DataSourceProperties props,
                                                    DataSourceRegistry registry) {
        // 传入站点 LIS 取数编码：源 config_lis_item 不完整（A 院缺总胆红素与肌酐、
        // B 院缺总胆红素），不补进字典会让 fact_lab 把这两项整片判成「非白名单」过滤。
        // 详见 DimItemDictionaryLoader#requiredItemCodes 的注释。
        return new DimItemDictionaryLoader(registry::getIcu, registry::getEtl,
                props.getIcu().getSchema(), props.getResearch().getSchemas().getCore(),
                DimLabItemLoader.SOURCE_MODULE,
                new java.util.LinkedHashSet<>(props.getIcu().getLisSofaCodes()));
    }

    @Bean
    public DimItemDictionaryLoader dimAbsItemLoader(DataSourceProperties props,
                                                    DataSourceRegistry registry) {
        return new DimItemDictionaryLoader(registry::getIcu, registry::getEtl,
                props.getIcu().getSchema(), props.getResearch().getSchemas().getCore(),
                DimAbsItemLoader.SOURCE_MODULE);
    }

    @Bean
    public DimItemDictionaryLoader dimObserveItemLoader(DataSourceProperties props,
                                                        DataSourceRegistry registry) {
        return new DimItemDictionaryLoader(registry::getIcu, registry::getEtl,
                props.getIcu().getSchema(), props.getResearch().getSchemas().getCore(),
                DimObserveItemLoader.SOURCE_MODULE);
    }

    @Bean
    public DimItemDictionaryLoader dimIoItemLoader(DataSourceProperties props,
                                                   DataSourceRegistry registry) {
        return new DimItemDictionaryLoader(registry::getIcu, registry::getEtl,
                props.getIcu().getSchema(), props.getResearch().getSchemas().getCore(),
                DimIoItemLoader.SOURCE_MODULE);
    }

    @Bean
    public EtlTaskHandler etlDimLabItems(DimItemDictionaryLoader dimLabItemLoader) {
        // 【lab 字典必须声明依赖 LIS 的 STG 通道】
        //
        // 它不是「只读源库配置表」那么纯粹：取数白名单里源字典缺的编码
        // （B 院 100010 总胆红素、A 院 502330/502338），名称要从
        // stg_patient_info_lis_item 里读。STG 还没搬完时它必然失败。
        //
        // 实测（B 院 2026-11-25 首轮）：lab 字典先于 LIS 抽取完成执行，
        // 报「100010 既不在源字典也不在 STG」，随即 fact_lab / kdigo / apache2
        // 三个下游全部因「前置未成功」跳过——一条字典报错打断整条实验室链。
        // 声明依赖后由调度器拓扑排序保证顺序，不再靠注册顺序碰运气。
        //
        // 通道号按「etl_ + STG 表名」拼（见 StgTableHandler#taskCode），
        // 故这里只需表名，不构造完整映射（那要求站点已配好三个 LIS 编码）。
        return new DimItemDictionaryHandler(dimLabItemLoader, LAB_TASK_CODE,
                java.util.Set.of("etl_stg_patient_info_lis_item"));
    }

    @Bean
    public EtlTaskHandler etlDimAbsItems(DimItemDictionaryLoader dimAbsItemLoader) {
        return new DimItemDictionaryHandler(dimAbsItemLoader, ABS_TASK_CODE);
    }

    @Bean
    public EtlTaskHandler etlDimObserveItems(DimItemDictionaryLoader dimObserveItemLoader) {
        return new DimItemDictionaryHandler(dimObserveItemLoader, OBSERVE_TASK_CODE);
    }

    @Bean
    public EtlTaskHandler etlDimIoItems(DimItemDictionaryLoader dimIoItemLoader) {
        return new DimItemDictionaryHandler(dimIoItemLoader, IO_TASK_CODE);
    }

    @Bean
    public DimItemDictionaryLoader dimDrugItemLoader(DataSourceProperties props,
                                                    DataSourceRegistry registry) {
        return new DimItemDictionaryLoader(registry::getIcu, registry::getEtl,
                props.getIcu().getSchema(), props.getResearch().getSchemas().getCore(),
                DimDrugItemLoader.SOURCE_MODULE);
    }

    @Bean
    public EtlTaskHandler etlDimDrugItems(DimItemDictionaryLoader dimDrugItemLoader) {
        return new DimItemDictionaryHandler(dimDrugItemLoader, DRUG_TASK_CODE);
    }
}

package com.ccr.web.lineage;

import com.ccr.core.DimItemEtlConfig;
import com.ccr.core.FactBloodgasLoader;
import com.ccr.core.FactDiagnosisLoader;
import com.ccr.core.FactInputLoader;
import com.ccr.core.FactLabLoader;
import com.ccr.core.FactMedicationLoader;
import com.ccr.core.FactObservationLoader;
import com.ccr.core.FactObservationRevisionLoader;
import com.ccr.core.FactOutputLoader;
import com.ccr.core.FactScoreLoader;
import com.ccr.derived.DerivedApache2Loader;
import com.ccr.derived.DerivedFluidLoader;
import com.ccr.derived.DerivedKdigoLoader;
import com.ccr.derived.DerivedSofaLoader;

import java.util.List;
import java.util.Map;

/**
 * 血缘目录：代码里各通道「读哪些表、写哪张表、怎么加工」的静态声明。
 *
 * <p><b>为什么不从代码自动推导：</b>STG 段的映射是声明式的
 * （{@code StgMapping.Column}），可以直接直出；而 STG→事实、事实→派生
 * 这两段的加工逻辑写在 Java mapper/loader 里（归属窗口、角色解析、
 * 两表拼接），不是机械扫描能还原的——扫出来的「血缘」会假装精确，
 * 实际误导。因此这两段用人工注解，写在这里，与 loader 头部注释同源。
 *
 * <p><b>漂移防护：</b>{@code LineageCatalogTest} 断言——
 * 每个通道常量必须出现在本目录、每条 load/derive 边必须有加工说明、
 * 每条边的端点必须是已声明节点。新增通道不补声明，构建期就会被拦住。
 *
 * <p><b>与依赖视图的分工：</b>依赖视图（/api/etl/graph）讲「执行顺序与
 * 失败传播」，边来自 {@code requiredPredecessors()}——那是<b>运行闸门</b>，
 * 例如 core_dims 等全部 STG 成功是运行要求，不代表它读全部 STG。
 * 血缘讲「数据从哪来到哪去」，边来自本目录——是<b>数据流向</b>。
 * 两套图回答两个问题，不混用。
 */
public final class LineageCatalog {

    private LineageCatalog() {
    }

    /** 源系统归属：血缘图按系统给源表分组着色。键 = 源表名（不含库名前缀）。 */
    public static final Map<String, String> SOURCE_SYSTEM = Map.ofEntries(
            Map.entry("patient_observe_module_item_record", "护理·观测记录"),
            Map.entry("patient_io_module_item_record", "护理·出入量记录"),
            Map.entry("patient_measure_module_item_record", "护理·测量记录"),
            Map.entry("patient_crrt_module_item_record", "护理·CRRT 记录"),
            Map.entry("patient_ecmo_module_item_record", "护理·ECMO 记录"),
            Map.entry("patient_abs_record_item", "手麻·血气明细"),
            Map.entry("patient_info_lis_item", "LIS·检验明细"),
            Map.entry("patient_info", "HIS·患者住院信息"),
            Map.entry("patient_advice_execute", "医嘱·执行记录"),
            Map.entry("patient_advice_execute_drug", "医嘱·药品明细"),
            Map.entry("patient_tube_record", "护理·管路记录"),
            Map.entry("patient_doc_record_score", "护理·评分记录"),
            Map.entry("patient_info_diagnosis", "HIS·诊断"),
            Map.entry("config_lis_item", "LIS·检验项目字典"),
            Map.entry("config_abs_item", "手麻·血气项目字典"),
            Map.entry("config_observe_item", "护理·观测项目字典"),
            Map.entry("config_io_item", "护理·出入量项目字典"),
            Map.entry("config_drug", "药品字典"));

    /**
     * 字典通道（源 config 表 → dim_item）。
     *
     * @param channel  任务标识
     * @param module   dim_item.source_module
     * @param label    字典中文名
     * @param srcTable 源字典表（不含库名前缀）
     * @param note     加工说明
     */
    public record DictChannel(String channel, String module, String label,
                              String srcTable, String note) {
    }

    public static final List<DictChannel> DICT_CHANNELS = List.of(
            new DictChannel(DimItemEtlConfig.LAB_TASK_CODE, "lab", "检验项目字典",
                    "config_lis_item",
                    "源 config_lis_item 两院都不完整（A 院缺总胆红素与肌酐、B 院缺总胆红素），"
                            + "按站点取数编码把缺项补进字典——不补会让 fact_lab 把这两项"
                            + "整片判成「非白名单」过滤"),
            new DictChannel(DimItemEtlConfig.ABS_TASK_CODE, "abs", "血气项目字典",
                    "config_abs_item", "血气面板 14 项全量入字典，事实层按角色取三项"),
            new DictChannel(DimItemEtlConfig.OBSERVE_TASK_CODE, "observe", "观测项目字典",
                    "config_observe_item",
                    "五本字典里唯一带逐行标记列的，白名单口径靠它逐行判定"),
            new DictChannel(DimItemEtlConfig.IO_TASK_CODE, "io", "出入量项目字典",
                    "config_io_item",
                    "io_type（入/出方向）的唯一权威来源，fact_input/fact_output 按它拆方向"),
            new DictChannel(DimItemEtlConfig.DRUG_TASK_CODE, "drug", "药品字典",
                    "config_drug",
                    "28 列异构（编码列叫 drug_code 不叫 item_code）。非阻塞前置："
                            + "drug_code 行级命中 97%，剩 3% 是「NS48ml+多巴胺2mg」类配方串"
                            + "永远对不上，字典缺失只影响名称显示、不影响装载"));

    /**
     * 事实/维度通道（STG → 核心层）。
     *
     * @param channel    任务标识
     * @param target     写入的核心表
     * @param label      目标中文名
     * @param stgSources 读取的 STG 表
     * @param note       加工说明（P1 注解，与 loader 头部注释同源）
     */
    public record LoadChannel(String channel, String target, String label,
                              List<String> stgSources, String note) {
    }

    /** 核心维表通道：三层维表（患者/住院/停留） */
    public static final String CORE_DIM_CHANNEL = "etl_core_dims";
    public static final String CORE_DIM_TARGET = "dim_stay";
    public static final String CORE_DIM_LABEL = "维表（患者/住院/停留）";
    public static final String CORE_DIM_NOTE =
            "stg_patient_info 落成患者/住院/停留三层维表。"
                    + "「哪一列是患者、哪一列是住院」两院实测结论相反，分层判断放在"
                    + " Java（CoreDimPlanner）统一裁决，两种方言共用一份逻辑。"
                    + "幂等靠「已存在则跳过」，不用 MERGE";

    public static final List<LoadChannel> LOAD_CHANNELS = List.of(
            new LoadChannel(FactObservationLoader.TASK_CODE,
                    "fact_observation", "观测事实",
                    List.of("stg_observe_module_item_record"),
                    "只读 _record、不读 history（院方确认 history 是改值历史，且缺必需列）。"
                            + "白名单 = dim_item(observe)，非白名单项判为过滤；"
                            + "按患者停留窗口归属"),
            new LoadChannel(FactObservationRevisionLoader.TASK_CODE,
                    "fact_observation_revision", "观测修订事实",
                    List.of("stg_observe_module_item_record", "stg_io_module_item_record"),
                    "修订层：只回答「某一时点曾经记的是什么」。护士改数时源系统把旧值"
                            + "追加进 *_history，本表收旧值、fact 表收当前值，两者不重叠。"
                            + "只收 observe/io 两张"),
            new LoadChannel(FactInputLoader.TASK_CODE,
                    "fact_input", "入量事实",
                    List.of("stg_io_module_item_record"),
                    "与出量读同一张 STG、同一套游标分页，唯一差别是白名单取"
                            + " io_type='i' 那半边。方向差异收敛成参数，骨架不复制两份"),
            new LoadChannel(FactOutputLoader.TASK_CODE,
                    "fact_output", "出量事实",
                    List.of("stg_io_module_item_record"),
                    "同入量装载器，白名单取 io_type='o' 那半边。"
                            + "KDIGO 的尿量取数消费方（item_code='ii_nl'）"),
            new LoadChannel(FactBloodgasLoader.TASK_CODE,
                    "fact_bloodgas", "血气事实",
                    List.of("stg_abs_record_item"),
                    "归属靠患者 + 时间窗（源表无住院流水号）。只取 PaO2/FiO2/Lac 三项"
                            + "面板（角色按院区字典解析，两院编码体系完全不同），面板外项"
                            + "计入过滤。simple_time 缺失的行隔离，绝不回退 report_time 顶替"
                            + "（实测平均滞后 28 分钟，会配出假氧合指数）"),
            new LoadChannel(FactLabLoader.TASK_CODE,
                    "fact_lab", "检验事实",
                    List.of("stg_patient_info_lis_item"),
                    "住院流水号归属 encounter。白名单 = dim_item(lab)。"
                            + "SOFA/KDIGO 只用血小板/总胆红素/肌酐三项时按 code 分片抽取"
                            + "（IN 三项实测撞 range 扫描超时）"),
            new LoadChannel(FactMedicationLoader.TASK_CODE,
                    "fact_medication", "用药事实",
                    List.of("stg_advice_execute", "stg_advice_execute_drug"),
                    "药品明细 + 执行时点两表按 execute_id 拼接（执行信息预取到内存，"
                            + "不在分页 SQL 里 JOIN——实测同类 JOIN 让单批从 13.8 秒涨到"
                            + " 88 秒）。drug_code 经 dim_item(drug) 补可读名称"),
            new LoadChannel(FactScoreLoader.TASK_CODE,
                    "fact_score", "评分事实",
                    List.of("stg_doc_record_score"),
                    "源表无住院字段（19 列里既无 stay_id 也无 encounter_id），按"
                            + " patient_info.id 取该患者全部停留窗口、按时点判定归属；"
                            + "多次停留逐窗口判定，不只取一个窗口"),
            new LoadChannel(FactDiagnosisLoader.TASK_CODE,
                    "fact_diagnosis", "诊断事实",
                    List.of("stg_diagnosis"),
                    "行粒度是住院（encounter_id），stay_id 只是溯源。"
                            + "两个时间窗必须分清；附两个主要诊断标志"));

    /**
     * 派生通道（事实 → 派生评分）。
     *
     * @param channel      任务标识
     * @param target       写入的派生表
     * @param label        派生中文名
     * @param factSources  读取的事实表
     * @param note         口径说明（与 loader 头部注释同源）
     */
    public record DeriveChannel(String channel, String target, String label,
                                List<String> factSources, String note) {
    }

    public static final List<DeriveChannel> DERIVE_CHANNELS = List.of(
            new DeriveChannel(DerivedSofaLoader.TASK_CODE,
                    "derived_sofa", "SOFA 评分",
                    List.of("fact_bloodgas", "fact_lab", "fact_score"),
                    "窗口 = 入 ICU 后 24 小时内各器官最差值，不是最后一次"
                            + "（取最后一次会把当日经历重度低氧的患者记成 0 分）。"
                            + "缺项写 NULL 绝不写 0（方案历史缺陷正是缺失静默计 0）。"
                            + "GCS 经 CnsItemExtractor 从 fact_score 观测项取数"),
            new DeriveChannel(DerivedApache2Loader.TASK_CODE,
                    "derived_apache2", "APACHE II 评分",
                    List.of("fact_bloodgas", "fact_lab", "fact_observation", "fact_score"),
                    "12 项分档 + ARF 加倍 + 死亡率公式。取数逐项在生产库核对过可用性"
                            + "（体温/平均动脉压/心率来自 fact_observation，血气来自"
                            + " fact_bloodgas，GCS 来自 fact_score）"),
            new DeriveChannel(DerivedKdigoLoader.TASK_CODE,
                    "derived_kdigo", "KDIGO 分期",
                    List.of("fact_lab", "fact_output"),
                    "肌酐 → fact_lab（item_name 含「肌酐」），尿量 → fact_output"
                            + "（item_code='ii_nl'，io_type='o'）。按 KDIGO 标准分期"),
            new DeriveChannel(DerivedFluidLoader.TASK_CODE,
                    "derived_fluid", "液体平衡（72h）",
                    List.of("fact_input", "fact_output"),
                    "窗口 = 入 ICU 后 72 小时，不是全程（住了 3 天与 30 天的患者"
                            + "「全程」含义不同）。空值不写 0；过负荷百分比按单位换算"));
}

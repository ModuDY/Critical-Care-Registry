package com.ccr.etl.stg;

import java.util.List;

/**
 * 十三张 STG 表的源表映射（任务 T2.5）。
 * <p>
 * <b>列名来自实测，不是推断。</b>源表列清单由 tools/dm-probe/DumpSrcColumns 从
 * A 院 MariaDB 的 information_schema 导出（见 src-columns.txt），目标列来自
 * deploy/sql/{dm,mysql}/007~009。任何一侧改了而另一侧没跟上，
 * {@code StgMappingTest} 会在构建期失败——否则抽取能跑通、行数也对，
 * 但某些列永远为空，直到写论文时才发现。
 *
 * <p><b>几个容易写错的地方（都是按想象写就会踩的）：</b>
 * <ul>
 *   <li>{@code stg_patient_info.age} 源是 varchar(10) 且带单位列 age_unit，
 *       不能在 STG 转数值——转坏了就找不回原值；</li>
 *   <li>{@code stg_patient_info.birth_time} 对应源列名 {@code birthday}，
 *       按规范 §3.3「时间列以 _time 结尾」改名，映射时必须显式写出对应关系；</li>
 *   <li>{@code stg_patient_info} 的科室列是 {@code depart_code/depart_name}，
 *       不是 {@code department_*}；</li>
 *   <li>{@code stg_abs_record_item} 的上级是 {@code record_id}（血气分析单），
 *       不是 patient_id——该源表确实没有 patient_id 列；</li>
 *   <li>{@code stg_advice_execute} 来自 {@code patient_advice_execute}，
 *       它的 {@code drug_start_speed} 是 double，目标按 varchar 落地保留原始精度表述；</li>
 *   <li>{@code stg_tube_record} 的 {@code del_flag} 源值是 0/1/2（2=已拔管），
 *       目标列是 CHAR(3) 而非 CHAR(1)，不能当布尔用。</li>
 * </ul>
 *
 * <p><b>关于 CAST：</b>源多数字段是 varchar(32)，目标按 DM 的
 * {@code LENGTH_IN_CHAR=0} 声明为 96（字符×3）。显式 CAST 让宽度换算是刻意的；
 * 目标列若被改窄，这里会立刻报错而不是静默截断。
 * <b>不用 {@code CHAR(n)}</b>：DM 的 CHAR 是定长会补空格，
 * {@code 'abc'} 读出来变成 {@code 'abc  '}，逐值比对会全不一致。
 *
 * <p><b>关于过滤：</b>{@code del_flag = 0} 必须加——源侧逻辑删除的行进了 STG，
 * CORE 每处查询都要记得再过滤一遍，漏一处就是统计错误。
 * 被过滤的行数作为「明确过滤数」进入对账，差额仍可解释。
 *
 * <p><b>为什么 5 张模块表一律取 {@code _record}，不给 {@code _history} 留开关：</b>
 * 2026-11-03 对两院逐表实测（{@code information_schema} / {@code ALL_TAB_COLUMNS} /
 * 索引清单），三条结论各自独立地否掉了 history：
 * <ol>
 *   <li><b>record 本身就是当前值。</b>observe / measure / io / crrt / ecmo 五张
 *       {@code _record} <b>全部</b>有唯一键
 *       {@code (patient_id, item_code, item_time)}（io 多带 {@code tenant_id}），
 *       业务键在库层面已被约束成唯一，取它不会出现同键多行。
 *       history 五张<b>一张都没有</b>唯一键。</li>
 *   <li><b>history 缺关键列。</b>observe / measure 的 history 只有 10 列，
 *       没有 {@code item_unit}、{@code del_flag}、{@code update_time}：
 *       前者让带单位指标无法跨患者比较（血压 mmHg 与 kPa 混算），
 *       中者把已作废记录当成有效数据取回，后者让「最新版本」无从判定。</li>
 *   <li><b>history 不是全量。</b>实测 5 个患者的业务键差集，history 覆盖 record
 *       达 100%，但行数只多 9%——它只覆盖被记录过的时点；而且
 *       observe / measure / io 三张表<b>根本没有</b> {@code computer_record_id}，
 *       曾被当作统一去重键的 {@code (computer_record_id, item_code, item_time)}
 *       在这三张表上无法执行（该键只出自 crrt / ecmo 的勘查，被误推广了）。</li>
 * </ol>
 * 旧的 {@code datasources.icu.observe-source} 开关与 {@code ObserveSql} 去重生成器
 * 因此一并删除：它们保护的是一个不可达的分支，留着的唯一效果是让人以为
 * 「还有一条可选路径」。{@code ModuleTablesUseRecordTest} 钉住这条约束。
 */
public final class StgMappings {

    /** 源侧统一过滤：只取未逻辑删除的行 */
    private static final String NOT_DELETED = "del_flag = 0";

    private StgMappings() {
    }

    /** 十三张表全部映射，顺序与脚本编号一致 */
    public static List<StgMapping> all() {
        return List.of(
                observe(), io(), measure(),
                crrt(), ecmo(), abs(), lis(),
                patientInfo(), advice(), adviceDrug(), tube(),
                docScore(), diagnosis());
    }

    /** 观测记录（A 院 1,810 万行） */
    public static StgMapping observe() {
        return new StgMapping(
                "stg_observe_module_item_record",
                "patient_observe_module_item_record",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("item_code", cast("item_code", 96)),
                        // 源 item_name 实测 100% 为 NULL，仍原样搬运：
                        // 让「源确实为空」可验证，而不是靠文档断言
                        col("item_name", cast("item_name", 150)),
                        col("item_value", cast("item_value", 1500)),
                        col("item_json_value", cast("item_json_value", 900)),
                        col("item_unit", cast("item_unit", 96)),
                        col("item_time", "item_time"),
                        col("is_auto", cast("is_auto", 1)),
                        col("doc_record_id", cast("doc_record_id", 96)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /** 出入量（127 万行）；item_value 源为 double，转字符串保留原样 */
    public static StgMapping io() {
        return new StgMapping(
                "stg_io_module_item_record",
                "patient_io_module_item_record",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("item_code", cast("item_code", 96)),
                        col("item_name", cast("item_name", 96)),
                        col("item_value", cast("item_value", 96)),
                        col("item_json_value", cast("item_json_value", 765)),
                        col("item_unit", cast("item_unit", 90)),
                        col("item_time", "item_time"),
                        col("item_remark", cast("item_remark", 96)),
                        col("item_out_remark", cast("item_out_remark", 96)),
                        col("drainage_remark", cast("drainage_remark", 1500)),
                        col("is_auto", cast("is_auto", 1)),
                        col("record_type", cast("record_type", 96)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /** 措施记录（980 万行） */
    public static StgMapping measure() {
        return new StgMapping(
                "stg_measure_module_item_record",
                "patient_measure_module_item_record",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("item_code", cast("item_code", 96)),
                        col("item_name", cast("item_name", 150)),
                        col("item_value", cast("item_value", 1500)),
                        col("item_json_value", cast("item_json_value", 1500)),
                        col("item_unit", cast("item_unit", 96)),
                        col("item_time", "item_time"),
                        col("is_auto", cast("is_auto", 1)),
                        col("doc_record_id", cast("doc_record_id", 96)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /** CRRT（81 万行）；item_unit 源侧全为 NULL，仍保留以便 CORE 判断「源为空」 */
    public static StgMapping crrt() {
        return new StgMapping(
                "stg_crrt_module_item_record",
                "patient_crrt_module_item_record",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("computer_record_id", cast("computer_record_id", 96)),
                        col("item_code", cast("item_code", 96)),
                        col("item_name", cast("item_name", 96)),
                        col("item_value", cast("item_value", 90)),
                        col("item_json_value", cast("item_json_value", 900)),
                        col("item_time", "item_time"),
                        col("item_unit", cast("item_unit", 90)),
                        col("record_type", cast("record_type", 96)),
                        col("doc_record_id", cast("doc_record_id", 96)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /** ECMO（6.4 万行） */
    public static StgMapping ecmo() {
        return new StgMapping(
                "stg_ecmo_module_item_record",
                "patient_ecmo_module_item_record",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("computer_record_id", cast("computer_record_id", 96)),
                        col("item_code", cast("item_code", 96)),
                        col("item_name", cast("item_name", 96)),
                        col("item_value", cast("item_value", 90)),
                        col("item_json_value", cast("item_json_value", 900)),
                        col("item_time", "item_time"),
                        col("item_unit", cast("item_unit", 90)),
                        col("record_type", cast("record_type", 96)),
                        col("doc_record_id", cast("doc_record_id", 96)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /**
     * 血气/检验单明细（153 万行）。
     * <p>
     * <b>该源表没有 patient_id，也没有任何时间列</b>（实测 21 列里两者都不存在）。
     * 时点与标本号在上级单 {@code patient_abs_record}。
     * <p>
     * <b>关联键是 {@code record_no}，不是 {@code id}——实测：</b>
     * 明细 {@code record_id} 形如 {@code 2024101300170495}（16 位业务单号），
     * 而上报表 {@code id} 是 19 位雪花 ID，两者不同域。
     * 按 {@code p.id = record_id} 关联实测 <b>0 行命中</b>，
     * sample_time / record_no 会静默全为 NULL——不报错，只是时间轴整段丢失。
     * <p>
     * <b>不能用标量子查询：</b>第一版写成
     * {@code (SELECT MAX(p.simple_time) FROM ... WHERE p.record_no = record_id)}，
     * 实测执行计划为 {@code DEPENDENT SUBQUERY ... type=ALL}（全表扫 14 万行），
     * 因为 {@code record_no} 上<b>没有索引</b>。
     * 200 行耗时 8.1 秒，1000 行直接超时——按此比例全量 153 万行需约 17 小时。
     * 改成 JOIN 上级表（一次哈希连接）后，代价从「每行一次全表扫」降到「一次全表扫」。
     * <p>
     * <b>JOIN 的去重：</b>上级表 {@code record_no} 有重复（实测最多 3 次），
     * 直接 JOIN 会让同一份明细被复制多行，血气指标计数翻倍。
     * 因此先在子查询里按 {@code record_no} 聚合去重，再 JOIN——
     * 这既解决行数放大，也让「一条明细只对一条上级单」成为确定性行为。
     * <p>
     * <b>取 simple_time 而非 report_time：</b>上午抽血、下午出报告，
     * 用报告时间会把整条血气的时间轴后移，与同一时点的其他观测对不上。
     * <p>
     * <b>已知数据质量：</b>上级表 record_no 重复率约 (166256-166101)/166256 ≈ 0.09%，
     * 去重后取 MAX 意味着同号多单时取较小的时间值。这是源数据缺陷，
     * 已记入待确认事项；若需精确应按停留时间窗择优，那属于 CORE 层职责。
     */
    public static StgMapping abs() {
        return new StgMapping(
                "stg_abs_record_item",
                "patient_abs_record_item",
                List.of(
                        // JOIN 场景下源侧列必须全限定为 s.：
                        // 上级表也有 id / del_flag，不限定会报 ambiguous column
                        col("src_record_id", cast("s.id", 96)),
                        // 患者标识来自上级单：源明细表 21 列里没有 patient_id。
                        // 不铺平这一列，事实层要么再关联一次无索引的源表，
                        // 要么整段丢失患者维度——后者不报错，只是血气全变孤儿。
                        col("src_patient_id", cast("p.patient_id", 96)),
                        // 上级单同号跨患者的数量：>1 时事实层必须隔离。
                        // 实测 114 个重复 record_no 中 114 个患者不一致，
                        // 影响 480 条面板明细。只取 MAX(patient_id) 会把明细
                        // 静默归到错误患者且不报错。
                        col("abs_patient_count", "p.patient_count"),
                        col("src_abs_record_id", cast("s.record_id", 96)),
                        col("sample_time", "p.simple_time"),
                        col("record_no", "p.record_no"),
                        col("depart_code", cast("s.depart_code", 96)),
                        col("item_code", cast("s.item_code", 96)),
                        col("item_name", cast("s.item_name", 150)),
                        col("item_value", cast("s.item_value", 1500)),
                        col("item_unit", cast("s.item_unit", 96)),
                        col("src_del_flag", cast("s.del_flag", 1)),
                        col("src_del_time", "s.del_time"),
                        col("load_batch", batchPlaceholder())),
                // 过滤条件同样要限定，StgExtractor 会替换 del_flag -> s.del_flag
                NOT_DELETED,
                // 用 JOIN 代替标量子查询：见方法注释里的实测数据。
                // 子查询先按 record_no 聚合，保证一条明细最多对一条上级单。
                // 聚合同时带出 patient_id 与 patient_count：
                //   MAX(patient_id)    —— 同号同患者时无影响；跨患者时记数 >1 供隔离
                //   COUNT(DISTINCT patient_id) —— 判定是否跨患者共用单号
                " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                        + "             MAX(patient_id) AS patient_id,"
                        + "             COUNT(DISTINCT patient_id) AS patient_count"
                        + " FROM {srcDb}.patient_abs_record"
                        + " WHERE del_flag = 0 GROUP BY record_no) p"
                        + " ON p.record_no = s.record_id",
                // INNER JOIN 会丢掉关联不上的明细。实测 1,536,286 行里少 1,715，
                // 拆开是两件完全不同的事，必须分别计数：
                //   1,714 行 —— 上级单被作废（del_flag<>0）。这是我们主动执行的规则：
                //               单子作废了，明细跟着不采，天经地义 → 明确过滤
                //       1 行 —— 上级单根本不存在。这是源数据缺陷，需要信息科核查
                //               → 明确隔离
                // 若一律记成「过滤」，第 1 行那类缺陷就永远没人追；
                // 若一律记成「隔离」，人工要去核对 1,714 行本来就有答案的数据。
                List.of(
                        new StgMapping.Unmatched(
                                "上级血气单已作废（del_flag<>0），明细随之不采",
                                "EXISTS (SELECT 1 FROM {srcDb}.patient_abs_record d"
                                        + "         WHERE d.record_no = s.record_id"
                                        + "           AND d.del_flag <> 0)"
                                        + " AND NOT EXISTS (SELECT 1 FROM {srcDb}.patient_abs_record a"
                                        + "         WHERE a.record_no = s.record_id"
                                        + "           AND a.del_flag = 0)",
                                false),
                        new StgMapping.Unmatched(
                                "上级血气单不存在（源数据缺陷），明细无法归属时点与标本号",
                                "NOT EXISTS (SELECT 1 FROM {srcDb}.patient_abs_record x"
                                        + "         WHERE x.record_no = s.record_id)",
                                true)));
    }

    /**
     * LIS 检验（行数极大，实测整表 COUNT 都会超时）。
     * <p>
     * 该表以 {@code in_hospital_no} 关联住院，无 patient_id。
     * <p>
     * <b>限定取数范围</b>：全表 8,125 万行、整表 COUNT 必超时；
     * 而 SOFA 与 KDIGO 只需要血小板、总胆红素、肌酐三项，目标队列窗口内约 352 万行。
     * 因此用 scope 白名单裁剪，而不是全量搬运。
     * <p>
     * <b>三个 code 是实测确认的，不能按名称模糊匹配：</b>
     * <pre>
     *   502227  血小板计数        ← 注意 502228 是「血小板比容」，选错就是另一个指标
     *   502330  Δ*总胆红素        ← SOFA 肝项用总胆红素；502331 是直接、502332 是间接
     *   502338  Δ*肌酐            ← KDIGO 唯一的肌酐来源
     * </pre>
     * 名称里的 {@code Δ*} 前缀是院方软件版本的标记，同一 code 在库里可能有多种
     * 名称形态（与血气一致），所以<b>只能按 code 取</b>，不能按 {@code LIKE '%胆红素%'}：
     * 那个模式会同时命中直接与间接胆红素，把三项混成一项。
     * <p>
     * <b>为何用精确 IN 而非范围扫描：</b>实测该表
     * {@code idx_pili_lic_ct (lis_item_code, check_time)} 复合索引下，
     * 单 code + 时间窗 2.1 秒返回；而 {@code code > '502200' AND code < '502260'}
     * 这类范围条件与 {@code LIKE '%肌酐%'} 均 Socket timeout（回表量过大）。
     *
     * <p><b>【code 必须按站点配置，不能写死】</b>实测两院的 LIS 编码体系完全不同：
     * <pre>
     *              A 院          B 院
     *   血小板     502227        200050
     *   总胆红素   502330        100010
     *   肌酐       502338        100210
     * </pre>
     * 写死 A 院 code 的后果是 B 院一行都取不到，而 scope 机制会让对账
     * <b>报「通过 0 = 0」</b>——范围外 2,282 万行被如实报告，等式确实闭合，
     * 但 fact_lab 从此永久为空，SOFA 的凝血/肝/肾三项全部缺失且不报错。
     * 这是本项目最需要防的一类错误：不是丢数据，而是「静默地什么都没取」。
     */
    public static StgMapping lis() {
        return lis(LIS_SOFA_CODES);
    }

    /**
     * 按站点给定的项目编码构造 LIS 映射。
     *
     * @param codes 该站点的三项 code（顺序不限）；为空时直接抛错而不是退化成全表，
     *              因为 LIS 全表 8,125 万行在单批语句里根本抽不出来
     */
    public static StgMapping lis(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            throw new IllegalArgumentException(
                    "LIS 项目编码不能为空：该表 8,125 万行，无 scope 时整表抽不出来；"
                            + "请按站点配置血小板/总胆红素/肌酐的 lis_item_code"
                            + "（两院编码体系不同，A 院 502227/502330/502338，"
                            + "B 院 200050/100010/100210）");
        }
        return new StgMapping(
                "stg_patient_info_lis_item",
                "patient_info_lis_item",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("in_hospital_no", cast("in_hospital_no", 96)),
                        col("in_hospital_serial_no", cast("in_hospital_serial_no", 96)),
                        col("lis_code", cast("lis_code", 96)),
                        col("lis_item_code", cast("lis_item_code", 96)),
                        col("lis_item_name", cast("lis_item_name", 765)),
                        col("lis_item_result", cast("lis_item_result", 765)),
                        col("lis_item_alarm_flag", cast("lis_item_alarm_flag", 96)),
                        col("lis_item_unit", cast("lis_item_unit", 96)),
                        col("lis_item_low_value", cast("lis_item_low_value", 96)),
                        col("lis_item_height_value", cast("lis_item_height_value", 96)),
                        col("check_time", "check_time"),
                        col("save_time", "save_time"),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                // 【本表不在 STG 阶段过滤 del_flag】——由干净连接下的逐项实测确定。
                //
                // 同一份数据、同一 code、同样行数，唯一差别是 WHERE 里有没有 del_flag：
                //   502227  无 del_flag 1.3 秒 / 带 del_flag 334 秒（260 倍）
                //   502330  无 del_flag 3.1 秒 / 带 del_flag 241 秒（ 77 倍）
                //   502338  无 del_flag 2.6 秒 / 带 del_flag 232 秒（ 90 倍）
                // 三者的行数完全相同（如 1,403,661），说明这张表里几乎没有已删除行，
                // del_flag 过滤实际上什么都没排除，却要付 200 秒以上的代价。
                //
                // 之前我用「单项 + del_flag 成功」（那是长查询污染连接后仍返回旧结果）
                // 推出「del_flag 可行」，是错的。现在用全新连接 + 单条查询重测，
                // 三种 code 一致地慢 77–260 倍，结论稳定。
                //
                // 因此 del_flag 原样搬到 stg.src_del_flag（见列映射），
                // 由 CORE 层 FactLabLoader.readChunk 在已落库的 STG 上过滤。
                // 语义不变，且 STG 是本库表、(load_batch, id) 有主键，代价可忽略。
                "",
                "",
                List.of(),
                // 取数范围的公共部分：队列时间窗。
                // 它命中 idx_pili_lic_ct 的第二个键，是唯一可用的高效形状。
                "check_time >= '" + LIS_SCOPE_FROM + "'",
                // 分片：每个 code 一片。
                //
                // 【为什么必须分片】实测同一份数据、同一索引，形状差一点就决定成败：
                //   lis_item_code = '502227' AND 时间窗 AND del_flag=0 → 140 万行，成功
                //   lis_item_code IN (三项)  AND 时间窗 AND del_flag=0 → Socket timeout
                // 执行计划显示 IN 把 ref 变 range（预估 776 万行），回表量放大数倍后
                // 撞上 A 院约 15 秒的单语句窗口。分片让每片保持 ref 形状。
                codes.stream().map(c -> "lis_item_code = '" + c + "'").toList(),
                // 【游标的第一段必须是 check_time】源表 id 是 32 位随机 UUID，实测同一 code、
                // 同一时间窗内 id 与时间毫无相关：
                //   ORDER BY id ASC 前三行 check_time = 2026-06 / 2026-10 / 2025-04
                //   ORDER BY id DESC 首行   check_time = 2026-02
                // 拿 create_time 当第一段同样不行（此表 create_time 也不在
                // idx_pili_lic_ct 内）。check_time 在索引内，分片固定 code 后天然有序。
                //
                // 【但光有时间不够——必须带 id 做第二段】2026-11-26 首轮全量实测：
                // 单列 check_time 游标丢掉 19 行，全都发生在「同一秒有 2~3 行」的批边界。
                // 只写 check_time > 批尾时间 会把同秒剩余行整批跳过。
                // 第二段固定 id（由 StgCursor 拼装），它只需在同秒内可比较，
                // 不要求有序——索引顺序由第一段保证。
                "check_time",
                // 【批量 5,000】LIS 是本项目唯一「单批要几十秒」的表。
                //
                // 实测（完整 INSERT，不是 COUNT）：
                //   5,000 行/批 → 50–62 秒
                // 而其余表同一批量只要 5 秒左右。差异来自这张表的取数形状：
                // 从源库按 check_time 范围扫、回表取 20 多列，再写本库。
                //
                // 【一个被推翻的数字】这里曾写「降到 5,000 后单批约 3.3 秒」——
                // 那个值是拿 COUNT 测出来的，与真实 INSERT 差了 15 倍。
                // 教训：估算批耗时必须用与生产同形的语句，取数骨架的代价
                // （0.5 秒）和回表+写入的代价（50 秒）根本不是一个量级。
                //
                // 批量没有再降：5,000 已经是 50 秒/批，再降只会让批数翻倍、
                // 固定开销占比更高。LIS 因此必须靠 getEtl() 放宽 socketTimeout
                // 才能跑完（不加的话每批都在 15 秒被切断）。
                // 一片约 140 万行 ≈ 3 小时，三片约 9 小时，属夜间调度范畴。
                5_000);
    }

    /**
     * A 院的 SOFA / KDIGO 所需 LIS 项目编码（默认值）。
     * <p>
     * <b>每一项都有易混的邻近 code，选错不会报错、只会得到另一个指标的值：</b>
     * <pre>
     *   502227 血小板计数     vs 502228 血小板比容
     *   502330 总胆红素       vs 502331 直接胆红素 / 502332 间接胆红素
     *   502338 肌酐
     * </pre>
     * 放在常量里而不是散在 SQL 字符串中，是为了让测试能直接校验这三项，
     * 也便于以后 KDIGO 需要尿量时在这里扩展。
     * <p>
     * <b>这不是「通用编码」，只是 A 院的。</b>B 院是另一套（见 {@link #LIS_SOFA_CODES_B}），
     * 站点配置优先于本默认值——原因见 {@link #lis(List)} 的注释。
     */
    public static final List<String> LIS_SOFA_CODES =
            List.of("502227", "502330", "502338");

    /**
     * B 院（达梦）的同一批项目编码，实测确认：
     * <pre>
     *   200050  *血小板计数    ← 对应 A 院 502227
     *   100010  *总胆红素      ← 对应 A 院 502330
     *   100210  *肌酐          ← 对应 A 院 502338
     * </pre>
     * 与 A 院没有任何交集，也无法用任何规则从一方推导出另一方
     * （一个是 50 万段 6 位，一个是 10/20 万段 6 位，另一院还有 8 位 code）。
     * 只能逐院实测后配置。
     */
    public static final List<String> LIS_SOFA_CODES_B =
            List.of("200050", "100010", "100210");

    /**
     * LIS 取数范围的时间下界。
     *
     * <p>与方案里 A 院完整队列起点一致（2024-10）。
     * 更早的检验缺少可归属的 ICU 停留，搬进来只会变成孤儿行；
     * 而该表 8,125 万行的规模决定了「多取一年」的代价是数百万行与数十秒的扫描。
     */
    public static final String LIS_SCOPE_FROM = "2024-10-01";

    private static List<String> quoteAll(List<String> codes) {
        return codes.stream().map(c -> "'" + c + "'").toList();
    }

    /**
     * 患者/停留主表（6,616 行）。
     * <p>
     * <b>隐私红线：</b>不映射 name / idcard / contact_phone / contact_address。
     * 源表 123 列里这些直接标识一律不搬——一旦进了 STG，
     * 后面每层都要靠纪律记得别带出去；更稳的做法是压根不搬。
     * <p>
     * <b>列名差异：</b>科室是 {@code depart_code/depart_name}（不是 department_*），
     * 出生日期是 {@code birthday}，映射到 {@code birth_time}。
     */
    public static StgMapping patientInfo() {
        return new StgMapping(
                "stg_patient_info",
                "patient_info",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("in_hospital_no", cast("in_hospital_no", 96)),
                        col("in_hospital_serial_no", cast("in_hospital_serial_no", 96)),
                        // 患者级键：crosswalk 判患者用的是它，不是 in_hospital_no。
                        // 漏了这列，dim_patient 只能退回用住院号当患者键，
                        // 同一患者的多次入 ICU 会被算成多个人。
                        col("in_hospital_his_no", cast("in_hospital_his_no", 96)),
                        // dim_patient.gender 的唯一直达来源。原样搬运不做编码翻译：
                        // 源取值实测只有「男」「女」，翻译反而多一处可能错的映射。
                        col("gender", cast("gender", 30)),
                        col("age", cast("age", 30)),
                        col("age_unit", cast("age_unit", 30)),
                        col("birth_time", "birthday"),
                        col("ward_code", cast("ward_code", 96)),
                        col("ward_name", cast("ward_name", 150)),
                        // 注意：DDL 里的列名是 depart_code/depart_name（与源表同名），
                        // 不是 department_*。按想象写会报「列不存在」。
                        col("depart_code", cast("depart_code", 90)),
                        col("depart_name", cast("depart_name", 150)),
                        col("bed_code", cast("bed_code", 60)),
                        col("in_hospital_time", "in_hospital_time"),
                        // 出院时间：dim_encounter.discharge_time 的唯一来源。
                        // 别拿 out_depart_time 顶替，那是出 ICU、不是出院。
                        col("out_hospital_time", "out_hospital_time"),
                        col("in_depart_time", "in_depart_time"),
                        col("out_depart_time", "out_depart_time"),
                        // transfer_in_time 已删除：源表 patient_info 没有这一列，
                        // 入科时间就是 in_depart_time。留着它会在建表/抽取时直接报「列不存在」。
                        col("out_vest_type", cast("out_vest_type", 1)),
                        col("out_vest_remark", cast("out_vest_remark", 600)),
                        col("die_time", "die_time"),
                        col("is_in_hospital", cast("is_in_hospital", 1)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /**
     * 医嘱执行（液体平衡与血管活性药的来源）。
     * <p>
     * 源 94 列里的人员字段（open_staff_* / check_staff_* / reviewer_staff_* 等）
     * 全部舍弃：与科研分析无关，且人员标识属隐私，保留只会扩大泄露面。
     * <p>
     * <b>【已实测】两列时间会越界，必须显式隔离。</b>
     * 源列是 {@code datetime}（支持到 9999 年），而目标列是 {@code TIMESTAMP}
     * （上界 2038-01-19）。实测 {@code start_time}/{@code end_time} 各有 1 行
     * 是 {@code 3025-11-16}，显然是 {@code 2025} 打成 {@code 3025}。
     * <p>
     * 这 1 行会让<b>整批 106 万行一条都进不去</b>——MariaDB 报
     * {@code 1292 Incorrect datetime value}，整条 INSERT 回滚。
     * 因此必须在源侧就排除并计为隔离，而不是指望数据库容错或事后截断。
     * 截断（改成 2038 或 9999）等于把一个明显的录入错误伪装成正常数据，
     * 而且没人会再去追查那条医嘱。
     */
    public static StgMapping advice() {
        // TIMESTAMP 的上界，与 MySQL/MariaDB 一致
        String maxTs = "'2038-01-19 03:14:07'";

        return new StgMapping(
                "stg_advice_execute",
                "patient_advice_execute",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("in_hospital_no", cast("in_hospital_no", 96)),
                        col("in_hospital_serial_no", cast("in_hospital_serial_no", 96)),
                        col("name", cast("name", 1500)),
                        col("his_id", cast("his_id", 300)),
                        col("open_time", "open_time"),
                        col("stop_advice_time", "stop_advice_time"),
                        col("check_time", "check_time"),
                        col("plan_start_time", "plan_start_time"),
                        col("plan_end_time", "plan_end_time"),
                        col("start_time", "start_time"),
                        col("end_time", "end_time"),
                        col("drug_start_speed", cast("drug_start_speed", 1500)),
                        col("drug_now_speed", cast("drug_now_speed", 1500)),
                        // 泵速单位：实测全为 'ml/h'，原样搬运不归一。
                        // 若统一换算成 μg/kg/min，需要体重且需 ml→mg 量纲对齐，
                        // 两者都不可靠（溶媒量 13.3% 为空或 0），会在事实层制造假精度。
                        col("drug_speed_unit", cast("drug_speed_unit", 96)),
                        // group_id：同一次泵注的溶媒与附加药靠它串起来。
                        // 实测 execute.group_id → advice.group_id 命中 97%
                        //（→ advice.id 命中 0，方案那句「不通过 advice.id 错连」由此印证）。
                        // fact_medication 要靠它把「溶媒行 + 主药行」归为一组做浓度折算，
                        // 否则下游只能按时间相邻去猜，猜错就把两种药混成一次泵注。
                        col("group_id", cast("group_id", 96)),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED,
                "",
                // 【NULL 三值逻辑陷阱，实测踩到】最初写的是
                //   (start_time > '2038-01-19' OR end_time > '2038-01-19')
                // 在 DM 上，end_time 为 NULL 的行使整个 OR 表达式为 UNKNOWN，
                // 而 NOT (UNKNOWN) 仍是 UNKNOWN —— 这些行<b>既不满足也不违反</b>，
                // 于是被 WHERE 一起排除。实测 B 院白丢了 2,511 行
                // （del_flag=0 有 475,993，只入仓 473,482，而「越界」却数出 0）。
                //
                // 必须把 NULL 显式折成「非越界」：COALESCE(x, 安全值) > 上界 为假。
                // 两院行为一致，且语义正确——没有结束时间的医嘱不是越界。
                List.of(new StgMapping.Unmatched(
                        "时间越界（超出 TIMESTAMP 上界 2038-01-19），疑似将 2025 误录为 3025；"
                                + "该行会使整批插入失败，故隔离待人工修正",
                        "(COALESCE(start_time, '1970-01-02') > " + maxTs
                                + " OR COALESCE(end_time, '1970-01-02') > " + maxTs + ")",
                        true)));
    }

    /**
     * 医嘱执行药品明细（{@code fact_medication} 的唯一结构化来源）。
     *
     * <p><b>为什么单独立一张 STG 表，不塞进 {@code stg_advice_execute}：</b>
     * 两者是 1:N 关系（实测一个 {@code execute_id} 最多挂 13 条明细）。
     * 塞进同一张表会让主键从「一次给药」变成「一次给药×一个组分」，
     * 所有按执行记录的统计（液体平衡、泵注时长）都会被静默放大数倍。
     *
     * <p><b>为什么事实层直接读这张表、不再关联 {@code patient_advice}：</b>
     * 方案 §4.3 原写 drug_code / drug_dose 来自 {@code patient_advice}。
     * 实测那条路代价高且会丢行：
     * <pre>
     *   patient_advice 名称全表扫（LIKE '%去甲%'）   141 秒
     *   GROUP BY group_id 聚合                      800 秒仍被 max_statement_time 打断
     *   按 group_id JOIN is_master=0                 丢 739 行血管活性药执行记录
     *                                                 （其中 738 行 group_id 为 NULL）
     * </pre>
     * 而本表自带 {@code drug_code / drug_dose / drug_dose_unit / liquid_amount}，
     * 与 {@code patient_advice_execute} 按 {@code execute_id} 关联即可。
     * 方案那句「不通过 patient_advice.id 错连」也得到实测印证：
     * {@code execute.group_id → advice.id} 命中 0，{@code → advice.group_id} 才是对的。
     *
     * <p><b>不做任何 scope 过滤：</b>药品明细 184 万行，全量搬运约 7 秒（实测）。
     * 按血管活性药名称过滤只能省 98%，却会让「这个患者用过什么药」这类问题
     * 在事实层永远查不到——而这张表的价值恰恰在覆盖全量用药。
     */
    public static StgMapping adviceDrug() {
        return new StgMapping(
                "stg_advice_execute_drug",
                "patient_advice_execute_drug",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_execute_id", cast("execute_id", 96)),
                        // patient_id 与 execute 表同源同形态，实测仅 26 行两者不一致
                        col("src_patient_id", cast("patient_id", 96)),
                        col("drug_code", cast("drug_code", 96)),
                        col("drug_name", cast("drug_name", 1500)),
                        col("drug_dose", cast("drug_dose", 300)),
                        // 单位不归一：实测量纲混杂（ml 87 万 / mg 48 万 / g 36 万 / iu 3.7 万），
                        // 统一成任一量纲都会让另一批的数值含义改变
                        col("drug_dose_unit", cast("drug_dose_unit", 96)),
                        // DOUBLE 原样搬运，不 CAST 成 VARCHAR：它是浓度折算的分母，
                        // 转字符串后再转回数值会引入精度与格式两种风险
                        col("liquid_amount", "liquid_amount"),
                        col("liquid_unit", cast("liquid_unit", 96)),
                        col("is_master", "is_master"),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /**
     * 管路记录。
     * <p>
     * <b>该表的 del_flag 是 0/1/2，不是布尔：2 表示已拔管。</b>
     * 因此目标列是 CHAR(3)，且过滤条件必须只取 0（未删除）；
     * 已拔管的 2 属于正常业务状态，不能当删除处理——若误把 2 过滤掉，
     * 管路日统计会系统性地少算。
     */
    public static StgMapping tube() {
        return new StgMapping(
                "stg_tube_record",
                "patient_tube_record",
                List.of(
                        col("src_record_id", cast("id", 96)),
                        col("src_patient_id", cast("patient_id", 96)),
                        col("src_patient_tube_id", cast("patient_tube_id", 96)),
                        col("record_user_id", cast("record_user_id", 96)),
                        col("audit_staff_code", cast("audit_staff_code", 96)),
                        col("record_time", "record_time"),
                        col("ca_record_id", cast("ca_record_id", 96)),
                        col("src_del_flag", cast("del_flag", 3)),
                        col("src_del_time", "del_time"),
                        col("is_add_tube_num", cast("is_add_tube_num", 20)),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED);
    }

    /**
     * 文书评分（GCS / RASS / CPOT / CAM / APACHE / SOFA）。
     * <p>
     * <b>这是全项目唯一一处「明细表没有时间也没有分项」的双表铺平。</b>
     * {@code patient_doc_record_score} 13 列里只有 {@code score_value} 与
     * {@code score_json_value}，既无 {@code record_time} 也无 {@code doc_code}——
     * 两者都在上级 {@code patient_doc_record}。若不在此 JOIN 铺平，
     * 下游每次取数都要重做一遍关联，而该关联键在源表实测无索引。
     * <p>
     * <b>实测关联结果（全量，不是抽样）：</b>
     * <pre>
     *   明细未删总数      1,040,247
     *   关联成功          1,040,247   ← 孤儿 0 行
     *   其中上级已作废       19,603
     *   其中上级有效      1,020,644
     * </pre>
     * 孤儿为 0 说明本 JOIN 不会偷偷丢行；但「上级已作废」那 19,603 行
     * 是被我们主动排除的，必须作为「明确过滤」计数，否则对账会永远差一截。
     * <p>
     * <b>{@code src_patient_id} 存原文不转数值：</b>实测两种形态混存
     * （19 位雪花 / 32 位 UUID）。转数值会让 UUID 形态那批变成 NULL，
     * CORE 层就分不清「填了但填错形态」与「根本没填」——排查方向完全不同。
     */
    public static StgMapping docScore() {
        return new StgMapping(
                "stg_doc_record_score",
                "patient_doc_record_score",
                List.of(
                        // JOIN 场景下所有源侧列必须全限定为 s.：
                        // 上级表同样有 id / del_flag / patient_id，不限定会报 ambiguous column
                        col("src_record_id", cast("s.id", 96)),
                        col("src_doc_record_id", cast("s.doc_record_id", 96)),
                        // 患者标识取上级的：明细表也有 patient_id，但实测存在两者不一致的行，
                        // 归属应以文书头为准
                        col("src_patient_id", cast("d.patient_id", 96)),
                        col("doc_code", cast("d.doc_code", 96)),
                        // 时点只能来自上级 record_time（明细无时间列）
                        col("record_time", "d.record_time"),
                        // 存盘时间取文书头的 create_time；明细自身的 create_time 是记录行创建时间
                        col("store_time", "d.create_time"),
                        col("score_value", cast("s.score_value", 500)),
                        col("score_json_value", cast("s.score_json_value", 1500)),
                        col("src_del_flag", cast("s.del_flag", 1)),
                        col("src_del_time", "s.del_time"),
                        col("load_batch", batchPlaceholder())),
                NOT_DELETED,
                // 【上级有效性必须写进 JOIN，不能只靠 unmatchedRules】
                // 「上级已作废」是 quarantined=false（明确过滤）的规则，而
                // insertExclusion() 只从 quarantined=true 的规则推导排除条件——
                // 所以过滤类规则【不会】让 INSERT 少插一行。若 JOIN 只按主键关联，
                // 作废单的明细照旧被插入，同时又被计为「过滤」，
                // 对账报「入仓比源多 10,754 行」（B 院实测 621,379 = 621,379 + 10,754）。
                //
                // 这与 abs() 的形态一致：那里把上级有效性放在聚合子查询的
                // WHERE del_flag = 0 里，作废明细根本进不了 JOIN 结果，
                // 「计为过滤」与「实际未插入」因此天然对齐。
                // 计数侧不受影响：countWithFilter 与 tallyUnmatched 都基于
                // JOIN 之前的源集，过滤数仍按源行数统计。
                " JOIN {srcDb}.patient_doc_record d"
                        + " ON d.id = s.doc_record_id AND d.del_flag = 0",
                List.of(
                        // 「存在但已作废」必须排除「另有有效单」的情形，与 abs() 同构：
                        // 否则该规则与孤儿规则重叠，同一行会被计两次
                        new StgMapping.Unmatched(
                                "上级文书已作废（del_flag<>0），明细随之不采",
                                "EXISTS (SELECT 1 FROM {srcDb}.patient_doc_record x"
                                        + "         WHERE x.id = s.doc_record_id"
                                        + "           AND x.del_flag <> 0)"
                                        + " AND NOT EXISTS (SELECT 1 FROM {srcDb}.patient_doc_record z"
                                        + "         WHERE z.id = s.doc_record_id"
                                        + "           AND z.del_flag = 0)",
                                false),
                        new StgMapping.Unmatched(
                                "上级文书不存在（源数据缺陷），明细无法归属时点与评分类型",
                                "NOT EXISTS (SELECT 1 FROM {srcDb}.patient_doc_record y"
                                        + "         WHERE y.id = s.doc_record_id)",
                                true)));
    }

    /**
     * 诊断记录（源 {@code patient_info_diagnosis}，23 列中保留 16 列）。
     *
     * <p><b>为什么现在才建这张表：</b>源表一直在库，但 007~024 从未镜像它，
     * 于是队列检索里 {@code diagnosis} 一直硬编码为 {@code null}，页面显示「—」。
     * 医生看到的是「这个人没有诊断」，而真相是「我们没搬」——
     * 这两种情况在屏幕上长得一模一样，后果却完全不同：
     * 前者会被当成临床事实写进论文的基线表。
     *
     * <p><b>【四个最容易被人「顺手改坏」的地方，改之前先读完】</b>
     * <ol>
     *   <li><b>{@code src_patient_id} 是源 {@code patient_info.id}，即一次 ICU 停留的源主键，
     *       是把诊断挂回住院的唯一可靠入口。</b>加载顺序必须是
     *       {@code stg_diagnosis.src_patient_id → dim_stay.src_stay_id → stay.encounter_id}，
     *       不能跳过停留直接按住院号关联。</li>
     *   <li><b>{@code in_hospital_no} 在 A 院是病案号，跨住院不变</b>——
     *       同一患者多次入院共用一个号。因此它<b>不能当关联键</b>用，
     *       只留作人工核对与院方对账。若有人「为了简单」改成按它 JOIN 住院，
     *       同一患者历次住院的诊断会互相串台，且行数看上去仍然正常。</li>
     *   <li><b>源 {@code diag_level} 实测 69,974 行全为 NULL</b>，列注释写的
     *       「01 主要诊断 / 02 次要诊断」从未被源系统写入过。按它判主要诊断会得到
     *       0 条；唯一可用的是 {@code diag_type_name = '主要诊断'}（4,613 条，6.6%）。
     *       本列仍原样搬运，让「源确实为空」可验证，而不是靠文档断言。</li>
     *   <li><b>诊断是住院级概念，却被塞在停留字段上：STG 阶段不裁剪是对的，
     *       但事实层必须按【住院窗】裁——不是为了覆盖率，是为了内容正确性。</b>
     *       源表用 {@code patient_info.id}（一次 ICU 停留）做关联，而 69,974 条诊断
     *       只对应 <b>1,969 个</b>不同的 {@code patient_info.id}（平均 <b>35 条/停留</b>）：
     *       同一个 id 下堆的是这个病人<b>历次住院</b>的诊断，不是本次住院的诊断。
     *       <ul>
     *         <li><b>不加窗：不是「多留了数据」，而是「留了错的数据」。</b>
     *             一次住院的「主要诊断」最多 <b>78 条</b>，其中包含上一次因骨折入院的诊断；
     *             4,532 个（停留, 主要诊断）配对里 <b>2,670 条（59%）</b>早于入院时间。</li>
     *         <li><b>按 ICU 停留窗 {@code [in_depart_time, out_depart_time]} 裁：错的。</b>
     *             只剩 619 个停留（9.3%），且把出院诊断、他科会诊、入院前门诊诊断
     *             一并丢掉——丢掉的正是临床最关心的那部分。</li>
     *         <li><b>按住院窗 {@code [admit_time, discharge_time + 1 天]} 裁：对的。</b>
     *             剩 1,941 个停留（29.3%），内容干净：只掉 4 个停留，
     *             却清掉上面那 59% 的历次住院诊断。见 026。</li>
     *       </ul>
     *       <b>本映射因此不做任何时间窗裁剪（只排除 {@code del_flag}，
     *       外加一条「时间越界」隔离，理由见下方 unmatchedRules）：
     *       STG 的职责是如实镜像源表，裁剪是事实层的语义判断。</b>
     *       但「事实层要裁」不等于「事实层可以随便裁」：别把 026 的住院窗
     *       改回停留窗，也别为了「覆盖率好看」把窗整个拆掉。</li>
     * </ol>
     *
     * <p><b>为什么 {@code src_status} / {@code src_sort_no} 要改名：</b>
     * 源表自带 {@code status}（1 正常 / 0 不启用）与 {@code sort_no}，
     * 而本平台每张 stg 表统一有同名审计列（由 STG 层自己填）。同名不同义，
     * 混用会让「诊断已停用」被当成「行已停用」。故源侧两列加 {@code src_} 前缀。
     *
     * <p><b>不映射的列：</b>{@code del_by / create_by / update_by}（操作人，无分析价值且含人员标识）、
     * {@code tenant_id}（本院单租户）、{@code create_time / update_time}
     * （行维护时间，不是临床时间；误当成诊断时间会全线错位）。
     * 目标表里这些列由 STG 层自己填，{@code StgMappingTest.NOT_MAPPED} 已列入
     * 「允许不映射」，不是漏写。
     *
     * <p><b>数值列不加 CAST：</b>{@code is_auto} / {@code diag_type} 是 TINYINT、
     * {@code src_sort_no} 是 INT，与 {@link #adviceDrug()} 里 {@code liquid_amount} /
     * {@code is_master} 同理——原样搬运，转成字符串再转回数值只会引入格式风险。
     */
    public static StgMapping diagnosis() {
        return new StgMapping(
                "stg_diagnosis",
                "patient_info_diagnosis",
                List.of(
                        // 源 id 是 varchar(32) 主键
                        col("src_record_id", cast("id", 96)),
                        // 病案号：跨住院不变，只作核对，不作关联键（见方法注释第 2 条）
                        col("in_hospital_no", cast("in_hospital_no", 96)),
                        // 一次 ICU 停留的源主键，诊断挂回住院的唯一可靠入口（第 1 条）
                        col("src_patient_id", cast("patient_id", 96)),
                        // 诊断名称：源 varchar(50)，中文按 UTF-8 计 150 字符足够
                        col("diag_name", cast("diag_name", 150)),
                        // 诊断编码：兼容院内码与 ICD-10，实测长度 <= 12
                        col("diag_code", cast("diag_code", 60)),
                        // 诊断方式：1-西医 / 2-中医，保留源语义不做翻译
                        col("diag_kind_code", cast("diag_kind_code", 30)),
                        col("diag_kind_name", cast("diag_kind_name", 30)),
                        // 诊断类别。实测取值域：其它诊断 56,002 / 门诊诊断 4,619
                        // / 主要诊断 4,613 / 入院初诊 4,610 / 损伤和中毒的外部原因 118
                        // / 根本死亡原因 12
                        col("diag_type_code", cast("diag_type_code", 150)),
                        col("diag_type_name", cast("diag_type_name", 150)),
                        // 源注释 01主要/02次要，实测 100% 为 NULL，不可用（第 3 条）。
                        // 仍原样搬运：让「源确实为空」可验证
                        col("diag_level", cast("diag_level", 30)),
                        // 诊断时间：源为 datetime（1000~9999 年），本列为 TIMESTAMP
                        //（1970-01-01 00:00:01 ~ 2038-01-19 03:14:07）。
                        // 实测源里 min=2022-03-16、max=<b>4025-07-11</b>——
                        // 那一行超出上界，直接插会让整块 5 万行一起失败（见下方隔离规则）
                        col("diag_time", "diag_time"),
                        col("is_auto", "is_auto"),
                        col("diag_type", "diag_type"),
                        col("src_status", cast("status", 16)),
                        col("src_sort_no", "sort_no"),
                        col("src_del_flag", cast("del_flag", 1)),
                        col("src_del_time", "del_time"),
                        col("load_batch", batchPlaceholder())),
                // 只排除逻辑删除，不做任何时间窗裁剪——
                // STG 如实镜像；停留窗是错的裁法（只剩 619 个停留 9.3%），
                // 住院窗留给事实层（1,941 个停留 29.3%，见第 4 条与 026）
                NOT_DELETED,
                "",
                // 【唯一的时间相关排除，且它不是为了筛选，是为了让插入能成功】
                //
                // 全量抽取实测报错：1292-22007 Incorrect datetime value
                // '4025-07-11 16:14:00' for column diag_time at row 10577。
                // 源 69,974 行里有 1 行年份写成了 4025（疑似 2025 误录），
                // 而 TIMESTAMP 上界是 2038-01-19——这一行会让<b>整块 5 万行</b>一起回滚，
                // 抽取任务直接失败。不是「少了一条诊断」，是「这张表一条都装不进来」。
                //
                // 声明成 quarantined 而不是 filtered：年份错到 4025 属源数据缺陷，
                // 要人工去 HIS 改，不是我们主动决定不要它（理由与 adviceDrug 那条一致）。
                // 规则一旦 quarantined，StgMapping.insertExclusion() 会把它
                // 拼成 NOT(...) 加进 INSERT 的 WHERE，行才真的不会被读到——
                // 只声明不排除的话规则是白写的（这个坑实测踩过）。
                //
                // 【NULL 必须显式折成「非越界」】COALESCE(diag_time,'1970-01-02')：
                // 直接写 diag_time > 上界 时，NULL 行使整个表达式为 UNKNOWN，
                // NOT(UNKNOWN) 仍是 UNKNOWN，这些行会<b>既不插入也不被归因</b>，
                // 对账变成「N 行去向不明」——adviceDrug 那次实测白丢了 2,511 行。
                List.of(new StgMapping.Unmatched(
                        "诊断时间越界（超出 TIMESTAMP 可表示范围 1970-01-01~2038-01-19），"
                                + "实测 1 行为 4025-07-11，疑似将 2025 误录为 4025；"
                                + "该行会使整批插入失败，故隔离待人工修正",
                        "(COALESCE(diag_time, '1970-01-02') > '2038-01-19 03:14:07'"
                                + " OR COALESCE(diag_time, '1970-01-02') < '1970-01-01 00:00:01')",
                        true)));
    }

    /** 批次占位符：由 StgExtractor 在执行前替换为实际 load_batch */
    public static String batchPlaceholder() {
        return "{batch}";
    }

    private static StgMapping.Column col(String stgColumn, String srcExpr) {
        return new StgMapping.Column(stgColumn, srcExpr);
    }

    /**
     * CAST 到指定字符宽度。
     * <p>
     * <b>用 {@code VARCHAR} 不用 {@code CHAR}：</b>DM 的 CHAR 是定长，
     * 不足部分补空格，读回来 {@code 'abc'} 会变成 {@code 'abc   '}；
     * 逐值比对会全部不一致，而且这个差异在有索引比较时还会导致命中失败。
     */
    private static String cast(String column, int width) {
        return "CAST(" + column + " AS VARCHAR(" + width + "))";
    }
}

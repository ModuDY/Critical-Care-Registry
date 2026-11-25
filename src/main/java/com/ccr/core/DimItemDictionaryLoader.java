package com.ccr.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 把某个模块的源字典同步到 {@code dim_item}（任务 T2.4）。
 *
 * <p><b>为什么做成按模块参数化，而不是复制一份血气版：</b>
 * 实测 A 院 {@code config_lis_item}（检验）与 {@code config_abs_item}（血气）
 * 的字段结构除两个本层用不到的列外完全一致：
 * <pre>
 *   config_abs_item 多出 is_print_show、depart_code
 *   两表其余列同名同型：item_code / item_name / item_unit / min_value /
 *   max_value / sort_no / status / del_flag / del_by / del_time /
 *   create_by / create_time / update_by / update_time / tenant_id
 * </pre>
 * 复制一份装载器意味着「改一处口径要记得改两处」——本项目已经因为
 * 两处各拼同一套过滤条件而出过闸门永远不满足的问题，这里不再重演。
 *
 * <p><b>为什么模块与源表用白名单而不是自由传参：</b>
 * 源表名会直接拼进 SQL。用白名单把「调用方传什么」收敛成两个确定组合，
 * 既挡住拼接注入，也让「新增一个字典模块」必须先在这里登记——
 * 漏登记会在启动期报错，而不是等到某次任务执行时才失败。
 *
 * <p><b>为什么软删项目也写入：</b>
 * {@code del_flag<>0} 的项目在源侧已停用，但历史事实仍指向它。
 * 不写进来的后果是：老数据在事实层找不到项目名，报表显示为编码；
 * 或者更糟——被当成「非白名单」过滤掉，历史批次行数凭空变小。
 * 删除标记照实写入 {@code dim_item.del_flag}，由下游自行决定是否展示。
 */
public class DimItemDictionaryLoader {

    /** 模块 -> 源字典表。新增模块必须在此登记。 */
    private static final Map<String, String> ALLOWED_SOURCES = Map.of(
            "lab", "config_lis_item",
            "abs", "config_abs_item",
            "observe", "config_observe_item",
            "io", "config_io_item",
            // 药品：11,983→14,983 行（A 院实测）。列名与检验/血气/观测同构
            //（item_code / item_name / item_unit / del_flag / status 都在），
            // 故可复用本装载器；差异只在无区间列、无 io_type，见下方两处登记。
            "drug", "config_drug");

    /**
     * 需要把源 {@code is_number} 带进 {@code dim_item} 的模块。
     *
     * <p><b>只有 observe 需要，这不是图省事：</b>实测 {@code config_observe_item}
     * 的 175 个有效项里 {@code is_number=1} 只有 7 项，其余是文字型观测
     * （如 GCS 编码串、大便性状、皮色）。{@code obs_out_of_range} 这条 DQ
     * 明确写 {@code i.is_number='1'} 才比较数值区间——若统一留空，
     * 该 DQ 会一行都不命中，报表显示「没有越界」，实际是全被跳过。
     *
     * <p>检验与血气字典没有该列（或该列与数值判定无关），保持留空：
     * 用「实验室结果是否数值」来推断会重复 {@code fact_lab} 已有的解析结果，
     * 反而制造两套口径。
     */
    private static final Set<String> MODULES_WITH_IS_NUMBER = Set.of("observe");

    /**
     * 需要把源 {@code is_number} 列读出来的模块。
     *
     * <p>{@code config_lis_item} 与 {@code config_abs_item} 没有该列，
     * 无条件查会在真实库上直接 {@code Unknown column}。
     */
    private static final Map<String, String> IS_NUMBER_COLUMN = Map.of(
            "observe", "is_number");

    /**
     * 出入方向列：仅 io 字典有 {@code io_type}（i=入量/o=出量/d=描述项）。
     *
     * <p><b>为什么必须带进 dim_item：</b>{@code fact_input}/{@code fact_output}
     * 用「同一份 item_code 白名单 + io_type」区分方向——实测源数据 item_code 前缀
     * 不可靠（出量项 {@code ii_nl} 尿量、{@code ii_cll} 超滤仍以 ii_ 开头），
     * 唯一权威是 {@code config_io_item.io_type}。不沉淀到维度，两个事实装载器
     * 就得各自回查源字典，方向口径会出现两份。
     *
     * <p><b>d（描述项）不带进：</b>753 项里 11 项是描述/标题，无出入量含义，
     * 入维度会让它成为一个永远查不到事实的「幽灵项目」。这里直接不读进来。
     */
    private static final Set<String> MODULES_WITH_IO_TYPE = Set.of("io");

    /**
     * 没有 min_value/max_value 列的字典。
     *
     * <p>实测 {@code config_io_item} 与 {@code config_drug} 都没有这两列
     * （前者按「量」、后者按「剂量与浓度」管理，都不是「区间」），
     * 无条件查会 {@code Unknown column}。lab/abs/observe 字典有该列，照常读取。
     */
    private static final Set<String> MODULES_WITHOUT_VALUE_RANGE = Set.of("io", "drug");

    /**
     * 编码列名为 {@code drug_code} 而不是 {@code item_code} 的字典。
     *
     * <p>实测 {@code config_drug} 的列是 {@code drug_code / drug_name / unit_code ...}，
     * 没有 {@code item_code}。不加这层映射会 {@code Unknown column 'item_code'}，
     * 而错误信息只指向一条 SELECT，看不出是「列名差异」还是「表不存在」。
     *
     * <p>{@code item_name} 与 {@code item_unit} 在 {@code config_drug} 里同样不存在，
     * 而是 {@code drug_name} 与 {@code unit_code}，一并映射。
     */
    private static final Set<String> MODULES_WITH_DRUG_CODE = Set.of("drug");

    private static final Logger log = LoggerFactory.getLogger(DimItemDictionaryLoader.class);

    private final Supplier<DataSource> icuProvider;
    private final Supplier<DataSource> researchProvider;
    private final String sourceDb;
    private final String targetDb;
    private final String sourceModule;
    private final String sourceTable;

    /**
     * 必须出现在 {@code dim_item(lab)} 的编码（由调用方注入站点 LIS 取数编码）。
     *
     * <p><b>为什么需要这个补丁：</b>实测两院 {@code config_lis_item} 都不完整——
     * A 院 10 条里没有 502330（总胆红素）与 502338（肌酐），
     * B 院 11 条里没有 100010（总胆红素）。但源 LIS 明细表里这些编码有大量数据，
     * 抽取阶段的 {@code lis_item_code} 白名单也是按这三项配的。
     *
     * <p>于是形成一个**双向不一致的死角**：
     * <pre>
     *   抽取白名单（StgMappings.LIS_SOFA_CODES）：血小板 / 总胆红素 / 肌酐  ← 三项都要
     *   字典（config_lis_item → dim_item）    ：只有血小板及其它无关项   ← 缺两项
     * </pre>
     * 结果：总胆红素与肌酐被抽进 STG，却在 {@code fact_lab} 装载时判
     * 「非 lab 字典白名单」整片过滤。对账仍平衡（过滤数如实计入），
     * 报表只显示「SOFA 缺项较多」，看不出根因是字典缺项。
     *
     * <p>故：抽取白名单里的编码，字典里没有就按 STG 里的真实名称补进去。
     * 这不是「绕过字典」，而是让字典覆盖住「我们已经决定要取的那三项」——
     * 取数范围与白名单必须一致，任何一边单独变更都会静默丢数据。
     */
    private final Set<String> requiredItemCodes;

    /**
     * 本次未能解析出名称的白名单编码。
     *
     * <p>它们不会进 {@code dim_item}，对应的 {@code fact_lab} 行会被如实计为
     * 「非白名单过滤」——损失可见，但不是黑洞。记下来是为了让调用方能把它
     * 写进任务日志，而不是只在跑批那一刻的 stdout 里出现过一次。
     */
    private final java.util.List<String> unresolvedCodes = new java.util.ArrayList<>();

    public DimItemDictionaryLoader(Supplier<DataSource> icuProvider,
                                   Supplier<DataSource> researchProvider,
                                   String sourceDb, String targetDb,
                                   String sourceModule) {
        this(icuProvider, researchProvider, sourceDb, targetDb, sourceModule, Set.of());
    }

    public DimItemDictionaryLoader(Supplier<DataSource> icuProvider,
                                   Supplier<DataSource> researchProvider,
                                   String sourceDb, String targetDb,
                                   String sourceModule, Set<String> requiredItemCodes) {
        if (icuProvider == null || researchProvider == null) {
            throw new IllegalArgumentException("源库与目标库连接提供者不能为空");
        }
        if (sourceDb == null || sourceDb.isBlank() || targetDb == null || targetDb.isBlank()) {
            throw new IllegalArgumentException("源库与目标库名不能为空");
        }
        if (sourceModule == null || sourceModule.isBlank()) {
            throw new IllegalArgumentException("字典模块不能为空");
        }
        String table = ALLOWED_SOURCES.get(sourceModule);
        if (table == null) {
            throw new IllegalArgumentException("未登记的字典模块: " + sourceModule
                    + "，已登记: " + ALLOWED_SOURCES.keySet());
        }
        this.icuProvider = icuProvider;
        this.researchProvider = researchProvider;
        this.sourceDb = sourceDb;
        this.targetDb = targetDb;
        this.sourceModule = sourceModule;
        this.sourceTable = table;
        this.requiredItemCodes = requiredItemCodes == null ? Set.of() : Set.copyOf(requiredItemCodes);
    }

    public String sourceModule() {
        return sourceModule;
    }

    /** 字典量小，使用单事务逐行 INSERT/UPDATE，避开 DM 对 IDENTITY 的 MERGE 限制。 */
    public Result load() throws SQLException {
        try (Connection source = icuProvider.get().getConnection();
             Connection target = researchProvider.get().getConnection()) {
            target.setAutoCommit(false);
            try {
                Map<String, DictionaryItem> items = readSource(source);
                fillRequiredItems(target, items);
                Map<String, Long> existing = readExisting(target);
                // 逐行 UPDATE/INSERT 在药品字典（8,745 项）上要跑几十分钟，
                // 期间研究库连接会被服务端切断（实测 2 分 20 秒后 Socket error）。
                // 改为批量写：批量 INSERT + 一条批量 UPDATE，往返次数从 O(行数) 降到 O(批数)。
                List<DictionaryItem> toInsert = new ArrayList<>();
                List<DictionaryItem> toUpdate = new ArrayList<>();
                for (DictionaryItem item : items.values()) {
                    if (existing.containsKey(item.itemCode())) {
                        toUpdate.add(item);
                    } else {
                        toInsert.add(item);
                    }
                }
                int inserted = batchWrite(target, toInsert, true);
                int updated = batchWrite(target, toUpdate, false);
                target.commit();
                Result result = new Result(items.size(), inserted, updated,
                        java.util.List.copyOf(unresolvedCodes));
                log.info("dim_item 字典同步完成：module={}，源={}，新增={}，更新={}"
                                + (drugDuplicateRows > 0
                                ? "，同码多规格跳过=" + drugDuplicateRows : "")
                                + (!result.unresolvedCodes().isEmpty()
                                ? "，白名单未解析=" + result.unresolvedCodes() : ""),
                        sourceModule, result.sourceCount(), result.insertedCount(),
                        result.updatedCount());
                return result;
            } catch (SQLException | RuntimeException e) {
                // 连接已被 socketTimeout 切断时 rollback 也会抛，
                // 直接写 target.rollback() 会让「Connection is closed」
                // 顶掉真正的失败原因，看到的就是假象
                SafeRollback.attempt(target, e);
                throw e;
            }
        }
    }

    /** 批量写单次提交的行数 */
    private static final int BATCH_SIZE = 500;

    /** 药品字典中因同一 drug_code 多规格而被跳过的行数（仅用于日志说明） */
    private int drugDuplicateRows;

    private Map<String, DictionaryItem> readSource(Connection c) throws SQLException {
        // 只取本层用到的列。各字典列有差异，按模块裁剪：
        //   io 无 min_value/max_value（按量管理，无区间）；
        //   is_number 仅 observe 有；io_type 仅 io 有；
        //   drug 的编码列叫 drug_code 而不是 item_code（实测 config_drug 无 item_code）。
        boolean withIsNumber = MODULES_WITH_IS_NUMBER.contains(sourceModule);
        boolean withRange = !MODULES_WITHOUT_VALUE_RANGE.contains(sourceModule);
        boolean withIoType = MODULES_WITH_IO_TYPE.contains(sourceModule);
        // 药品字典的列名与其它四本字典几乎全不同（实测 config_drug 共 28 列，
        // 只有 drug_code/drug_name/unit_code/del_flag 能与公共列对上，
        // 其余如 status/sort_no/tenant_id/del_by/create_by 根本不存在）。
        // 用别名把差异收敛到一条 SELECT 里，下游读列名不必再分支。
        boolean isDrug = MODULES_WITH_DRUG_CODE.contains(sourceModule);
        String sql = isDrug
                ? "SELECT drug_code AS item_code, drug_name AS item_name,"
                + " unit_code AS item_unit, NULL AS sort_no,"
                + " NULL AS status, del_flag, NULL AS tenant_id, NULL AS del_by,"
                + " NULL AS del_time, NULL AS create_by, NULL AS create_time,"
                + " NULL AS update_by, NULL AS update_time"
                + " FROM " + sourceDb + "." + sourceTable
                // 按 (drug_code, unit_code, dose) 排序：同一 code 多规格时，
                // 保留的第一条是「最小的单位与剂量」，让「保留哪一条」是确定的，
                // 而不是取决于物理存储顺序（后者会让两次重跑的字典内容不同）
                + " ORDER BY drug_code, unit_code, dose"
                : "SELECT item_code AS item_code, item_name, item_unit,"
                + (withRange ? " min_value, max_value," : "")
                + " sort_no,"
                + " status, del_flag, tenant_id, del_by, del_time, create_by, create_time,"
                + " update_by, update_time"
                + (withIsNumber ? ", " + IS_NUMBER_COLUMN.get(sourceModule) : "")
                + (withIoType ? ", io_type" : "")
                + " FROM " + sourceDb + "." + sourceTable
                + " ORDER BY item_code";
        Map<String, DictionaryItem> items = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                DictionaryItem item = new DictionaryItem(trim(rs.getString("item_code")),
                        rs.getString("item_name"), rs.getString("item_unit"),
                        withRange ? rs.getBigDecimal("min_value") : null,
                        withRange ? rs.getBigDecimal("max_value") : null,
                        nullableInt(rs, "sort_no"), rs.getString("status"),
                        rs.getString("del_flag"), rs.getString("tenant_id"), rs.getString("del_by"),
                        rs.getTimestamp("del_time"), rs.getString("create_by"),
                        rs.getTimestamp("create_time"), rs.getString("update_by"),
                        rs.getTimestamp("update_time"),
                        withIsNumber ? yesNo(rs.getString(IS_NUMBER_COLUMN.get(sourceModule))) : null,
                        withIoType ? ioType(rs.getString("io_type")) : null);
                if (withIoType && item.ioType() == null) {
                    // io_type='d'（描述项）或无方向：不进维度，见 MODULES_WITH_IO_TYPE 注释
                    continue;
                }
                validate(item);
                DictionaryItem previous = items.putIfAbsent(item.itemCode(), item);
                if (previous != null) {
                    if (MODULES_WITH_DRUG_CODE.contains(sourceModule)) {
                        // 药品字典里同一 drug_code 可以对应多种规格：实测 8,745 个编码里
                        // 5,428 个有多行，其中 135 个连 unit_code 都不同
                        //（如 1mg 与 5mg 两支同码）。dim_item 唯一键是
                        // (source_module, item_code)，无法分行登记。
                        // 保留首行（按 unit_code 排序后取最小规格）并跳过其余，
                        // 不报错——报错会让整个字典任务失败，而药品事实本身
                        // 允许 item_id 为空，不依赖这张字典完整性。
                        drugDuplicateRows++;
                        continue;
                    }
                    throw new SQLException(sourceTable + ".item_code 去空格后重复: "
                            + item.itemCode());
                }
            }
        }
        if (items.isEmpty()) {
            throw new SQLException(sourceTable + " 为空，拒绝清空或绕过 "
                    + sourceModule + " 科研白名单");
        }
        return items;
    }

    /**
     * 把「取数白名单里、但源字典里没有」的编码补进字典。
     *
     * <p>补进来的项名称与单位取自 <b>STG 里已搬运的真实值</b>
     * （{@code stg_patient_info_lis_item.lis_item_name/lis_item_unit}），
     * 不是编造的占位文本——编造会让报表显示「未命名项目」，
     * 反而看不出它其实是被正常抽取的真实指标。
     *
     * <p><b>【STG 里也查不到时：不抛异常，但绝不静默】</b>
     *
     * <p>早期版本在这里直接抛 {@code SQLException}，意图是「宁可失败也不留洞」。
     * 实测证明这个取舍错了（B 院 2026-11-25 首轮 app-console.log）：
     * <pre>
     *   任务 15 etl_dim_lab_items 失败：编码 100010 既不在源字典也不在 STG
     *   任务 25 etl_fact_lab         前置未成功，跳过
     *   任务 30 etl_derived_kdigo    前置未成功，跳过
     *   任务 31 etl_derived_apache2  前置未成功，跳过
     * </pre>
     * 一个解析不出的编码，把<b>整条实验室链路</b>一起拖死——血小板、肌酐
     * 这些能正常解析的项目也一条都没进 {@code dim_item}，
     * {@code fact_lab} 一行都没装。丢的从「一项」变成「全部」。
     *
     * <p>更糟的是失败原因指向「字典与抽取不一致」，而那次真正的原因是
     * STG 本身为空（首跑把历史全跳过），排查方向完全被带偏。
     *
     * <p>现在的口径：
     * <ul>
     *   <li>能解析的照常补入、照常提交——不让一个坏编码连累其余项目；</li>
     *   <li>解析不出的记进 {@link Result#unresolvedCodes()}，由调用方写进日志与
     *       对账原因，<b>并且不把通道判为失败</b>——因为下游装载本就能把这类行
     *       如实计为「非白名单过滤」，样本量损失是可见的（{@code filteredCount}），
     *       不是黑洞；</li>
     *   <li>仍然打 ERROR，措辞明确指出该补什么（院方 {@code config_lis_item}）。</li>
     * </ul>
     */
    private void fillRequiredItems(Connection target, Map<String, DictionaryItem> items)
            throws SQLException {
        if (requiredItemCodes.isEmpty()) {
            return;
        }
        List<String> missing = requiredItemCodes.stream()
                .filter(code -> !items.containsKey(code))
                .sorted()
                .toList();
        if (missing.isEmpty()) {
            return;
        }
        Map<String, String[]> fromStg = readNamesFromStg(target, missing);
        for (String code : missing) {
            String[] nameUnit = fromStg.get(code);
            if (nameUnit == null) {
                // 不抛异常，但必须留下不可忽视的痕迹
                unresolvedCodes.add(code);
                log.error("取数白名单编码 {} 在源字典 {} 与 STG 中都查不到名称："
                                + "该编码的 {} 行会被判为「非白名单」过滤，"
                                + "对应临床项在结果里恒缺。"
                                + "常见原因有二：① LIS 抽取尚未搬入该编码（先确认 STG 非空）；"
                                + "② 站点配置 lisSofaCodes 与院方实际编码不一致。"
                                + "补全院方 config_lis_item 可根治。其余编码照常同步",
                        code, sourceTable, sourceModule);
                continue;
            }
            DictionaryItem filler = new DictionaryItem(code, nameUnit[0], nameUnit[1],
                    null, null, null, "1", "0", null, null, null,
                    // 【必须填 create_time / update_time】
                    // 初版这里传 null，实测 dim_item 里补入的 100010 审计时间为空，
                    // 而同一张表的其它 11 条都有值。后果不是「少个字段」：
                    // 排查「为什么某编码 0 行」时，只能靠 create_time 判断
                    // 「字典是不是在事实装载之后才补入的」——这条线索一旦为空，
                    // 就只剩两种同样合理的猜测（字典缺项 / 取数写错），
                    // 而它们的修法完全相反。B 院总胆红素 36,822 行全被过滤，
                    // 就是这么被误判过一次的。
                    null, Timestamp.from(java.time.Instant.now()), null,
                    Timestamp.from(java.time.Instant.now()),
                    null, null);
            validate(filler);
            items.put(code, filler);
            log.warn("字典 {} 不含编码 {}（{}），已按 STG 中的真实名称补入 dim_item。"
                            + "建议院方补全 config_lis_item，否则每次同步都要走这条补丁路径",
                    sourceModule, code, nameUnit[0]);
        }
    }

    /**
     * 从 STG 里取编码的真实名称与单位（取出现最多的一行）。
     *
     * <p>只查 STG 不查源明细表：源 LIS 表 8,125 万行且无名称索引，
     * 一次聚合要几十秒到超时；STG 只装本次取数范围（百万级）且有批次索引。
     */
    private Map<String, String[]> readNamesFromStg(Connection target, List<String> codes) {
        Map<String, String[]> out = new LinkedHashMap<>();
        if (!"lab".equals(sourceModule)) {
            return out;
        }
        // 【必须按编码取「众数名称」而不是 MAX(名称)】
        // MAX() 取的是字典序最大者，实测会把同一编码下的异常写法（乱码、带星号前缀）
        // 选中，写进 dim_item 后下游按名称匹配就全部落空：
        // 502338 的真实项目名是「肌酐」，而 MAX() 取到的是一个乱码串，
        // 于是 KDIGO 按 item_name LIKE '%肌酐%' 一条都匹配不到，
        // 6,623 个停留全部报缺项——而 dim_item 里明明有这一行、fact_lab 里也有数据。
        //
        // 改成「按名称分组计数、取出现最多的那个」，这才是同一编码的真实名称。
        StringBuilder in = new StringBuilder();
        for (String c : codes) {
            if (in.length() > 0) {
                in.append(',');
            }
            in.append('\'').append(c.replace("'", "''")).append('\'');
        }
        String sql = "SELECT lis_item_code, lis_item_name, lis_item_unit, COUNT(*) AS n"
                + " FROM " + targetDb + ".stg_patient_info_lis_item"
                + " WHERE lis_item_code IN (" + in + ")"
                + " GROUP BY lis_item_code, lis_item_name, lis_item_unit"
                + " ORDER BY lis_item_code, COUNT(*) DESC";
        try (PreparedStatement ps = target.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            // 按编码排列且行数降序，第一条即该编码出现最多的名称
            while (rs.next()) {
                String code = trim(rs.getString("lis_item_code"));
                if (out.containsKey(code)) {
                    continue;
                }
                String name = trim(rs.getString("lis_item_name"));
                String unit = trim(rs.getString("lis_item_unit"));
                if (name == null || name.isBlank()) {
                    name = "LIS-" + code;
                }
                out.put(code, new String[]{name, unit});
            }
        } catch (SQLException e) {
            log.warn("从 STG 补名称失败（将回退为报错）: {}", e.toString());
        }
        return out;
    }

    private Map<String, Long> readExisting(Connection c) throws SQLException {
        Map<String, Long> existing = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + targetDb
                + ".dim_item WHERE source_module = '" + sourceModule + "'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = trim(rs.getString("item_code"));
                Long previous = existing.putIfAbsent(code, rs.getLong("id"));
                if (previous != null && previous.longValue() != rs.getLong("id")) {
                    throw new SQLException("dim_item 编码去空格后对应多个代理键: " + code);
                }
            }
        }
        return existing;
    }

    /**
     * 批量写入（插入或更新），返回实际处理行数。
     *
     * <p>用 {@code addBatch/executeBatch} 而不是逐行 {@code executeUpdate}：
     * 药品字典 8,745 项的逐行写入实测 2 分钟后连接被服务端切断，
     * 而成批提交把往返次数降到 1/500。
     */
    private int batchWrite(Connection c, List<DictionaryItem> items, boolean isInsert)
            throws SQLException {
        if (items.isEmpty()) {
            return 0;
        }
        String sql = isInsert
                ? "INSERT INTO " + targetDb + ".dim_item (source_module, item_code,"
                + " item_name, item_unit, sign_code, val_min, val_max, risk_min, risk_max,"
                + " is_number, io_type, tenant_id, del_flag, del_by, del_time, create_by,"
                + " create_time, update_by, update_time, sort_no, status)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                : "UPDATE " + targetDb + ".dim_item SET item_name = ?, item_unit = ?,"
                + " sign_code = ?, val_min = ?, val_max = ?, risk_min = ?, risk_max = ?,"
                + " is_number = ?, io_type = ?, tenant_id = ?, del_flag = ?, del_by = ?,"
                + " del_time = ?, create_by = ?, create_time = ?, update_by = ?, update_time = ?,"
                + " sort_no = ?, status = ? WHERE source_module = '" + sourceModule
                + "' AND item_code = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int pending = 0;
            for (DictionaryItem item : items) {
                if (isInsert) {
                    ps.setString(1, sourceModule);
                    ps.setString(2, item.itemCode());
                    bindValues(ps, item, 3);
                } else {
                    bindValues(ps, item, 1);
                    ps.setString(20, item.itemCode());
                }
                ps.addBatch();
                pending++;
                if (pending % BATCH_SIZE == 0) {
                    ps.executeBatch();
                }
            }
            if (pending % BATCH_SIZE != 0) {
                ps.executeBatch();
            }
        }
        return items.size();
    }

    private void insert(Connection c, DictionaryItem item) throws SQLException {
        String sql = "INSERT INTO " + targetDb + ".dim_item (source_module, item_code,"
                + " item_name, item_unit, sign_code, val_min, val_max, risk_min, risk_max,"
                + " is_number, io_type, tenant_id, del_flag, del_by, del_time, create_by, create_time,"
                + " update_by, update_time, sort_no, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, sourceModule);
            ps.setString(2, item.itemCode());
            bindValues(ps, item, 3);
            ps.executeUpdate();
        }
    }

    private void update(Connection c, DictionaryItem item) throws SQLException {
        String sql = "UPDATE " + targetDb + ".dim_item SET item_name = ?, item_unit = ?,"
                + " sign_code = ?, val_min = ?, val_max = ?, risk_min = ?, risk_max = ?,"
                + " is_number = ?, io_type = ?, tenant_id = ?, del_flag = ?, del_by = ?, del_time = ?,"
                + " create_by = ?, create_time = ?, update_by = ?, update_time = ?,"
                + " sort_no = ?, status = ? WHERE source_module = '" + sourceModule
                + "' AND item_code = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindValues(ps, item, 1);
            ps.setString(20, item.itemCode());
            ps.executeUpdate();
        }
    }

    private static void bindValues(PreparedStatement ps, DictionaryItem item, int offset)
            throws SQLException {
        ps.setString(offset, item.itemName());
        ps.setString(offset + 1, item.itemUnit());
        ps.setString(offset + 2, null);
        setDecimal(ps, offset + 3, item.valMin());
        setDecimal(ps, offset + 4, item.valMax());
        setDecimal(ps, offset + 5, null);
        setDecimal(ps, offset + 6, null);
        // is_number：观测字典如实写入（obs_out_of_range 只比较数值型项目）；
        // 检验/血气/io 字典无该列，保持 null，不臆造。
        if (item.isNumber() == null) {
            ps.setNull(offset + 7, Types.CHAR);
        } else {
            ps.setString(offset + 7, item.isNumber());
        }
        // io_type：仅 io 字典有值（i/o）；其余模块保持 null，不占语义。
        if (item.ioType() == null) {
            ps.setNull(offset + 8, Types.CHAR);
        } else {
            ps.setString(offset + 8, item.ioType());
        }
        ps.setString(offset + 9, item.tenantId());
        ps.setString(offset + 10, item.delFlag());
        ps.setString(offset + 11, item.delBy());
        ps.setTimestamp(offset + 12, item.delTime());
        ps.setString(offset + 13, item.createBy());
        ps.setTimestamp(offset + 14, item.createTime());
        ps.setString(offset + 15, item.updateBy());
        ps.setTimestamp(offset + 16, item.updateTime());
        if (item.sortNo() == null) {
            ps.setNull(offset + 17, Types.INTEGER);
        } else {
            ps.setInt(offset + 17, item.sortNo());
        }
        ps.setString(offset + 18, item.status());
    }

    private void validate(DictionaryItem item) throws SQLException {
        requireLength("item_code", item.itemCode(), 64, false);
        requireLength("item_name", item.itemName(), 128, true);
        requireLength("item_unit", item.itemUnit(), 32, true);
        requireLength("tenant_id", item.tenantId(), 32, true);
        requireLength("del_by", item.delBy(), 32, true);
        requireLength("create_by", item.createBy(), 32, true);
        requireLength("update_by", item.updateBy(), 32, true);
        requireLength("status", item.status(), 16, true);
        // 实测两字典的 del_flag / status 都是 tinyint（0/1），
        // 但读成字符串后仍是 "0"/"1"；出现别的值说明源系统口径变了，必须显式失败
        if (!"0".equals(item.delFlag()) && !"1".equals(item.delFlag())) {
            throw new SQLException(sourceTable + ".del_flag 仅支持 0/1，项目=" + item.itemCode()
                    + "，实际=" + item.delFlag());
        }
    }

    private void requireLength(String column, String value, int max, boolean nullable)
            throws SQLException {
        if (value == null) {
            if (nullable) {
                return;
            }
            throw new SQLException(sourceTable + "." + column + " 不能为空");
        }
        if (value.isBlank() && !nullable) {
            throw new SQLException(sourceTable + "." + column + " 不能为空白");
        }
        if (value.length() > max) {
            throw new SQLException(sourceTable + "." + column + " 超过 " + max + " 字符，禁止截断");
        }
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static void setDecimal(PreparedStatement ps, int index, BigDecimal value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    public record Result(int sourceCount, int insertedCount, int updatedCount,
                         java.util.List<String> unresolvedCodes) {
        /** 兼容旧调用方：无未解析编码时等价于空列表 */
        public Result(int sourceCount, int insertedCount, int updatedCount) {
            this(sourceCount, insertedCount, updatedCount, java.util.List.of());
        }

        public int processedCount() {
            return insertedCount + updatedCount;
        }

        public boolean balanced() {
            return sourceCount == processedCount();
        }

        /** 白名单里既不在源字典、也不在 STG 的编码（未解析，恒缺该临床项） */
        public java.util.List<String> unresolvedCodes() {
            return unresolvedCodes == null ? java.util.List.of() : java.util.List.copyOf(unresolvedCodes);
        }
    }

    private record DictionaryItem(String itemCode, String itemName, String itemUnit,
                                  BigDecimal valMin, BigDecimal valMax, Integer sortNo,
                                  String status, String delFlag, String tenantId,
                                  String delBy, Timestamp delTime, String createBy,
                                  Timestamp createTime, String updateBy, Timestamp updateTime,
                                  String isNumber, String ioType) {
    }

    /**
     * 源 {@code is_number}（tinyint 0/1）转 {@code dim_item.is_number CHAR(1)}。
     *
     * <p>只认 0/1：出现别的值说明源系统口径变了，静默当成 null 会让
     * {@code obs_out_of_range} 悄悄少检查一批项目。
     */
    private static String yesNo(String raw) throws SQLException {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        if (!"0".equals(v) && !"1".equals(v)) {
            throw new SQLException("is_number 仅支持 0/1，实际=" + v);
        }
        return v;
    }

    /**
     * 源 {@code io_type}（i/o/d）归一化。
     *
     * <p>只放行 i（入量）与 o（出量）——这两类才进 {@code dim_item}；
     * d（描述/标题项）与其余任何值一律返回 {@code null}，由调用方跳过该条，
     * 不进维度。出现 i/o/d 之外的值说明源口径变了，按「无方向」处理并跳过，
     * 比猜一个方向更安全：猜错会把入量项写进出量白名单，液体平衡直接失真。
     */
    private static String ioType(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        if ("i".equals(v) || "o".equals(v)) {
            return v;
        }
        return null;
    }

    /** 已登记模块，供配置类与测试断言用。 */
    public static Set<String> registeredModules() {
        return ALLOWED_SOURCES.keySet();
    }
}

package com.ccr.web;

import java.util.List;
import java.util.Map;

/**
 * 变量字典的模块 → 事实表映射，以及覆盖率的分母口径。
 *
 * <p><b>为什么单独成类而不是写在 SQL 字符串里：</b>
 * 这张映射表是「一个变量到底落在哪张事实表、覆盖率的分母该数谁」的唯一依据。
 * 散落在各处会立刻出错 —— 而错的方式很隐蔽：分母取错不会报 SQL 错误，
 * 只会让覆盖率数字偏大或偏小，看的人以为「这个变量缺得多」或「覆盖得很好」。
 *
 * <p><b>映射依据来自装载器常量，不是猜的：</b>
 * <ul>
 *   <li>{@code DimAbsItemLoader.SOURCE_MODULE = "abs"} → {@code FactBloodgasLoader}</li>
 *   <li>{@code DimLabItemLoader} = {@code "lab"} → {@code FactLabLoader}</li>
 *   <li>{@code DimObserveItemLoader} = {@code "observe"} → {@code FactObservationLoader}</li>
 *   <li>{@code DimIoItemLoader} = {@code "io"} → {@code FactInputLoader} / {@code FactOutputLoader}</li>
 *   <li>{@code DimDrugItemLoader} = {@code "drug"} → {@code FactMedicationLoader}</li>
 * </ul>
 *
 * <p><b>分母口径必须按事实表的实际粒度区分</b>，这是本类最重要的一处细节：
 * {@code fact_lab} 只有 {@code encounter_id}，<b>没有</b> {@code stay_id}；
 * 其余事实表都有 {@code stay_id}。
 * 若统一按 {@code dim_stay} 计数，检验类变量的覆盖率会算成
 * 「覆盖停留数 / 总停留数」，看起来成立，实际量的是两套粒度的比值 ——
 * 一个住院可以对应多次 ICU 停留，这个比值可能大于 1，
 * 而页面上没有任何东西提示它无意义。
 */
public final class VariableCatalog {

    /**
     * 事实表里的数值列名。
     *
     * <p><b>【实测纠正】所有事实表统一是 {@code item_value}，没有 {@code value_num}。</b>
     * 抽取层的 {@code stg_*} 表也没有这一列。曾误以为 {@code fact_lab} 用
     * {@code value_num}，导致 MySQL 报 {@code 1054 Unknown column}。
     *
     * <p>集中成常量而不是各模块写字面量：一旦将来某张表真的分叉，
     * 只改这一处（或改回按模块取值），而不是在六处字面量里找漏。
     */
    static final String NUMERIC_COLUMN = "item_value";

    private VariableCatalog() {
    }

    /**
     * 一个模块的覆盖率口径。
     *
     * @param module      dim_item.source_module
     * @param factTable   事实表名
     * @param grainColumn 用于统计「被覆盖的实体数」的列（stay_id 或 encounter_id）
     * @param baseTable   分母来源的维表（dim_stay 或 dim_encounter）
     * @param valueExpr   数值列名：所有事实表统一为 item_value（见下方说明）
     * @param ioType      仅 io 模块使用：i=入量 / o=出量；其它模块为 null
     */
    public record Grain(String module, String factTable, String grainColumn,
                        String baseTable, String valueExpr, String ioType) {

        /** 覆盖率分母的 SQL。按维表真实行数，不是估算 */
        String baseCountSql(String db) {
            return baseCountSql(db, "");
        }

        /**
         * 带队列范围的分母 SQL。
         *
         * <p><b>为什么分母也要按队列缩：</b>缺失率 = 1 − 覆盖数 / 分母。
         * 覆盖数按队列缩了、分母不缩，缺失率立刻变成大负数或恒为 0
         * ——「这个变量在课题人群里 120% 覆盖」是个只会让人不再信任整页的数字。
         * 两侧必须来自同一次筛选。
         *
         * <p>{@code cohortPredicate} 由调用方拼好（形如
         * {@code " AND id IN (SELECT ...)"}），本类不解释其含义：
         * 队列条件的编译在 {@code CohortFilterSql} 一处，
         * 在这里再拼一遍就会出现「分母与队列页人数差几个」那种查不出来的偏差。
         * 这里只用 {@code id}，因为两张基表（{@code dim_stay} /
         * {@code dim_encounter}）的主键都叫 {@code id}。
         */
        String baseCountSql(String db, String cohortPredicate) {
            return "SELECT COUNT(*) FROM " + db + "." + baseTable + " WHERE del_flag = '0'"
                    + (cohortPredicate == null ? "" : cohortPredicate);
        }
    }

    /**
     * 全部模块的口径。
     *
     * <p><b>【实测纠正 2026-11-05】数值列在所有事实表里统一叫 {@code item_value}，
     * 没有任何一张表叫 {@code value_num}。</b>
     *
     * <p>此前这里给 {@code lab / io / drug} 写的是 {@code value_num}，
     * 依据是"列名不统一"的假设。该假设是错的：{@code value_num} 只在设计稿里
     * 存在过，落地时所有事实表（{@code fact_lab / fact_input / fact_output /
     * fact_medication / fact_observation / fact_bloodgas}）都用 {@code item_value}。
     * 后果是 MySQL 直接报 {@code 1054 Unknown column 'value_num'}，
     * 变量详情页与质量页在 lab / io / drug 三个模块上全部打不开。
     *
     * <p>这个错误能躲过 1074 个单测，是因为它们都是**源码扫描或纯逻辑测试**，
     * 没有一条真正执行 SQL —— 列名拼错只有在真库上才暴露。
     *
     * <p><b>为什么不按表分别写列名了：</b>既然统一，就统一用
     * {@link #NUMERIC_COLUMN} 一个常量。各模块若真要分叉，
     * 那时再改回按模块取值，而不是先假想一个不存在的差异。
     */
    private static final List<Grain> GRAINS = List.of(
            new Grain("observe", "fact_observation", "stay_id", "dim_stay",
                    NUMERIC_COLUMN, null),
            new Grain("lab", "fact_lab", "encounter_id", "dim_encounter",
                    NUMERIC_COLUMN, null),
            new Grain("abs", "fact_bloodgas", "stay_id", "dim_stay",
                    NUMERIC_COLUMN, null),
            new Grain("io", "fact_input", "stay_id", "dim_stay",
                    NUMERIC_COLUMN, "i"),
            new Grain("io", "fact_output", "stay_id", "dim_stay",
                    NUMERIC_COLUMN, "o"),
            new Grain("drug", "fact_medication", "stay_id", "dim_stay",
                    NUMERIC_COLUMN, null));

    /**
     * 全部粒度声明。血缘视图（{@code com.ccr.web.lineage}）跨包消费，
     * 与变量字典页同源——两处看到「模块在哪张事实表」必须是同一份事实。
     */
    public static List<Grain> grains() {
        return GRAINS;
    }

    /** 按模块名 + io 方向找口径 */
    public static Grain grain(String module, String ioType) {
        if (module == null) {
            return null;
        }
        for (Grain g : GRAINS) {
            if (!module.equals(g.module())) {
                continue;
            }
            if ("io".equals(module)) {
                // 出入量两个方向各自一张事实表，必须按 io_type 区分。
                // 不分会把入量项算到出量表上，覆盖率直接为 0
                if (g.ioType() != null && g.ioType().equals(ioType)) {
                    return g;
                }
                continue;
            }
            return g;
        }
        return null;
    }

    /** 该模块是否已被支持（有事实表可统计）。未支持的模块如实返回 null，不猜 */
    static boolean supported(String module) {
        if (module == null) {
            return false;
        }
        for (Grain g : GRAINS) {
            if (module.equals(g.module())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 一次查询能覆盖多个模块时的合并查询。
     *
     * <p><b>为什么按事实表合并而不是按变量逐个查：</b>
     * {@code fact_observation} 是 1,812 万行。为 30 个变量各发一条
     * {@code SELECT COUNT(DISTINCT stay_id) WHERE item_id = ?}，
     * 即使走 {@code (item_id, item_time)} 索引，也是 30 次索引扫描。
     * 按 {@code item_id} 分组一次扫完，代价只跟该表的 item 基数有关。
     *
     * <p>返回 SQL 只做「按 item_id 统计覆盖实体数与总行数」，
     * 不在这里拼取值分布 —— 那需要按值域分桶，代价高得多，见
     * {@link #valueStatsSql}。
     */
    static String coverageSql(String db, Grain g, boolean mysql, String itemIdIn) {
        return coverageSql(db, g, mysql, itemIdIn, "");
    }

    /**
     * 带队列范围的覆盖率 SQL。
     *
     * <p><b>队列条件为什么放在 {@code item_id IN (...)} 之后、而不是驱动查询：</b>
     * 事实表上只有 {@code (item_id, item_time)} 索引，{@code stay_id} 不在索引里。
     * 若让队列子查询去驱动（把 {@code stay_id IN (...)} 写在最前面、让优化器
     * 先算人再找人），一次查询就要把 1,812 万行按 {@code stay_id} 过滤一遍
     * ——而这是每批 50 个变量各扫一次。反过来，保留 {@code item_id IN (...)}
     * 的索引范围扫、把队列集合当作过滤项叠加，扫描量与本轮改动前<b>完全相同</b>，
     * 只多一次对几千行的哈希探测。
     *
     * <p>故本方法只负责「把谓词接在正确的位置」，<b>不改变访问路径</b>。
     *
     * @param cohortPredicate 形如 {@code " AND stay_id IN (SELECT ...)"}，
     *                        空串表示全库口径（与改动前逐字相同）
     */
    static String coverageSql(String db, Grain g, boolean mysql, String itemIdIn,
                              String cohortPredicate) {
        // DM8 与 MySQL 的 COUNT(DISTINCT) 语义一致，这里无需分方言。
        // 但 del_flag 条件必须带上：软删行不该计入覆盖
        //
        // 【必须带 item_id 范围，不能整表 GROUP BY】
        // fact_observation 是 1,812 万行，而它只有 (item_id, item_time) 索引，
        // 该索引不含 stay_id 和 del_flag —— 整表 GROUP BY item_id 并
        // COUNT(DISTINCT stay_id) 意味着 1,812 万次回表读 stay_id。
        // 院方 innodb_buffer_pool_size 仅 128 MB，这个量的随机回表
        // 会把 buffer pool 全刷掉，拖慢同时在跑的装载。
        //
        // 限定 item_id IN (...) 后，优化器可以走 (item_id, item_time) 索引
        // 的等值前缀逐段扫，只回表读该 item 的行 —— 总量仍与整表聚合相同，
        // 但变成若干次范围扫而不是一次全范围扫，且能分批释放锁。
        return "SELECT item_id, COUNT(DISTINCT " + g.grainColumn() + ") AS covered,"
                + " COUNT(*) AS total"
                + " FROM " + db + "." + g.factTable()
                + " WHERE del_flag = '0' AND item_id IN (" + itemIdIn + ")"
                + (cohortPredicate == null ? "" : cohortPredicate)
                + " GROUP BY item_id";
    }

    /**
     * 单变量的值分布统计（缺失率与数值范围）。
     *
     * <p><b>为什么缺失率要按「覆盖实体数 / 分母实体数」而不是「空值数 / 总行数」：</b>
     * 变量的事实行数是变化的 —— 一个病人测了 10 次乳酸就有 10 行。
     * 按行算缺失率会得到「乳酸缺失率 0%」（因为有行就不缺），
     * 但那 10 行可能只来自 1 个病人，其余 6,622 个停留根本没测。
     * 科研上关心的正是后者：<b>有多少个病例有这个变量</b>。
     *
     * <p>故：缺失率 = 1 - 覆盖实体数 / 分母实体数。
     */
    static String valueStatsSql(String db, Grain g, long itemId) {
        return valueStatsSql(db, g, itemId, "");
    }

    /**
     * 带队列范围的单变量值分布。
     *
     * <p><b>为什么详情也必须跟着队列：</b>页面上覆盖率与数值范围是并排显示的。
     * 覆盖率按队列缩、数值范围按全库算，用户会看到「在我这 200 人里覆盖 82%，
     * 数值范围 0.5–38.2」——而那个区间的最大值可能来自一个不在队列里的病人。
     * 两个数字都能算得通，只有并排看才矛盾，而并排正是它们的摆放方式。
     *
     * <p>谓词位置与 {@link #coverageSql} 一致：接在 {@code item_id = ?} 之后，
     * 不改变访问路径。
     */
    static String valueStatsSql(String db, Grain g, long itemId, String cohortPredicate) {
        return "SELECT COUNT(DISTINCT " + g.grainColumn() + ") AS covered,"
                + " COUNT(*) AS total,"
                + " SUM(CASE WHEN " + g.valueExpr() + " IS NULL THEN 1 ELSE 0 END) AS nullRows,"
                + " MIN(" + g.valueExpr() + ") AS vmin,"
                + " MAX(" + g.valueExpr() + ") AS vmax"
                + " FROM " + db + "." + g.factTable()
                + " WHERE del_flag = '0' AND item_id = " + itemId
                + (cohortPredicate == null ? "" : cohortPredicate);
    }

    /** 模块中文名。与页面展示一致，集中在这里避免两处写不同译名 */
    public static String label(String module) {
        if (module == null) {
            return "未分类";
        }
        return switch (module) {
            case "lab" -> "实验室";
            case "abs" -> "血气";
            case "obs", "observation", "observe" -> "观测";
            case "io" -> "出入量";
            case "measure" -> "测量";
            case "doc" -> "文书评分";
            case "crrt" -> "CRRT";
            case "ecmo" -> "ECMO";
            case "drug" -> "药品";
            default -> module;
        };
    }

    /**
     * 变量类型判定。<b>三态：数值 / 文本 / 未声明。</b>
     *
     * <p><b>【实测纠正 2026-11-05】必须区分「明确是文本」与「字典没声明」。</b>
     * 原实现是 {@code "1".equals(rs.getString("is_number"))} 得到 boolean，
     * NULL 与 '0' 一起被判成 false → 一律标「文本」。
     *
     * <p>实测 {@code dim_item} 的分布是：
     * <pre>
     *   observe  is_number='1'   7 项   ← 唯一真的声明了数值的
     *   observe  is_number='0' 168 项
     *   abs      NULL           15 项
     *   drug     NULL         8,745 项
     *   io       NULL         1,722 项
     *   lab      NULL            12 项
     * </pre>
     * 即<b>只有 observe 模块把 is_number 写进字典</b>
     * （见 {@code DimItemDictionaryLoader.MODULES_WITH_IS_NUMBER}）。
     * 于是 lab 的血小板/胆红素/肌酐、drug 的剂量，全被标成「文本型」，
     * 而它们实际上都是能算的数值。
     *
     * <p><b>为什么不去猜：</b>「有单位就大概是数值」对检验成立，
     * 对药品不成立（药品名也有单位字段的语义），对描述型观测更不成立。
     * 用猜测填这一列，等于把一个已知的空白换成一个未知的对错。
     * 故如实标「未声明」，把判断依据留给用户 ——
     * 这也是本项目对「不知道」的一贯处理：不显示假值，也不显示 —。
     *
     * @param isNumber 字典声明：{@code "1"} 数值 / {@code "0"} 文本 / {@code null} 未声明
     */
    static String valueType(String isNumber, boolean hasUnit) {
        if (isNumber == null || isNumber.isBlank()) {
            // 字典没这一列，或该模块的装载器没有写入 —— 无法断言
            return "未声明";
        }
        if (!"1".equals(isNumber)) {
            return "文本";
        }
        return hasUnit ? "数值（带单位）" : "数值";
    }

    /** 参考区间描述。两段区间都可能是 NULL，此时如实说「未定义」 */
    static String referenceRange(String valMin, String valMax,
                                 String riskMin, String riskMax) {
        StringBuilder sb = new StringBuilder();
        if (valMin != null || valMax != null) {
            sb.append("正常 ").append(valMin == null ? "-∞" : valMin)
                    .append(" ~ ").append(valMax == null ? "+∞" : valMax);
        }
        if (riskMin != null || riskMax != null) {
            if (!sb.isEmpty()) {
                sb.append("；");
            }
            sb.append("危急 ").append(riskMin == null ? "-∞" : riskMin)
                    .append(" ~ ").append(riskMax == null ? "+∞" : riskMax);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /** 供测试断言用的映射快照 */
    static Map<String, Grain> asMap() {
        Map<String, Grain> m = new java.util.LinkedHashMap<>();
        for (Grain g : GRAINS) {
            m.put(g.module() + (g.ioType() == null ? "" : ":" + g.ioType()), g);
        }
        return m;
    }
}

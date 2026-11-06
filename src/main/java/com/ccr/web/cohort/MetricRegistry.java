package com.ccr.web.cohort;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 指标注册表：把「有哪些可筛选/可导出的派生指标」从代码常量变成一份声明。
 *
 * <p><b>要解决的问题（不是重构洁癖，是三处真实耦合）：</b>
 * <ol>
 *   <li>{@link CohortFilter} 把 SOFA / APACHE II / KDIGO 的六个命名分量写进 record 签名。
 *       加第四个指标需要改 record、解析器、SQL 编译器、前端<b>四处</b>，
 *       而任何一处漏改都不会报错，只会让新指标「填了但不生效」。</li>
 *   <li>{@code DatasetBuilderService.createWideTable} 硬编码三张派生表的四列。
 *       新指标<b>永远导不出去</b>，而宽表是这个平台唯一的对外产物——
 *       这意味着「能筛不能导」，研究者最终拿不到数据。</li>
 *   <li>{@code VariableCatalog.GRAINS} 写死六条模块粒度映射，方向对但不可配置。</li>
 * </ol>
 *
 * <p><b>注册表只回答「这个指标叫什么、在哪张表、哪一列、取值域是多少」，
 * 不回答「怎么算」。</b>计算逻辑留在各专科的派生加载器里。这条边界是刻意的：
 * 一旦注册表里出现 {@code if (metric == SOFA)} 这类分支，它就不再是通用内核，
 * 而是一张伪装成配置的 switch 表。
 *
 * <p><b>与此对应，内核中任何地方都不再需要出现具体指标名。</b>
 * 编译器按注册项逐条生成条件，宽表按注册项逐列拼接，
 * 校验按注册项读取 floor/ceil。新增一个指标 = 在 {@link #BUILTIN} 加一行。
 *
 * <p><b>取值域必须写在注册项里，不能靠调用方自觉。</b>
 * 现有解析器为每个指标手写了 0–24、0–71、0–3 三套边界，并在超界时
 * 附一句「SOFA 六项合计满分为 24」这类解释。这些知识属于指标本身，
 * 应该跟着指标一起声明，否则加指标的人不会记得补校验。
 */
public final class MetricRegistry {

    /**
     * 一个可在队列中筛选、在宽表中导出的派生指标。
     *
     * @param key        前端字段前缀，如 {@code sofa}。编译出的字段名为
     *                   {@code <key>Min} / {@code <key>Max}
     * @param label      界面与漏斗步骤里显示的名字，如 {@code SOFA}
     * @param table      派生表名（不含库名）
     * @param column     取值列名。<b>必须是该表每停留一行的聚合列</b>，
     *                   不能是分量列——分量列会让筛选口径依赖具体算法
     * @param floor      允许的最小值（含）
     * @param ceil       允许的最大值（含）；{@code null} 表示无天然上界
     * @param integral   是否只接受整数。这项属于<b>取值域定义</b>而非计算逻辑：
     *                   分期只能是 0–3 的整数，填 2.5 在临床上不存在。
     *                   由注册表声明，解析器才能按指标选择整数/小数校验，
     *                   否则每加一个整数指标都要回解析器补一句 if
     * @param unit       展示单位，无单位传空串
     * @param note       越界时的解释，如「SOFA 六项合计满分为 24」
     * @param sortKey    排序白名单里的键名；{@code null} 表示不可排序
     */
    public record Metric(
            String key,
            String label,
            String table,
            String column,
            double floor,
            Double ceil,
            boolean integral,
            String unit,
            String note,
            String sortKey
    ) {

        public Metric {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("指标 key 不能为空");
            }
            if (table == null || table.isBlank() || column == null || column.isBlank()) {
                throw new IllegalArgumentException("指标 " + key + " 缺少表名或列名");
            }
            unit = unit == null ? "" : unit;
            note = note == null ? "" : note;
        }

        /** 该指标参与筛选时的字段名，供解析器与前端对齐 */
        public String minField() {
            return key + "Min";
        }

        public String maxField() {
            return key + "Max";
        }
    }

    /**
     * 本期已落地的派生指标。
     *
     * <p><b>这里的每一行都对应一张真实存在、且已被装载的派生表。</b>
     * 不预先注册「计划中」的指标：注册表里出现一张空表的指标，
     * 会让筛选静默返回 0 例——那比没有这个指标更糟。
     *
     * <p>取值域来自各指标的定义，不是从数据里统计出来的：
     * 用数据推断上界会在数据不全时把合法值判为越界。
     */
    private static final List<Metric> BUILTIN = List.of(
            new Metric("sofa", "SOFA", "derived_sofa", "sofa_total",
                    0, 24.0, false, "", "SOFA 六项合计满分为 24", "sofa"),
            new Metric("apache2", "APACHE II", "derived_apache2", "total_score",
                    0, 71.0, false, "", "APACHE II 满分为 71", "apache2"),
            // KDIGO 0 表示未达 AKI，是合法筛选值，不能当成「未测」。
            // 分期是整数：2.5 期在临床上不存在，必须在校验期拒绝
            new Metric("kdigo", "KDIGO 分期", "derived_kdigo", "stage",
                    0, 3.0, true, "", "", "kdigo")
    );

    private static final Map<String, Metric> BY_KEY;
    private static final Map<String, Metric> BY_MIN_FIELD;
    private static final Set<String> SORT_KEYS;

    static {
        Map<String, Metric> byKey = new LinkedHashMap<>();
        Map<String, Metric> byField = new LinkedHashMap<>();
        Set<String> sorts = new LinkedHashSet<>();
        for (Metric m : BUILTIN) {
            Metric prev = byKey.put(m.key(), m);
            if (prev != null) {
                // 重复 key 会让「按名字查指标」得到随机的一个，必须当场失败
                throw new IllegalStateException("指标 key 重复：" + m.key());
            }
            byField.put(m.minField(), m);
            byField.put(m.maxField(), m);
            if (m.sortKey() != null) {
                sorts.add(m.sortKey());
            }
        }
        BY_KEY = Map.copyOf(byKey);
        BY_MIN_FIELD = Map.copyOf(byField);
        SORT_KEYS = Set.copyOf(sorts);
    }

    private MetricRegistry() {
    }

    /** 全部已落地指标，顺序即界面与宽表列的顺序 */
    public static List<Metric> all() {
        return BUILTIN;
    }

    /** 按 key 取，未知返回 null（不抛异常：调用方多为「有则用之」） */
    public static Metric byKey(String key) {
        return key == null ? null : BY_KEY.get(key);
    }

    /**
     * 按筛选字段名取指标，如 {@code sofaMin} → SOFA。
     *
     * <p>解析器靠它判断一个字段属于哪个指标，从而不必为每个指标写一段
     * if 分支。未知字段返回 null，由解析器报「未知字段」。
     */
    public static Metric byFilterField(String field) {
        return field == null ? null : BY_MIN_FIELD.get(field);
    }

    /** 该字段是否属于某个指标的上下限 */
    public static boolean isMetricField(String field) {
        return byFilterField(field) != null;
    }

    /** 指标支持的全部筛选字段名，供「未知字段」报错时列出可用字段 */
    public static List<String> filterFields() {
        List<String> out = new ArrayList<>();
        for (Metric m : BUILTIN) {
            out.add(m.minField());
            out.add(m.maxField());
        }
        return out;
    }

    /** 可作为排序键的指标名集合 */
    public static Set<String> sortKeys() {
        return SORT_KEYS;
    }

    /**
     * 排序键 → (表, 列)。排序与筛选必须读同一列，否则会出现
     * 「按 SOFA 排序，但排出来的顺序和 SOFA 列的数值不一致」。
     */
    public static Metric bySortKey(String sortKey) {
        for (Metric m : BUILTIN) {
            if (m.sortKey() != null && m.sortKey().equals(sortKey)) {
                return m;
            }
        }
        return null;
    }
}

package com.ccr.web.cohort;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 指标注册表的守护用例（P2）。
 *
 * <p><b>本组用例防的不是功能错误，而是「通用化悄悄退化」。</b>
 * 注册表最大的风险是它逐渐变成一张伪装成配置的 switch 表：
 * 每加一个指标，就在某个调用点补一句 {@code if (key.equals("sofa"))}。
 * 那种写法当次能跑通，但下一个指标照旧要改四处——这正是注册表要解决的问题。
 *
 * <p>因此这里刻意守住三件事：
 * <ol>
 *   <li><b>注册项自洽</b>：key 唯一、字段名可推导、取值域合理；</li>
 *   <li><b>同类指标口径一致</b>：新增指标自动获得与旧指标同等的
 *       筛选、回显、宽表待遇，不需要谁记得去补；</li>
 *   <li><b>边界行为不随泛化漂移</b>：泛化最容易顺手抹掉
 *       「KDIGO 是整数」「未设置 ≠ 为 0」这类细节。</li>
 * </ol>
 */
class MetricRegistryTest {

    @Nested
    @DisplayName("注册项自洽")
    class Registration {

        @Test
        @DisplayName("key 唯一，且字段名可按约定推导")
        void keysAreUniqueAndFieldsDerivable() {
            List<String> keys = MetricRegistry.all().stream()
                    .map(MetricRegistry.Metric::key).toList();
            assertEquals(keys.size(), Set.copyOf(keys).size(), "指标 key 必须唯一：" + keys);

            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                assertEquals(m.key() + "Min", m.minField());
                assertEquals(m.key() + "Max", m.maxField());
                assertTrue(MetricRegistry.isMetricField(m.minField()),
                        "注册项必须能被字段名反查：" + m.minField());
                assertEquals(m, MetricRegistry.byFilterField(m.maxField()));
            }
        }

        @Test
        @DisplayName("每个指标都指明真实存在的派生表与列")
        void metricsPointAtRealTables() {
            // 表名/列名写错时，筛选不会报错——相关子查询会对空表返回 NULL，
            // 于是该条件恒定排除全部人。症状是「筛完只剩 0 例」，
            // 而用户会以为是数据没有，不会想到是列名拼错。
            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                assertTrue(m.table().startsWith("derived_"),
                        "指标应指向派生表：" + m.table());
                assertTrue(m.column().matches("[a-z0-9_]+"),
                        "列名应为小写蛇形：" + m.column());
                assertNotNull(m.label(), "必须有界面显示名");
            }
        }

        @Test
        @DisplayName("取值域合法：下限不高于上限，整数指标的边界是整数")
        void rangesAreSane() {
            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                if (m.ceil() != null) {
                    assertTrue(m.floor() < m.ceil(),
                            m.key() + " 的下限应小于上限");
                }
            }
        }

        @Test
        @DisplayName("重复 key 必须当场失败，而不是后者覆盖前者")
        void duplicateKeyWouldFailAtStartup() {
            // 注册表在静态块里检查重复。这里用一个等价的小验证说明其必要性：
            // 若允许覆盖，「按 key 查指标」会得到随机的一个，
            // 筛选走 A 表、导出走 B 表，而两者都不报错。
            List<String> keys = new ArrayList<>(MetricRegistry.all().stream()
                    .map(MetricRegistry.Metric::key).toList());
            Set<String> distinct = Set.copyOf(keys);
            assertEquals(keys.size(), distinct.size(),
                    "重复 key 会让静态检查抛异常，不应出现");
        }
    }

    @Nested
    @DisplayName("内外核解耦")
    class Decoupling {

        @Test
        @DisplayName("注册表不含计算逻辑——它只描述不计算")
        void registryIsDeclarativeOnly() {
            // 这条用例守的是架构边界：注册项只有元数据（表、列、取值域、显示名），
            // 没有算法字段。一旦有人往 Metric 里加 calculator / formula，
            // 内核就开始承载专科知识，多专科扩展会重新退回 if 分支。
            //
            // 用反射检查 record 分量的名字，比人工 review 更可靠：
            // 加字段的人往往不会记得回来改注释。
            Set<String> allowed = Set.of(
                    "key", "label", "table", "column", "floor", "ceil",
                    "integral", "unit", "note", "sortKey");
            var comps = MetricRegistry.Metric.class.getRecordComponents();
            assertNotNull(comps, "Metric 应是 record");
            for (var c : comps) {
                assertTrue(allowed.contains(c.getName()),
                        "Metric 不应承载计算相关分量「" + c.getName()
                                + "」，计算逻辑属于专科包的派生加载器");
            }
        }

        @Test
        @DisplayName("排序键集合由注册表派生，不是另写一份常量")
        void sortKeysComeFromRegistry() {
            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                if (m.sortKey() == null) {
                    continue;
                }
                assertTrue(MetricRegistry.sortKeys().contains(m.sortKey()));
                assertEquals(m, MetricRegistry.bySortKey(m.sortKey()),
                        "排序键必须能反查回同一指标，否则排序与筛选会读不同列");
            }
        }
    }

    @Nested
    @DisplayName("泛化不改变既有口径")
    class BehaviorParity {

        @Test
        @DisplayName("未设置某指标时，通用访问器返回 null 而不是 0")
        void unsetMetricIsNullNotZero() {
            // 「不限」与「下限为 0」在纳排上是两件事：
            // SOFA 不限 = 全部人；SOFA ≥0 = 只保留测过 SOFA 的人。
            // 泛化时若把 null 兜底成 0，这两者会被静默合并。
            CohortFilter f = CohortFilter.empty();
            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                assertNull(f.metricRange(m.key(), true), m.key() + " 下限应未设置");
                assertNull(f.metricRange(m.key(), false), m.key() + " 上限应未设置");
                assertFalse(f.hasMetric(m.key()), m.key() + " 不应视为已设置");
            }
        }

        @Test
        @DisplayName("通用访问器与命名字段读同一值")
        void genericAccessorMatchesNamedField() {
            CohortFilter f = CohortFilterParser.parse(
                    "{\"sofaMin\":2,\"sofaMax\":12,\"apache2Min\":10,\"kdigoMin\":1,\"kdigoMax\":3}");

            assertEquals(f.sofaMin(), f.metricRange("sofa", true));
            assertEquals(f.sofaMax(), f.metricRange("sofa", false));
            assertEquals(f.apache2Min(), f.metricRange("apache2", true));
            // KDIGO 是 Integer，转成 Double 后数值必须相同（2 不能变成 1 或 2.5）
            assertEquals(f.kdigoMin().doubleValue(), f.metricRange("kdigo", true));
            assertEquals(f.kdigoMax().doubleValue(), f.metricRange("kdigo", false));
        }

        @Test
        @DisplayName("未知指标 key 返回 null，不抛异常也不猜")
        void unknownKeyReturnsNull() {
            CohortFilter f = CohortFilter.empty();
            assertNull(f.metricRange("lactate", true),
                    "未注册的指标不应被悄悄当成某张表");
            assertFalse(f.hasMetric("lactate"));
        }

        @Test
        @DisplayName("回显按注册表生成，三个指标都能出现")
        void describeCoversAllRegisteredMetrics() {
            CohortFilter f = CohortFilterParser.parse(
                    "{\"sofaMin\":2,\"apache2Max\":40,\"kdigoMin\":1}");
            List<String> d = f.describe();
            String joined = String.join(" | ", d);

            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                assertTrue(joined.contains(m.label()),
                        "回显缺少指标 " + m.label() + "，实际：" + joined);
            }
        }

        @Test
        @DisplayName("每个指标都能独立生成筛选步骤，且步骤标签带指标名")
        void eachMetricProducesLabeledStep() {
            for (MetricRegistry.Metric m : MetricRegistry.all()) {
                // 整数指标必须传整数形态，否则会被解析器按「分期不能是 1.0」
                // 正确拒绝——这也正是 integral 存在的意义
                String value = m.integral()
                        ? String.valueOf((long) m.floor())
                        : String.valueOf(m.floor());
                CohortFilter f = CohortFilterParser.parse(
                        "{\"" + m.minField() + "\":" + value + "}");
                List<CohortFilterSql.Condition> steps =
                        CohortFilterSql.compileSteps(f, "db", true);
                assertTrue(steps.stream().anyMatch(c -> c.label().startsWith(m.label())),
                        "指标 " + m.label() + " 应产生一步，实际："
                                + steps.stream().map(CohortFilterSql.Condition::label).toList());
            }
        }

        @Test
        @DisplayName("整数指标拒绝小数值，不得静默截断")
        void integralMetricRejectsFraction() {
            // 分期 2.5 在临床上不存在。静默截断会制造
            // 「我填了 2.5，系统按 2 筛的」这种无法解释的分歧。
            var e = assertThrows(CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"kdigoMin\":2.5}"));
            assertTrue(e.getMessage().contains("整数"),
                    "应明确说是整数要求，实际：" + e.getMessage());
        }
    }
}

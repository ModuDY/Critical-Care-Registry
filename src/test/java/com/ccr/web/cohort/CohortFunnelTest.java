package com.ccr.web.cohort;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 纳排漏斗的自洽性守卫。
 *
 * <p>漏斗最容易出的错不是算错某一格，而是<b>各格之间对不上</b>：
 * 各步独立计数会让排除量重复累加，「总数 − 各步排除」出现缺口或超出。
 * 那种漏斗每一格看起来都合理，只有把数字加起来才发现不对——
 * 而它会被直接拿去写样本量估算。
 *
 * <p>因此这里重点测两类：
 * ① 逐级累加后「总数 − 排除之和 = 末步剩余」恒成立；
 * ② 不一致必须被<b>显式报出</b>，不能被静默吞下。
 */
@DisplayName("纳排漏斗")
class CohortFunnelTest {

    @Test
    void hospitalDaysUsesEncounterTimesAndSurvivesKeywordOverride() {
        CohortFilter filter = CohortFilterParser.parse(
                "{\"hospitalDaysMin\":3.5,\"hospitalDaysMax\":7}").withKeyword("test");
        assertFalse(filter.isEmpty());
        for (boolean mysql : List.of(true, false)) {
            var step = CohortFilterSql.compileSteps(filter, "research", mysql).stream()
                    .filter(condition -> condition.label().startsWith("住院天数"))
                    .findFirst().orElseThrow();
            assertEquals(List.of(3.5, 7.0), step.params());
            String sql = step.fragments().getFirst();
            assertTrue(sql.contains("e.id = s.encounter_id"));
            assertTrue(sql.contains((mysql ? "TIMESTAMPDIFF" : "DATEDIFF")
                    + "(SECOND, e.admit_time, e.discharge_time) / 86400.0"));
        }
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"hospitalDaysMin\":7,\"hospitalDaysMax\":3}"));
    }

    private static CohortFunnel funnel(long base, long... remainings) {
        // remainings 交替表示「每步之后剩余」，排除量由相邻差值得出
        List<CohortFunnel.Step> steps = new java.util.ArrayList<>();
        long prev = base;
        for (int i = 0; i < remainings.length; i++) {
            steps.add(new CohortFunnel.Step("步骤" + (i + 1), remainings[i], prev - remainings[i]));
            prev = remainings[i];
        }
        long finalCount = remainings.length == 0 ? base : remainings[remainings.length - 1];
        return new CohortFunnel(base, steps, finalCount, List.of());
    }

    @Nested
    @DisplayName("自洽性")
    class Consistency {

        @Test
        @DisplayName("逐级累加的漏斗自洽，且总数 = 排除之和 + 末步剩余")
        void cascadeIsSelfConsistent() {
            CohortFunnel f = funnel(1000, 800, 500, 120);
            assertTrue(f.consistent(), "累加式漏斗必须自洽");

            long excludedSum = f.steps().stream().mapToLong(CohortFunnel.Step::excluded).sum();
            assertEquals(f.baseAvailable(),
                    excludedSum + f.finalCount(),
                    "总数 − 各步排除之和 必须等于末步剩余。若不等，说明某步分母口径不同");
        }

        @Test
        @DisplayName("排除量被重复计数时必须报出，不能静默通过")
        void duplicateExclusionIsReported() {
            // 模拟「各步独立计数」的错做法：分别对每个条件单独 COUNT，
            // 得到 300、400，两者之和 700 超过总基数 1000 时看似没问题，
            // 但若两个条件排除的人群有重叠，实际剩余应该是 600 而不是 300。
            // 这里构造一个典型的不自洽结果：第二步剩余比第一步还多
            CohortFunnel bad = new CohortFunnel(1000,
                    List.of(new CohortFunnel.Step("年龄", 700, 300),
                            new CohortFunnel.Step("SOFA", 750, 250)),
                    750, List.of());
            assertFalse(bad.consistent(), "剩余数回升说明条件被解析成 OR，或分母不同");
            assertTrue(bad.inconsistencies().stream().anyMatch(s -> s.contains("大于上一步")),
                    "必须指出是哪一步剩余回升，而不是只报一个总数不平");
        }

        @Test
        @DisplayName("排除数与相邻两步之差不符时必须报出")
        void excludedMismatchIsReported() {
            CohortFunnel bad = new CohortFunnel(1000,
                    List.of(new CohortFunnel.Step("年龄", 600, 300)),
                    600, List.of());
            assertFalse(bad.consistent());
            assertTrue(bad.inconsistencies().stream().anyMatch(s -> s.contains("不符")),
                    "1000→600 应排除 400，写 300 必须被拦下");
        }

        @Test
        @DisplayName("末步剩余与 finalCount 不符时必须报出")
        void finalCountMismatchIsReported() {
            CohortFunnel bad = new CohortFunnel(1000,
                    List.of(new CohortFunnel.Step("年龄", 600, 400)),
                    500, List.of());
            assertFalse(bad.consistent());
            assertTrue(bad.inconsistencies().stream().anyMatch(s -> s.contains("最终人数")));
        }

        @Test
        @DisplayName("空条件漏斗自洽：基数即最终数")
        void emptyFunnelIsConsistent() {
            CohortFunnel f = new CohortFunnel(1200, List.of(), 1200, List.of());
            assertTrue(f.consistent(), "未加条件时末步剩余应等于基数");
            assertTrue(f.steps().isEmpty());
        }
    }

    @Nested
    @DisplayName("排除率")
    class Percent {

        @Test
        @DisplayName("排除率相对上一步剩余，不是相对基数")
        void percentIsRelativeToPrevious() {
            CohortFunnel.Step s = new CohortFunnel.Step("第二步", 500, 300);
            // 上一步剩 800，本步排 300 → 37.5%
            assertEquals(37.5, s.excludedPercent(800));
            // 若误按基数 1000 算会是 30%，那会让后置步骤显得不那么"致命"
            assertEquals(30.0, 300 * 100.0 / 1000);
        }

        @Test
        @DisplayName("上一步为 0 时排除率返回 null，不返回 0 或 100")
        void percentUndefinedWhenPreviousZero() {
            CohortFunnel.Step s = new CohortFunnel.Step("空", 0, 0);
            assertNull(s.excludedPercent(0),
                    "上一步为 0 时排除率无定义。返回 0 会显示「排除了 0%」，"
                            + "返回 100 会显示「全部排除」，两种都是假信息");
        }
    }

    @Nested
    @DisplayName("条件分步")
    class Steps {

        @Test
        @DisplayName("年龄区间编译为一个步骤，不拆成上下限两步")
        void ageRangeIsOneStep() {
            CohortFilter f = new CohortFilter(null, 18, 65, Set.of(), null, null,
                    null, null, null, null, null, null, null, null, false, "inDepart", true,
                    null, null, null, null, null, null, null, null, null);
            List<CohortFilterSql.Condition> steps =
                    CohortFilterSql.compileSteps(f, "db", true);

            assertTrue(steps.stream().anyMatch(c -> c.label().startsWith("年龄")),
                    "必须有年龄步骤");
            // 两条片段归在同一步里，否则漏斗图会出现「≥18 排除 30 人」这种无意义中间态
            CohortFilterSql.Condition age = steps.stream()
                    .filter(c -> c.label().startsWith("年龄")).findFirst().orElseThrow();
            assertEquals(2, age.fragments().size(), "上下限两条片段应在同一步内");
            assertEquals(2, age.params().size());
        }

        @Test
        @DisplayName("评分区间同样编译为单步")
        void scoreRangeIsOneStep() {
            CohortFilter f = new CohortFilter(null, null, null, Set.of(), 8.0, 24.0,
                    null, null, null, null, null, null, null, null, false, "inDepart", true,
                    null, null, null, null, null, null, null, null, null);
            List<CohortFilterSql.Condition> steps =
                    CohortFilterSql.compileSteps(f, "db", true);
            CohortFilterSql.Condition sofa = steps.stream()
                    .filter(c -> c.label().startsWith("SOFA")).findFirst().orElseThrow();
            assertEquals(2, sofa.fragments().size());
        }

        @Test
        @DisplayName("未设置的条件不产生步骤")
        void unsetConditionsProduceNoStep() {
            List<CohortFilterSql.Condition> steps =
                    CohortFilterSql.compileSteps(CohortFilter.empty(), "db", true);
            assertTrue(steps.isEmpty(),
                    "全空条件不应产生任何步骤，否则漏斗图上会有一排「排除 0 人」的空步");
        }

        @Test
        @DisplayName("步骤标签不得出现多余小数位或「不限」字样")
        void stepLabelsAreCleanForReporting() {
            // 漏斗标签会被原样抄进标书与 STROBE 流程图。
            // 「SOFA ≥2.0」「停留时长 ≥1.0天」这类多出来的小数位，
            // 以及「≥2 且 ≤不限」这种虚假上界，都是对外材料上的可见瑕疵。
            CohortFilter f = new CohortFilter(null, 18, 80, Set.of(), 2.0, null,
                    null, null, null, null, null, null, 1.0, null,
                    false, "inDepart", true, null, null, null, null, null, null, null, null, null);
            List<CohortFilterSql.Condition> steps =
                    CohortFilterSql.compileSteps(f, "db", true);

            for (CohortFilterSql.Condition c : steps) {
                assertTrue(!c.label().contains(".0"), "标签不应出现 .0：" + c.label());
                assertTrue(!c.label().contains("不限"), "单侧条件不应出现「不限」：" + c.label());
            }
            assertTrue(steps.stream().anyMatch(c -> c.label().contains("≥2")),
                    "SOFA 下限应显示为 ≥2，实际：" + steps.stream().map(
                            CohortFilterSql.Condition::label).toList());
        }

        @Test
        @DisplayName("compile 由 compileSteps 拼接，两者 SQL 完全一致")
        void compileMatchesSteps() {
            CohortFilter f = new CohortFilter(null, 18, 65, Set.of("男"), 8.0, null,
                    null, null, 2, 3, "2024-01-01", "2025-01-01", 2.0, null,
                    false, "sofa", true, null, null, null, null, null, null, null, null, null);

            CohortFilterSql.Compiled compiled = CohortFilterSql.compile(f, "db", true);
            List<CohortFilterSql.Condition> steps =
                    CohortFilterSql.compileSteps(f, "db", true);

            String fromSteps = steps.stream()
                    .flatMap(c -> c.fragments().stream())
                    .reduce((a, b) -> a + " AND " + b).orElse("");
            assertEquals(fromSteps, compiled.whereClause(),
                    "两处若各写一遍条件，「漏斗末步剩余」与「队列 total」会在某个条件上分叉");

            int stepParams = steps.stream().mapToInt(c -> c.params().size()).sum();
            assertEquals(stepParams, compiled.params().size());
        }
    }

    @Nested
    @DisplayName("关键词合并")
    class KeywordMerge {

        @Test
        @DisplayName("withKeyword 只补未设置的关键词，不覆盖已有条件")
        void doesNotOverrideExistingKeyword() {
            CohortFilter withKw = CohortFilter.empty().withKeyword("张三");
            assertNotNull(withKw.keyword());
            assertEquals("张三", withKw.keyword());

            // 条件里已有 keyword 时，URL 上的自由文本不应覆盖它
            CohortFilter again = withKw.withKeyword("李四");
            assertEquals("张三", again.keyword(),
                    "结构化条件比 URL 自由文本更明确，不应被覆盖");
        }

        @Test
        @DisplayName("withKeyword 保留其余全部字段")
        void preservesOtherFields() {
            CohortFilter base = new CohortFilter(null, 18, 65, Set.of("男"), 8.0, null,
                    null, null, 2, 3, "2024-01-01", "2025-01-01", 2.0, null,
                    true, "sofa", false, null, null, null, null, null, null, null, null, null);
            CohortFilter merged = base.withKeyword("icu");

            assertEquals(18, merged.ageMin());
            assertEquals(65, merged.ageMax());
            assertEquals(Set.of("男"), merged.genders());
            assertEquals(8.0, merged.sofaMin());
            assertEquals(2, merged.kdigoMin());
            assertEquals("2024-01-01", merged.inDepartFrom());
            assertEquals(2.0, merged.losDaysMin());
            assertTrue(merged.onlyDeceased());
            assertEquals("sofa", merged.sortBy());
            assertFalse(merged.sortDesc());
        }

        @Test
        @DisplayName("空白关键词不产生条件")
        void blankKeywordIgnored() {
            assertNull(CohortFilter.empty().withKeyword("   ").keyword());
            assertNull(CohortFilter.empty().withKeyword(null).keyword());
        }
    }
}

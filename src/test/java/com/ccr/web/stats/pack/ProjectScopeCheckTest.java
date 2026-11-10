package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「课题快照 vs 数据集口径」这一项的判定（<b>不连库</b>）。
 *
 * <p><b>为什么这一项必须有单测，而且是四类结论各钉一条：</b>
 * 产品已定「出表/出图用课题快照、出包强制数据集」两者并存，并存唯一的不变量
 * 就是两侧口径一致。这一项判错的两种方向后果完全不同：
 * <ul>
 *   <li><b>判松</b>（分叉了却 PASS）→ 产出分母已过期的包，而包里没有任何标记。
 *       它不会报错，接收方也看不出来——这是本项存在的全部理由，失守即等于没有。</li>
 *   <li><b>判紧</b>（条件文本坏了就拦）→ 一个历史课题从此永远出不了包，
 *       而真因只是那串 JSON 里有个写错的字段，与数据毫无关系。
 *       报错信息会把人引向「去查数据」这条完全错误的路上。</li>
 * </ul>
 * 故 {@code UNKNOWN} 归证据类（放行但标注），{@code FAIL} 归分母类（阻断）。
 * 这条分工靠 {@link ConsistencyItem#blocks()} 体现，测试直接断它，不断枚举。
 */
class ProjectScopeCheckTest {

    private static PackConsistencyChecker.DatasetMeta dataset(String cohortFilter) {
        return new PackConsistencyChecker.DatasetMeta("DS-20261110-001", "ds_20261110_001",
                "ready", 6623L, 48L, cohortFilter, "batch-1");
    }

    private static CohortFilter f(String json) {
        return CohortFilterParser.parse(json);
    }

    // ================================================================
    @Nested
    @DisplayName("两侧条件一致 → PASS，不拦")
    class SameCondition {

        @Test
        @DisplayName("同一组条件：PASS、不阻断、归证据类")
        void identicalIsPass() {
            String json = "{\"ageMin\":18,\"losDaysMin\":3}";
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f(json), 812, dataset(json), f(json));

            assertEquals("project.scope", it.key());
            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict());
            assertFalse(it.blocks(), "条件一致却拦人，等于把并存这条路焊死");
            assertEquals(ConsistencyItem.ItemClass.EVIDENCE, it.itemClass());
        }

        @Test
        @DisplayName("条件相同但例数与行数不同 → 仍然 PASS，说明里要讲清原因")
        void sameConditionDifferentCountsStillPass() {
            // 课题记 812 例、数据集 6,623 行：这不是分叉，是「数据集是某一刻的物化产物，
            // 源数据后续新增不会改变它」。把这种情形判 FAIL 会让所有老数据集都出不了包
            String json = "{\"ageMin\":18}";
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f(json), 812, dataset(json), f(json));

            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict());
            assertTrue(it.explain().contains("不代表行数必须相等"),
                    "报文必须解释「为何例数不同仍算一致」，否则用户会当成矛盾："
                            + it.explain());
        }

        @Test
        @DisplayName("两侧都没条件（全库） → PASS")
        void bothEmptyIsPass() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", CohortFilter.empty(), null, dataset(""), CohortFilter.empty());

            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict());
            assertFalse(it.blocks());
        }
    }

    // ================================================================
    @Nested
    @DisplayName("两侧条件分叉 → FAIL 且阻断")
    class Diverged {

        @Test
        @DisplayName("课题重新筛过、数据集没重建：FAIL、阻断、归分母类")
        void divergedBlocks() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1",
                    f("{\"ageMin\":65}"),
                    210,
                    dataset("{\"ageMin\":18}"),
                    f("{\"ageMin\":18}"));

            assertEquals(ConsistencyItem.Verdict.FAIL, it.verdict());
            assertTrue(it.blocks(), "口径已分叉却不拦，产出的包分母是旧数据集那一批人");
            assertEquals(ConsistencyItem.ItemClass.DENOMINATOR, it.itemClass(),
                    "分叉判的是「这批人是不是同一批」，错了整个包的分母就错，必属分母类");
        }

        @Test
        @DisplayName("一侧全库、一侧有条件 → 也算分叉，不能当「没条件所以一致」")
        void oneSideEmptyIsDiverged() {
            // 这是最容易漏的一种：空条件看起来「什么都没限」，但它等于全库。
            // 若判成 PASS，一个「课题已绑 18 岁以上队列、数据集却是全院」的包会被放行
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f("{\"ageMin\":18}"), 812, dataset(""), CohortFilter.empty());

            assertEquals(ConsistencyItem.Verdict.FAIL, it.verdict());
            assertTrue(it.blocks());
        }

        @Test
        @DisplayName("FAIL 的报文必须说「怎么修」，且点明这不是数据缺陷")
        void failExplainsNextStep() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f("{\"ageMin\":65}"), 210,
                    dataset("{\"ageMin\":18}"), f("{\"ageMin\":18}"));

            assertTrue(it.explain().contains("重建数据集"), it.explain());
            assertTrue(it.explain().contains("不是数据缺陷"), it.explain());
        }
    }

    // ================================================================
    @Nested
    @DisplayName("判不了 → UNKNOWN，放行但标注")
    class Unjudgeable {

        @Test
        @DisplayName("条件文本坏了：不阻断（归证据类），否则历史课题永久出不了包")
        void unparsableDoesNotBlock() {
            // 传 null 表示「原文解析失败」。若这里被归类为分母类，
            // blocks() 会把 UNKNOWN 当 FAIL，于是这个课题再也出不了包——
            // 而真因只是那串 JSON 里有个写错的字段
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", null, 210, dataset("{\"ageMin\":18}"), f("{\"ageMin\":18}"));

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks(), "文本坏掉属于证据缺口，不是分母错");
            assertTrue(it.softGap(), "既然放行，就必须同时标为软缺口，让包内写明");
            assertEquals(ConsistencyItem.ItemClass.EVIDENCE, it.itemClass());
        }

        @Test
        @DisplayName("数据集侧条件坏了：同样放行，且报文要点名是哪一侧坏了")
        void datasetSideUnparsableNamesTheSide() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f("{\"ageMin\":18}"), 210, dataset("不是JSON"), null);

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks());
            assertTrue(it.explain().contains("数据集记录"),
                    "报文必须指明是哪一侧无法解析，否则用户不知道去改哪一份：" + it.explain());
        }

        @Test
        @DisplayName("两侧都坏了：只报一次，不重复也不崩")
        void bothUnparsable() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", null, null, dataset("坏"), null);

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks());
            assertNotNull(it.explain());
        }
    }

    // ================================================================
    @Test
    @DisplayName("这一项要带得动对账：两侧出处必须可追溯，不能只给结论数字")
    void evidenceIsTraceable() {
        ConsistencyItem it = PackConsistencyChecker.scopeItem(
                "PRJ-1", f("{\"ageMin\":18}"), 812, dataset("{\"ageMin\":18}"),
                f("{\"ageMin\":18}"));

        // 接收方要能自己复核：课题例数从哪个接口来、数据集行数从哪张表来
        assertNotNull(it.aSource());
        assertNotNull(it.bSource());
        assertTrue(it.aSource().contains("/api/projects/PRJ-1"), it.aSource());
        assertTrue(it.bSource().contains("research_dataset(DS-20261110-001)"), it.bSource());
    }
}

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

    /** 数据集元数据；{@code batch} 是建库时记录的派生批次（可 null = 未记录） */
    private static PackConsistencyChecker.DatasetMeta dataset(String cohortFilter, String batch) {
        return new PackConsistencyChecker.DatasetMeta("DS-20261110-001", "ds_20261110_001",
                "ready", 6623L, 48L, cohortFilter, batch);
    }

    /** 两侧批次相同的情形：默认即「都记在 20261109 上」，便于用例只关心条件本身 */
    private static PackConsistencyChecker.DatasetMeta dataset(String cohortFilter) {
        return dataset(cohortFilter, "20261109");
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
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", f(json), 812, "20261109", dataset(json), f(json));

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
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", f(json), 812, "20261109", dataset(json), f(json));

            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict());
            assertTrue(it.explain().contains("不代表行数必须相等"),
                    "报文必须解释「为何例数不同仍算一致」，否则用户会当成矛盾："
                            + it.explain());
        }

        @Test
        @DisplayName("两侧都没条件（全库） → PASS")
        void bothEmptyIsPass() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", CohortFilter.empty(), null, "20261109", dataset(""), CohortFilter.empty());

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
                    "20261109",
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
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", f("{\"ageMin\":18}"), 812, "20261109", dataset(""), CohortFilter.empty());

            assertEquals(ConsistencyItem.Verdict.FAIL, it.verdict());
            assertTrue(it.blocks());
        }

        @Test
        @DisplayName("FAIL 的报文必须说「怎么修」，且点明这不是数据缺陷")
        void failExplainsNextStep() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f("{\"ageMin\":65}"), 210, "20261109",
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
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", null, 210, "20261109", dataset("{\"ageMin\":18}"), f("{\"ageMin\":18}"));

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks(), "文本坏掉属于证据缺口，不是分母错");
            assertTrue(it.softGap(), "既然放行，就必须同时标为软缺口，让包内写明");
            assertEquals(ConsistencyItem.ItemClass.EVIDENCE, it.itemClass());
        }

        @Test
        @DisplayName("数据集侧条件坏了：同样放行，且报文要点名是哪一侧坏了")
        void datasetSideUnparsableNamesTheSide() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", f("{\"ageMin\":18}"), 210, "20261109", dataset("不是JSON"), null);

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks());
            assertTrue(it.explain().contains("数据集记录"),
                    "报文必须指明是哪一侧无法解析，否则用户不知道去改哪一份：" + it.explain());
        }

        @Test
        @DisplayName("两侧都坏了：只报一次，不重复也不崩")
        void bothUnparsable() {
            ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", null, null, "20261109", dataset("坏"), null);

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks());
            assertNotNull(it.explain());
        }
    }

    // ================================================================
    @Nested
    @DisplayName("条件相同但批次不同 → 仍是分叉")
    class BatchDiverged {

        @Test
        @DisplayName("条件一字不差、批次不同：必须 FAIL，不能按「条件相同」放行")
        void sameFilterDifferentBatchBlocks() {
            // 这是本轮最容易被误判成 PASS 的一种：条件文本比对起来完全相等，
            // 而批号在 CohortFilterSql 里不是 WHERE 的一部分（挂在 LEFT JOIN 子查询上），
            // 所以 CohortFilter.equals 永远看不见批次差异。
            // 真实后果：同一个 SOFA>=8 按 20261101 筛出 200 人、按 20261109 筛出 203 人
            String json = "{\"sofaMin\":8}";
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f(json), 203, "20261109",
                    dataset(json, "20261101"), f(json));

            assertEquals(ConsistencyItem.Verdict.FAIL, it.verdict());
            assertTrue(it.blocks(), "条件相同就放行，等于声称同一批人而依据只有一段文字");
            assertEquals(ConsistencyItem.ItemClass.DENOMINATOR, it.itemClass());
            // 报文必须把两个批号都写出来，否则用户不知道该用哪一批重建
            assertTrue(it.explain().contains("20261109"), it.explain());
            assertTrue(it.explain().contains("20261101"), it.explain());
            assertTrue(it.explain().contains("条件完全相同"), it.explain());
        }

        @Test
        @DisplayName("条件相同、两侧批次也相同：PASS，且说明里要写出批次")
        void sameFilterSameBatchPasses() {
            String json = "{\"sofaMin\":8}";
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f(json), 203, "20261109",
                    dataset(json, "20261109"), f(json));

            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict());
            assertFalse(it.blocks());
            assertTrue(it.explain().contains("20261109"),
                    "PASS 也要写出依据的批次，否则「为什么可信」无从复核：" + it.explain());
        }

        @Test
        @DisplayName("课题侧没记批次（032 之前绑的）：放行但标注，不能拦")
        void projectWithoutBatchIsUnknownNotFail() {
            // 032 之前绑过的课题全都没有这个值。判 FAIL 会让它们从此永远出不了包，
            // 而真因只是当时没这一列——不是数据错，也不是用户做错了什么
            String json = "{\"ageMin\":18}";
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f(json), 812, null,
                    dataset(json, "20261109"), f(json));

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks(), "缺记录不等于分叉，不能阻断出包");
            assertTrue(it.softGap(), "放行就必须同时标为软缺口，让包内写明");
            assertTrue(it.explain().contains("没有记录派生批次"), it.explain());
            assertTrue(it.explain().contains("重新绑定队列"), it.explain());
        }

        @Test
        @DisplayName("数据集侧没记批次：同样只标注，且要说清是哪一侧缺")
        void datasetWithoutBatchNamesTheSide() {
            String json = "{\"ageMin\":18}";
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f(json), 812, "20261109",
                    dataset(json, null), f(json));

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks());
            assertTrue(it.explain().contains("数据集"),
                    "必须点名是哪一侧缺，否则用户不知道该重建课题还是数据集：" + it.explain());
        }

        @Test
        @DisplayName("条件分叉优先于批次差异：报文要指向真正该修的那一件")
        void filterDivergenceWinsOverBatch() {
            // 条件已经不同时，再报「批次不同」会把用户引到错的方向：
            // 他要做的是按当前条件重建数据集，而不是先对齐批次
            ConsistencyItem it = PackConsistencyChecker.scopeItem(
                    "PRJ-1", f("{\"ageMin\":65}"), 210, "20261109",
                    dataset("{\"ageMin\":18}", "20261101"), f("{\"ageMin\":18}"));

            assertEquals(ConsistencyItem.Verdict.FAIL, it.verdict());
            assertTrue(it.explain().contains("不是同一组"), it.explain());
            assertFalse(it.explain().contains("派生批次不同"),
                    "条件已经分叉就不要再报批次，两件事一起说会让人不知先修哪个");
        }
    }

    // ================================================================
    @Test
    @DisplayName("这一项要带得动对账：两侧出处必须可追溯，不能只给结论数字")
    void evidenceIsTraceable() {
        ConsistencyItem it = PackConsistencyChecker.scopeItem("PRJ-1", f("{\"ageMin\":18}"), 812, "20261109", dataset("{\"ageMin\":18}"),
                f("{\"ageMin\":18}"));

        // 接收方要能自己复核：课题例数从哪个接口来、数据集行数从哪张表来
        assertNotNull(it.aSource());
        assertNotNull(it.bSource());
        assertTrue(it.aSource().contains("/api/projects/PRJ-1"), it.aSource());
        assertTrue(it.bSource().contains("research_dataset(DS-20261110-001)"), it.bSource());
    }

    // ================================================================
    @Nested
    @DisplayName("课题记录的人数 vs 按同条件同批复算")
    class SizeRecount {

        @Test
        @DisplayName("复算一致：PASS，不阻断")
        void sameSizePasses() {
            ConsistencyItem it = PackConsistencyChecker.sizeItem(
                    "PRJ-1", 1807, "20261109", 1807L, null);

            assertEquals("project.cohortSize", it.key());
            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict());
            assertFalse(it.blocks());
            assertTrue(it.explain().contains("仍然成立"), it.explain());
        }

        @Test
        @DisplayName("批号没变、人数变了：FAIL，且必须阻断")
        void driftedSizeBlocks() {
            // 重装同一个 load_batch 是完全正常的操作：批号不变，内容换了
            ConsistencyItem it = PackConsistencyChecker.sizeItem(
                    "PRJ-1", 1807, "20261109", 1800L, null);

            assertEquals(ConsistencyItem.Verdict.FAIL, it.verdict());
            assertTrue(it.blocks(), "分母已经不对，放行等于让两个不同的数进同一篇论文");
            assertEquals(-7L, it.gap(), "差额方向要能直接读：复算比记录少 7 例");
            assertTrue(it.explain().contains("重装") || it.explain().contains("补"),
                    "要给出最可能的成因，否则用户只会去重建数据集：" + it.explain());
            assertTrue(it.explain().contains("重新绑定"), it.explain());
        }

        @Test
        @DisplayName("课题没记批次：只能 UNKNOWN，且绝对不能阻断")
        void noBatchNeverBlocks() {
            // 032 之前绑定的课题全都没有这个值。若这里阻断，
            // 所有历史课题会永久出不了包，而真因只是当年没人记批次
            ConsistencyItem it = PackConsistencyChecker.sizeItem(
                    "PRJ-1", 1807, null, null,
                    "课题没有记录派生批次（032 之前绑定的队列均无此值）。");

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks(), "判不了不等于错了");
            assertEquals(ConsistencyItem.ItemClass.EVIDENCE, it.itemClass());
            assertTrue(it.explain().contains("未验证"),
                    "要说清「没验过」而不是「不一致」：" + it.explain());
            assertTrue(it.explain().contains("不代表记录有误"),
                    "判不了与判错是两件事，前者不该让人去重建数据集：" + it.explain());
        }

        @Test
        @DisplayName("复算查询失败：UNKNOWN，不阻断")
        void recountFailureIsUnknown() {
            ConsistencyItem it = PackConsistencyChecker.sizeItem(
                    "PRJ-1", 1807, "20261109", null, null);

            assertEquals(ConsistencyItem.Verdict.UNKNOWN, it.verdict());
            assertFalse(it.blocks());
            assertEquals("未复算", it.bValue(), "取不到数就该写「未复算」，不能写 0");
        }

        @Test
        @DisplayName("课题没记人数：本项不适用，不进报告")
        void noRecordedSizeIsNotApplicable() {
            // 报告里多一行「不适用」会让读者去猜是不是漏了
            org.junit.jupiter.api.Assertions.assertNull(
                    PackConsistencyChecker.sizeItem("PRJ-1", null, "20261109", 1807L, null));
        }

        @Test
        @DisplayName("出处必须可追溯：读的是哪个接口、复算用的是哪条口径")
        void sourcesAreTraceable() {
            ConsistencyItem it = PackConsistencyChecker.sizeItem(
                    "PRJ-1", 1807, "20261109", 1800L, null);
            assertTrue(it.aSource().contains("/api/projects/PRJ-1"), it.aSource());
            assertTrue(it.bSource().contains("Table1Service.total"),
                    "复算口径必须写出来，否则接收方无法自己重算：" + it.bSource());
        }
    }
}

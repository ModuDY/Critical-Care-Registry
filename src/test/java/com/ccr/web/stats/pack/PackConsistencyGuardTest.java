package com.ccr.web.stats.pack;

import com.ccr.web.stats.export.ChartExportService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一致性判定的守卫（PRD §6 的八条分支）。
 *
 * <p><b>这批用例守的不是「判定能跑」，而是「判错的代价不对称」。</b>
 * 归错类的两个方向后果完全不同：
 * <ul>
 *   <li>把<b>证据类</b>误归为分母类 → 功能被焊死（所有带长条件的数据集都出不了包），
 *       而症状会被误读成「数据有问题」，用户会去重建数据集、换数据集，全都无效；</li>
 *   <li>把<b>分母类</b>误归为证据类 → 一个两个分母对不上的包被放行，
 *       而那正是本特性全部价值要拦的东西。</li>
 * </ul>
 * 故每个用例都同时断言 {@code verdict} 与 {@code denominatorClass}——
 * 只看 verdict 会漏掉「判定对了但后果错了」。
 */
class PackConsistencyGuardTest {

    // ================================================================
    @Nested
    @DisplayName("分母类 UNKNOWN 视同 FAIL")
    class DenominatorUnknownBlocks {

        @Test
        @DisplayName("manifest 缺 baseRowCount → UNKNOWN，且属于分母类 → 阻断")
        void missingBaseRowCountBlocks() {
            // 这是「冻结记录本身缺失」的标准形态：没有记录不等于一致。
            // 若判 PASS，包会声称「构建读过的库与现在读的是同一批人」，
            // 而这句话没有任何证据支撑
            Map<String, Object> manifest = healthyManifest();
            manifest.remove("baseRowCount");
            PackMeasures m = healthy().manifest(manifest).build();

            ConsistencyItem item = item(evaluate(m), "base.funnel.vs.manifest");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.UNKNOWN, item.verdict()),
                    () -> assertTrue(item.denominatorClass(), "基数组是分母类"),
                    () -> assertTrue(item.blocks(), "分母类 UNKNOWN 必须阻断出包"),
                    () -> assertTrue(item.explain().contains("未记录"),
                            "说明必须写清「未记录」而不是「不一致」: " + item.explain()));
        }

        @Test
        @DisplayName("漏斗取数失败 → UNKNOWN 而非 FAIL，且文案指向取数异常")
        void funnelErrorIsUnknownNotInconsistent() {
            // 【这条来自一次真实的误判风险】funnel() 的 catch 分支只写
            // error / steps / baseAvailable=0 / finalCount=0，**不写 consistent**。
            // 若判定写成 Boolean.TRUE.equals(m.get("consistent")) → DB 异常时
            // 得到 false → 命中「纳排漏斗不自洽」→ 页面让用户去查纳排条件，
            // 而真因是库连不上
            Map<String, Object> funnel = new LinkedHashMap<>();
            funnel.put("error", "数据库查询失败：connection refused");
            funnel.put("steps", List.of());
            funnel.put("baseAvailable", 0);
            funnel.put("finalCount", 0);
            PackMeasures m = healthy().funnel(funnel).build();

            ConsistencyItem item = item(evaluate(m), "funnel.consistent");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.UNKNOWN, item.verdict(),
                            "取数失败不能判成「漏斗不自洽」"),
                    () -> assertTrue(item.explain().contains("取数失败"),
                            "文案必须指向真因: " + item.explain()),
                    () -> assertFalse(item.explain().contains("纳排条件"),
                            "不得让用户去改纳排条件——他改了也没用"));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("漏斗自洽")
    class FunnelConsistency {

        @Test
        @DisplayName("consistent=false 必须阻断")
        void inconsistentBlocks() {
            Map<String, Object> funnel = healthyFunnel();
            funnel.put("consistent", false);
            funnel.put("inconsistencies", List.of("末步剩余与最终人数不符"));
            PackMeasures m = healthy().funnel(funnel).build();

            ConsistencyItem item = item(evaluate(m), "funnel.consistent");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, item.verdict()),
                    () -> assertTrue(item.blocks()),
                    () -> assertTrue(item.explain().contains("不自洽"), item.explain()));
        }

        @Test
        @DisplayName("基数 − 各步排除之和 = 最终纳入 → PASS")
        void consistentPasses() {
            // 6623 − (800 + 900 + 1074) = 3849
            ConsistencyItem item = item(evaluate(healthy().build()), "funnel.consistent");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, item.verdict()),
                    () -> assertEquals(0L, item.gap()),
                    () -> assertTrue(item.explain().contains("6623"), item.explain()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("三图分母与跨组分母")
    class Denominators {

        @Test
        @DisplayName("三张图任一队列分母与漏斗不等 → FAIL")
        void anyChartCohortDiffers() {
            // T5.3b 实测已踩过：两张图有 scope、一张忘了，页面显示「口径：undefined」。
            // 三图各自独立实现取数、没有共用模板，故必须逐一比对——
            // 「一张相等就推定另两张」正是这个缺陷的成因
            for (String key : List.of("los", "outcome", "score")) {
                Builder b = healthy();
                b.chart(key, 3848);
                List<ConsistencyItem> items = evaluate(b.build());
                long fails = items.stream()
                        .filter(i -> i.key().startsWith("B.funnel.finalCount.vs." + key))
                        .filter(i -> i.verdict() == ConsistencyItem.Verdict.FAIL
                                && i.blocks())
                        .count();
                assertEquals(1, fails, "图 " + key + " 的分母 3848 ≠ 漏斗 3849 必须判 FAIL");
            }
        }

        @Test
        @DisplayName("跨组 A≠B → FAIL，且说明里点出 P-001 平台缺陷")
        void crossGroupDiffBlocks() {
            // PRD §6.3 唯一需要取舍的地方：拒绝出包，绝不提供「忽略并继续生成」。
            // 用户的下一步动作必须是「找管理员」，故文案必须点出缺陷编号
            Builder b = healthy();
            b.table1Total = 3850;   // Table 1 多 1：恰是「多了一条缺入科时间的停留」
            b.datasetRowCount = 3850;
            ConsistencyItem item = item(evaluate(b.build()),
                    "AB.table1.total.vs.funnel.finalCount");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, item.verdict()),
                    () -> assertEquals(1L, item.gap()),
                    () -> assertTrue(item.blocks()),
                    () -> assertTrue(item.explain().contains("P-001"),
                            "必须给出缺陷编号让用户知道找谁: " + item.explain()),
                    () -> assertTrue(item.explain().contains("系统管理员"), item.explain()));
        }

        @Test
        @DisplayName("Table 1 与数据集行数不等 → FAIL（数据集不是用这份条件物化的）")
        void table1VsDatasetRowCount() {
            Builder b = healthy();
            b.table1Total = 3846;
            ConsistencyItem item = item(evaluate(b.build()), "A.table1.total.vs.dataset.row_count");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, item.verdict()),
                    () -> assertEquals(-3L, item.gap()),
                    () -> assertTrue(item.explain().contains("物化"), item.explain()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("允许不同的数字：差额必须被写出来")
    class AllowedDifferences {

        @Test
        @DisplayName("los.total < 队列分母 → PASS，且差额有说明")
        void losDenominatorTwoLevels() {
            // 差额 = 缺入科时间、无法进图的停留数。PASS 但必须写出差额，
            // 「只是不报错」不够——读者会拿一个比真实分母大的数去算百分比
            Builder b = healthy();
            b.chart("los", 3849);
            b.losTotal = 3800;
            ConsistencyItem item = item(evaluate(b.build()), "relation.los.total ≤ los.cohortTotal");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, item.verdict()),
                    () -> assertEquals(49L, item.gap()),
                    () -> assertTrue(item.explain().contains("入科时间"), item.explain()));
        }

        @Test
        @DisplayName("子集大于分母 → FAIL（两处取数条件已分叉）")
        void subsetLargerThanParentFails() {
            Builder b = healthy();
            b.chart("los", 3849);
            b.losTotal = 3900;
            ConsistencyItem item = item(evaluate(b.build()), "relation.los.total ≤ los.cohortTotal");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, item.verdict()),
                    () -> assertTrue(item.explain().contains("不可能超过"), item.explain()));
        }

        @Test
        @DisplayName("overMax 不是扣减项：counted ≤ total 单独成项")
        void overMaxNotSubtracted() {
            // 实测「>90d」档 118 例是 counted 内部的一档。把它当扣减项会让
            // 「total − missing − nonPositive = counted」这个等式算不平，
            // 而读者一定会去算
            ConsistencyItem item = item(evaluate(healthy().build()),
                    "relation.los.counted ≤ los.total");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, item.verdict()),
                    () -> assertEquals(108L, item.gap(), "6623 − 6515 = 108 = 103 + 5"),
                    () -> assertTrue(item.explain().contains("扣减项"),
                            "必须写明 overMax 不是扣减项: " + item.explain()));
        }

        /**
         * <b>说明列不得写「SOFA 七项」。</b>
         *
         * <p>`SofaScore.ITEM_NAMES` 是<b>六项</b>（{@code resp/coag/liver/cardio/cns/renal}），
         * {@code ChartService.SOFA_ITEMS} 也是六项，{@code ChartService:129} 的注释
         * 明写「SOFA 六项」。PRD 那 4 处「七项」是错的（已派 PM 订正）。
         *
         * <p><b>为什么这条必须在 {@code evaluate()} 的真实输出上断言，而不是在 builder 的
         * 产物上：</b>测试 fixture 传给 {@code build()} 的是<b>自己造的</b>
         * {@code PrecheckResult.items()}，故那里根本走不到本类的文案——在产物上断言
         * 「不得含七项」会永远绿，等于什么都没测（我试过，反证时它没红）。
         * 真正会进包的那句话由 {@code evaluate()} 生成，只能在这里查。
         *
         * <p><b>为什么这条比「必须含六项」更重要：</b>写「七项」不是文案瑕疵，是
         * 一条会把人带进死胡同的指令——接收方按「七项齐全」去筛，永远筛不出任何病例，
         * 而他会以为自己手里的数据坏了，不会想到是包里数错了项数。
         */
        @Test
        @DisplayName("判定说明列不得写「SOFA 七项」——代码是六项，七项会让人永远筛不出病例")
        void explainNeverSaysSevenItems() {
            List<ConsistencyItem> items = evaluate(healthy().build());

            for (ConsistencyItem it : items) {
                assertFalse(it.explain().contains("七项"),
                        "校验项「" + it.key() + "」的说明里出现了「七项」。"
                                + "SOFA 是六项（resp/coag/liver/cardio/cns/renal），"
                                + "接收方按「七项齐全」筛永远筛不出病例，"
                                + "而他会以为自己数据坏了。实际说明：" + it.explain());
            }
            // 正例：可判读那条必须讲清「六项中缺项 ≤1」，否则读者不知道口径
            ConsistencyItem readable = item(items, "relation.score.n ≤ score.cohortScored");
            assertTrue(readable.explain().contains("六项"),
                    "可判读项的说明必须写出「六项」这个口径，否则读者不知道"
                            + "94 是怎么来的: " + readable.explain());
        }
    }

    // ================================================================
    @Nested
    @DisplayName("变量字典全量（PRD §6.5.1）")
    class DictionaryFull {

        @Test
        @DisplayName("逐模块条目数一致 → PASS")
        void allModulesMatch() {
            List<ConsistencyItem> items = new PackConsistencyCheckerHarness().dictionary();
            assertAll(
                    () -> assertTrue(items.stream().allMatch(
                            i -> i.verdict() == ConsistencyItem.Verdict.PASS), "全部应 PASS"),
                    () -> assertEquals(5, items.size(), "五个模块各一条"));
        }

        @Test
        @DisplayName("drug 被截断到 1,000 → FAIL，且说明写明「不得生成缺项但看起来完整的 CSV」")
        void truncatedModuleFails() {
            // 【这正是本项要拦的形态】list() 返回 Map、不抛异常、groups 非空，
            // 构建流程一路绿灯；只有把「库里 8,745」与「拿到 1,000」摆在一起比才会发现
            List<ConsistencyItem> items = new PackConsistencyCheckerHarness()
                    .dictionary(8745L, 1000L);
            ConsistencyItem drug = items.stream()
                    .filter(i -> i.key().equals("dictionary.drug")).findFirst().orElseThrow();
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, drug.verdict()),
                    () -> assertTrue(drug.blocks(), "字典被截断必须阻断出包"),
                    // 差额符号与 relation() 一致：正数 = 「少了多少」。
                    // 8745 − 1000 = 7745 项没进包。写成 -7745 会让读者以为「多了 7745 项」，
                    // 而多出来是不可能的——列表被截断只会少
                    () -> assertEquals(7745L, drug.gap(), "差额 = 应有 − 实得"),
                    () -> assertTrue(drug.explain().contains("8,745"), drug.explain()),
                    () -> assertTrue(drug.explain().contains("1,000"), drug.explain()),
                    () -> assertTrue(drug.explain().contains("看起来完整"),
                            "必须点出这个失败形态: " + drug.explain()));
        }

        @Test
        @DisplayName("模块在行里存在但计数查不到 → FAIL（两条查询的 WHERE 已不同）")
        void moduleMissingFromCountsFails() {
            // 反向也要查：只查「counts 里的模块行数够不够」会漏掉
            // 「行里有、counts 里没有」这种不一致——它说明两条查询的 WHERE 分叉了
            PackConsistencyCheckerHarness h = new PackConsistencyCheckerHarness();
            List<Map<String, Object>> rows = h.rows(3, "ghost");
            List<ConsistencyItem> items = h.checker.requireDictionaryFull(rows, Map.of("drug", 3L));
            assertTrue(items.stream().anyMatch(i -> i.key().equals("dictionary.ghost")
                            && i.verdict() == ConsistencyItem.Verdict.FAIL),
                    "行里有 counts 里没有的模块必须判 FAIL: " + items);
        }
    }

    // ================================================================
    @Nested
    @DisplayName("宽表内容哈希（PRD §6.9）")
    class ContentHash {

        @Test
        @DisplayName("哈希一致 → PASS，但说明必须写明「不证明包内图表与宽表一致」")
        void matchPassesWithCaveat() {
            // 缺这句会让接收方做一个错误外推：包里的图不是宽表算的，
            // 它 PASS 只说明「宽表没被改过」
            ConsistencyItem item = item(evaluate(healthy().build()), "contentHash");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, item.verdict()),
                    () -> assertTrue(item.explain().contains("只证明宽表未被改过"),
                            "必须写明本项的边界: " + item.explain()));
        }

        @Test
        @DisplayName("未重算 → UNKNOWN，不假 PASS")
        void notRecomputedIsUnknown() {
            Builder b = healthy();
            b.contentHashNow = null;
            b.contentHashWhy = "预检阶段不重算";
            ConsistencyItem item = item(evaluate(b.build()), "contentHash");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.UNKNOWN, item.verdict()),
                    () -> assertFalse(item.blocks(), "内容哈希属证据类，UNKNOWN 允许出包"),
                    () -> assertTrue(item.softGap(), "但必须列入软缺口"),
                    () -> assertTrue(item.explain().contains("预检阶段不重算"), item.explain()));
        }

        @Test
        @DisplayName("哈希不一致 → FAIL（宽表已被改写）")
        void mismatchFails() {
            Builder b = healthy();
            b.contentHashNow = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
            ConsistencyItem item = item(evaluate(b.build()), "contentHash");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, item.verdict()),
                    () -> assertTrue(item.blocks()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("结果聚合")
    class Aggregation {

        @Test
        @DisplayName("软缺口允许出包，但必须出现在 softGaps 里")
        void softGapsDoNotBlock() {
            Builder b = healthy();
            b.contentHashNow = null;
            List<ConsistencyItem> items = evaluate(b.build());
            PrecheckResult r = PrecheckResult.of(items, Map.of(), Map.of(), null);
            assertAll(
                    () -> assertTrue(r.ok(), "只有证据类 UNKNOWN 时应可出包"),
                    () -> assertTrue(r.blocks().isEmpty()),
                    () -> assertFalse(r.softGaps().isEmpty(), "缺口必须被登记，不能只是不报错"),
                    () -> assertEquals("PASS", r.verdictCode()));
        }

        @Test
        @DisplayName("有 FAIL 时 ok=false，且 firstBlock 给出首条原因")
        void failProducesBlock() {
            Builder b = healthy();
            b.table1Total = 6624;
            b.datasetRowCount = 6624;
            PrecheckResult r = PrecheckResult.of(evaluate(b.build()), Map.of(), Map.of(), null);
            assertAll(
                    () -> assertFalse(r.ok()),
                    () -> assertEquals("FAIL", r.verdictCode()),
                    () -> assertFalse(r.blocks().isEmpty()),
                    () -> assertTrue(r.firstBlock().contains("跨组分母")
                            || r.firstBlock().contains("跨组"), r.firstBlock()));
        }

        @Test
        @DisplayName("冻结条件 FAIL 也要进 blocks（它不在 items 里）")
        void whereFailBlocks() {
            WhereCheck wc = WhereCheck.compare(
                    com.ccr.web.cohort.CohortFilter.empty(),
                    new com.ccr.web.cohort.CohortFilterSql.Compiled("", List.of()),
                    "s.del_flag = '0' AND (age >= ?)", "[30]");
            PrecheckResult r = PrecheckResult.of(List.of(), Map.of(), Map.of(), wc);
            assertAll(
                    () -> assertFalse(r.ok()),
                    () -> assertTrue(r.blocks().stream().anyMatch(s -> s.contains("冻结条件")),
                            "冻结条件不一致必须在 blocks 里: " + r.blocks()));
        }

        @Test
        @DisplayName("WhereCheck 的 UNKNOWN 进 softGaps，不进 blocks")
        void whereUnknownIsSoftGap() {
            // 【这一条是全类最关键的守卫】按分母类处理会让所有带长条件的数据集
            // 都出不了包，而症状会被误读成「数据有问题」
            WhereCheck wc = WhereCheck.compare(
                    filter("a"), compiled("s.del_flag='0' AND k LIKE ?", List.of("%a%")),
                    "s.del_flag='0' AND k LIKE ?...", "[\"%a%\"]");
            PrecheckResult r = PrecheckResult.of(List.of(), Map.of(), Map.of(), wc);
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.UNKNOWN, wc.verdict()),
                    () -> assertTrue(r.ok(), "被截断的前缀比对不得阻断出包"),
                    () -> assertTrue(r.blocks().isEmpty(), "不得进 blocks: " + r.blocks()),
                    () -> assertTrue(r.softGaps().stream().anyMatch(s -> s.contains("截断")),
                            "必须进 softGaps: " + r.softGaps()));
        }

        /**
         * <b>截断说明里不许写具体的字符上限数。</b>
         *
         * <p>原写「该列历史上限 900 字符，现为 8000」。两个数都读不到出处：
         * {@code ManifestService.CLIP_COHORT_TEXT} 是 {@code private}（跨包读编译不过），
         * 而同类的 {@code CLIP_SHORT_COL} <b>恰好也是 900</b> —— 那是另一类列的上限
         * （{@code hash_columns} / {@code algorithm_versions}），其注释明写
         * 「两类语义不同，上限不能共用」。引用它等于把一个正确的数贴到错误的语义上。
         * 而 {@code 8000} 一旦随版本改动，产物里没有任何断言会发现，文案静默变成假话。
         *
         * <p><b>本条断言的是「这件事本身」（不写数），不是某个具体数字</b>：
         * 断言 {@code import} 一个常量值会把未来的正确改动判成红。
         */
        @Test
        @DisplayName("截断说明不得写死字符上限（900 / 8000），且必须仍说明「被截断」")
        void clipNoteCarriesNoHardcodedLimit() {
            WhereCheck wc = WhereCheck.compare(
                    filter("a"), compiled("s.del_flag='0' AND k LIKE ?", List.of("%a%")),
                    "s.del_flag='0' AND k LIKE ?...", "[\"%a%\"]");
            String note = wc.compareNote();
            assertAll(
                    () -> assertTrue(wc.whereTruncated(),
                            "本用例要的是「WHERE 被截断」这一支，否则下面断言的是别处的文案"),
                    () -> assertFalse(note.contains("900"),
                            "截断说明不得出现 900：那是 CLIP_SHORT_COL 的值（另一语义族），"
                                    + "而 CLIP_COHORT_TEXT 是 private 读不到。实际：" + note),
                    () -> assertFalse(note.contains("8000"),
                            "截断说明不得出现 8000：它随平台版本变，产物里没有断言会发现"
                                    + "它已过期。实际：" + note),
                    () -> assertTrue(note.contains("截断"),
                            "删掉数字不是删掉信息：必须仍告诉读者「为什么只比到前缀」。"
                                    + "实际：" + note));
        }

        @Test
        @DisplayName("冻结条件项已在 items 里时，同一缺口不得被报告两遍")
        void whereGapNotReportedTwice() {
            // 【为什么需要这一条】precheck() 的真实形态是
            //   items = evaluate(...); items.add(whereItem(where));
            //   return PrecheckResult.of(items, ..., where);
            // 即同一个 where 既进了 items（EVIDENCE + UNKNOWN → softGap 进 gaps），
            // 又作为第 4 个参数传进来。若 of() 再按 verdict 加一次，诊断页会出现
            // 两条近义中文（一句讲差异、一句讲截断），用户以为有两个缺口。
            //
            // 上面 whereUnknownIsSoftGap 传的是空 items，走不到这条路径 ——
            // 用 anyMatch 也看不见重复，这正是它一直绿的原因。
            WhereCheck wc = WhereCheck.compare(
                    filter("a"), compiled("s.del_flag='0' AND k LIKE ?", List.of("%a%")),
                    "s.del_flag='0' AND k LIKE ?...", "[\"%a%\"]");

            // 模拟 precheck 的真实形态：把 whereItem 放进 items 再调 of()
            java.lang.reflect.Method whereItem = null;
            ConsistencyItem item;
            try {
                whereItem = Class.forName("com.ccr.web.stats.pack.PackConsistencyChecker")
                        .getDeclaredMethod("whereItem", WhereCheck.class);
                whereItem.setAccessible(true);
                item = (ConsistencyItem) whereItem.invoke(null, wc);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("找不到 whereItem(WhereCheck)：本用例必须与实现同步", e);
            }

            PrecheckResult r = PrecheckResult.of(List.of(item), Map.of(), Map.of(), wc);
            long mentioning = r.softGaps().stream()
                    .filter(s -> s.contains("冻结条件"))
                    .count();
            assertAll(
                    () -> assertTrue(r.ok(), "被截断的前缀比对不得阻断出包"),
                    () -> assertTrue(r.blocks().isEmpty(), "不得进 blocks: " + r.blocks()),
                    // 恰好 1 条：来自 items 循环里 whereItem 的 softGap()。
                    // 若变 2 条，说明 of() 又按 whereCheck.verdict() 加了一条 ——
                    // 同一个缺口在诊断页出现两遍，用户会以为发现两个不同缺口。
                    () -> assertEquals(1, mentioning,
                            "冻结条件缺口必须恰好报告 1 次（2 次即重复）。实际 softGaps="
                                    + r.softGaps()),
                    () -> assertEquals(1, r.softGaps().size(),
                            "softGaps 总数也必须是 1（items 里只有 where.frozen 一条）。实际="
                                    + r.softGaps()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("每条校验项都必须自我解释")
    class SelfExplaining {

        @Test
        @DisplayName("PASS 的项也要有说明")
        void passHasExplain() {
            // 无说明的 PASS 在接收方眼里与无说明的 UNKNOWN 同样可疑：
            // 他无从判断这一项比了什么
            List<ConsistencyItem> items = evaluate(healthy().build());
            List<String> silent = new ArrayList<>();
            for (ConsistencyItem i : items) {
                if (i.explain() == null || i.explain().isBlank()) {
                    silent.add(i.key());
                }
            }
            assertTrue(silent.isEmpty(), "以下项没有说明：" + silent);
        }

        @Test
        @DisplayName("不允许空的 explain / key / name")
        void constructorsRejectBlank() {
            assertAll(
                    () -> assertThrows(IllegalArgumentException.class, () ->
                            new ConsistencyItem("k", "n", "A", "a", 1, "", "b", 1, "",
                                    ConsistencyItem.Verdict.PASS, null, " ",
                                    ConsistencyItem.ItemClass.EVIDENCE)),
                    () -> assertThrows(IllegalArgumentException.class, () ->
                            new ConsistencyItem("  ", "n", "A", "a", 1, "", "b", 1, "",
                                    ConsistencyItem.Verdict.PASS, null, "ok",
                                    ConsistencyItem.ItemClass.EVIDENCE)),
                    () -> assertThrows(IllegalArgumentException.class, () ->
                            new ConsistencyItem("k", "", "A", "a", 1, "", "b", 1, "",
                                    ConsistencyItem.Verdict.PASS, null, "ok",
                                    ConsistencyItem.ItemClass.EVIDENCE)));
        }

        @Test
        @DisplayName("itemClass 缺失必须抛错，不得默认成证据类")
        void nullItemClassRejects() {
            // 【这条防的是最危险的默认值】boolean 的默认值是 false，而 false 恰好
            // 等于「证据类」——漏写这一位时，一条本该阻断的分母类校验会静默降级成
            // 不阻断，方向正好是危险的那一侧。枚举没有默认值，构造器再显式拦住 null
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                    new ConsistencyItem("k", "n", "A", "a", 1, "", "b", 1, "",
                            ConsistencyItem.Verdict.UNKNOWN, null, "判不了", null));
            assertTrue(e.getMessage().contains("itemClass"), e.getMessage());
        }

        @Test
        @DisplayName("枚举只有两个取值，且中文标签可用")
        void itemClassHasExactlyTwoValues() {
            // 出现第三个取值（如 UNKNOWN_ONLY）就意味着「该不该阻断」要重新想一次，
            // 而两处规则必然分叉
            assertAll(
                    () -> assertEquals(2, ConsistencyItem.ItemClass.values().length),
                    () -> assertEquals("分母类", ConsistencyItem.ItemClass.DENOMINATOR.label()),
                    () -> assertEquals("证据类", ConsistencyItem.ItemClass.EVIDENCE.label()));
        }

        @Test
        @DisplayName("必须相等项不得出现 gap=0（0 会被读成「差额为零」而不是「本项不适用」）")
        void equalItemsHaveNullGapOnPass() {
            List<ConsistencyItem> items = evaluate(healthy().build());
            List<String> bad = new ArrayList<>();
            for (ConsistencyItem i : items) {
                if (i.verdict() == ConsistencyItem.Verdict.PASS && i.gap() != null
                        && i.name().contains("分母") && !i.key().startsWith("relation.")) {
                    bad.add(i.key() + " gap=" + i.gap());
                }
            }
            assertTrue(bad.isEmpty(), "相等项不应带差额：" + bad);
        }

        @Test
        @DisplayName("判定所需的数字必须全部来自 PackMeasures（不偷偷读别的）")
        void evaluateOnlyReadsMeasures() {
            // 若判定开始读 PackSnapshot 的其它字段（如三个 Built 的 csv 文本），
            // 它就退化成「从显示值反解事实」——round2 之后 6515.49 与 6515.51
            // 都会被读成 6515，而判定会以为自己拿到了原始数
            String src = source("PackConsistencyChecker");
            int start = src.indexOf("List<ConsistencyItem> evaluate(");
            int end = src.indexOf("private static ConsistencyItem funnelConsistency(");
            assertTrue(start > 0 && end > start, "evaluate 应位于 funnelConsistency 之前");
            String body = src.substring(start, end);
            assertAll(
                    () -> assertTrue(body.contains("m.table1Total"), "应读 PackMeasures"),
                    () -> assertFalse(body.contains(".csv()"),
                            "不得从已格式化的 CSV 反解数字"),
                    () -> assertFalse(body.contains(".figure()"), "判定不碰画布"));
        }
    }

    // ================================================================
    // 构造工具
    // ================================================================

    static List<ConsistencyItem> evaluate(PackMeasures m) {
        return new PackConsistencyCheckerHarness().checker.evaluate(m, rowsOf(m));
    }

    private static List<Map<String, Object>> rowsOf(PackMeasures m) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Long> e : m.dictCounts.entrySet()) {
            rows.addAll(new PackConsistencyCheckerHarness()
                    .rows((int) (long) e.getValue(), e.getKey()));
        }
        return rows;
    }

    private static ConsistencyItem item(List<ConsistencyItem> items, String key) {
        return items.stream().filter(i -> i.key().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("找不到校验项 " + key
                        + "，实际有：" + items.stream().map(ConsistencyItem::key).toList()));
    }

    private static Map<String, Object> healthyManifest() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", true);
        m.put("tableName", "research_ds_20261107_001");
        m.put("baseRowCount", 6623L);
        m.put("algorithmVersions", "sofa_1996:first_24h_worst:icu_admission");
        m.put("dictionaryVersion", "n=10672;max_update=2026-11-05;hash=abc");
        m.put("appVersion", "1.2.0");
        m.put("contentHash", "a".repeat(64));
        m.put("hashColumns", "stay_id_key,los_hours,sofa_total");
        m.put("cohortWhereSql", "(无附加条件)");
        m.put("cohortParams", "[]");
        return m;
    }

    private static Map<String, Object> healthyFunnel() {
        // 6623 − (800 + 900 + 1074) = 3849
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("baseAvailable", 6623L);
        f.put("finalCount", 3849L);
        f.put("consistent", true);
        f.put("inconsistencies", List.of());
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(step("年龄", 5823, 800));
        steps.add(step("SOFA", 4923, 900));
        steps.add(step("停留时长", 3849, 1074));
        f.put("steps", steps);
        return f;
    }

    private static Map<String, Object> step(String label, long remaining, long excluded) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("label", label);
        s.put("remaining", remaining);
        s.put("excluded", excluded);
        return s;
    }

    private static com.ccr.web.cohort.CohortFilter filter(String keyword) {
        return new com.ccr.web.cohort.CohortFilter(keyword, null, null, java.util.Set.of(),
                null, null, null, null, null, null, null, null, null, null, false,
                com.ccr.web.cohort.CohortFilter.DEFAULT_SORT, true, null, null, null, null, null, null, null,
                null, null);
    }

    private static com.ccr.web.cohort.CohortFilterSql.Compiled compiled(String where, List<Object> p) {
        return new com.ccr.web.cohort.CohortFilterSql.Compiled(where, p);
    }

    private static Builder healthy() {
        return new Builder();
    }

    private static String source(String simpleName) {
        try {
            String raw = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "src/main/java/com/ccr/web/stats/pack/" + simpleName + ".java"));
            StringBuilder sb = new StringBuilder();
            for (String line : raw.split("\\R")) {
                String t = line.trim();
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) {
                    continue;
                }
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            throw new AssertionError("无法读取源码 " + simpleName, e);
        }
    }

    /**
     * 可调字段的 {@link PackMeasures} 构造器。
     *
     * <p><b>为什么用一个可变的 builder 而不是直接 {@code new PackMeasures(...)}：</b>
     * 那个构造器有 20 个位置参数，相邻的 {@code long} 全可互换，
     * 错位一次就是「los 分母写进了 outcome 分母」而 compile 期抓不到。
     * 命名赋值让每个用例只写它关心的字段。
     *
     * <p><b>默认值即「一份健康包」的真实量级：</b>库里有 6,623 条停留
     * （{@code baseAvailable}），纳排三步各排除 800 / 900 / 1074 后剩 3,849
     * ——这个 3,849 同时是漏斗最终纳入、Table 1 的 total、数据集 row_count、
     * 三张图的队列分母。**它们必须相等**：这些数在真实包里本来就是同一个队列，
     * 若默认值里有一个不等，则每个用例都会带着一条假 FAIL 起跑，
     * 而断言会因此指向错误的地方。
     */
    static final class Builder {
        long baseAvailable = 6623L;
        long funnelFinal = 3849L;
        long table1Total = 3849L;
        long datasetRowCount = 3849L;
        long datasetColumnCount = 24L;
        Map<String, Object> manifest = healthyManifest();
        Map<String, Object> funnel = healthyFunnel();
        long losTotal = 3849L;
        long losCounted = 3741L;
        long outcomeTotal = 3849L;
        long outcomeSettled = 3741L;
        long scoreScored = 3849L;
        long scoreN = 94L;
        String contentHashNow = "a".repeat(64);
        String contentHashWhy = null;
        final Map<String, Long> dictCounts = new LinkedHashMap<>();

        Builder() {
            dictCounts.put("drug", 8745L);
            dictCounts.put("io", 1725L);
            dictCounts.put("observe", 175L);
            dictCounts.put("abs", 15L);
            dictCounts.put("lab", 12L);
        }

        Builder manifest(Map<String, Object> m) {
            this.manifest = m;
            return this;
        }

        Builder funnel(Map<String, Object> f) {
            this.funnel = f;
            // 漏斗自己的数决定 base/final，避免「改了 funnel 却忘了改字段」
            // 导致用例断言在两个数字之间摇摆
            this.baseAvailable = PackMeasures.num(f.get("baseAvailable"));
            this.funnelFinal = PackMeasures.num(f.get("finalCount"));
            return this;
        }

        /** 只调某张图的队列分母，其余保持不变 */
        Builder chart(String key, long cohortTotal) {
            chartCohorts.put(key, cohortTotal);
            return this;
        }

        private final Map<String, Long> chartCohorts = new LinkedHashMap<>();

        PackMeasures build() {
            return new PackMeasures(manifest, funnel,
                    baseAvailable, funnelFinal, table1Total, datasetRowCount, datasetColumnCount,
                    chartCohorts.getOrDefault("los", funnelFinal), losTotal, losCounted,
                    chartCohorts.getOrDefault("outcome", funnelFinal), outcomeTotal, outcomeSettled,
                    chartCohorts.getOrDefault("score", funnelFinal), scoreScored, scoreN,
                    contentHashNow, contentHashWhy,
                    dictTotal(), dictCounts);
        }

        /** 字典总条数 = 逐模块之和。**由 counts 推出，不另写一个字面量** */
        private long dictTotal() {
            long n = 0;
            for (Long v : dictCounts.values()) {
                n += v == null ? 0 : v;
            }
            return n;
        }
    }

    /**
     * 只为了拿 {@code requireDictionaryFull} 与 {@code evaluate} 的入口。
     *
     * <p>{@code checker} 的构造器要 7 个依赖，而这两个方法都不碰库；
     * 全传 {@code null} 是安全的，也正是「判定能脱离库单测」这条设计的验证：
     * 若哪天它们开始读库，这里会立刻 NPE 而不是悄悄通过。
     */
    static final class PackConsistencyCheckerHarness {
        final PackConsistencyChecker checker = new PackConsistencyChecker(
                null, props(), null, null, null, null, null);

        private static com.ccr.config.DataSourceProperties props() {
            return new com.ccr.config.DataSourceProperties();
        }

        List<ConsistencyItem> dictionary() {
            return dictionary(8745L, 8745L);
        }

        List<ConsistencyItem> dictionary(long drugExpected, long drugActual) {
            Map<String, Long> counts = new LinkedHashMap<>();
            counts.put("drug", drugExpected);
            counts.put("io", 1725L);
            counts.put("observe", 175L);
            counts.put("abs", 15L);
            counts.put("lab", 12L);
            List<Map<String, Object>> rows = new ArrayList<>();
            rows.addAll(rows(drugActual, "drug"));
            rows.addAll(rows(1725L, "io"));
            rows.addAll(rows(175L, "observe"));
            rows.addAll(rows(15L, "abs"));
            rows.addAll(rows(12L, "lab"));
            return checker.requireDictionaryFull(rows, counts);
        }

        /**
         * 造 n 行同一模块的字典行。
         *
         * <p>参数用 {@code long} 而不是 {@code int}：模块条目数在真库里是
         * {@code COUNT(*)}（BIGINT 语义），而 {@code drug=8,745} 这类值将来
         * 若随字典增长越过 {@code int} 边界，用 {@code int} 的辅助方法会先溢出，
         * 报的却是「断言不符」而不是「辅助方法溢出」。
         */
        List<Map<String, Object>> rows(long n, String module) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (long i = 0; i < n; i++) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("module", module);
                r.put("code", module + "_" + i);
                out.add(r);
            }
            return out;
        }
    }
}

package com.ccr.etl.stg;

import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 不匹配行的归因口径（{@link StgMapping#unmatchedRules()}）。
 *
 * <p><b>守的是什么：</b>INNER JOIN 会静默丢行，而对账的硬要求是
 * 「每一行没进仓的数据都能指到一个有名字的原因」。
 * 实测血气：1,536,286 → 1,534,571，差 1,715，拆开是
 * <pre>
 *   1,714 行  上级单已作废（del_flag&lt;&gt;0）  → 主动过滤，天经地义
 *       1 行  上级单根本不存在                → 源缺陷，必须隔离并人工核查
 * </pre>
 *
 * <p>把这两类混成「隔离」，人工要去核对 1,714 行本来就有答案的数据；
 * 混成「过滤」，那 1 行真缺陷就永远没人追。所以本组用例分别锁定两件事。
 */
class StgUnmatchedTest {

    @Nested
    @DisplayName("映射声明")
    class Declarations {

        @Test
        @DisplayName("血气映射必须声明两条不匹配规则——否则 1,715 行去向不明")
        void absDeclaresBothRules() {
            StgMapping m = StgMappings.abs();

            assertEquals(2, m.unmatchedRules().size(),
                    "血气有 INNER JOIN，必须逐因声明丢失原因；不声明只能记成「去向不明」，"
                            + "对账会恒定不平衡");

            StgMapping.Unmatched cancelled = m.unmatchedRules().get(0);
            StgMapping.Unmatched orphan = m.unmatchedRules().get(1);

            assertFalse(cancelled.quarantined(),
                    "「上级单已作废」是我们主动执行的规则，应算明确过滤（1,714 行），"
                            + "不是待核查的异常");
            assertTrue(orphan.quarantined(),
                    "「上级单不存在」是源数据缺陷，必须算隔离并要求人工核查（1 行）");
        }

        @Test
        @DisplayName("两条规则的判定条件互斥：一行不可能同时是「作废」和「不存在」")
        void rulesAreMutuallyExclusive() {
            List<StgMapping.Unmatched> rules = StgMappings.abs().unmatchedRules();

            assertTrue(rules.get(0).predicate().contains("EXISTS"),
                    "作废规则的判据是「存在但已作废」");
            assertTrue(rules.get(0).predicate().contains("NOT EXISTS"),
                    "作废规则还必须排除「另有有效单」的情形，否则会与第一条重叠");
            assertTrue(rules.get(1).predicate().contains("NOT EXISTS"),
                    "孤儿规则的判据是「上级单完全不存在」");
        }

        @Test
        @DisplayName("理由是给人看的，不能为空——否则对账结果里只有数字没有原因")
        void reasonsAreReadable() {
            for (StgMapping.Unmatched r : StgMappings.abs().unmatchedRules()) {
                assertFalse(r.reason().isBlank());
                assertTrue(r.reason().length() > 8,
                        "理由太短等于没说清: " + r.reason());
            }
        }

        @Test
        @DisplayName("有 JOIN 的表必须声明规则——JOIN 会静默丢行，不声明就只能记「去向不明」")
        void joinedTablesMustDeclareRules() {
            for (StgMapping m : StgMappings.all()) {
                if (m.hasJoin()) {
                    assertFalse(m.unmatchedRules().isEmpty(),
                            m.stgTable() + " 有 JOIN 却没声明不匹配规则。"
                                    + "JOIN 丢掉的行会全部记成「去向不明」，对账恒定不平，"
                                    + "而且没人知道少的是作废单还是真孤儿");
                }
            }
        }

        @Test
        @DisplayName("隔离规则必须真的把行从 INSERT 里排除——只声明不排除等于规则白写")
        void quarantineRulesAlsoExcludeFromInsert() {
            StgMapping advice = StgMappings.advice();

            assertFalse(advice.unmatchedRules().isEmpty(),
                    "advice 有 1 行 3025 年会超出 TIMESTAMP 上界，必须声明并隔离");
            assertTrue(advice.unmatchedRules().get(0).quarantined(),
                    "越界时间是源缺陷，应算隔离而非过滤");

            String excl = advice.insertExclusion();
            assertFalse(excl.isBlank(),
                    "声明了隔离却不排除，那 1 行照旧会被 INSERT 带上，"
                            + "结果是整批 106 万行因 1292 全部失败");
            assertTrue(excl.startsWith("NOT ("), "排除条件应是 NOT (...)： " + excl);
            assertTrue(excl.contains("2038-01-19"), excl);
        }

        @Test
        @DisplayName("没有隔离规则的表，INSERT 不应附加排除条件")
        void noQuarantineMeansNoExclusion() {
            for (StgMapping m : StgMappings.all()) {
                boolean hasQuarantine = m.unmatchedRules().stream()
                        .anyMatch(StgMapping.Unmatched::quarantined);
                if (!hasQuarantine) {
                    assertTrue(m.insertExclusion().isEmpty(),
                            m.stgTable() + " 没有隔离规则，却生成了排除条件："
                                    + m.insertExclusion()
                                    + "——那会把正常行也排除掉，且对账会显示为「过滤」");
                }
            }
        }

        /**
         * <b>过滤类规则不会让 INSERT 少插一行——这是 insertExclusion 的既定语义。</b>
         * <p>
         * 因此凡是「计为过滤」的丢失，必须由 JOIN / WHERE 本身真正丢掉那些行，
         * 否则同一行会<b>既被入仓、又被计入过滤</b>，对账出现负差额。
         * <p>
         * 实测 B 院 {@code stg_doc_record_score}：源 621,379、入仓 621,379、
         * 过滤 10,754，等式 {@code 621379 = 621379 + 10754} 不成立。
         * 原因是 JOIN 只按主键关联，作废文书（{@code d.del_flag<>0}）的明细
         * 照样被插入，而「作废」规则是 {@code quarantined=false}，不进排除条件。
         * <p>
         * 修法是让 JOIN 自带有效性条件（与 {@code abs()} 的聚合子查询同构），
         * 这样「计为过滤」与「实际未插入」天然对齐。本用例钉住这一点：
         * 凡声明了过滤类不匹配规则且带 JOIN 的表，JOIN 条件里必须出现 del_flag。
         */
        @Test
        @DisplayName("带 JOIN 的表不得生成 INSERT 排除条件——冗余且会让单批慢 6 倍以上")
        void joinedTablesNeverGenerateExclusion() {
            for (StgMapping m : StgMappings.all()) {
                if (!m.hasJoin()) {
                    continue;
                }
                assertTrue(m.insertExclusion().isEmpty(),
                        m.stgTable() + " 带 JOIN 却生成了 INSERT 排除条件：" + m.insertExclusion()
                                + "\n带 JOIN 时 quarantined 规则描述的是「关联不上上级单」的行，"
                                + "这类行本来就进不了 INNER JOIN 结果集，再判一次对每行都恒为真——"
                                + "逻辑上无作用。但拼进 WHERE 会让优化器对每行执行一次相关子查询："
                                + "实测 A 院血气单批从 13.8 秒涨到 88 秒仍未完成，"
                                + "叠加 socketTimeout=15s 就必然被切断。");
            }
        }

        @Test
        @DisplayName("过滤类规则必须由 JOIN 条件真正丢掉行——否则既入仓又计过滤，对账负差额")
        void filterOnlyRulesMustBeExcludedByJoin() {
            for (StgMapping m : StgMappings.all()) {
                boolean hasFilterRule = m.unmatchedRules().stream()
                        .anyMatch(r -> !r.quarantined());
                if (!hasFilterRule || !m.hasJoin()) {
                    continue;
                }
                assertTrue(m.joinClause().contains("del_flag"),
                        m.stgTable() + " 声明了「过滤」类不匹配规则，但 JOIN 条件里没有 del_flag："
                                + m.joinClause()
                                + "\ninsertExclusion() 只排除 quarantined=true 的规则，"
                                + "过滤类规则不会让 INSERT 少插一行。若 JOIN 也不丢行，"
                                + "那些行会既被入仓、又被计入过滤数，对账报「入仓比源多 N 行」。");
            }
        }

        @Test
        @DisplayName("构造期拒绝空理由或空判据，避免规则写了等于没写")
        void rejectsIncompleteRules() {
            assertThrows(IllegalArgumentException.class,
                    () -> new StgMapping.Unmatched("", "x = 1", false));
            assertThrows(IllegalArgumentException.class,
                    () -> new StgMapping.Unmatched("理由", "", true));
        }

        /**
         * {@code StgMapping} 构造时会对 {@code joinClause} 做 {@code trim()}，
         * 所以它<b>不带前导空格</b>（实测值为 {@code "JOIN (...) ON ..."}）。
         * 拼接处若写成 {@code source + " s" + joinClause}，会得到
         * {@code "..._item sJOIN (...)"} —— 两种方言都报语法错误。
         *
         * <p>这个缺陷是探针在真库上跑出来的，单测此前完全没覆盖到：
         * 因为之前的 STG 冒烟用的是探针自己拼的 SQL，而不是 {@link StgExtractor} 生成的。
         * 这里直接断言「trim 后仍以 JOIN 开头」，把这件事钉住——
         * 将来若有人在 StgMapping 里改成保留前导空格，这条会提醒他同步改拼接处。
         */
        @Test
        @DisplayName("joinClause 被 trim 过，拼接时必须自己补空格——否则生成 sJOIN 语法错误")
        void joinClauseIsTrimmedAndNeedsSeparator() {
            String jc = StgMappings.abs().joinClause();

            assertEquals(jc.trim(), jc, "构造器已 trim，值不应有前导/尾随空格");
            assertTrue(jc.startsWith("JOIN"),
                    "trim 后的实际值是: " + jc);

            // 反证：错误写法会得到 sJOIN
            String wrong = "tbl s" + jc;
            assertTrue(wrong.startsWith("tbl sJOIN"),
                    "若拼接处不补空格，就会生成这样的 SQL: " + wrong.substring(0, 20));

            // 正确写法
            String right = "tbl s " + jc;
            assertTrue(right.startsWith("tbl s JOIN "), right.substring(0, 20));
        }

        /**
         * <b>对账分母必须用游标终点界定，不能取「对账那一刻的全表行数」。</b>
         * <p>
         * 源是活库。实测血气这一轮：抽取耗时 313 秒，期间源表从 1,537,153
         * 涨到 1,537,183。新增的 30 行 id 全部大于游标终点，本批永远读不到——
         * 它们没丢、没被过滤，只是属于下一批。若分母取「插入后重算的全表数」，
         * 就会报「30 行去向不明」，把人引去查一个根本不存在的丢失。
         * <p>
         * 本用例用实测数字复演两种口径的差别，并断言正确口径下等式自洽。
         */
        @Test
        @DisplayName("活库增长：分母用游标终点界定，否则会误报「N 行去向不明」")
        void denominatorMustBeBoundedByCursor() {
            // 游标终点之前的真实构成（探针 AbsGapBreakdown 实测）
            long upToCursor = 1_535_438L   // JOIN 命中
                    + 1_744L               // 上级已作废（过滤）
                    + 1L;                  // 上级不存在（隔离）

            Reconciliation bounded = new Reconciliation("t", "20261101",
                    upToCursor, 1_535_438L, 1_744L, 1L, List.of());
            assertTrue(bounded.balanced(),
                    "用游标终点作分母时等式必须闭合："
                            + upToCursor + " = 1535438 + 1744 + 1");

            // 错误口径：把抽取期间新增的 30 行也算进分母
            Reconciliation unbounded = new Reconciliation("t", "20261101",
                    upToCursor + 30, 1_535_438L, 1_744L, 1L, List.of());
            assertFalse(unbounded.balanced(),
                    "这正是真机上发生的误报：多算 30 行新增，就得出「30 行去向不明」");
            assertEquals(30L, unbounded.unexplainedCount(),
                    "差额恰好等于抽取期间的增量——这个巧合会让人以为是逻辑缺陷");
        }
    }

    @Nested
    @DisplayName("对账等式")
    class ReconciliationArithmetic {

        /**
         * 用实测数字复演一遍：这是本组最重要的用例。
         * <p>
         * 若有人把「已作废」也标成隔离，或把「不存在」标成过滤，
         * 总数仍然平衡（因为隔离与过滤之和不变），但**分配错了**——
         * 而这个错误在等式上看不出来。所以这里同时断言两个分量。
         * <p>
         * <b>口径（三次写错才定下来）：</b>
         * <pre>
         *   sourceValid = 源总行数（未经任何过滤）
         *   filtered    = sourceFilter 过滤掉的 + JOIN 丢掉且属主动规则的
         *   quarantined = JOIN 丢掉且属源缺陷的
         * </pre>
         * 取「过滤后」会让 patient_info 报「入仓比源多 1」；
         * 取「JOIN 后」会让血气报 -1,715（提示「疑似重复写入」，指向不存在的问题）。
         */
        @Test
        @DisplayName("实测复演：1,536,286 源 = 1,534,571 入仓 + 1,714 过滤 + 1 隔离")
        void replaysRealNumbers() {
            Reconciliation rec = new Reconciliation("etl_stg_abs_record_item", "20261031",
                    1_536_286L,   // 源总行数（不经任何过滤）
                    1_534_571L,   // 入仓：INNER JOIN 后实际插入
                    1_714L,       // 过滤：上级单已作废（主动规则）
                    1L,           // 隔离：上级单不存在（源缺陷）
                    List.of("1714 行：上级血气单已作废", "1 行：上级血气单不存在"));

            assertTrue(rec.balanced(), rec.describeImbalance());
            assertEquals(1_715L, rec.explainedCount());
            assertEquals(0L, rec.unexplainedCount());

            // 两个分量分别核对：只看总数会让「分配错了」这件事溜过去
            assertEquals(1_714L, rec.filteredCount(), "作废单应算过滤");
            assertEquals(1L, rec.quarantinedCount(), "真孤儿应算隔离");
        }

        @Test
        @DisplayName("单表被 del_flag 过滤时，过滤数是相对源总行数的差额")
        void singleTableFilterCountsAgainstTotal() {
            // A 院 patient_info 实测：源总 6,624，其中 del_flag=0 是 6,623，
            // 则 filtered=1、入仓 6,623，等式 6,624 = 6,623 + 1 闭合。
            Reconciliation rec = new Reconciliation("etl_stg_patient_info", "20261031",
                    6_624L, 6_623L, 1L, 0L, List.of());

            assertTrue(rec.balanced(),
                    "6,624 = 6,623 + 1 才闭合。若把左边取成 6,623（过滤后），"
                            + "就会报「入仓比源有效数多 1 行」——那 1 行其实是被过滤掉的");
        }

        @Test
        @DisplayName("若把 1,715 全算成隔离，等式仍平衡但性质已错——用分量断言挡住")
        void allQuarantinedWouldStillBalance() {
            Reconciliation wrong = new Reconciliation("t", "20261031",
                    1_536_286L, 1_534_571L, 0L, 1_715L, List.of());

            assertTrue(wrong.balanced(),
                    "这正是危险之处：全算隔离也平衡，所以平衡本身不能证明口径正确");
            assertEquals(0L, wrong.filteredCount(),
                    "作废单被误记为隔离时，filteredCount 会变成 0——"
                            + "本断言的意义就是让这个错误在测试里显形");
        }

        @Test
        @DisplayName("未归因的差额会让对账不平衡，任务被标失败等人补规则")
        void unattributedDifferenceBreaksBalance() {
            // 归因只覆盖了 1,714，实际丢了 1,715
            Reconciliation rec = new Reconciliation("t", "20261031",
                    1_536_286L, 1_534_571L, 1_714L, 0L,
                    List.of("1714 行：上级单已作废", "1 行：未归因"));

            assertFalse(rec.balanced(),
                    "有未归因的丢失却判通过，那类新缺陷会永久隐身");
            assertEquals(1L, rec.unexplainedCount());
            assertTrue(rec.describeImbalance().contains("去向不明"),
                    rec.describeImbalance());
        }

        @Test
        @DisplayName("入仓数多于源有效数时也算不通过——那是重复写入")
        void overLoadedBreaksBalance() {
            Reconciliation rec = new Reconciliation("t", "20261031",
                    100L, 120L, 0L, 0L, List.of());

            assertFalse(rec.balanced());
            assertTrue(rec.describeImbalance().contains("重复写入"),
                    rec.describeImbalance());
        }
    }
}

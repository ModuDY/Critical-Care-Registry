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
        @DisplayName("没有 JOIN 的表不需要声明不匹配规则——它们的差额就是 del_flag 过滤")
        void singleTableNeedsNoRules() {
            for (StgMapping m : StgMappings.all()) {
                if (!m.hasJoin()) {
                    assertTrue(m.unmatchedRules().isEmpty(),
                            m.stgTable() + " 没有 JOIN，差额来自 sourceFilter，"
                                    + "多声明规则只会重复计数");
                }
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
         * <b>sourceValid 是 1,536,286 而不是 1,534,571：</b>对账等式左边是
         * 「满足过滤条件的源行数」，JOIN 丢掉的行属于右边的过滤/隔离。
         * 我第一版把左边取值成 JOIN 之后，测试立刻报出 -1,715 的负差额——
         * 那个提示语是「疑似重复写入」，会把排查引向完全错误的方向。
         */
        @Test
        @DisplayName("实测复演：1,536,286 源 = 1,534,571 入仓 + 1,714 过滤 + 1 隔离")
        void replaysRealNumbers() {
            Reconciliation rec = new Reconciliation("etl_stg_abs_record_item", "20261031",
                    1_536_286L,   // 源有效数：满足 del_flag=0 的源行数（不含 JOIN 影响）
                    1_534_571L,   // 入仓：INNER JOIN 后实际插入
                    1_714L,       // 明确过滤：上级单已作废
                    1L,           // 明确隔离：上级单不存在
                    List.of("1714 行：上级血气单已作废", "1 行：上级血气单不存在"));

            assertTrue(rec.balanced(), rec.describeImbalance());
            assertEquals(1_715L, rec.explainedCount());
            assertEquals(0L, rec.unexplainedCount());

            // 两个分量分别核对：只看总数会让「分配错了」这件事溜过去
            assertEquals(1_714L, rec.filteredCount(), "作废单应算过滤");
            assertEquals(1L, rec.quarantinedCount(), "真孤儿应算隔离");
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

package com.ccr.web.stats.pack;

import com.ccr.web.ManifestService;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 冻结条件比对的三层降级与参数数值归一（PRD §6.2.1 / §6.2.2）。
 *
 * <p><b>这一项是本特性最容易被「改对测试」而不是「改对实现」的地方</b>，
 * 因为它有两条完全相反的失败方向：
 * <ul>
 *   <li>判宽了（把 {@code [3.0]} 与 {@code [3]} 判成不一致）→ 一切带小数条件的
 *       队列都出不了包，而用户会去重建数据集，全无效；</li>
 *   <li>判松了（把 {@code 3} 与 {@code "3"} 判成一致）→ 两个语义不同的条件被当作同一组，
 *       包声称的条件与真正筛出这批人的条件不同。</li>
 * </ul>
 * 故每条用例都同时钉住「结论」与「原因文案」：红了要能立刻看出是哪种错。
 */
class PackWhereCheckTest {

    // ================================================================
    @Nested
    @DisplayName("参数按数值归一（PRD §6.2.2）")
    class ParamNormalization {

        /** 两侧 WHERE 相同，只让参数不同 —— 这样 FAIL 一定来自参数比对而不是文本比对 */
        private static final String SAME_WHERE = "s.del_flag='0' AND (s.age >= ?)";

        @Test
        @DisplayName("3.0 vs 3 → PASS（同一个数，标度不同）")
        void scaleDifferenceIsSameNumber() {
            // 实测 DS-20261107-001 落库的 cohort_params 是 [3.0] 不是 [3]：
            // CohortFilter 里 ageMin 是 Integer、losDaysMin 是 Double，
            // 而 metricRange() 统一 doubleValue() 返回 Double。今天两侧一致，
            // 靠的是「两侧都过 CohortFilterParser」这个约定，不是代码强制
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled(SAME_WHERE, List.<Object>of(3.0)),
                    SAME_WHERE, "[3]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, wc.verdict(),
                            "3.0 与 3 是同一个数，判不一致会让所有带小数条件的队列都出不了包"),
                    () -> assertTrue(wc.differences().isEmpty(), "PASS 不应带差异：" + wc.differences()));
        }

        @Test
        @DisplayName("3.0 vs 3.00 → PASS（证明用的是 compareTo 而不是 equals）")
        void scaleEqualityProvesCompareTo() {
            // 【这条用例的全部意义就是区分两个方法】
            // new BigDecimal("3.0").equals(new BigDecimal("3.00")) 是 false（scale 不同），
            // 而 .compareTo(...) == 0 是 true。用错了方法，这条会红而前一条仍绿 ——
            // 于是「只跑过一次 3.0 vs 3 就以为对了」的人不会被这条放过
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled(SAME_WHERE, List.<Object>of(3.0)),
                    SAME_WHERE, "[3.00]");
            assertEquals(ConsistencyItem.Verdict.PASS, wc.verdict(),
                    "3.0 与 3.00 数值相等：必须用 BigDecimal.compareTo，不能用 equals");
        }

        @Test
        @DisplayName("3.00001 vs 3 → FAIL（真的不是同一个数）")
        void realDifferenceFails() {
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled(SAME_WHERE, List.<Object>of(3.00001)),
                    SAME_WHERE, "[3]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict()),
                    () -> assertTrue(wc.blocks(), "条件不一致必须阻断出包"),
                    () -> assertTrue(wc.differences().stream().anyMatch(s -> s.contains("数值不同")),
                            "原因要写「数值不同」而不是笼统的「不一致」：" + wc.differences()));
        }

        @Test
        @DisplayName("3 vs \"3\" → FAIL，且原因写明「一侧为数值、一侧为字符串」")
        void numberVersusNumericStringFails() {
            // 【不得试图 parse 后比较】keyword 的值可能是 "3" 这种数字形态字符串，
            // 强行 parse 会让 "3" 与 3 判等 —— 但前者是要模糊匹配的文本
            // （会匹配所有含 3 的 ID），后者是数值条件
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled(SAME_WHERE, List.<Object>of(3)),
                    SAME_WHERE, "[\"3\"]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict()),
                    () -> assertTrue(
                            wc.differences().stream().anyMatch(s -> s.contains("语义不同")),
                            "原因必须点出语义不同，否则用户会去检查自己填了什么：" + wc.differences()));
        }

        @Test
        @DisplayName("null vs \"null\" → FAIL（IS NULL 与 = 'null' 选出的是不同的人）")
        void literalNullDiffersFromMissing() {
            // 这两档无法经 Compiled 构造（List.copyOf 拒绝 null 元素），
            // 故直接测 compareParams —— 它才是 Hold 住这条语义的那一层
            List<String> diff = WhereCheck.compareParams("[null]", "[\"null\"]");
            assertAll(
                    () -> assertFalse(diff.isEmpty(), "null 与 \"null\" 必须判不等"),
                    () -> assertTrue(diff.get(0).contains("null"),
                            "差异描述要点出 null：" + diff));
        }

        @Test
        @DisplayName("[null] vs [null] → 相等（两侧都真的没有值）")
        void bothMissingIsEqual() {
            assertTrue(WhereCheck.compareParams("[null]", "[null]").isEmpty());
        }

        @Test
        @DisplayName("paramsJson 逗号不转义 —— 必须走 JSON 解析器，不能按逗号切分")
        void commaInsideStringIsNotSeparator() {
            // keyword="a,b" 序列化成 ["a,b"]。按 , 切分会得到两项，
            // 于是「本次 2 个参数 vs manifest 2 个参数」这种假一致会出现
            String withComma = ManifestService.paramsJson(List.<Object>of("a,b"));
            assertEquals("[\"a,b\"]", withComma);
            assertTrue(WhereCheck.compareParams(withComma, withComma).isEmpty(),
                    "同一串必须判相等");
            assertFalse(WhereCheck.compareParams(withComma, "[a, b]").isEmpty(),
                    "一侧不是合法 JSON 时必须判不等，不能把「读不懂」当成「一致」");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("三层降级：截断、前缀、UNKNOWN 归证据类")
    class TruncationFallback {

        @Test
        @DisplayName("manifest 以 ... 结尾且前缀相同 → UNKNOWN（不是 FAIL）")
        void truncatedPrefixMatchIsUnknown() {
            // 【这一条决定功能是否可用】按分母类处理就变成「恒 UNKNOWN → 恒 FAIL」，
            // 症状与「逐字比对恒 FAIL」一模一样，用户同样出不了包
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("s.del_flag='0' AND k LIKE ?", List.<Object>of("%a%")),
                    "s.del_flag='0' AND k LIKE ?...", "[\"%a%\"]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.UNKNOWN, wc.verdict()),
                    () -> assertTrue(wc.whereTruncated(), "必须记录「这一侧被截断」"),
                    () -> assertFalse(wc.blocks(), "被截断的比对不得阻断出包"),
                    () -> assertTrue(wc.compareNote().contains("截断"), wc.compareNote()));
        }

        @Test
        @DisplayName("manifest 以 ... 结尾但前缀不同 → FAIL（可证明的不一致）")
        void truncatedPrefixMismatchFails() {
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("s.del_flag='0' AND k LIKE ?", List.<Object>of("%a%")),
                    "s.del_flag='0' AND age >= ?...", "[]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict(),
                            "前缀不同是可证明的不一致，证据比「另一侧判不了」更强"),
                    () -> assertTrue(wc.blocks()));
        }

        @Test
        @DisplayName("本次 WHERE 比 manifest 已存的前缀还短 → FAIL")
        void shorterThanStoredPrefixFails() {
            // manifest 被截断说明原文更长，故它不可能是本次这条短 WHERE 的原文
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("s.del_flag='0'", List.of()),
                    "s.del_flag='0' AND age >= ? AND gender IN ('1')...", "[]");
            assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict());
        }

        @Test
        @DisplayName("长度恰为 8000 但不以 ... 结尾 → 不判截断（PRD 的旧判据已失效）")
        void lengthAloneDoesNotMeanTruncated() {
            // 【这是与 PRD §6.2.1 ② 的明确差异】PRD 写的是「长度恰为 900 且末三字符 ...」，
            // 因为那时上限就是 900。上限改 8000 之后「长度恰为 900」不再是截断的必要条件，
            // 按旧判据会把新截断的行漏掉（它是 8000 长）。故判据改为「以 ... 结尾」
            String longWhere = "s.del_flag='0' AND (" + "x".repeat(7979) + ")";
            assertEquals(8000, longWhere.length(), "构造失败：这条用例要的正是恰 8000 字符");
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled(longWhere, List.of()), longWhere, "[]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, wc.verdict(),
                            "整 8000 字符且逐字相同 → PASS，不得因长度而误判截断"),
                    () -> assertFalse(wc.whereTruncated()));
        }

        @Test
        @DisplayName("三种落点列都不会天然以 ... 结尾，故「以 ... 结尾」是可靠标记")
        void naturalValuesDoNotEndWithDots() {
            // WHERE 以列名 / 括号 / 数字结尾；参数数组以 ] 结尾。
            // 若某天有一列以 ... 结尾（如 keyword 恰好是 "..."），本判据会把
            // 「原样 ...」误当截断。那时应当改 clip 的标记字符，而不是放宽判据
            assertAll(
                    () -> assertFalse("s.del_flag='0' AND (s.age >= ?)".endsWith("...")),
                    () -> assertFalse("[]".endsWith("...")),
                    () -> assertFalse("[\"%a%b%\"]".endsWith("...")));
        }

        @Test
        @DisplayName("manifest 该列为 NULL → UNKNOWN，不判 PASS")
        void nullManifestIsUnknown() {
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("s.del_flag='0' AND k LIKE ?", List.<Object>of("%a%")),
                    null, null);
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.UNKNOWN, wc.verdict(),
                            "没有记录不等于一致"),
                    () -> assertFalse(wc.blocks()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("空条件的判据必须来自包侧")
    class EmptyCondition {

        @Test
        @DisplayName("空条件 + manifest 记「(无附加条件)」→ PASS")
        void emptyMatchesEmpty() {
            WhereCheck wc = WhereCheck.compare(CohortFilter.empty(),
                    new CohortFilterSql.Compiled("", List.of()),
                    WhereCheck.NO_CONDITION, WhereCheck.EMPTY_PARAMS);
            assertEquals(ConsistencyItem.Verdict.PASS, wc.verdict());
        }

        @Test
        @DisplayName("空条件 + manifest 记了真条件 → FAIL（两个不同的人群）")
        void emptyAgainstRealConditionFails() {
            WhereCheck wc = WhereCheck.compare(CohortFilter.empty(),
                    new CohortFilterSql.Compiled("", List.of()),
                    "s.del_flag='0' AND (s.age >= ?)", "[30]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict()),
                    () -> assertTrue(wc.blocks()));
        }

        @Test
        @DisplayName("有条件但编译不出谓词 → FAIL，文案指向编译异常而非「条件写错了」")
        void emptyCompiledWithNonEmptyFilterFails() {
            // PRD §7.1 第 13 条：这不是筛选写得太宽，是编译环节异常。
            // 文案若指向条件，用户会反复重设条件而永远修不好
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("", List.of()),
                    "s.del_flag='0' AND (s.age >= ?)", "[30]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict()),
                    () -> assertTrue(wc.compareNote().contains("编译"), wc.compareNote()));
        }

        @Test
        @DisplayName("有条件而数据集是按空条件物化 → FAIL，文案说明「不是同一批人」")
        void conditionedAgainstEmptyManifestFails() {
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("s.del_flag='0' AND k LIKE ?", List.<Object>of("%a%")),
                    WhereCheck.NO_CONDITION, WhereCheck.EMPTY_PARAMS);
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict()),
                    () -> assertTrue(wc.compareNote().contains("不是同一批人"), wc.compareNote()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("空白不参与比对，但语义必须逐字")
    class WhitespaceOnly {

        @Test
        @DisplayName("换行与缩进不同 → 仍判 PASS")
        void formattingDiffIsNotMismatch() {
            String pretty = "s.del_flag = '0'\n  AND (s.age >= ?)";
            String compact = "s.del_flag='0' AND (s.age>=?)";
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled(compact, List.<Object>of(30)),
                    pretty, "[30]");
            assertEquals(ConsistencyItem.Verdict.PASS, wc.verdict(),
                    "同一份条件在不同版本的拼装代码里只差缩进，那不是语义差异");
        }

        @Test
        @DisplayName("列名差一个字符 → FAIL，并给出第一处差异的上下文")
        void realColumnDiffFails() {
            WhereCheck wc = WhereCheck.compare(filter("a"),
                    new CohortFilterSql.Compiled("s.del_flag='0' AND (s.age >= ?)", List.<Object>of(30)),
                    "s.del_flag='0' AND (s.ages >= ?)", "[30]");
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, wc.verdict()),
                    () -> assertTrue(wc.differences().get(0).contains("字符"),
                            "要让用户看到「差在第几个字符」，而不只是「不一致」：" + wc.differences()));
        }
    }

    // ---------------------------------------------------------------- 工具

    /** 非空条件（只带 keyword），用来区分「空条件」与「有条件」两条分支 */
    private static CohortFilter filter(String keyword) {
        return new CohortFilter(keyword, null, null, java.util.Set.of(),
                null, null, null, null, null, null, null, null, null, null, false,
                CohortFilter.DEFAULT_SORT, true, null, null, null, null, null, null, null,
                // analysisUnit / indexCase：null 归一成 STAY + NONE
                null, null);
    }

    /** 造一个含 null 元素的参数列表（{@code List.of} 与 {@code List.copyOf} 都不接受 null） */
    static List<Object> withNull() {
        List<Object> l = new ArrayList<>();
        l.add(null);
        return l;
    }
}

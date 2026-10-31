package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实查询服务的判据测试。
 *
 * <p>本类测的不是 SQL 能否执行（那是真机端到端的事），而是
 * <b>「什么算通过」这个判据本身是否与真实数据一致</b>。
 * 本轮在这里踩了两个坑：判据写错，结果看起来像严重数据问题。
 */
class ResearchQueryServiceTest {

    @Nested
    @DisplayName("评分解析判据")
    class ParseStatusJudgement {

        @Test
        @DisplayName("成功有四种取值，且都不含 'ok'")
        void fourSuccessStatuses() {
            // 实测：coded 228,719 / numeric 271,138 / text 68,287 / coded_partial 47。
            // 按 parse_status='ok' 判会得到「0 / 570,540 通过」——
            // 看起来像全表数据不可用，实际只是判据写错。
            assertEquals(4, ResearchQueryService.PARSE_OK.size());
            assertFalse(ResearchQueryService.PARSE_OK.contains("ok"),
                    "真实数据里没有 'ok'，用它会得到全表不通过");
            assertTrue(ResearchQueryService.PARSE_OK.contains("coded"));
            assertTrue(ResearchQueryService.PARSE_OK.contains("numeric"));
            assertTrue(ResearchQueryService.PARSE_OK.contains("text"));
        }

        @Test
        @DisplayName("失败只有 empty 与 out_of_range")
        void twoFailures() {
            assertEquals(2, ResearchQueryService.PARSE_FAIL.size());
            assertTrue(ResearchQueryService.PARSE_FAIL.contains("empty"));
            assertTrue(ResearchQueryService.PARSE_FAIL.contains("out_of_range"));
        }

        @Test
        @DisplayName("成功集与失败集不相交，且并集覆盖全部六种形态")
        void setsDisjointAndComplete() {
            // 漏一种形态的后果：那一整批数据既不进通过也不进不通过，
            // 「通过 + 不通过」对不上总行数，而表里看不出少了什么。
            for (String s : ResearchQueryService.PARSE_OK) {
                assertFalse(ResearchQueryService.PARSE_FAIL.contains(s),
                        "同一取值不能既算成功又算失败: " + s);
            }
            assertEquals(6, ResearchQueryService.PARSE_OK.size()
                    + ResearchQueryService.PARSE_FAIL.size());
        }
    }

    @Nested
    @DisplayName("SOFA 完整性阈值")
    class SofaThreshold {

        @Test
        @DisplayName("只有零缺项才算完整——缺 1 项也已不是完整评分")
        void onlyZeroMissingIsComplete() {
            // 曾写成「缺项 ≤1 视为可用」。实测缺项分布为 4/5/6 项，
            // 「≤1」永远得 0，那个阈值在当前数据下毫无意义，
            // 且会让人误以为「差一点就够」而不是「四项数据根本没装载」。
            assertEquals(0, ResearchQueryService.SOFA_COMPLETE_MISSING);
        }
    }

    @Nested
    @DisplayName("趋势窗口")
    class TrendWindow {

        @Test
        @DisplayName("取近 24 个月而非全部 66 个月")
        void recent24Months() {
            assertEquals(24, ResearchQueryService.TREND_MONTHS,
                    "源库跨度 66 个月，全画出来会把最近的变化压成平线");
            assertTrue(ResearchQueryService.TREND_MONTHS < 66);
        }
    }

}

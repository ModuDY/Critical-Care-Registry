package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CnsItemExtractor} 的用例。
 *
 * <p>重点不在"算出个分"，而在两条会改变临床结论的口径：
 * <b>取窗口最差而非最后</b>、<b>越界值不得参与最差比较</b>。
 * 两条都属于"错了也照样能跑、只是结果稳定偏一点"的类型。
 */
class CnsItemExtractorTest {

    private static final Instant T0 = Instant.parse("2025-01-01T00:00:00Z");

    /** 简便构造：第 n 小时 */
    private static CnsItemExtractor.TimedRaw at(int hour, String raw) {
        return new CnsItemExtractor.TimedRaw(T0.plusSeconds(hour * 3600L), raw);
    }

    private static CnsItemExtractor.Result run(String... raws) {
        List<CnsItemExtractor.TimedRaw> list = new ArrayList<>();
        for (int i = 0; i < raws.length; i++) {
            list.add(at(i, raws[i]));
        }
        return CnsItemExtractor.worstInWindow(list);
    }

    @Nested
    @DisplayName("最差窗口取值")
    class WorstSelection {

        @Test
        @DisplayName("取最差而非最后一次——回升的患者仍算重")
        void takesWorstNotLast() {
            // 凌晨 GCS 8（E4V1M3 = 4+1+3，实测 2,604 条），傍晚回升到 15。
            // 若取最后一次会记成 0 分；按 SOFA 定义应记 3 分（8 分落在 <=9 档）。
            CnsItemExtractor.Result r = run("E4V1M3", "E4V5M6");
            assertEquals(3, r.score(), "GCS 8 应给 3 分，不能因最后回升而无视当日深昏迷");
            assertEquals(8, r.gcsTotal(), "应选中最差那条");
            assertTrue(r.at().isBefore(T0.plusSeconds(1 * 3600L)),
                    "应选中第 0 小时那条，实际: " + r.at());
        }

        @Test
        @DisplayName("同为最差时取较早一条——代表障碍起点")
        void tieTakesEarliest() {
            // 两条都是 GCS 8：E4VTM3(4+1+3) 与 E4V1M3(4+1+3)，分别在第 1 与第 5 小时
            CnsItemExtractor.Result r = run("E4V1M3", "E4V5M6", "E4VTM3");
            assertEquals(8, r.gcsTotal());
            assertTrue(r.at().isBefore(T0.plusSeconds(5 * 3600L)),
                    "两个并列最差时应取更早的一条，实际: " + r.at());
        }

        @Test
        @DisplayName("单条记录直接采用")
        void singlePoint() {
            CnsItemExtractor.Result r = run("E4VTM3");
            assertEquals(8, r.gcsTotal());
            assertEquals(3, r.score());
            assertEquals(1, r.usablePoints());
        }
    }

    @Nested
    @DisplayName("越界值剔除")
    class OutOfRange {

        @Test
        @DisplayName("16 分必须剔除，否则会稳定胜出被打成 4 分")
        void outOfRangeDoesNotWin() {
            // 这是本类最重要的一条。实测源库 3 条 GCS=16（4+6+6，语言项被录成 6）。
            // 16 比任何合法值都"更差"，若参与比较会稳定钉成最差，
            // 再经 cns(16) 打成 4 分——一个录入错误变成"最重"的神经评分。
            CnsItemExtractor.Result r = run("16", "E4V5M6");
            assertEquals(15, r.gcsTotal(), "越界的 16 应被剔除，只剩 15 可用");
            assertEquals(0, r.score(), "GCS 15 应给 0 分");
            assertEquals(1, r.excludedOutOfRange(), "剔除数必须记下来进 DQ");
            assertTrue(r.hasExclusions());
        }

        @Test
        @DisplayName("全部越界时返回空结果，不硬凑一个分")
        void allOutOfRangeYieldsEmpty() {
            CnsItemExtractor.Result r = run("16", "16");
            assertNull(r.score(), "无合法记录时不该硬算");
            assertNull(r.gcsTotal());
            assertEquals(0, r.usablePoints());
            assertEquals(2, r.excludedOutOfRange());
        }

        @Test
        @DisplayName("越界值不得进入 GcsPoint 构造——在源头就拦住")
        void gcsPointRejectsOutOfRange() {
            assertThrows(IllegalArgumentException.class,
                    () -> new CnsItemExtractor.GcsPoint(T0, 16, false, false),
                    "16 不能构造出来，否则下游仍可能绕过剔除逻辑");
            assertThrows(IllegalArgumentException.class,
                    () -> new CnsItemExtractor.GcsPoint(T0, 2, false, false));
        }
    }

    @Nested
    @DisplayName("缺项剔除")
    class PartialRecords {

        @Test
        @DisplayName("缺项的 E4V5 算不出总分，不能当 9 分参与比较")
        void partialNotCountedAsNine() {
            // E4V5 缺运动项。若把缺项当 0，总分会是 9 分，
            // 看起来"神志尚可"，实际是漏填——必须剔除而非折算。
            CnsItemExtractor.Result r = run("E4V5", "E4V5M6");
            assertEquals(15, r.gcsTotal());
            assertEquals(0, r.score());
            assertEquals(1, r.excludedNoTotal());
        }

        @Test
        @DisplayName("语法坏掉的 EundefinedMundefined 也归入剔除")
        void malformedExcluded() {
            CnsItemExtractor.Result r = run("EundefinedMundefined", "E4VTM3");
            assertEquals(8, r.gcsTotal());
            assertEquals(1, r.excludedNoTotal());
        }

        @Test
        @DisplayName("全部是缺项时返回空结果")
        void allPartialYieldsEmpty() {
            CnsItemExtractor.Result r = run("E4V5", "VTM3", "M1");
            assertNull(r.score());
            assertEquals(3, r.excludedNoTotal());
        }

        @Test
        @DisplayName("空列表返回空结果，不抛异常")
        void emptyList() {
            CnsItemExtractor.Result r = CnsItemExtractor.worstInWindow(List.of());
            assertNull(r.score());
            assertFalse(r.present());
            assertFalse(r.hasExclusions());
        }
    }

    @Nested
    @DisplayName("插管与镇静标记传递")
    class MarkPropagation {

        @Test
        @DisplayName("被选中记录的 T/D 标记要传出来，供研究侧分层")
        void carriesMarks() {
            // 插管患者与镇静患者的 GCS 可比性不同，研究导出时需单独分组。
            // 只传总分不传标记，下游无从区分。
            CnsItemExtractor.Result r = run("E4VTM3");
            assertTrue(r.intubated());
            assertFalse(r.sedated());

            CnsItemExtractor.Result sed = run("E4VDM6");
            assertTrue(sed.sedated());
            assertFalse(sed.intubated());
        }
    }

    @Nested
    @DisplayName("与 SofaCalculator.cns 的分档衔接")
    class ScoringBoundary {

        @Test
        @DisplayName("分档边界在装配层不被改变——8 分给 3，9 分也给 3，10 分给 2")
        void boundariesPreserved() {
            // cns 的边界由 SofaCalculator 负责，本类只做取数与透传。
            // 这里验证衔接处没有引入额外偏移。
            assertEquals(4, run("E1VTM1").score(), "GCS 3 → 4 分");
            assertEquals(3, run("E4VTM3").score(), "GCS 8 → 3 分");
            assertEquals(3, run("E4VTM4").score(), "GCS 9 → 3 分");
            assertEquals(2, run("E4V2M4").score(), "GCS 10 → 2 分");
            assertEquals(1, run("E3V5M6").score(), "GCS 14 → 1 分");
            assertEquals(0, run("E4V5M6").score(), "GCS 15 → 0 分");
        }
    }
}

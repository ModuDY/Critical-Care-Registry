package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 尿量窗口评估的口径守护。
 *
 * <p><b>这组用例存在的唯一理由：原实现有一个「看不出来」的临床缺陷。</b>
 * 它把 {@code URINE_STEP_HOURS=6} 同时当步长和窗口长度，每个窗口恒 ≤6h，
 * 于是 2 期（h≥12）与 3 期（h≥24）在数学上不可达，尿量这一路只能输出 0 或 1 期。
 *
 * <p>为什么当初没被发现——B 院实跑的分期分布是
 * 0 期 2,468 / 1 期 102 / 2 期 21 / 3 期 174，看起来各档齐全。
 * 但那 21 与 174 全部来自<b>肌酐</b>标准，尿量的输出混迹其中。
 * 这类「一路静默失效、另一路兜住」的缺陷只能靠单测该路本身来暴露。
 *
 * <p><b>另一个同样隐蔽的陷阱是「累计量当瞬时值」：</b>
 * 护理记录的尿量是「自上次记录以来的累计量」。若按瞬时值处理，
 * 6 小时记一次 180ml 的病例会在 24h 窗口里被稀释成 1/4 速率，
 * 0.5 ml/kg/h 的正常尿量算成 0.125 → 假性 3 期。
 * 下面的 {@link IntervalSemantics} 一组专门钉住这一点。
 */
class UrineStageEvaluatorTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final double W = 60.0;

    /**
     * 等速率的尿量记录：每 {@code stepHours} 小时记一条，
     * 该条表示这段时间内的累计尿量（与真实护理记录语义一致）。
     */
    private static List<UrineStageEvaluator.Point> steady(double mlPerKgPerHour,
                                                          int totalHours, int stepHours) {
        List<UrineStageEvaluator.Point> out = new ArrayList<>();
        double mlPerStep = mlPerKgPerHour * W * stepHours;
        for (int h = stepHours; h <= totalHours; h += stepHours) {
            out.add(new UrineStageEvaluator.Point(T0.plus(Duration.ofHours(h)), mlPerStep));
        }
        return out;
    }

    @Nested
    @DisplayName("三档时长必须都可达")
    class Reachability {

        @Test
        @DisplayName("归零回归：持续 30h 少尿必须能判出 3 期——旧实现永远只能到 1 期")
        void reachesStage3() {
            var r = UrineStageEvaluator.worst(steady(0.2, 30, 1), W, T0,
                    T0.plus(Duration.ofHours(30)));
            assertEquals(3, r.stage(),
                    "旧实现窗口恒 6h，2 期(≥12h)与 3 期(≥24h)数学上不可达；"
                            + "这会让所有少尿型 AKI 被系统性低估");
            assertTrue(r.hours() >= 24, "取得 3 期时覆盖时长应 ≥24h，实际: " + r.hours());
        }

        @Test
        @DisplayName("持续 15h 中等少尿判 2 期")
        void reachesStage2() {
            var r = UrineStageEvaluator.worst(steady(0.4, 15, 1), W, T0,
                    T0.plus(Duration.ofHours(15)));
            assertEquals(2, r.stage());
            assertTrue(r.hours() >= 12 && r.hours() < 24, "覆盖时长: " + r.hours());
        }

        @Test
        @DisplayName("只持续 7h 的少尿只能判 1 期——不能把短窗口外推成 2 期")
        void stage1OnlyForShortSpan() {
            var r = UrineStageEvaluator.worst(steady(0.4, 7, 1), W, T0,
                    T0.plus(Duration.ofHours(7)));
            assertEquals(1, r.stage());
        }

        @Test
        @DisplayName("无尿 12h 即 3 期——不能因为速率门槛要 24h 就把极重病人判轻")
        void anuriaReachesStage3() {
            // 12 小时全部记为 0ml
            var r = UrineStageEvaluator.worst(steady(0.0, 12, 1), W, T0,
                    T0.plus(Duration.ofHours(12)));
            assertEquals(3, r.stage(),
                    "KDIGO 的无尿标准是 ≥12h 直接 3 期；只走速率门槛要 24h，会漏掉这一档");
        }
    }

    @Nested
    @DisplayName("区间累计量语义")
    class IntervalSemantics {

        @Test
        @DisplayName("6 小时一记的正常尿量不能因「分母用 24h」被稀释成 3 期")
        void longIntervalNotDiluted() {
            // 每 6h 记 180ml（0.5 ml/kg/h，正常），持续 24h
            var r = UrineStageEvaluator.worst(steady(0.5, 24, 6), W, T0,
                    T0.plus(Duration.ofHours(24)));
            assertEquals(0, r.stage(),
                    "累计量语义下 180ml 属于那 6 小时，速率就是 0.5。"
                            + "若当成瞬时值按 24h 做分母，会算成 0.125 → 假性 3 期，"
                            + "而假性 3 期会直接触发 RRT 评估，方向始终是「病情更重」");
        }

        @Test
        @DisplayName("超过 6h 才记录一次的条目不参与评估——无法区分累计与漏记")
        void overlongIntervalDropped() {
            // 12h 才记一次，虽然总量看着正常
            var pts = List.of(
                    new UrineStageEvaluator.Point(T0.plus(Duration.ofHours(12)), 12 * 0.8 * W));
            var r = UrineStageEvaluator.worst(pts, W, T0, T0.plus(Duration.ofHours(24)));
            assertNull(r.stage(),
                    "12h 一条记录既可能是「累计 12h 的量」，也可能是「只记了某一小时」。"
                            + "数据本身无法区分，此时宁可不判——缺失只让分期空着，"
                            + "误判会把健康人标成重度 AKI");
        }

        @Test
        @DisplayName("速率按区间折算，与记录频率无关")
        void rateIndependentOfFrequency() {
            // 同样是 0.4 ml/kg/h，1 小时记一次 vs 3 小时记一次，结论应一致
            var hourly = UrineStageEvaluator.worst(steady(0.4, 12, 1), W, T0,
                    T0.plus(Duration.ofHours(12)));
            var everyThree = UrineStageEvaluator.worst(steady(0.4, 12, 3), W, T0,
                    T0.plus(Duration.ofHours(12)));
            assertEquals(hourly.stage(), everyThree.stage(),
                    "记录频率不该改变分期结论，实际: 每小时=" + hourly.stage()
                            + " 每三小时=" + everyThree.stage());
        }

        @Test
        @DisplayName("体重翻倍则速率减半，分期随之上调")
        void weightHalvesRate() {
            var pts = steady(0.5, 24, 1);
            assertEquals(0, UrineStageEvaluator.worst(pts, W, T0,
                    T0.plus(Duration.ofHours(24))).stage());
            var heavy = UrineStageEvaluator.worst(pts, 120.0, T0,
                    T0.plus(Duration.ofHours(24)));
            assertEquals(3, heavy.stage(),
                    "同样 1800ml/24h，120kg 患者速率 0.25，达 3 期");
        }
    }

    @Nested
    @DisplayName("无数据不等于正常")
    class NoData {

        @Test
        @DisplayName("完全没有尿量记录返回 null，不能判 0 期")
        void emptyReturnsNull() {
            var r = UrineStageEvaluator.worst(List.of(), W, T0, T0.plus(Duration.ofHours(48)));
            assertNull(r.stage(),
                    "把「没记录」判成 0 期（正常）会让缺数据悄悄变成尿量正常，"
                            + "且该 0 期会参与 combine，结论偏向病情更轻");
            assertNull(r.rate());
        }

        @Test
        @DisplayName("记录全部落在窗口外返回 null")
        void pointsOutsideWindow() {
            List<UrineStageEvaluator.Point> pts = List.of(
                    new UrineStageEvaluator.Point(T0.plus(Duration.ofHours(30)), 100));
            var r = UrineStageEvaluator.worst(pts, W, T0, T0.plus(Duration.ofHours(10)));
            assertNull(r.stage());
        }

        @Test
        @DisplayName("首条记录的区间从入科算起，累计满 6h 后即可判定")
        void firstPointUsesAdmissionAsStart() {
            // 入科后每小时记 30ml（0.5 ml/kg/h），连续 7 小时。
            // 若首条没有归属区间（不从入科起算），会丢掉 1 小时的量并错位后续区间。
            var r = UrineStageEvaluator.worst(steady(0.5, 7, 1), W, T0,
                    T0.plus(Duration.ofHours(7)));
            assertEquals(0, r.stage(), "0.5 是正常下限（<0.5 才构成少尿）");
            assertNotNull(r.hours(), "应能给出取得该分期时的覆盖时长");
            assertTrue(r.hours() >= 6, "覆盖时长应至少达到最短窗口，实际: " + r.hours());
        }
    }

    @Nested
    @DisplayName("参数校验")
    class Guards {

        @Test
        @DisplayName("体重 ≤0 直接抛错，不静默算成无穷大速率")
        void rejectsNonPositiveWeight() {
            assertThrows(IllegalArgumentException.class,
                    () -> UrineStageEvaluator.worst(steady(0.2, 24, 1), 0.0, T0,
                            T0.plus(Duration.ofHours(24))));
            assertThrows(IllegalArgumentException.class,
                    () -> UrineStageEvaluator.worst(steady(0.2, 24, 1), -60.0, T0,
                            T0.plus(Duration.ofHours(24))));
        }

        @Test
        @DisplayName("空窗口或倒置窗口抛错")
        void rejectsBadWindow() {
            assertThrows(IllegalArgumentException.class,
                    () -> UrineStageEvaluator.worst(steady(0.2, 24, 1), W, T0, T0));
            assertThrows(IllegalArgumentException.class,
                    () -> UrineStageEvaluator.worst(steady(0.2, 24, 1), W,
                            T0.plus(Duration.ofHours(1)), T0));
        }

        @Test
        @DisplayName("常量与 KdigoStage 的门槛对齐")
        void constantsMatchThresholds() {
            assertArrayEquals(new int[]{6, 12, 24}, UrineStageEvaluator.WINDOW_HOURS,
                    "6/12/24 不是随意取值，而是三期时长门槛的最小可证明长度");
            assertEquals(12, UrineStageEvaluator.ANURIA_HOURS,
                    "KDIGO 无尿标准是 ≥12h");
            assertTrue(UrineStageEvaluator.STEP_HOURS < 6,
                    "步长必须显著小于最短窗口，否则会跳过短暂的少尿段");
            assertEquals(6, UrineStageEvaluator.MAX_INTERVAL_HOURS);
        }
    }
}

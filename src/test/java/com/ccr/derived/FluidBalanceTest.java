package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 液体平衡（任务 T4.4，课题 2）。
 * <p>
 * 这里守三件事：<b>单位</b>（mL 与 L 差 1,000 倍）、<b>符号</b>（负平衡同样是事件）、
 * <b>缺失</b>（返回 null 而不是 0）。三者的共同点是：算错了结果看起来仍然"像个数字"，
 * 不会抛异常，只会让论文里的结论整体偏移，且事后难以发现。
 */
class FluidBalanceTest {

    private static final double EPS = 1e-9;

    private static FluidBalance.Day day(double intake, double output) {
        return new FluidBalance.Day(intake, output);
    }

    @Nested
    @DisplayName("单日净平衡与累积")
    class NetAndCumulative {

        @Test
        @DisplayName("净平衡 = 入 − 出，正值为液体潴留")
        void net() {
            assertEquals(500.0, day(2500.0, 2000.0).net(), EPS);
            assertEquals(-500.0, day(1500.0, 2000.0).net(), EPS);
            assertEquals(0.0, day(2000.0, 2000.0).net(), EPS);
        }

        @Test
        @DisplayName("累积是逐日净平衡之和，不是入出总量各自相减后的四舍五入")
        void cumulative() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),   // +1000
                    day(2500.0, 3000.0),   //  -500
                    day(2000.0, 2200.0));  //  -200
            assertEquals(300.0, FluidBalance.cumulative(days), EPS);
        }

        @Test
        @DisplayName("空列表返回 null 而非 0")
        void emptyIsNull() {
            assertNull(FluidBalance.cumulative(null));
            assertNull(FluidBalance.cumulative(Collections.emptyList()));
        }
    }

    @Nested
    @DisplayName("液体过负荷百分比：mL→L 的换算")
    class OverloadPercent {

        @Test
        @DisplayName("3000mL / 60kg = 5%，不是 5000")
        void unitConversion() {
            assertEquals(5.0, FluidBalance.overloadPercent(3000.0, 60.0), EPS,
                    "直接 3000/60*100 会得到 5000，把轻度判成重度");
        }

        @Test
        @DisplayName("负平衡算出负百分比，不截断为 0")
        void negative() {
            assertEquals(-5.0, FluidBalance.overloadPercent(-3000.0, 60.0), EPS);
        }

        @Test
        @DisplayName("体重缺失返回 null，不代入 70kg")
        void weightMissing() {
            assertNull(FluidBalance.overloadPercent(3000.0, null),
                    "代入 70kg 会让 45kg 患者的过负荷被低估");
            assertNull(FluidBalance.overloadPercent(null, 60.0));
            assertNull(FluidBalance.overloadPercent(3000.0, 0.0));
            assertNull(FluidBalance.overloadPercent(3000.0, -60.0));
        }
    }

    @Nested
    @DisplayName("最大日平衡取绝对值")
    class MaxDailyMagnitude {

        @Test
        @DisplayName("正平衡更大时取正值")
        void picksPositive() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2500.0),   //  +500
                    day(4000.0, 1500.0));  // +2500
            assertEquals(2500.0, FluidBalance.maxDailyMagnitude(days), EPS);
        }

        @Test
        @DisplayName("负平衡绝对值更大时取负值——-3000 是重要事件，不能漏")
        void picksNegativeByMagnitude() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2500.0),   //  +500
                    day(800.0, 3800.0));   // -3000
            assertEquals(-3000.0, FluidBalance.maxDailyMagnitude(days), EPS,
                    "只取数值最大会返回 +500，漏掉过度脱水");
        }

        @Test
        @DisplayName("绝对值相等时保留先出现者，结果稳定")
        void tiesAreStable() {
            List<FluidBalance.Day> days = List.of(
                    day(2500.0, 3000.0),   //  -500
                    day(3000.0, 2500.0));  //  +500
            assertEquals(-500.0, FluidBalance.maxDailyMagnitude(days), EPS);
        }

        @Test
        @DisplayName("空列表返回 null")
        void empty() {
            assertNull(FluidBalance.maxDailyMagnitude(null));
            assertNull(FluidBalance.maxDailyMagnitude(Collections.emptyList()));
        }
    }

    @Nested
    @DisplayName("首次负平衡：看当日净平衡，不看累积")
    class FirstNegativeDay {

        @Test
        @DisplayName("第 2 天日净平衡转负即返回 2")
        void dayIndex() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),   // +1000，累积仍为正
                    day(2000.0, 2500.0),   //  -500
                    day(1500.0, 1500.0));
            assertEquals(2, FluidBalance.firstNegativeDay(days));
        }

        @Test
        @DisplayName("日净平衡为 0 不算负平衡")
        void zeroIsNotNegative() {
            List<FluidBalance.Day> days = List.of(
                    day(2000.0, 2000.0),   // 0
                    day(1500.0, 1500.0));  // 0
            assertNull(FluidBalance.firstNegativeDay(days));
        }

        @Test
        @DisplayName("从未出现负平衡返回 null，不是 0 也不是天数")
        void neverNegative() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),
                    day(2500.0, 2000.0));
            assertNull(FluidBalance.firstNegativeDay(days));
        }

        @Test
        @DisplayName("空列表返回 null")
        void empty() {
            assertNull(FluidBalance.firstNegativeDay(null));
            assertNull(FluidBalance.firstNegativeDay(Collections.emptyList()));
        }
    }

    @Nested
    @DisplayName("轨迹：数据不足的时点必须是 null")
    class Trajectory {

        @Test
        @DisplayName("3 天数据：24/48/72h 与全程都有值")
        void full() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),   // +1000
                    day(2500.0, 3000.0),   //  -500
                    day(2000.0, 2200.0));  //  -200
            FluidBalance.Trajectory t = FluidBalance.trajectory(days);
            assertEquals(1000.0, t.at24h(), EPS);
            assertEquals(500.0, t.at48h(), EPS);
            assertEquals(300.0, t.at72h(), EPS);
            assertEquals(300.0, t.overall(), EPS);
        }

        @Test
        @DisplayName("只有 2 天：72h 必须是 null，不能拿第 2 天的值顶替")
        void shortStay() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),
                    day(2500.0, 3000.0));
            FluidBalance.Trajectory t = FluidBalance.trajectory(days);
            assertEquals(1000.0, t.at24h(), EPS);
            assertEquals(500.0, t.at48h(), EPS);
            assertNull(t.at72h(), "用 48h 值顶替会让不同停留之间不可比");
            assertEquals(500.0, t.overall(), EPS);
        }

        @Test
        @DisplayName("只有 1 天：48h 与 72h 都是 null")
        void oneDay() {
            FluidBalance.Trajectory t = FluidBalance.trajectory(
                    List.of(day(3000.0, 2000.0)));
            assertEquals(1000.0, t.at24h(), EPS);
            assertNull(t.at48h());
            assertNull(t.at72h());
            assertEquals(1000.0, t.overall(), EPS);
        }

        @Test
        @DisplayName("空列表四个时点全 null")
        void empty() {
            FluidBalance.Trajectory t = FluidBalance.trajectory(Collections.emptyList());
            assertNull(t.at24h());
            assertNull(t.at48h());
            assertNull(t.at72h());
            assertNull(t.overall());
        }

        @Test
        @DisplayName("入科当天不完整时必须按累计小时摊分——不能把半天当成一整天")
        void partialFirstDay() {
            // 实测形态：入科当天只有 4 小时（例如 20:00 入科），次日 24 小时
            // 若按「第几个元素」求：at24h = 2000 + 1000 = 3000（那其实是 28 小时）
            var days = List.of(
                    new FluidBalance.Day(3000.0, 1000.0, 4.0),   // 4h，净 +2000
                    new FluidBalance.Day(3000.0, 2000.0, 24.0)); // 24h，净 +1000

            // 真实 24h 累积 = 2000 + 1000×(20/24) ≈ 2833.3
            assertEquals(2000.0 + 1000.0 * 20.0 / 24.0,
                    FluidBalance.cumulativeAtHours(days, 24), 1e-6,
                    "入科当天 4 小时，24h 时点应摊分第 2 天内的 20 小时，"
                            + "而不是把 4 小时窗口也算成整天");

            var t = FluidBalance.trajectory(days);
            assertEquals(2000.0 + 1000.0 * 20.0 / 24.0, t.at24h(), 1e-6);
            // 累计时长只有 28h，48h 与 72h 时点数据不足
            assertNull(t.at48h(), "累计 28 小时不足 48 小时，不得用全程值顶替");
            assertNull(t.at72h());
            assertEquals(3000.0, t.overall(), EPS);
        }

        @Test
        @DisplayName("窗口跨越时点按小时线性摊分")
        void splitsCrossingWindow() {
            // 单个 48h 窗口，净 +4800 → 24h 处应得一半
            var days = List.of(new FluidBalance.Day(6000.0, 1200.0, 48.0));
            assertEquals(2400.0, FluidBalance.cumulativeAtHours(days, 24), 1e-6);
            assertEquals(4800.0, FluidBalance.cumulativeAtHours(days, 48), 1e-6);
            assertNull(FluidBalance.cumulativeAtHours(days, 72), "48h 数据不足以回答 72h");
        }

        @Test
        @DisplayName("覆盖小时数必须为正——否则摊分会出现除零")
        void rejectsZeroCoverage() {
            assertThrows(IllegalArgumentException.class,
                    () -> new FluidBalance.Day(1000.0, 500.0, 0.0));
            assertThrows(IllegalArgumentException.class,
                    () -> new FluidBalance.Day(1000.0, 500.0, -2.0));
        }

        @Test
        @DisplayName("超过 3 天：前三个时点固定在第 1/2/3 天，全程继续累加")
        void longerStay() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),   // +1000
                    day(3000.0, 2000.0),   // +1000
                    day(3000.0, 2000.0),   // +1000
                    day(1000.0, 4000.0));  // -3000
            FluidBalance.Trajectory t = FluidBalance.trajectory(days);
            assertEquals(1000.0, t.at24h(), EPS);
            assertEquals(2000.0, t.at48h(), EPS);
            assertEquals(3000.0, t.at72h(), EPS);
            assertEquals(0.0, t.overall(), EPS);
        }
    }

    @Nested
    @DisplayName("与过负荷指标串联")
    class Combined {

        @Test
        @DisplayName("3 天累积 3000mL、体重 60kg → 5%")
        void cumulativeToPercent() {
            List<FluidBalance.Day> days = List.of(
                    day(3000.0, 2000.0),
                    day(3000.0, 2000.0),
                    day(3000.0, 2000.0));
            Double cum = FluidBalance.cumulative(days);
            assertEquals(5.0, FluidBalance.overloadPercent(cum, 60.0), EPS);
        }
    }
}

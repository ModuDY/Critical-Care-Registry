package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 机械通气参数与肺保护性通气判定（任务 T4.4，课题 3）。
 * <p>
 * 这里守的重点不是阈值本身，而是<b>「缺失」与「0」不能混为一谈</b>。
 * 实测 PEEP 有 1,105 条空串、650 条 null，若空串被解析成 0，
 * 大量已上机患者会被判成「未上机」；平台压缺失时若默认「达标」，
 * 达标率会被系统性抬高，而达标率正是课题 3 的主要结局。
 */
class VentilationParamsTest {

    private static final double EPS = 1e-9;

    @Nested
    @DisplayName("item_value 解析：四种形态混存")
    class Parsing {

        @Test
        @DisplayName("整数与字符串形式浮点都要能读")
        void plainAndDecimal() {
            assertEquals(5.0, VentilationParams.parse("5"), EPS);
            assertEquals(5.0, VentilationParams.parse("5.0"), EPS,
                    "实测 29 条 '5.0'，直接转 int 会抛异常");
            assertEquals(5.5, VentilationParams.parse("5.5"), EPS);
        }

        @Test
        @DisplayName("首尾空白不算非法值")
        void trimsWhitespace() {
            assertEquals(7.0, VentilationParams.parse(" 7 "), EPS);
        }

        @Test
        @DisplayName("空串返回 null 而不是 0——0 会被当成「未上机」")
        void emptyStringIsNull() {
            assertNull(VentilationParams.parse(""), "实测 1,105 条空串");
            assertNull(VentilationParams.parse("   "));
        }

        @Test
        @DisplayName("null 原样返回 null")
        void nullStaysNull() {
            assertNull(VentilationParams.parse(null), "实测 650 条 null");
        }

        @Test
        @DisplayName("非数值文本返回 null，不抛异常")
        void garbageIsNull() {
            assertNull(VentilationParams.parse("abc"));
            assertNull(VentilationParams.parse("5cmH2O"));
        }

        @Test
        @DisplayName("真正的 0 照常读成 0——那是有效观测值")
        void realZeroIsKept() {
            assertEquals(0.0, VentilationParams.parse("0"), EPS,
                    "PEEP 可设为 0，不能和「没记录」合并");
        }
    }

    @Nested
    @DisplayName("单次观测")
    class Snapshot {

        @Test
        @DisplayName("有 PEEP 或有 FiO2 即为通气中；PEEP=0 也算")
        void onVentilator() {
            assertTrue(new VentilationParams.Snapshot(null, 5.0, null, null).onVentilator());
            assertTrue(new VentilationParams.Snapshot(40.0, null, null, null).onVentilator());
            assertTrue(new VentilationParams.Snapshot(null, 0.0, null, null).onVentilator(),
                    "PEEP=0 是设定值，不是「未上机」");
            assertFalse(new VentilationParams.Snapshot(null, null, 500.0, null).onVentilator(),
                    "自主呼吸也有潮气量监测，不能据此判定机械通气");
        }

        @Test
        @DisplayName("FiO2 百分数转小数")
        void fio2Fraction() {
            assertEquals(0.4, new VentilationParams.Snapshot(40.0, null, null, null)
                    .fio2Fraction(), EPS);
            assertNull(new VentilationParams.Snapshot(null, null, null, null).fio2Fraction());
        }

        @Test
        @DisplayName("驱动压近似值缺任一输入返回 null")
        void drivingPressure() {
            assertEquals(10.0, new VentilationParams.Snapshot(null, 15.0, null, 25.0)
                    .drivingPressureApprox(), EPS);
            assertNull(new VentilationParams.Snapshot(null, null, null, 25.0)
                    .drivingPressureApprox());
            assertNull(new VentilationParams.Snapshot(null, 15.0, null, null)
                    .drivingPressureApprox());
        }

        @Test
        @DisplayName("潮气量按体重折算：体重缺失或非正一律 null")
        void tidalVolumePerKg() {
            assertEquals(8.0, new VentilationParams.Snapshot(null, null, 560.0, null)
                    .tidalVolumePerKg(70.0), EPS);
            assertNull(new VentilationParams.Snapshot(null, null, 560.0, null)
                    .tidalVolumePerKg(null), "不代入默认体重");
            assertNull(new VentilationParams.Snapshot(null, null, 560.0, null)
                    .tidalVolumePerKg(0.0));
            assertNull(new VentilationParams.Snapshot(null, null, 560.0, null)
                    .tidalVolumePerKg(-70.0));
            assertNull(new VentilationParams.Snapshot(null, null, null, null)
                    .tidalVolumePerKg(70.0));
        }
    }

    @Nested
    @DisplayName("肺保护性通气：三个阈值各成对测边界")
    class LungProtectiveRules {

        @Test
        @DisplayName("潮气量 ≤6 达标，逐档边界")
        void lowTidalVolume() {
            assertTrue(new VentilationParams.LungProtective(6.0, 5.0, 25.0).lowTidalVolume());
            assertFalse(new VentilationParams.LungProtective(6.01, 5.0, 25.0).lowTidalVolume());
            assertFalse(new VentilationParams.LungProtective(8.0, 5.0, 25.0).lowTidalVolume());
            assertNull(new VentilationParams.LungProtective(null, 5.0, 25.0).lowTidalVolume());
        }

        @Test
        @DisplayName("PEEP ≥5 达最低水平；PEEP=0 为不达标而非缺失")
        void adequatePeep() {
            assertTrue(new VentilationParams.LungProtective(6.0, 5.0, 25.0).adequatePeep());
            assertFalse(new VentilationParams.LungProtective(6.0, 4.9, 25.0).adequatePeep());
            assertFalse(new VentilationParams.LungProtective(6.0, 0.0, 25.0).adequatePeep());
            assertNull(new VentilationParams.LungProtective(6.0, null, 25.0).adequatePeep());
        }

        @Test
        @DisplayName("平台压 ≤30 为安全；缺失返回 null 不返回 true")
        void safePlateau() {
            assertTrue(new VentilationParams.LungProtective(6.0, 5.0, 30.0).safePlateau());
            assertFalse(new VentilationParams.LungProtective(6.0, 5.0, 30.1).safePlateau());
            assertNull(new VentilationParams.LungProtective(6.0, 5.0, null).safePlateau(),
                    "缺失判 true 会抬高达标率");
        }

        @Test
        @DisplayName("任一项缺失，整体判定为 null 而不是达标/不达标")
        void allMet() {
            assertTrue(new VentilationParams.LungProtective(6.0, 5.0, 28.0).allMet());
            assertFalse(new VentilationParams.LungProtective(9.0, 5.0, 28.0).allMet());
            assertFalse(new VentilationParams.LungProtective(6.0, 5.0, 32.0).allMet());
            assertNull(new VentilationParams.LungProtective(6.0, 5.0, null).allMet(),
                    "平台压缺失时 A 院几乎无人可判达标，必须显式分层");
            assertNull(new VentilationParams.LungProtective(null, 5.0, 28.0).allMet());
            assertNull(new VentilationParams.LungProtective(6.0, null, 28.0).allMet());
        }
    }

    @Nested
    @DisplayName("代表值取中位数")
    class Median {

        @Test
        @DisplayName("奇数个取正中，偶数个取中间两值平均")
        void oddAndEven() {
            assertEquals(8.0, VentilationParams.median(Arrays.asList(5.0, 8.0, 12.0)), EPS);
            assertEquals(6.5, VentilationParams.median(Arrays.asList(5.0, 6.0, 7.0, 8.0)), EPS);
        }

        @Test
        @DisplayName("乱序输入先排序，不受录入顺序影响")
        void unordered() {
            assertEquals(8.0, VentilationParams.median(Arrays.asList(12.0, 5.0, 8.0)), EPS);
        }

        @Test
        @DisplayName("null 参与时被剔除，不影响其余取值")
        void skipsNulls() {
            assertEquals(6.5, VentilationParams.median(Arrays.asList(null, 5.0, 8.0, null)), EPS,
                    "剔除 null 后是 [5,8]，不是把 null 当 0");
        }

        @Test
        @DisplayName("空列表、全 null 返回 null 而不是 0")
        void noValue() {
            assertNull(VentilationParams.median(null));
            assertNull(VentilationParams.median(Collections.emptyList()));
            assertNull(VentilationParams.median(Arrays.asList(null, null)));
        }
    }

    @Nested
    @DisplayName("通气区间占比")
    class VentilatedRatio {

        @Test
        @DisplayName("按「有 PEEP 或 FiO2」计数")
        void counts() {
            List<VentilationParams.Snapshot> seq = List.of(
                    new VentilationParams.Snapshot(40.0, 5.0, 500.0, 20.0),
                    new VentilationParams.Snapshot(null, 0.0, 500.0, null),
                    new VentilationParams.Snapshot(null, null, 400.0, null),
                    new VentilationParams.Snapshot(null, null, null, null));
            assertEquals(0.5, VentilationParams.ventilatedRatio(seq), EPS);
        }

        @Test
        @DisplayName("空序列返回 null——「0 分钟通气」与「无记录」不同")
        void empty() {
            assertNull(VentilationParams.ventilatedRatio(null));
            assertNull(VentilationParams.ventilatedRatio(Collections.emptyList()));
        }
    }
}

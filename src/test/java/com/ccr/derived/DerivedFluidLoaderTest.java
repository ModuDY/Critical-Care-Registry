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
 * {@code derived_fluid} 装载器的取数口径测试。
 *
 * <p><b>为什么这个装载器必须专门钉住口径：</b>{@link FluidBalance} 的算术有 23 个用例，
 * 但「算法对」不等于「链路可用」——KDIGO 就是算法与用例都齐、产物 0 行。
 * 本类的口径（窗口、日桶切法、空桶处理、单位过滤）任何一条走偏，
 * 产出的都是看起来完全正常、但跨患者不可比的数字。
 */
class DerivedFluidLoaderTest {

    private static final Instant IN = Instant.parse("2026-01-01T08:00:00Z");

    private static Instant h(int hours) {
        return IN.plus(Duration.ofHours(hours));
    }

    private static DerivedFluidLoader.FlowPoint in(int hours, double ml) {
        return new DerivedFluidLoader.FlowPoint(h(hours), ml);
    }

    private static DerivedFluidLoader.FlowPoint out(int hours, double ml) {
        return new DerivedFluidLoader.FlowPoint(h(hours), ml);
    }

    private static DerivedFluidLoader.StayWindow stay(Instant out) {
        return new DerivedFluidLoader.StayWindow(1L, IN, out);
    }

    @Nested
    @DisplayName("窗口")
    class Window {

        @Test
        @DisplayName("窗口是入科后 72 小时——课题 2 的核心时间窗")
        void seventyTwoHours() {
            assertEquals(Duration.ofHours(72), DerivedFluidLoader.WINDOW,
                    "课题 2 的主要指标就是 72 小时累积平衡；改成全程会让不同 LOS 的患者不可比");
        }

        @Test
        @DisplayName("停留短于 72 小时时窗口截止到出科")
        void clippedByDischarge() {
            Instant discharge = h(30);
            assertEquals(discharge, DerivedFluidLoader.windowEnd(stay(discharge)),
                    "出科后的记录属于下一段停留，不能算进本次");
        }

        @Test
        @DisplayName("仍在 ICU 时按 72 小时截断，不按「现在」截断")
        void openEndedUsesWindowNotNow() {
            // 关键：用 now() 会让同一停留隔天重跑得到不同数字，可复现性直接失效
            assertEquals(h(72), DerivedFluidLoader.windowEnd(stay(null)));
        }
    }

    @Nested
    @DisplayName("日桶切分")
    class Buckets {

        @Test
        @DisplayName("桶宽从入科时间起算，不从自然日零点起算")
        void bucketsStartAtAdmission() {
            List<FluidBalance.Day> days = DerivedFluidLoader.buildDays(
                    List.of(in(2, 1000.0)), List.of(out(2, 500.0)),
                    IN, h(24), 24.0);

            assertEquals(1, days.size());
            assertEquals(24.0, days.get(0).hoursCovered(), 1e-9,
                    "距入科 2 小时的记录必须落在第一个桶里；"
                            + "若按自然日切，20:00 入科的患者首个桶只有 4 小时却被记成一天");
            assertEquals(1000.0, days.get(0).intakeMl(), 1e-9);
            assertEquals(500.0, days.get(0).outputMl(), 1e-9);
        }

        @Test
        @DisplayName("边界记录属下一桶——左闭右开，不重复计入")
        void boundaryBelongsToNextBucket() {
            List<FluidBalance.Day> days = DerivedFluidLoader.buildDays(
                    List.of(in(0, 500.0), in(24, 500.0)), List.of(out(24, 1.0)),
                    IN, h(48), 24.0);

            assertEquals(2, days.size());
            assertEquals(500.0, days.get(0).intakeMl(), 1e-9,
                    "正好第 24 小时的记录属于第 2 桶；两边都算会让总量翻倍");
            assertEquals(500.0, days.get(1).intakeMl(), 1e-9);
        }

        @Test
        @DisplayName("空桶中断序列，不按 0 平衡计入")
        void emptyBucketBreaksTheSeries() {
            // 第 1 天有记录，第 2 天完全没记录，第 3 天又有
            List<FluidBalance.Day> days = DerivedFluidLoader.buildDays(
                    List.of(in(2, 1000.0), in(50, 900.0)), List.of(out(2, 500.0), out(50, 100.0)),
                    IN, h(72), 24.0);

            assertEquals(1, days.size(),
                    "第 2 天没有记录就是「不知道」，不能当作「进出相等」的 0 平衡；"
                            + "按 0 计入会让累积平衡朝 0 收缩，而收缩量随停留长度增长");
            assertEquals(500.0, days.get(0).net(), 1e-9);
        }

        @Test
        @DisplayName("首桶即空时返回空列表，由调用方标缺项")
        void firstBucketEmpty() {
            List<FluidBalance.Day> days = DerivedFluidLoader.buildDays(
                    List.of(in(30, 1000.0)), List.of(out(30, 500.0)), IN, h(72), 24.0);
            assertTrue(days.isEmpty(), "入科 24 小时内毫无记录，等于这段时间的状态未知");
        }

        @Test
        @DisplayName("最后一桶被出科截断时 hoursCovered 随之缩短")
        void lastBucketClippedByDischarge() {
            Instant discharge = h(30);
            List<FluidBalance.Day> days = DerivedFluidLoader.buildDays(
                    List.of(in(2, 600.0), in(28, 300.0)), List.of(out(2, 200.0)),
                    IN, DerivedFluidLoader.windowEnd(stay(discharge)), 24.0);

            assertEquals(2, days.size());
            assertEquals(24.0, days.get(0).hoursCovered(), 1e-9);
            assertEquals(6.0, days.get(1).hoursCovered(), 1e-9,
                    "住 30 小时，第 2 桶只有 6 小时；记成 24 小时会让 at24h 摊分错位");
        }
    }

    @Nested
    @DisplayName("单位与非正值过滤")
    class UnitFilter {

        @Test
        @DisplayName("空单位按 ml 计入——出入量模块本身就以「量」计")
        void blankUnitTreatedAsMl() {
            assertTrue(DerivedFluidLoader.volumeUnit(null));
            assertTrue(DerivedFluidLoader.volumeUnit(""));
            assertTrue(DerivedFluidLoader.volumeUnit("ml"));
            assertTrue(DerivedFluidLoader.volumeUnit("ML"));
            assertTrue(DerivedFluidLoader.volumeUnit("毫升"));
        }

        @Test
        @DisplayName("非体积单位必须排除——把 2 U 当 2 ml 相加不报错但会算错")
        void nonVolumeUnitExcluded() {
            assertFalse(DerivedFluidLoader.volumeUnit("U"), "输血单位「U」不是体积");
            assertFalse(DerivedFluidLoader.volumeUnit("g"));
            assertFalse(DerivedFluidLoader.volumeUnit("mmol"));
        }
    }

    @Nested
    @DisplayName("轨迹三时点")
    class Trajectory {

        @Test
        @DisplayName("数据不足 72 小时时 at72h 为 NULL，不用更短窗口顶替")
        void insufficientDataGivesNull() {
            DerivedFluidLoader.Row row = DerivedFluidLoader.compute(
                    stay(h(30)),
                    DerivedFluidLoader.windowEnd(stay(h(30))),
                    List.of(in(2, 3000.0), in(28, 1000.0)),
                    List.of(out(2, 1000.0)),
                    null, 0L, 0L);

            assertEquals(2, row.dayCount());
            assertEquals(2000.0, row.net24hMl(), 1e-9, "第 1 桶就是第 24 小时");
            assertNull(row.net72hMl(),
                    "只覆盖 30 小时就给 72 小时值，会让不同停留之间不可比");
            assertNull(row.overloadPercent(), "体重不可用时百分比必须为 NULL，不代入默认值");
        }

        @Test
        @DisplayName("跨时点按小时线性摊分，而不是取整桶")
        void crossBucketIsSplit() {
            // 首桶只有 8 小时（8:00 入科后到当日 16:00 之前……这里用 8h 桶模拟短窗）
            List<FluidBalance.Day> days = List.of(
                    new FluidBalance.Day(800.0, 0.0, 8.0),
                    new FluidBalance.Day(2400.0, 0.0, 24.0));

            Double at24 = FluidBalance.cumulativeAtHours(days, 24);
            assertEquals(800.0 + 2400.0 * (16.0 / 24.0), at24, 1e-9,
                    "第 24 小时落在第 2 桶中间，必须按 16/24 摊分；整桶取会多算 800ml");
        }

        @Test
        @DisplayName("首次负平衡按「当日净平衡 < 0」判定，不是累积转负")
        void firstNegativeIsDaily() {
            // 第 1 天净 +1000，第 2 天净 -1000 → 累积始终为 0，从未转负
            DerivedFluidLoader.Row row = DerivedFluidLoader.compute(stay(h(48)),
                    DerivedFluidLoader.windowEnd(stay(h(48))),
                    List.of(in(2, 2000.0), in(26, 500.0)),
                    List.of(out(2, 1000.0), out(26, 1500.0)),
                    null, 0L, 0L);

            assertEquals(2, row.dayCount());
            assertEquals(0.0, row.netTotalMl(), 1e-9, "累积净平衡恰好为 0");
            assertEquals(2, row.firstNegativeDay(),
                    "累积从未转负，但第 2 天当日净平衡为 -1000，仍须报出；"
                            + "课题 2 用的是「当日净平衡为负」，不是「累积转负」");
        }
    }

    @Nested
    @DisplayName("口径声明")
    class Declarations {

        @Test
        @DisplayName("三列版本化声明都必须非空，否则结果无法复现")
        void declarationsPresent() {
            assertFalse(DerivedFluidLoader.ALGORITHM_VERSION.isBlank());
            assertFalse(DerivedFluidLoader.WINDOW_RULE.isBlank());
            assertFalse(DerivedFluidLoader.BASELINE_RULE.isBlank());
            assertEquals("icu_first_72h_24h_bucket_linear", DerivedFluidLoader.WINDOW_RULE,
                    "window_rule 必须把桶宽与摊分规则都写进去：换桶宽等于换口径，"
                            + "不换版本号会让两个「72 小时平衡」被当成同一个数");
        }

        @Test
        @DisplayName("重量缺项的编码必须与「完全没记录」区分开")
        void weightDistinctFromMissingRecords() {
            assertNotEquals(DerivedFluidLoader.MISSING_WEIGHT,
                    DerivedFluidLoader.MISSING_INTAKE,
                    "缺体重是「有数据但算不出百分比」，缺入量是「根本没采」；"
                            + "两者混成一个名字，运维不知道该补哪一项");
            assertNotEquals(DerivedFluidLoader.MISSING_NO_BUCKET, DerivedFluidLoader.MISSING_GAP,
                    "「首桶即空」与「中途被空桶截断」的处理不同，报同一个名字会掩盖中断位置");
        }

        @Test
        @DisplayName("窗口截断必须用 72 小时而不是 now()")
        void noNowInWindowEnd() throws Exception {
            String src = java.nio.file.Files.readString(
                    java.nio.file.Path.of(
                            "src/main/java/com/ccr/derived/DerivedFluidLoader.java"));
            // 只取 windowEnd 方法体：load() 里用 Instant.now() 生成 create_time 是正确的，
            // 整文件扫描会把那处误判为违规（本轮就踩了一次）
            String body = methodBody(src, "static Instant windowEnd");
            assertFalse(body.contains("Instant.now()"),
                    "windowEnd 里出现 Instant.now() 会让同一停留隔天重跑得到不同结果，"
                            + "可复现性直接失效。实际: " + body.trim());
        }

        /**
         * 取某个方法的方法体：从签名行起，到第一个括号配平结束。
         *
         * <p>先去掉注释，避免注释里引用的错误写法被当成违规代码——
         * 本项目多次用「注释说明为什么要避免 X」的写法，扫注释会让守则自己违反自己。
         */
        private static String methodBody(String src, String signature) {
            String code = src.replaceAll("(?s)/\\*.*?\\*/", "")
                    .replaceAll("//[^\\n]*", "");
            int start = code.indexOf(signature);
            assertTrue(start >= 0, "找不到方法签名: " + signature);
            int open = code.indexOf('{', start);
            int depth = 0;
            for (int i = open; i < code.length(); i++) {
                char ch = code.charAt(i);
                if (ch == '{') {
                    depth++;
                } else if (ch == '}') {
                    depth--;
                    if (depth == 0) {
                        return code.substring(open, i + 1);
                    }
                }
            }
            fail("方法未正常闭合: " + signature);
            return "";
        }
    }
}

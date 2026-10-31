package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SOFA 派生层取数与打分口径。
 *
 * <p>重点锁定两处真机踩到的缺陷：
 * <ol>
 *   <li>呼吸支持未知时<b>不能把整个呼吸项丢弃</b>（实测丢掉了 9,474 条血气）；</li>
 *   <li>{@code fact_lab} 无 {@code stay_id}，多停留患者必须按窗口定位唯一停留。</li>
 * </ol>
 */
class DerivedSofaLoaderTest {

    private static final long STAY = 1001L;
    private static final long OTHER_STAY = 1002L;
    private static final long PATIENT = 2001L;
    private static final Instant IN = Instant.parse("2025-01-01T00:00:00Z");

    private static DerivedSofaLoader.StayWindow window(long stayId, Instant in, Instant out) {
        return new DerivedSofaLoader.StayWindow(stayId, PATIENT, in, out);
    }

    private static DerivedSofaLoader.Stays stays(List<DerivedSofaLoader.StayWindow> all) {
        Map<Long, List<DerivedSofaLoader.StayWindow>> byPatient = new LinkedHashMap<>();
        for (DerivedSofaLoader.StayWindow w : all) {
            byPatient.computeIfAbsent(w.patientId(), k -> new java.util.ArrayList<>()).add(w);
        }
        return new DerivedSofaLoader.Stays(all, byPatient);
    }

    @Nested
    @DisplayName("呼吸项：呼吸支持未知时的保守下界")
    class RespLowerBound {

        @Test
        @DisplayName("P/F < 300 给 2 分下界，不是把整项丢弃")
        void lowPfGivesLowerBound() {
            // 这是本轮修掉的真机缺陷：原实现传 null 支持状态给 SofaCalculator.resp，
            // 它要求三参全非空 → 返回 null → 9,474 条血气全部被丢弃、resp=0/6,623。
            // 把「一个未知的次要条件」升级成「整项没有数据」，明显过度。
            DerivedSofaLoader.BloodgasPoint bg =
                    new DerivedSofaLoader.BloodgasPoint(IN, 150.0, 60.0);
            Integer score = DerivedSofaLoader.respLowerBound(bg);

            assertNotNull(score, "有 PaO2/FiO2 就必须给出能确定的分数下界");
            assertEquals(2, score, "P/F=250 < 300 → 2 分（该档与呼吸支持无关）");
        }

        @Test
        @DisplayName("P/F < 200 取 2 而非 3/4：支持状态未知时不能猜")
        void veryLowPfStaysAtLowerBound() {
            // 若假定 support=false 会给 2；若假定 true 会给 3 或 4。
            // 两者都是猜，且猜错的后果不对称：低估最重的插管患者。
            // 取可确定的下界 2，并在 resp_data 里写明「实际可能为 3 或 4」。
            DerivedSofaLoader.BloodgasPoint bg =
                    new DerivedSofaLoader.BloodgasPoint(IN, 88.0, 100.0);
            assertEquals(2, DerivedSofaLoader.respLowerBound(bg));
            assertEquals(88.0, bg.pfRatio(), 0.001);
        }

        @Test
        @DisplayName("P/F 400 以上为 0 分，300–400 为 1 分")
        void normalRangeExact() {
            // P/F ≥ 300 区间与呼吸支持无关，是准确值而非下界
            assertEquals(1, DerivedSofaLoader.respLowerBound(
                    new DerivedSofaLoader.BloodgasPoint(IN, 280.0, 80.0)));
            assertEquals(0, DerivedSofaLoader.respLowerBound(
                    new DerivedSofaLoader.BloodgasPoint(IN, 400.0, 80.0)));
            assertEquals(0, DerivedSofaLoader.respLowerBound(
                    new DerivedSofaLoader.BloodgasPoint(IN, 500.0, 80.0)));
        }

        @Test
        @DisplayName("PaO2 或 FiO2 缺失时返回 null（真缺项）")
        void missingHalfIsNull() {
            assertNull(DerivedSofaLoader.respLowerBound(
                    new DerivedSofaLoader.BloodgasPoint(IN, null, 40.0)));
            assertNull(DerivedSofaLoader.respLowerBound(
                    new DerivedSofaLoader.BloodgasPoint(IN, 150.0, null)));
        }
    }

    @Nested
    @DisplayName("多停留归属：fact_lab 无 stay_id，须按窗口定位")
    class StayResolution {

        @Test
        @DisplayName("两段停留各自的检验归到各自停留")
        void routesToCorrectStay() {
            // 实测 3,328 人 1 次停留、2 人 4 次以上。
            // 若把检验挂到该患者的所有停留上，第二次入科的血小板会算进第一次的 SOFA。
            DerivedSofaLoader.Stays s = stays(List.of(
                    window(STAY, Instant.parse("2025-01-01T00:00:00Z"),
                            Instant.parse("2025-01-10T00:00:00Z")),
                    window(OTHER_STAY, Instant.parse("2025-03-01T00:00:00Z"),
                            Instant.parse("2025-03-10T00:00:00Z"))));

            assertEquals(STAY, s.resolve(PATIENT, Instant.parse("2025-01-05T00:00:00Z")));
            assertEquals(OTHER_STAY, s.resolve(PATIENT, Instant.parse("2025-03-05T00:00:00Z")));
        }

        @Test
        @DisplayName("两段之间的空档返回 null，不塞进邻近停留")
        void gapReturnsNull() {
            DerivedSofaLoader.Stays s = stays(List.of(
                    window(STAY, Instant.parse("2025-01-01T00:00:00Z"),
                            Instant.parse("2025-01-10T00:00:00Z")),
                    window(OTHER_STAY, Instant.parse("2025-03-01T00:00:00Z"),
                            Instant.parse("2025-03-10T00:00:00Z"))));

            assertNull(s.resolve(PATIENT, Instant.parse("2025-02-01T00:00:00Z")),
                    "两段 ICU 之间的普通病房时段不属于任何停留");
        }

        @Test
        @DisplayName("窗口重叠时返回 null（歧义不猜）")
        void overlapReturnsNull() {
            DerivedSofaLoader.Stays s = stays(List.of(
                    window(STAY, Instant.parse("2025-01-01T00:00:00Z"),
                            Instant.parse("2025-01-20T00:00:00Z")),
                    window(OTHER_STAY, Instant.parse("2025-01-10T00:00:00Z"),
                            Instant.parse("2025-02-01T00:00:00Z"))));

            assertNull(s.resolve(PATIENT, Instant.parse("2025-01-15T00:00:00Z")),
                    "重叠说明维表口径或时点有问题，选哪个都是猜");
        }

        @Test
        @DisplayName("未知患者返回 null")
        void unknownPatientReturnsNull() {
            DerivedSofaLoader.Stays s = stays(List.of(window(STAY, IN, null)));
            assertNull(s.resolve(PATIENT + 999, Instant.parse("2025-01-05T00:00:00Z")),
                    "不在任何停留集合里的患者不该被推断归属");
        }
    }

    @Nested
    @DisplayName("窗口右端：停留短于 24h 时截至出科")
    class WindowEnd {

        @Test
        @DisplayName("停留长于 24h 时用完整的入科 + 24h")
        void longStayUsesFullWindow() {
            Instant out = IN.plusSeconds(48 * 3600);
            DerivedSofaLoader.StayWindow w = window(STAY, IN, out);
            assertEquals(IN.plus(DerivedSofaLoader.WINDOW),
                    DerivedSofaLoader.windowEnd(w));
        }

        @Test
        @DisplayName("停留短于 24h 时右端收到出科时间")
        void shortStayClipsToOutDepart() {
            Instant out = IN.plusSeconds(6 * 3600);
            DerivedSofaLoader.StayWindow w = window(STAY, IN, out);
            // 6 小时停留：窗口右端就是出科时刻，不能把出科后的数据算进来
            assertEquals(out, DerivedSofaLoader.windowEnd(w),
                    "出科后的状态属于下一段，算进来等于用别的时段给这次 ICU 评分");
        }

        @Test
        @DisplayName("未出科时用完整的入科 + 24h")
        void openStayUsesFullWindow() {
            DerivedSofaLoader.StayWindow w = window(STAY, IN, null);
            assertEquals(IN.plus(DerivedSofaLoader.WINDOW),
                    DerivedSofaLoader.windowEnd(w));
        }
    }

    @Nested
    @DisplayName("分项覆盖与缺项语义")
    class Coverage {

        @Test
        @DisplayName("缺项写 null 而非 0：false 才是「完整」")
        void missingIsNullNotZero() {
            // 方案 §6.3：缺失静默计 0 会让缺 3 项者得 3 分、跨 Sepsis-3 阈值。
            SofaScore partial = new SofaScore(null, null, null, null, 4, null,
                    List.of("resp", "coag", "liver", "cardio", "renal"),
                    DerivedSofaLoader.ALGORITHM_VERSION,
                    DerivedSofaLoader.WINDOW_RULE,
                    DerivedSofaLoader.BASELINE_RULE);

            assertEquals(4, partial.total(), "只对已知项求和");
            assertEquals(5, partial.missingItemCount());
            assertFalse(partial.complete());
            assertFalse(partial.researchUsable(), "缺 5 项不可用于研究导出");
        }

        @Test
        @DisplayName("只有两项时也不能误判为可用")
        void twoOfSixNotUsable() {
            SofaScore two = new SofaScore(2, null, null, null, 3, null,
                    List.of("coag", "liver", "cardio", "renal"),
                    DerivedSofaLoader.ALGORITHM_VERSION,
                    DerivedSofaLoader.WINDOW_RULE,
                    DerivedSofaLoader.BASELINE_RULE);
            assertFalse(two.researchUsable());
        }
    }
}

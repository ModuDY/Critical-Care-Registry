package com.ccr.derived;

import com.ccr.core.BloodgasItemResolver;
import com.ccr.etl.stg.StgMappings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * APACHE II 取数层的两个窗口/配对缺陷（任务 T4.2，方案 §5.2）。
 *
 * <p><b>这两个缺陷有一个共同点：参数算了却没用。</b>
 * {@code windowEnd()} 一直算出窗口右端并传给 {@code compute}，
 * 但取值方法全都不接收窗口，等于窗口从未生效；
 * 氧合项则把 PaO2 与 FiO2 分别取极值，两个不同时刻的值被拼成一次"检测"。
 *
 * <p>这类缺陷之所以长期没被发现，是因为<b>它不报错、对账也平衡</b>——
 * 每个停留照样产出一行、缺项分布照样正常，只是数值口径错了。
 * 所以必须直接测取值方法本身，而不是测装载总量。
 */
class DerivedApache2WindowTest {

    private static Instant t(int minutes) {
        return Instant.parse("2026-01-01T00:00:00Z").plusSeconds(minutes * 60L);
    }

    private static DerivedApache2Loader.Point p(int minutes, double v, String kind) {
        return new DerivedApache2Loader.Point(t(minutes), v, kind);
    }

    private static DerivedApache2Loader.BloodgasPoint bg(int minutes, double pao2, double fio2) {
        return new DerivedApache2Loader.BloodgasPoint(t(minutes), pao2,
                DerivedApache2Loader.BloodgasPoint.toFraction(fio2));
    }

    private static DerivedApache2Loader.Facts facts(
            List<DerivedApache2Loader.Point> vitals,
            List<DerivedApache2Loader.BloodgasPoint> bloodgas) {
        Map<Long, List<DerivedApache2Loader.Point>> v = new LinkedHashMap<>();
        v.put(1L, vitals);
        Map<Long, List<DerivedApache2Loader.BloodgasPoint>> b = new LinkedHashMap<>();
        b.put(1L, bloodgas);
        return new DerivedApache2Loader.Facts(v, b, new LinkedHashMap<>(), new LinkedHashMap<>());
    }

    @Nested
    @DisplayName("窗口必须真的生效：入科后 24h 之外的数据不得参与")
    class WindowBound {

        @Test
        @DisplayName("第 30 小时的极端值不能覆盖第 2 小时的值")
        void afterWindowIgnored() {
            // 入科 0min，窗口右端 1440min。第 1800 分钟的体温 42.5 是窗口外
            List<DerivedApache2Loader.Point> vitals = new ArrayList<>(List.of(
                    p(120, 37.0, "temp"),
                    p(1800, 42.5, "temp")));

            Double within24h = facts(vitals, List.of()).worst(1L, "temp", t(0), t(1440));
            assertEquals(37.0, within24h, 1e-9,
                    "窗口外的 42.5 若被算进来，得分会从 0 直接变 4");
        }

        @Test
        @DisplayName("窗口外的高体温进来会把体温项推高 4 分——这就是旧行为")
        void showsTheImpact() {
            assertEquals(0, Apache2Score.temperature(37.0).points());
            assertEquals(4, Apache2Score.temperature(42.5).points());

            // 正确的窗口内取值
            List<DerivedApache2Loader.Point> vitals = new ArrayList<>(List.of(
                    p(120, 37.0, "temp"),
                    p(1800, 42.5, "temp")));
            assertEquals(0, Apache2Score.temperature(
                    facts(vitals, List.of()).worst(1L, "temp", t(0), t(1440))).points());
        }

        @Test
        @DisplayName("入科之前的记录也不得参与")
        void beforeWindowIgnored() {
            List<DerivedApache2Loader.Point> vitals = new ArrayList<>(List.of(
                    p(-120, 41.0, "temp"),
                    p(60, 36.8, "temp")));
            assertEquals(36.8,
                    facts(vitals, List.of()).worst(1L, "temp", t(0), t(1440)), 1e-9);
        }

        @Test
        @DisplayName("边界为闭区间：入科那一刻与正好 24h 都在窗口内")
        void closedInterval() {
            List<DerivedApache2Loader.Point> vitals = new ArrayList<>(List.of(
                    p(0, 38.6, "temp"),
                    p(1440, 38.6, "temp")));
            assertEquals(38.6,
                    facts(vitals, List.of()).worst(1L, "temp", t(0), t(1440)), 1e-9,
                    "两端闭合，与 SOFA loader 的口径一致");
        }

        @Test
        @DisplayName("窗口内无数据时返回 null，而不是拿窗口外的值顶上")
        void emptyWindowReturnsNull() {
            List<DerivedApache2Loader.Point> vitals = new ArrayList<>(List.of(
                    p(2000, 40.0, "temp")));
            assertNull(facts(vitals, List.of()).worst(1L, "temp", t(0), t(1440)),
                    "宁可缺项，也不要窗口外的值");
        }
    }

    @Nested
    @DisplayName("氧合必须同一次检测配对，不能各自取最差")
    class BloodgasPairing {

        @Test
        @DisplayName("FiO2 最低那一刻的 PaO2 与 FiO2 最高那一刻的 PaO2 不得跨时刻拼接")
        void doesNotMixTwoRecords() {
            // 两条都在 FiO2 ≥0.5，才走 P/F 档（否则走 PaO2 绝对值，测不到配对）
            // 03:00 PaO2 160 / FiO2 0.5  → P/F 320（0 分）
            // 09:00 PaO2 110 / FiO2 1.0  → P/F 110（4 分）
            // 真实最差是 110（4 分）；各自取极值会拼出 110/0.5=220（2 分）
            List<DerivedApache2Loader.BloodgasPoint> bg = new ArrayList<>(List.of(
                    bg(180, 160, 50),
                    bg(540, 110, 100)));
            DerivedApache2Loader.Facts f = facts(new ArrayList<>(), bg);

            DerivedApache2Loader.BloodgasPoint worst = f.worstBloodgas(1L, t(0), t(1440));
            assertNotNull(worst);
            assertEquals(110.0, worst.pao2(), 1e-9);
            assertEquals(1.0, worst.fio2Fraction(), 1e-9, "配到的必须是同一条的 100%，不是 50%");

            // 按配对取值，氧合项得 4 分
            assertEquals(4, Apache2Score.oxygenation(worst.pao2(), worst.fio2Fraction()).points());
            // 若按旧的双向取极值（PaO2 最低 110 / FiO2 最低 0.5），会算出 220 → 2 分
            assertEquals(2, Apache2Score.oxygenation(110.0, 0.5).points(),
                    "这个 2 分就是跨时刻拼接会产生的不存在的值");
        }

        @Test
        @DisplayName("P/F 最低的那一次被选中，而不是 PaO2 最低的那一次")
        void picksLowestPfNotLowestPao2() {
            // A: PaO2 55 / FiO2 0.21 → P/F 262
            // B: PaO2 90 / FiO2 1.0   → P/F 90（更差）
            List<DerivedApache2Loader.BloodgasPoint> bg = new ArrayList<>(List.of(
                    bg(60, 55, 21),
                    bg(120, 90, 100)));
            DerivedApache2Loader.BloodgasPoint worst =
                    facts(new ArrayList<>(), bg).worstBloodgas(1L, t(0), t(1440));

            assertNotNull(worst);
            assertEquals(90.0, worst.pao2(), 1e-9, "应选中 P/F=90 的那一次，尽管它的 PaO2 更高");
            assertEquals(4, Apache2Score.oxygenation(worst.pao2(), worst.fio2Fraction()).points());
        }

        @Test
        @DisplayName("百分数 FiO2 必须在配对时就转成小数")
        void fractionConversion() {
            assertEquals(0.4, DerivedApache2Loader.BloodgasPoint.toFraction(40.0), 1e-9);
            assertEquals(1.0, DerivedApache2Loader.BloodgasPoint.toFraction(100.0), 1e-9);
            assertEquals(0.21, DerivedApache2Loader.BloodgasPoint.toFraction(21.0), 1e-9);
            assertEquals(0.4, DerivedApache2Loader.BloodgasPoint.toFraction(0.4), 1e-9,
                    "已是小数的值原样返回");
            assertNull(DerivedApache2Loader.BloodgasPoint.toFraction(null));
        }

        @Test
        @DisplayName("窗口外的血气不参与，即使它的 P/F 更低")
        void bloodgasOutsideWindowIgnored() {
            List<DerivedApache2Loader.BloodgasPoint> bg = new ArrayList<>(List.of(
                    bg(60, 250, 40),      // P/F 625，窗口内
                    bg(3000, 60, 100)));  // P/F 60，窗口外
            DerivedApache2Loader.BloodgasPoint worst =
                    facts(new ArrayList<>(), bg).worstBloodgas(1L, t(0), t(1440));

            assertNotNull(worst);
            assertEquals(250.0, worst.pao2(), 1e-9);
            assertEquals(0, Apache2Score.oxygenation(worst.pao2(), worst.fio2Fraction()).points());
        }
    }

    @Nested
    @DisplayName("其余取值项同样受窗口约束")
    class OtherItemsBound {

        @Test
        @DisplayName("心率、呼吸频率、GCS、肌酐都不例外")
        void allItemsRespectWindow() {
            // 只验证「窗口外的高值不会进来」这一共同机制；
            // 各指标取最低还是最高，由 worstOf 按指标性质决定，不在本用例职责内。
            List<DerivedApache2Loader.Point> vitals = new ArrayList<>(List.of(
                    p(60, 80.0, "hr"),
                    p(5000, 190.0, "hr")));
            assertEquals(80.0,
                    facts(vitals, List.of()).worstWide(1L, "hr", t(0), t(1440)), 1e-9);
            assertEquals(0, Apache2Score.heartRate(80.0).points());
            assertEquals(4, Apache2Score.heartRate(190.0).points(),
                    "窗口外的 190 若进来会得 4 分");
        }
    }

    @Nested
    @DisplayName("缺项的三种性质必须分得清：装了 / 可补 / 不可补")
    class MissingItemProvenance {

        /**
         * 这一组不测数值，钉的是「缺项原因」这件事本身。
         *
         * <p>把「源里有、我们没装」说成「源里没有」，会让后来人放弃一个本可补的指标，
         * 而且这种说法有自证效果：缺项分布正常、missing_item_codes 里写着 ph，
         * 一切看起来都已被如实记录。
         */
        @Test
        @DisplayName("pH / 钠 / 钾 在源侧血气面板里有实测编码——不能写成「无数据源」")
        void phSodiumPotassiumExistInSourcePanel() {
            List<String> panel = SofaItemCodes.BLOODGAS_PANEL;
            assertTrue(panel.contains("502844"), "502844 是 PH，与 PaO2 同一次检测出全套");
            assertTrue(panel.contains("502848"), "502848 是 Na+");
            assertTrue(panel.contains("502847"), "502847 是 K+");
        }

        @Test
        @DisplayName("本层只解析三角色，故这三项被过滤而非取不到——过滤是对账里可见的")
        void onlyThreeRolesAreResolved() {
            assertEquals(3,
                    BloodgasItemResolver.Role.values().length,
                    "Role 只定义 PAO2/FIO2/LACTATE；pH/Na/K 因此被 panelCodes 过滤掉");
            assertFalse(java.util.Arrays.stream(BloodgasItemResolver.Role.values())
                            .anyMatch(r -> r.name().contains("PH")),
                    "若 Role 里有 PH 角色，说明取数范围已扩，本注释与文档须同步更新");
        }

        @Test
        @DisplayName("红细胞压积 / 白细胞 确实不在 LIS 取数 scope 内——这两项是真不可补")
        void hematocritAndWbcOutOfLisScope() {
            List<String> codes = StgMappings.LIS_SOFA_CODES;
            assertEquals(3, codes.size(),
                    "LIS 表 8,125 万行必须靠 scope 裁剪；scope 固定为血小板/总胆红素/肌酐");
            assertTrue(codes.contains("502227"), "血小板");
            assertTrue(codes.contains("502330"), "总胆红素");
            assertTrue(codes.contains("502338"), "肌酐");
        }
    }
}

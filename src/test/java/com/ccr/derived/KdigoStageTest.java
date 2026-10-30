package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * KDIGO 分期边界值（任务 T4.3，方案 §5.1、§13.5）。
 * <p>
 * 与 SOFA 测试同一条理由：分期错都错在临界点上。
 * 基线 100 µmol/L 时，当前值 150 是 1 期还是 0 期，
 * 取决于把 `≥1.5` 还是 `>1.5` 写进代码——而 1.5 倍正是最常见的临床临界。
 */
class KdigoStageTest {

    // ---------- 肌酐标准 ----------

    @Nested
    @DisplayName("肌酐标准：1.5 / 2.0 / 3.0 倍，26.5 µmol/L 增量，353.6 绝对值")
    class Creatinine {

        @Test
        @DisplayName("1.5 倍是 1 期分界，恰好 1.5 归 1 期")
        void ratio1_5Boundary() {
            // 注意：130→149.9 的增量只有 19.9，不触发 26.5 的独立标准，测得的是纯倍数逻辑
            assertEquals(0, KdigoStage.creatinineStage(149.9, 130.0, false),
                    "比值 1.153 < 1.5，增量 19.9 < 26.5，故 0 期");
            assertEquals(1, KdigoStage.creatinineStage(195.0, 130.0, false),
                    "比值恰好 1.5，属于 1 期");
            // 用 100 做基线时，1.5 倍处的增量已达 50，会同时满足两条 1 期标准
            assertEquals(1, KdigoStage.creatinineStage(150.0, 100.0, false),
                    "KDIGO 原文是「1.5–1.9 倍」，恰好 1.5 倍属于 1 期");
            assertEquals(1, KdigoStage.creatinineStage(199.9, 100.0, false));
        }

        @Test
        @DisplayName("2.0 倍是 2 期分界")
        void ratio2_0Boundary() {
            assertEquals(1, KdigoStage.creatinineStage(199.9, 100.0, false));
            assertEquals(2, KdigoStage.creatinineStage(200.0, 100.0, false));
            assertEquals(2, KdigoStage.creatinineStage(299.9, 100.0, false));
        }

        @Test
        @DisplayName("3.0 倍是 3 期分界")
        void ratio3_0Boundary() {
            assertEquals(2, KdigoStage.creatinineStage(299.9, 100.0, false));
            assertEquals(3, KdigoStage.creatinineStage(300.0, 100.0, false));
        }

        @Test
        @DisplayName("增量 ≥26.5 µmol/L 且未达 1.5 倍时也算 1 期")
        void absoluteRiseBoundary() {
            // 基线 200，当前 226.5：比值仅 1.13 倍，但增量恰好 26.5
            assertEquals(1, KdigoStage.creatinineStage(226.5, 200.0, false),
                    "KDIGO 的「48h 内升高 ≥0.3 mg/dL」是独立于倍数的 1 期标准");
            assertEquals(0, KdigoStage.creatinineStage(226.4, 200.0, false),
                    "增量 26.4 不足 26.5，且比值 1.132 < 1.5，故 0 期");
        }

        @Test
        @DisplayName("绝对值 ≥353.6 µmol/L 直接 3 期，即使倍数不高")
        void absolute353Boundary() {
            // 基线 300，当前 353.6：比值仅 1.18 倍
            assertEquals(3, KdigoStage.creatinineStage(353.6, 300.0, false),
                    "4.0 mg/dL 绝对值是独立的 3 期标准");
            assertEquals(1, KdigoStage.creatinineStage(353.5, 300.0, false),
                    "353.5 未达绝对值，增量 53.5 ≥26.5 故为 1 期");
        }

        @Test
        @DisplayName("RRT 一启动即 3 期，与肌酐无关")
        void rrtIsStage3() {
            assertEquals(3, KdigoStage.creatinineStage(80.0, 100.0, true),
                    "已开始肾脏替代治疗即为 3 期，哪怕肌酐低于基线");
            assertEquals(3, KdigoStage.creatinineStage(1000.0, 100.0, true));
        }

        @Test
        @DisplayName("缺项返回 null，不当 0 期")
        void missing() {
            assertNull(KdigoStage.creatinineStage(null, 100.0, false));
            assertNull(KdigoStage.creatinineStage(150.0, null, false));
            assertNull(KdigoStage.creatinineStage(150.0, 100.0, null),
                    "RRT 状态未知时无法判断是否已达 3 期");
        }

        @Test
        @DisplayName("基线为 0 或负数时拒绝分期——那是数据错误，不是病情")
        void invalidBaseline() {
            assertNull(KdigoStage.creatinineStage(150.0, 0.0, false));
            assertNull(KdigoStage.creatinineStage(150.0, -10.0, false));
        }
    }

    // ---------- 尿量标准 ----------

    @Nested
    @DisplayName("尿量标准：速率 × 持续时长，两者缺一不可")
    class Urine {

        private static KdigoStage.UrineWindow w(double rate, double hours) {
            return new KdigoStage.UrineWindow(rate, hours, null);
        }

        @Test
        @DisplayName("1 期：<0.5 ml/kg/h 持续 6–12h")
        void stage1() {
            assertEquals(1, KdigoStage.urineStage(w(0.4, 6)));
            assertEquals(1, KdigoStage.urineStage(w(0.4, 11.9)));
            assertEquals(0, KdigoStage.urineStage(w(0.4, 5.9)),
                    "不足 6 小时不满足 1 期时长要求");
        }

        @Test
        @DisplayName("2 期：<0.5 ml/kg/h 持续 ≥12h（覆盖 1 期区间的上端）")
        void stage2() {
            assertEquals(2, KdigoStage.urineStage(w(0.4, 12)),
                    "满 12 小时即升为 2 期，不再是 1 期");
            assertEquals(2, KdigoStage.urineStage(w(0.4, 23.9)));
        }

        @Test
        @DisplayName("3 期：<0.3 ml/kg/h 持续 ≥24h")
        void stage3ByRate() {
            assertEquals(3, KdigoStage.urineStage(w(0.29, 24)));
            assertEquals(2, KdigoStage.urineStage(w(0.29, 23.9)),
                    "速率已达 3 期标准但时长不足 24h，只能按 2 期");
        }

        @Test
        @DisplayName("3 期：无尿 ≥12h（与速率无关）")
        void stage3ByAnuria() {
            assertEquals(3, KdigoStage.urineStage(new KdigoStage.UrineWindow(0.0, 12, 12.0)));
            assertEquals(3, KdigoStage.urineStage(new KdigoStage.UrineWindow(0.6, 12, 12.0)),
                    "无尿 12h 本身即 3 期，哪怕平均速率看着还行");
            // 无尿 11.9h 不足 12h：速率 0 < 0.5，时长落在 6–12h 区间，按 1 期
            assertEquals(1, KdigoStage.urineStage(new KdigoStage.UrineWindow(0.0, 11.9, 11.9)),
                    "无尿不足 12h 不构成 3 期；速率 <0.5 且时长 ≥6h 故为 1 期");
            assertEquals(1, KdigoStage.urineStage(new KdigoStage.UrineWindow(0.0, 6, 6.0)));
        }

        @Test
        @DisplayName("速率 ≥0.5 时不构成少尿，0 期")
        void normal() {
            assertEquals(0, KdigoStage.urineStage(w(0.5, 24)));
            assertEquals(0, KdigoStage.urineStage(w(1.2, 24)));
        }

        @Test
        @DisplayName("未采集尿量返回 null")
        void missing() {
            assertNull(KdigoStage.urineStage(null));
        }
    }

    // ---------- 双标准合并 ----------

    @Nested
    @DisplayName("双标准取较高期")
    class Combine {

        @Test
        @DisplayName("取较高期")
        void takesHigher() {
            assertEquals(2, KdigoStage.combine(1, 2));
            assertEquals(3, KdigoStage.combine(3, 1));
            assertEquals(0, KdigoStage.combine(0, 0));
        }

        @Test
        @DisplayName("缺一项时用另一项，不当 0 参与比较")
        void oneMissing() {
            assertEquals(2, KdigoStage.combine(null, 2));
            assertEquals(3, KdigoStage.combine(3, null));
        }

        @Test
        @DisplayName("两项都缺返回 null——不能默认成 0 期")
        void bothMissing() {
            assertNull(KdigoStage.combine(null, null));
        }
    }

    // ---------- 结果对象 ----------

    @Nested
    @DisplayName("结果对象：缺项与 0 期必须可区分")
    class Result {

        private static KdigoStage of(Integer stage, Integer cStage, Integer uStage,
                                     List<String> missing, KdigoStage.BaselineRule rule) {
            return new KdigoStage(stage, cStage, uStage, missing,
                    "kdigo_2012", rule, "rolling_48h");
        }

        @Test
        @DisplayName("AKI 判定：≥1 期")
        void akiFlag() {
            assertTrue(of(1, 1, 0, List.of(), KdigoStage.BaselineRule.ADMISSION_FIRST).aki());
            assertFalse(of(0, 0, 0, List.of(), KdigoStage.BaselineRule.ADMISSION_FIRST).aki());
            assertFalse(of(null, null, null, List.of("creatinine", "urine"),
                    KdigoStage.BaselineRule.ADMISSION_FIRST).aki(),
                    "分期未知不是「没发生 AKI」");
        }

        @Test
        @DisplayName("总期不得低于任一分标准——否则说明合并逻辑写反了")
        void stageCannotBeLowerThanParts() {
            assertThrows(IllegalArgumentException.class,
                    () -> of(1, 2, 1, List.of(), KdigoStage.BaselineRule.ADMISSION_FIRST));
            assertThrows(IllegalArgumentException.class,
                    () -> of(0, 0, 2, List.of(), KdigoStage.BaselineRule.ADMISSION_FIRST));
        }

        @Test
        @DisplayName("baselineRule 必填——方案 §13.5：替代基线是分类误差的主要来源")
        void baselineRuleRequired() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> of(1, 1, 0, List.of(), null));
            assertTrue(ex.getMessage().contains("基线"));
        }

        @Test
        @DisplayName("版本与窗口规则必填")
        void versionAndWindowRequired() {
            assertThrows(IllegalArgumentException.class,
                    () -> new KdigoStage(1, 1, 0, List.of(), null,
                            KdigoStage.BaselineRule.ADMISSION_FIRST, "w"));
            assertThrows(IllegalArgumentException.class,
                    () -> new KdigoStage(1, 1, 0, List.of(), "kdigo_2012",
                            KdigoStage.BaselineRule.ADMISSION_FIRST, " "));
        }

        @Test
        @DisplayName("complete：双项齐全才是完整分期")
        void complete() {
            assertTrue(of(1, 1, 0, List.of(), KdigoStage.BaselineRule.ADMISSION_FIRST).complete());
            assertFalse(of(1, 1, null, List.of("urine"),
                    KdigoStage.BaselineRule.ADMISSION_FIRST).complete(),
                    "缺尿量时分期只是已知部分的下界");
        }
    }

    // ---------- MDRD 反推基线 ----------

    @Nested
    @DisplayName("MDRD 反推 eGFR=75 的基线肌酐")
    class Mdrd {

        @Test
        @DisplayName("反推值落在生理合理区间")
        void plausibleRange() {
            double male40 = KdigoStage.mdrdBaselineUmol(40, false);
            double male80 = KdigoStage.mdrdBaselineUmol(80, false);

            assertTrue(male40 > 60 && male40 < 130, "40 岁男性反推值应在此区间，实际: " + male40);
            assertTrue(male80 > 40 && male80 < 110, "80 岁男性反推值应在此区间，实际: " + male80);
        }

        @Test
        @DisplayName("年龄越大反推值越低——MDRD 的年龄项是负指数")
        void olderIsLower() {
            assertTrue(KdigoStage.mdrdBaselineUmol(80, false) < KdigoStage.mdrdBaselineUmol(40, false));
        }

        @Test
        @DisplayName("女性反推值低于男性（性别系数 0.742）")
        void femaleIsLower() {
            assertTrue(KdigoStage.mdrdBaselineUmol(50, true) < KdigoStage.mdrdBaselineUmol(50, false));
        }

        @Test
        @DisplayName("年龄非正数时拒绝")
        void rejectsInvalidAge() {
            assertThrows(IllegalArgumentException.class, () -> KdigoStage.mdrdBaselineUmol(0, false));
            assertThrows(IllegalArgumentException.class, () -> KdigoStage.mdrdBaselineUmol(-5, true));
        }
    }
}

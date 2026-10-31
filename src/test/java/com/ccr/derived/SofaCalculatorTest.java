package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SOFA 六项打分的边界值用例（任务 T4.1，方案 §5.1 第 4 条「边界值用固定测试用例验证」）。
 * <p>
 * <b>为什么绝大部分用例都在边界上：</b>打分的错不会出现在 100 这种明显值上，
 * 而是出现在恰好等于阈值的值上。写 {@code > 5.0} 还是 {@code >= 5.0}，
 * 在几十万行结果里看不出差别，但会稳定偏移一小群人，而且报告出来的分数看起来完全合理。
 * <p>
 * 每个用例成对写「边界内侧」与「边界外侧」，只测一侧等于没测——
 * 把 {@code <} 写成 {@code <=} 时，只有成对断言才能发现。
 */
class SofaCalculatorTest {

    // ---------- 呼吸：PaO2/FiO2 ----------

    @Nested
    @DisplayName("呼吸项：P/F 阈值 400 / 300 / 200 / 100")
    class Resp {

        @Test
        @DisplayName("P/F ≥ 400 得 0 分")
        void normal() {
            assertEquals(0, SofaCalculator.resp(400.0, 1.0, false));
            assertEquals(0, SofaCalculator.resp(500.0, 1.0, true));
        }

        @Test
        @DisplayName("P/F 恰好 400 归 1 分（阈值是 < 400 才 1 分，400 本身不扣）")
        void exactly400() {
            // 400/1.0 = 400，不满足 <400，故 0 分
            assertEquals(0, SofaCalculator.resp(400.0, 1.0, false));
            // 399.9/1.0 < 400，1 分
            assertEquals(1, SofaCalculator.resp(399.9, 1.0, false));
        }

        @Test
        @DisplayName("P/F 边界成对验证：299/300、199/200、99/100")
        void pairedBoundaries() {
            assertEquals(1, SofaCalculator.resp(300.0, 1.0, false), "<300 才是 2 分，300 本身是 1 分");
            assertEquals(2, SofaCalculator.resp(299.9, 1.0, true));

            assertEquals(2, SofaCalculator.resp(200.0, 1.0, true), "<200 且需支持才是 3 分");
            assertEquals(3, SofaCalculator.resp(199.9, 1.0, true));

            assertEquals(3, SofaCalculator.resp(100.0, 1.0, true), "<100 且需支持才是 4 分");
            assertEquals(4, SofaCalculator.resp(99.9, 1.0, true));
        }

        @Test
        @DisplayName("无呼吸支持时最高只到 2 分——这条常被漏实现")
        void noSupportCapsAtTwo() {
            // P/F 极低但未插管
            assertEquals(2, SofaCalculator.resp(80.0, 1.0, false),
                    "无呼吸支持时 3/4 分的条件不成立，只能落到 2 分");
            assertEquals(2, SofaCalculator.resp(150.0, 1.0, false));
            // 有支持才升档
            assertEquals(4, SofaCalculator.resp(80.0, 1.0, true));
            assertEquals(3, SofaCalculator.resp(150.0, 1.0, true));
        }

        @Test
        @DisplayName("任一输入为 null 即缺项，返回 null 而不是 0")
        void missingAnyInput() {
            assertNull(SofaCalculator.resp(null, 0.4, true));
            assertNull(SofaCalculator.resp(100.0, null, true));
            assertNull(SofaCalculator.resp(100.0, 0.4, null), "呼吸支持未知时无法定档，不能猜");
        }

        @Test
        @DisplayName("FiO2 百分数转小数：40 与 0.4 等价")
        void fio2Conversion() {
            assertEquals(0.4, SofaCalculator.fio2Fraction(40.0), 1e-9);
            assertEquals(0.4, SofaCalculator.fio2Fraction(0.4), 1e-9);
            assertEquals(0.21, SofaCalculator.fio2Fraction(21.0), 1e-9);
            assertEquals(1.0, SofaCalculator.fio2Fraction(100.0), 1e-9);
            assertNull(SofaCalculator.fio2Fraction(null));
        }

        @Test
        @DisplayName("百分数单位不转换会算错一个数量级——用 40% 反证")
        void percentMustBeConverted() {
            // 正确：PaO2 90 / FiO2 0.40 = 225 -> 2 分
            Integer ok = SofaCalculator.resp(90.0, SofaCalculator.fio2Fraction(40.0), true);
            assertEquals(2, ok);

            // 错误示范：直接拿 40 当分母，90/40 = 2.25 -> 4 分，把轻症算成最重
            Integer wrong = SofaCalculator.resp(90.0, 40.0, true);
            assertEquals(4, wrong, "不转换会把 P/F 算成 2.25，这是必须避免的方向性错误");
        }
    }

    // ---------- 凝血：血小板 ----------

    @Nested
    @DisplayName("凝血项：血小板阈值 150 / 100 / 50 / 20")
    class Coag {

        @Test
        @DisplayName("成对验证四个阈值")
        void pairedBoundaries() {
            assertEquals(0, SofaCalculator.coag(150.0));
            assertEquals(1, SofaCalculator.coag(149.9));

            assertEquals(1, SofaCalculator.coag(100.0));
            assertEquals(2, SofaCalculator.coag(99.9));

            assertEquals(2, SofaCalculator.coag(50.0));
            assertEquals(3, SofaCalculator.coag(49.9));

            assertEquals(3, SofaCalculator.coag(20.0));
            assertEquals(4, SofaCalculator.coag(19.9));
        }

        @Test
        @DisplayName("缺项返回 null")
        void missing() {
            assertNull(SofaCalculator.coag(null));
        }
    }

    // ---------- 肝：胆红素 ----------

    @Nested
    @DisplayName("肝项：胆红素阈值 1.2 / 2.0 / 6.0 / 12.0 mg/dL")
    class Liver {

        @Test
        @DisplayName("成对验证（原文单位 mg/dL）")
        void pairedBoundaries() {
            assertEquals(0, SofaCalculator.liver(1.19, SofaCalculator.Unit.CONVENTIONAL));
            assertEquals(1, SofaCalculator.liver(1.2, SofaCalculator.Unit.CONVENTIONAL));

            assertEquals(1, SofaCalculator.liver(1.99, SofaCalculator.Unit.CONVENTIONAL));
            assertEquals(2, SofaCalculator.liver(2.0, SofaCalculator.Unit.CONVENTIONAL));

            assertEquals(2, SofaCalculator.liver(5.99, SofaCalculator.Unit.CONVENTIONAL));
            assertEquals(3, SofaCalculator.liver(6.0, SofaCalculator.Unit.CONVENTIONAL));

            assertEquals(3, SofaCalculator.liver(11.99, SofaCalculator.Unit.CONVENTIONAL));
            assertEquals(4, SofaCalculator.liver(12.0, SofaCalculator.Unit.CONVENTIONAL));
        }

        @Test
        @DisplayName("12.0 是原文空档：3 分写 6.0–11.9，4 分写 >12.0。本实现裁定 ≥12.0 归 4 分")
        void twelveIsNotGap() {
            // 若按字面 ">12.0"，12.0 无处可归，会落入 3 分——低估重度黄疸
            assertEquals(4, SofaCalculator.liver(12.0, SofaCalculator.Unit.CONVENTIONAL),
                    "12.0 必须有明确归属，不能落在空档里");
        }

        @Test
        @DisplayName("µmol/L 换算：1 mg/dL = 17.1 µmol/L")
        void siUnit() {
            // 205.2 µmol/L = 12.0 mg/dL -> 4 分
            assertEquals(4, SofaCalculator.liver(205.2, SofaCalculator.Unit.SI));
            // 102.6 µmol/L = 6.0 mg/dL -> 3 分
            assertEquals(3, SofaCalculator.liver(102.6, SofaCalculator.Unit.SI));
            // 34.2 µmol/L = 2.0 mg/dL -> 2 分
            assertEquals(2, SofaCalculator.liver(34.2, SofaCalculator.Unit.SI));
            // 20.5 µmol/L = 1.199 mg/dL -> 0 分
            assertEquals(0, SofaCalculator.liver(20.5, SofaCalculator.Unit.SI));
        }

        @Test
        @DisplayName("单位未声明时拒绝打分——猜错单位等于分数全错")
        void unitRequired() {
            assertNull(SofaCalculator.liver(12.0, null));
        }
    }

    // ---------- 循环：MAP / 升压药 ----------

    @Nested
    @DisplayName("循环项：MAP 70，升压药按剂量升档")
    class Cardio {

        @Test
        @DisplayName("无升压药：MAP < 70 得 1 分，≥ 70 得 0 分")
        void mapOnly() {
            assertEquals(0, SofaCalculator.cardio(70.0, null));
            assertEquals(1, SofaCalculator.cardio(69.9, null));
            assertEquals(0, SofaCalculator.cardio(90.0, null));
        }

        @Test
        @DisplayName("用了升压药就按药定档，MAP 不参与——否则最重的病人会被算成 0 分")
        void vasoOverridesMap() {
            var nor = new SofaCalculator.Vasopressor(SofaCalculator.Drug.NOREPINEPHRINE, 0.05);
            // MAP 被升压药维持在 80，只按 MAP 会是 0 分
            assertEquals(3, SofaCalculator.cardio(80.0, nor),
                    "用了去甲肾上腺素即至少 3 分，MAP 正常不能拿来降分");
        }

        @Test
        @DisplayName("去甲肾上腺素：剂量 0.1 是 3/4 分分界，恰好 0.1 归 3 分")
        void norepinephrineBoundary() {
            assertEquals(3, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.NOREPINEPHRINE, 0.1)));
            assertEquals(4, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.NOREPINEPHRINE, 0.11)));
        }

        @Test
        @DisplayName("多巴胺：5 与 15 两个分界，恰好等于时归低档")
        void dopamineBoundaries() {
            assertEquals(2, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.DOPAMINE, 5.0)));
            assertEquals(3, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.DOPAMINE, 5.1)));

            assertEquals(3, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.DOPAMINE, 15.0)));
            assertEquals(4, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.DOPAMINE, 15.1)));
        }

        @Test
        @DisplayName("多巴酚丁胺任何剂量都是 2 分")
        void dobutamineAnyDose() {
            assertEquals(2, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.DOBUTAMINE, null)));
            assertEquals(2, SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.DOBUTAMINE, 99.0)));
            // 且不参与 3/4 分升档
        }

        @Test
        @DisplayName("有药无剂量时按缺项处理，不猜档位")
        void vasoWithoutDose() {
            assertNull(SofaCalculator.cardio(70.0,
                    new SofaCalculator.Vasopressor(SofaCalculator.Drug.NOREPINEPHRINE, null)),
                    "去甲肾上腺素不知道剂量就无法区分 3 分与 4 分，必须留空而非取默认");
        }

        @Test
        @DisplayName("无药且 MAP 缺失 -> 缺项")
        void missing() {
            assertNull(SofaCalculator.cardio(null, null));
        }
    }

    // ---------- 神经：GCS ----------

    @Nested
    @DisplayName("神经项：GCS 阈值 15 / 13 / 10 / 6")
    class Cns {

        @Test
        @DisplayName("成对验证")
        void pairedBoundaries() {
            assertEquals(0, SofaCalculator.cns(15));
            assertEquals(1, SofaCalculator.cns(14));

            assertEquals(1, SofaCalculator.cns(13));
            assertEquals(2, SofaCalculator.cns(12));

            assertEquals(2, SofaCalculator.cns(10));
            assertEquals(3, SofaCalculator.cns(9));

            assertEquals(3, SofaCalculator.cns(6));
            assertEquals(4, SofaCalculator.cns(5));
        }

        @Test
        @DisplayName("GCS 3 是最低分，4 分档")
        void minimum() {
            assertEquals(4, SofaCalculator.cns(3));
        }

        @Test
        @DisplayName("缺项")
        void missing() {
            assertNull(SofaCalculator.cns(null));
        }
    }

    // ---------- 肾：肌酐 / 尿量 ----------

    @Nested
    @DisplayName("肾项：肌酐与尿量取较高分（并集语义）")
    class Renal {

        @Test
        @DisplayName("肌酐成对验证（mg/dL）")
        void creatininePaired() {
            var c = SofaCalculator.Unit.CONVENTIONAL;
            assertEquals(0, SofaCalculator.renal(1.19, null, c));
            assertEquals(1, SofaCalculator.renal(1.2, null, c));
            assertEquals(1, SofaCalculator.renal(1.99, null, c));
            assertEquals(2, SofaCalculator.renal(2.0, null, c));
            assertEquals(2, SofaCalculator.renal(3.49, null, c));
            assertEquals(3, SofaCalculator.renal(3.5, null, c));
            assertEquals(3, SofaCalculator.renal(4.99, null, c));
            assertEquals(4, SofaCalculator.renal(5.0, null, c));
        }

        @Test
        @DisplayName("肌酐 5.0 是原文空档（3 分 3.5–4.9，4 分 >5.0），裁定归 4 分")
        void creatinineFiveIsNotGap() {
            assertEquals(4, SofaCalculator.renal(5.0, null, SofaCalculator.Unit.CONVENTIONAL));
        }

        @Test
        @DisplayName("尿量阈值 500 / 200")
        void urinePaired() {
            var c = SofaCalculator.Unit.CONVENTIONAL;
            assertEquals(0, SofaCalculator.renal(1.0, 500.0, c), "尿量 500 不满足 <500，0 分");
            assertEquals(3, SofaCalculator.renal(1.0, 499.9, c));
            assertEquals(3, SofaCalculator.renal(1.0, 200.0, c), "尿量 200 不满足 <200，3 分");
            assertEquals(4, SofaCalculator.renal(1.0, 199.9, c));
        }

        @Test
        @DisplayName("少尿但肌酐正常时取尿量分——这是并集语义的关键")
        void urineCanRaiseScore() {
            // 肌酐 1.0 -> 0 分；尿量 150 -> 4 分。取较高者
            assertEquals(4, SofaCalculator.renal(1.0, 150.0, SofaCalculator.Unit.CONVENTIONAL),
                    "少尿患者肾功能同样差，取低分会低估");
        }

        @Test
        @DisplayName("肌酐很高但尿量正常时取肌酐分")
        void creatinineCanRaiseScore() {
            assertEquals(4, SofaCalculator.renal(6.0, 2000.0, SofaCalculator.Unit.CONVENTIONAL));
        }

        @Test
        @DisplayName("µmol/L 换算：1 mg/dL = 88.4 µmol/L")
        void siUnit() {
            var si = SofaCalculator.Unit.SI;
            assertEquals(4, SofaCalculator.renal(442.0, null, si), "442 µmol/L = 5.0 mg/dL");
            assertEquals(3, SofaCalculator.renal(309.4, null, si), "309.4 µmol/L = 3.5 mg/dL");
            assertEquals(2, SofaCalculator.renal(176.8, null, si), "176.8 µmol/L = 2.0 mg/dL");
            assertEquals(0, SofaCalculator.renal(97.2, null, si), "97.2 µmol/L = 1.1 mg/dL");
        }

        @Test
        @DisplayName("两者都缺才是缺项；缺一个用另一个")
        void partialMissing() {
            assertNull(SofaCalculator.renal(null, null, SofaCalculator.Unit.CONVENTIONAL));
            assertEquals(2, SofaCalculator.renal(2.5, null, SofaCalculator.Unit.CONVENTIONAL));
            assertEquals(3, SofaCalculator.renal(null, 400.0, SofaCalculator.Unit.CONVENTIONAL));
        }

        /**
         * 单次尿量必须汇总成 24h 总量再判分。
         * <p>
         * 实测 A 院尿量编码 {@code ii_nl} 是<b>单次值</b>（单条最大 5000 ml，
         * 大量落在 0–500 ml）。若把单条值直接喂给 {@code renal()}，
         * 每次排尿都会被判成 &lt;500 而成 3 分——几乎全库患者都是重度少尿。
         */
        @Test
        @DisplayName("单次尿量求和后再判分：直接把单条值当 24h 会全员 3 分")
        void urineMustBeSummedFirst() {
            var c = SofaCalculator.Unit.CONVENTIONAL;

            // 单条 200 ml：直接判分会得 3 分
            assertEquals(3, SofaCalculator.renal(1.0, 200.0, c),
                    "单条 200ml 若当作日总量，会被判成少尿");

            // 但一天内 8 次共 1600 ml 是正常尿量，应为 0 分
            java.util.List<Double> day = java.util.List.of(
                    200.0, 250.0, 180.0, 300.0, 150.0, 220.0, 180.0, 120.0);
            Double total = SofaCalculator.sumUrine24h(day);

            assertEquals(1600.0, total, 1e-9);
            assertEquals(0, SofaCalculator.renal(1.0, total, c),
                    "合计 1600ml 属正常，不能因为单次值小而判成少尿");
        }

        @Test
        @DisplayName("求和忽略 null，全部为 null 时返回 null 而不是 0")
        void sumUrineHandlesNull() {
            assertEquals(700.0, SofaCalculator.sumUrine24h(
                    java.util.Arrays.asList(300.0, null, 400.0)), 1e-9);

            assertNull(SofaCalculator.sumUrine24h(java.util.Arrays.asList(null, null)),
                    "全为 null 说明该窗口无记录。返回 0 会被判成无尿（4 分），方向完全错");
            assertNull(SofaCalculator.sumUrine24h(java.util.List.of()));
            assertNull(SofaCalculator.sumUrine24h(null));
        }
    }
}

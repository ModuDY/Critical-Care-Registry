package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 血管活性药剂量折算（任务 T4.4）。
 * <p>
 * 这里守的核心不是换算公式，而是<b>「缺项时绝不兜底」</b>。
 * 公式只有一行，写错的概率很低；而「体重缺失就套 70kg」这类兜底
 * 会让一个 45kg 老人的剂量被低估 35%，算出的分值看起来完全正常——
 * 这正是方案 §2.1 记录的 doctor 侧 SOFA 不可信的原因之一。
 */
class VasoactiveDoseTest {

    private static final double EPS = 1e-9;

    @Nested
    @DisplayName("药名识别：顺序敏感，长名优先")
    class NameParsing {

        @Test
        @DisplayName("识别四种药")
        void recognizesAll() {
            assertEquals(VasoactiveDose.Drug.NOREPINEPHRINE,
                    VasoactiveDose.Drug.fromName("重酒石酸去甲肾上腺素注射液"));
            assertEquals(VasoactiveDose.Drug.EPINEPHRINE,
                    VasoactiveDose.Drug.fromName("盐酸肾上腺素注射液"));
            assertEquals(VasoactiveDose.Drug.DOPAMINE,
                    VasoactiveDose.Drug.fromName("盐酸多巴胺注射液"));
            assertEquals(VasoactiveDose.Drug.DOBUTAMINE,
                    VasoactiveDose.Drug.fromName("多巴酚丁胺注射液"));
        }

        @Test
        @DisplayName("多巴酚丁胺不能被认成多巴胺——否则分值从固定 2 分变成按剂量升档")
        void dobutamineNotConfusedWithDopamine() {
            assertEquals(VasoactiveDose.Drug.DOBUTAMINE,
                    VasoactiveDose.Drug.fromName("盐酸多巴酚丁胺注射液"),
                    "「多巴酚丁胺」含「多巴胺」三字，判定顺序错就会误认");
        }

        @Test
        @DisplayName("去甲肾上腺素不能被认成肾上腺素")
        void norepinephrineNotConfusedWithEpinephrine() {
            assertEquals(VasoactiveDose.Drug.NOREPINEPHRINE,
                    VasoactiveDose.Drug.fromName("去甲肾上腺素"));
        }

        @Test
        @DisplayName("实测药名格式：带溶媒前缀的长串")
        void realWorldName() {
            assertEquals(VasoactiveDose.Drug.NOREPINEPHRINE,
                    VasoactiveDose.Drug.fromName(
                            "5%葡萄糖注射液 45ml+重酒石酸去甲肾上腺素注射液(XX)"));
        }

        @Test
        @DisplayName("无法识别返回 null，不默认成任何药")
        void unknownReturnsNull() {
            assertNull(VasoactiveDose.Drug.fromName("0.9%氯化钠注射液"));
            assertNull(VasoactiveDose.Drug.fromName(""));
            assertNull(VasoactiveDose.Drug.fromName(null));
        }
    }

    @Nested
    @DisplayName("浓度计算：用结构化字段，不解析药名")
    class Concentration {

        @Test
        @DisplayName("mg ÷ ml 转 µg/ml")
        void basic() {
            // 4mg 溶于 50ml = 80 µg/ml
            assertEquals(80.0, VasoactiveDose.concentrationFrom(4.0, 50.0), EPS);
            // 1mg 溶于 50ml = 20 µg/ml
            assertEquals(20.0, VasoactiveDose.concentrationFrom(1.0, 50.0), EPS);
        }

        @Test
        @DisplayName("药量或溶媒量缺失时返回 null，不猜")
        void missingInputs() {
            assertNull(VasoactiveDose.concentrationFrom(null, 50.0));
            assertNull(VasoactiveDose.concentrationFrom(4.0, null));
        }

        @Test
        @DisplayName("非正值返回 null——0 浓度会导致除零或荒谬剂量")
        void nonPositive() {
            assertNull(VasoactiveDose.concentrationFrom(0.0, 50.0));
            assertNull(VasoactiveDose.concentrationFrom(4.0, 0.0));
            assertNull(VasoactiveDose.concentrationFrom(-1.0, 50.0));
        }
    }

    @Nested
    @DisplayName("剂量折算：µg/kg/min = ml/h × µg/ml / 60 / kg")
    class Conversion {

        @Test
        @DisplayName("标准算例")
        void standard() {
            // 去甲 4mg/50ml = 80µg/ml，泵速 6ml/h，体重 60kg
            // 6 × 80 / 60 / 60 = 0.1333... µg/kg/min
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, 60.0);

            assertTrue(r.ok());
            assertEquals(0.1333333333, r.ugPerKgPerMin(), 1e-6);
        }

        @Test
        @DisplayName("体重越轻剂量越高——线性反比")
        void weightInverse() {
            var heavy = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, 80.0);
            var light = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, 40.0);

            assertEquals(2.0, light.ugPerKgPerMin() / heavy.ugPerKgPerMin(), 1e-6,
                    "体重减半，剂量翻倍");
        }

        @Test
        @DisplayName("零泵速是合法的：算得 0，不是缺项")
        void zeroSpeed() {
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 0.0, 80.0, 60.0);

            assertTrue(r.ok(), "泵速 0 是真实值（已停药），不能当缺项");
            assertEquals(0.0, r.ugPerKgPerMin(), EPS);
        }
    }

    @Nested
    @DisplayName("缺项时绝不兜底——这是与 doctor 侧 SOFA 的关键区别")
    class NoFallback {

        @Test
        @DisplayName("体重缺失返回失败结果，不代入默认 70kg")
        void weightMissing() {
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, null);

            assertFalse(r.ok());
            assertNull(r.ugPerKgPerMin());
            assertTrue(r.reason().contains("70kg"),
                    "原因须点明不得用默认体重兜底：" + r.reason());
        }

        @Test
        @DisplayName("浓度缺失返回失败结果")
        void concentrationMissing() {
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, null, 60.0);

            assertFalse(r.ok());
            assertTrue(r.reason().contains("浓度"), r.reason());
        }

        @Test
        @DisplayName("泵速缺失返回失败结果，并点明实测填充率")
        void speedMissing() {
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, null, 80.0, 60.0);

            assertFalse(r.ok());
            assertTrue(r.reason().contains("97.9"), "原因可附实测填充率便于判断影响面：" + r.reason());
        }

        @Test
        @DisplayName("药名无法识别返回失败结果")
        void drugUnknown() {
            var r = VasoactiveDose.convert(null, 6.0, 80.0, 60.0);

            assertFalse(r.ok());
            assertTrue(r.reason().contains("无法识别"), r.reason());
        }

        @Test
        @DisplayName("失败结果转成 SOFA 输入时得到 null，让上层记为缺项")
        void failedConvertsToNull() {
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, null);

            assertNull(r.toSofaVasopressor(),
                    "不能返回一个剂量为 0 的 Vasopressor——那会被当成「未用药」");
        }

        @Test
        @DisplayName("成功结果可转成 SOFA 输入")
        void successConverts() {
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, 60.0);

            var v = r.toSofaVasopressor();
            assertNotNull(v);
            assertEquals(SofaCalculator.Drug.NOREPINEPHRINE, v.drug());
            assertEquals(0.1333333333, v.doseUgPerKgPerMin(), 1e-6);
        }
    }

    @Nested
    @DisplayName("多药联用")
    class MultiDrug {

        private static VasoactiveDose.Result ok(VasoactiveDose.Drug d, double dose) {
            // 直接构造一个已折算好的结果：6ml/h × 80µg/ml / 60 / 60kg = 0.1333
            return VasoactiveDose.convert(d, 6.0, 80.0, 60.0);
        }

        @Test
        @DisplayName("多巴胺按 ÷100 折算成去甲当量")
        void dopamineScaled() {
            var nor = ok(VasoactiveDose.Drug.NOREPINEPHRINE, 0.1333);
            var dopa = ok(VasoactiveDose.Drug.DOPAMINE, 0.1333);

            Double norOnly = VasoactiveDose.norepinephrineEquivalent(List.of(nor));
            Double both = VasoactiveDose.norepinephrineEquivalent(List.of(nor, dopa));

            assertNotNull(norOnly);
            assertNotNull(both);
            // 多巴胺贡献只有 1/100
            assertEquals(norOnly + 0.1333333333 / 100.0, both, 1e-6);
        }

        @Test
        @DisplayName("多巴酚丁胺不计入去甲当量——它是强心药，无升压效应")
        void dobutamineExcluded() {
            var nor = ok(VasoactiveDose.Drug.NOREPINEPHRINE, 0.1333);
            var dob = ok(VasoactiveDose.Drug.DOBUTAMINE, 0.1333);

            Double norOnly = VasoactiveDose.norepinephrineEquivalent(List.of(nor));
            Double both = VasoactiveDose.norepinephrineEquivalent(List.of(nor, dob));

            assertEquals(norOnly, both, EPS);
        }

        @Test
        @DisplayName("dominant 取等效剂量最高的药，保留原始剂量供分档")
        void dominantPicksHighest() {
            var nor = ok(VasoactiveDose.Drug.NOREPINEPHRINE, 0.1333);
            var dopa = ok(VasoactiveDose.Drug.DOPAMINE, 0.1333);

            var d = VasoactiveDose.dominant(List.of(nor, dopa));

            assertNotNull(d);
            assertEquals(VasoactiveDose.Drug.NOREPINEPHRINE, d.drug(),
                    "多巴胺除以 100 后远低于去甲，应取去甲");
            assertEquals(0.1333333333, d.ugPerKgPerMin(), 1e-6,
                    "返原始剂量而非当量，供 SOFA 按该药自己的阈值定档");
        }

        @Test
        @DisplayName("选药按 SOFA 得分而非当量——当量最高不等于病情最重")
        void dominantByScoreNotEquivalent() {
            // 多巴胺 12 µg/kg/min → 当量 0.12，SOFA 3 分
            // 去甲  0.11 µg/kg/min → 当量 0.11，SOFA 4 分
            // 构造方式：剂量 × 60 × 60 / 80 = 泵速 ml/h
            var dopamine12 = VasoactiveDose.convert(
                    VasoactiveDose.Drug.DOPAMINE, 540.0, 80.0, 60.0);
            assertEquals(12.0, dopamine12.ugPerKgPerMin(), 1e-6);

            // 去甲 0.11：0.11 × 60 × 60 / 80 = 4.95 ml/h
            var nor011 = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 4.95, 80.0, 60.0);
            assertEquals(0.11, nor011.ugPerKgPerMin(), 1e-6);

            // 当量：多巴胺 12/100 = 0.12 > 去甲 0.11 —— 旧实现必然选中多巴胺得 3 分
            assertEquals(3, SofaCalculator.cardio(null, dopamine12.toSofaVasopressor()));
            assertEquals(4, SofaCalculator.cardio(null, nor011.toSofaVasopressor()));

            for (var order : List.of(
                    List.of(dopamine12, nor011),   // 多巴胺在前
                    List.of(nor011, dopamine12))) { // 去甲在前
                var chosen = VasoactiveDose.dominant(order);
                assertEquals(VasoactiveDose.Drug.NOREPINEPHRINE, chosen.drug(),
                        "必须选 SOFA 得分更高的去甲（4 分），而不是当量更高的多巴胺（3 分）");
                assertEquals(4, SofaCalculator.cardio(null, chosen.toSofaVasopressor()));
            }
        }

        @Test
        @DisplayName("当量相同时结果必须与源表行序无关")
        void dominantDeterministicOnTie() {
            // 多巴胺 5 → 当量 0.05、SOFA 2 分；去甲 0.05 → 当量 0.05、SOFA 3 分
            var dopa5 = VasoactiveDose.convert(VasoactiveDose.Drug.DOPAMINE, 225.0, 80.0, 60.0);
            var nor005 = VasoactiveDose.convert(VasoactiveDose.Drug.NOREPINEPHRINE, 2.25, 80.0, 60.0);
            assertEquals(5.0, dopa5.ugPerKgPerMin(), 1e-6);
            assertEquals(0.05, nor005.ugPerKgPerMin(), 1e-6);

            int a = SofaCalculator.cardio(null,
                    VasoactiveDose.dominant(List.of(dopa5, nor005)).toSofaVasopressor());
            int b = SofaCalculator.cardio(null,
                    VasoactiveDose.dominant(List.of(nor005, dopa5)).toSofaVasopressor());
            assertEquals(a, b,
                    "当量相同、得分不同时，旧实现取「先遇到的」，导致同一份数据两次重跑分期可能不同");
            assertEquals(3, a, "应取 3 分的去甲（得分更高）");
        }

        @Test
        @DisplayName("多药联用取最重档：多巴酚丁胺 2 分不能盖过去甲的 4 分")
        void dobutamineDoesNotOverridePressor() {
            var nor = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 9.0, 80.0, 60.0); // 0.2 → 4 分
            var dob = VasoactiveDose.convert(
                    VasoactiveDose.Drug.DOBUTAMINE, 9.0, 80.0, 60.0);     // 固定 2 分

            var chosen = VasoactiveDose.dominant(List.of(dob, nor));
            assertEquals(VasoactiveDose.Drug.NOREPINEPHRINE, chosen.drug(),
                    "多巴酚丁胺当量记为 0，旧实现下它不会被选中是对的；"
                            + "但若只按当量、且它排在最前，也需保证不压低分期");
            assertEquals(4, SofaCalculator.cardio(null, chosen.toSofaVasopressor()));
        }

        @Test
        @DisplayName("全部失败时返回 null，不返回 0")
        void allFailed() {
            var failed = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, null);

            assertNull(VasoactiveDose.norepinephrineEquivalent(List.of(failed)));
            assertNull(VasoactiveDose.dominant(List.of(failed)));
        }

        @Test
        @DisplayName("空列表与 null 都返回 null")
        void empty() {
            assertNull(VasoactiveDose.norepinephrineEquivalent(List.of()));
            assertNull(VasoactiveDose.norepinephrineEquivalent(null));
            assertNull(VasoactiveDose.dominant(List.of()));
            assertNull(VasoactiveDose.dominant(null));
        }
    }

    @Nested
    @DisplayName("与 SOFA 循环项衔接")
    class SofaIntegration {

        @Test
        @DisplayName("折算后的剂量能直接驱动 SOFA 循环项定档")
        void drivesSofa() {
            // 去甲 0.133 µg/kg/min > 0.1 -> 4 分
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 6.0, 80.0, 60.0);
            var v = r.toSofaVasopressor();

            assertEquals(4, SofaCalculator.cardio(80.0, v),
                    "剂量 >0.1 应为 4 分，且 MAP 正常不能降分");
        }

        @Test
        @DisplayName("低剂量去甲为 3 分")
        void lowDoseIsStage3() {
            // 1ml/h × 80 / 60 / 60 = 0.0222
            var r = VasoactiveDose.convert(
                    VasoactiveDose.Drug.NOREPINEPHRINE, 1.0, 80.0, 60.0);

            assertEquals(3, SofaCalculator.cardio(80.0, r.toSofaVasopressor()));
        }
    }
}

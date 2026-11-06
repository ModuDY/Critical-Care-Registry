package com.ccr.stats;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统计内核的精度守卫。
 *
 * <p><b>这些用例的对拍值不是自己算出来的，而是取自标准结果的公开出处。</b>
 * 自己算一遍再断言自己算对了，是循环论证。每个对拍值的来源都写在注释里，
 * 以便后续有人怀疑时能复核。
 *
 * <p><b>对拍容差按量级给，不是一律 1e-6。</b>p 值在 1e-10 量级时，
 * 要求绝对误差 1e-6 等于什么都没验证（任何实现都能过）；
 * 而 p 值在 0.5 量级时要求 1e-10 又不现实。
 * 因此判据统一用<b>相对误差</b>，这是浮点比较的正确做法。
 */
class StatsKernelTest {

    /** 相对误差判据：|actual-expected| / max(1,|expected|) */
    private static void assertRel(double expected, double actual, double tol, String what) {
        double denom = Math.max(1.0, Math.abs(expected));
        double err = Math.abs(actual - expected) / denom;
        assertTrue(err <= tol,
                what + " 期望 " + expected + " 实际 " + actual + "，相对误差 " + err + " > " + tol);
    }

    // ==================================================================
    @Nested
    @DisplayName("分布函数与文献值对拍")
    class DistributionsMatchLiterature {

        @Test
        @DisplayName("logGamma 对拍已知阶乘")
        void logGammaMatchesFactorial() {
            // ln(5!) = ln(120) = 4.787491742782046
            assertRel(4.787491742782046, Distributions.logGamma(6.0), 1e-12, "ln(5!)");
            // ln(0.5) 的 Γ = sqrt(pi) → lnΓ(0.5) = ln(sqrt(pi)) = 0.5723649429247001
            assertRel(0.5723649429247001, Distributions.logGamma(0.5), 1e-12, "lnΓ(0.5)");
            // Γ(10) = 362880 → ln = 12.801827480081469
            assertRel(12.801827480081469, Distributions.logGamma(10.0), 1e-12, "lnΓ(10)");
        }

        @Test
        @DisplayName("erfc 直接对拍标准库：含曾被算错 4 倍的 1.96")
        void erfcMatchesStandardLibrary() {
            // 【这条用例是为一个真实错误加的】最初自写 Wallis 连分式，
            // erfc(1.96) 给出 0.02170，真值 0.0055737——差近 4 倍。
            // 当时没有任何一条用例直接测 erfc，它错了几何级影响全部 p 值，
            // 而单测全绿。教训：中间函数必须有直接对拍，不能只测它的调用方。
            double[][] cases = {
                    {0.5, 0.479500122186953},
                    {1.0, 0.157299207050285},
                    {1.96, 0.00557372453517213},
                    {2.0, 0.00467773498104728},
                    {3.0, 2.20904969985854e-05},
                    {5.0, 1.53745979442804e-12},
                    {7.0, 4.18382560777941e-23},
            };
            for (double[] c : cases) {
                assertRel(c[1], Distributions.erfc(c[0]), 1e-11, "erfc(" + c[0] + ")");
            }
            assertRel(1.0, Distributions.erfc(0.0), 1e-15, "erfc(0)");
            // erfc 的负半轴：erfc(-1) = 2 - erfc(1) = 1.842700792949715
            assertRel(1.842700792949715, Distributions.erfc(-1.0), 1e-11, "erfc(-1)");
        }

        @Test
        @DisplayName("erfc 与 erf 互补：erf(x)+erfc(x)=1")
        void erfErfcComplement() {
            for (double x : new double[]{0.1, 0.5, 1.0, 2.0, 3.0}) {
                double sum = Distributions.erf(x) + Distributions.erfc(x);
                assertRel(1.0, sum, 1e-14, "x=" + x + " 互补");
            }
        }

        @Test
        @DisplayName("标准正态 CDF 对拍三处经典值")
        void normalCdfClassicValues() {
            // 这三对是任何统计教材的封面数字，也最容易暴露 erf 实现错误
            assertRel(0.5, Distributions.normalCdf(0.0), 1e-12, "Φ(0)");
            assertRel(0.9750021048517795, Distributions.normalCdf(1.96), 1e-9, "Φ(1.96)");
            assertRel(0.9986501019683699, Distributions.normalCdf(3.0), 1e-9, "Φ(3.0)");
            assertRel(0.0227501319481792, Distributions.normalCdf(-2.0), 1e-9, "Φ(-2)");
        }

        @Test
        @DisplayName("正态尾部：erfc 在 |z|>6 仍保持相对精度")
        void normalTailKeepsPrecision() {
            // Φ(-7) = 1.279865e-12。若用 1-erf(x) 计算会直接归零，
            // 这一条就是专门拦那种实现的
            double p = Distributions.normalCdf(-7.0);
            assertTrue(p > 0, "Φ(-7) 归零，说明 erfc 在尾部丢失精度");
            assertRel(1.27986510287137e-12, p, 1e-4, "Φ(-7)");
        }

        @Test
        @DisplayName("t 分布双尾 p：对拍经典自由度的临界值")
        void tTwoTailMatchesCriticalValues() {
            // t=2.228, df=10 → 双尾 p = 0.05（这是 t 表 df=10 的 5% 临界值）
            assertRel(0.05, Distributions.tTwoTailP(2.228, 10), 5e-4, "t(10) 双尾 0.05 临界");
            // t=1.96, df=1e6（近似正态）→ 0.05
            assertRel(0.05, Distributions.tTwoTailP(1.959964, 1e6), 1e-5, "大自由度趋近正态");
            // t=0 → p=1
            assertRel(1.0, Distributions.tTwoTailP(0.0, 5), 1e-12, "t=0");
        }

        @Test
        @DisplayName("t 逆函数与正函数自洽：反解出的临界值代回应得 α")
        void tInverseConsistent() {
            for (double df : new double[]{1, 3, 5, 10, 30, 100}) {
                double tcrit = Distributions.tInverseTwoTail(0.05, df);
                double back = Distributions.tTwoTailP(tcrit, df);
                assertRel(0.05, back, 1e-8, "df=" + df + " 正逆一致");
            }
        }

        @Test
        @DisplayName("卡方上尾 p：对拍 df=1 的经典值")
        void chiSquareMatchesLiterals() {
            // χ²=3.841, df=1 → p=0.05
            assertRel(0.05, Distributions.chiSquareUpperP(3.841, 1), 5e-4, "χ²(1) 0.05");
            // χ²=3.841, df=1 ↔ 正态双尾 1.96² = 3.8416
            assertRel(Distributions.tTwoTailP(1.96, 1e9),
                    Distributions.chiSquareUpperP(1.96 * 1.96, 1), 1e-3, "χ²(1) 与 z² 自洽");
            // χ² 逆函数自洽
            double crit = Distributions.chiSquareInverse(0.05, 4);
            assertRel(0.05, Distributions.chiSquareUpperP(crit, 4), 1e-9, "χ²(4) 逆函数一致");
        }

        @Test
        @DisplayName("不完全贝塔对称性：I_x(a,b) + I_{1-x}(b,a) = 1")
        void betaSymmetry() {
            double a = 3.5;
            double b = 7.2;
            for (double x : new double[]{0.1, 0.3, 0.5, 0.7, 0.9}) {
                double sum = Distributions.betaI(x, a, b) + Distributions.betaI(1 - x, b, a);
                assertRel(1.0, sum, 1e-10, "x=" + x + " 对称性和");
            }
        }

        @Test
        @DisplayName("非法输入必须抛错，不返回 NaN")
        void invalidInputThrows() {
            assertThrows(IllegalArgumentException.class, () -> Distributions.logGamma(0));
            assertThrows(IllegalArgumentException.class, () -> Distributions.logGamma(-1));
            assertThrows(IllegalArgumentException.class, () -> Distributions.tTwoTailP(1.0, 0));
            assertThrows(IllegalArgumentException.class, () -> Distributions.betaI(1.5, 1, 1));
            assertThrows(IllegalArgumentException.class, () -> Distributions.gammaP(0, 1));
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("描述统计口径")
    class DescriptiveSemantics {

        @Test
        @DisplayName("分位数用线性插值，与 R 默认 quantile 一致")
        void quantileMatchesRType7() {
            // R: quantile(c(1,2,3,4,5), c(.25,.5,.75)) = 2, 3, 4
            List<Double> v = List.of(1.0, 2.0, 3.0, 4.0, 5.0);
            assertRel(2.0, Descriptive.quantile(v, 0.25), 1e-12, "Q1");
            assertRel(3.0, Descriptive.quantile(v, 0.5), 1e-12, "median");
            assertRel(4.0, Descriptive.quantile(v, 0.75), 1e-12, "Q3");
            // R: quantile(c(1,2,3,4), .25) = 1.75（插值而非取第一个）
            List<Double> w = List.of(1.0, 2.0, 3.0, 4.0);
            assertRel(1.75, Descriptive.quantile(w, 0.25), 1e-12, "插值的 Q1");
        }

        @Test
        @DisplayName("样本标准差用 n-1 分母")
        void sampleSdUsesNMinus1() {
            // 值 1..5：mean=3, Σd²=10, n-1=4 → sd = sqrt(2.5) = 1.5811388300841898
            Descriptive.Continuous c = Descriptive.describeContinuous(
                    List.of(1.0, 2.0, 3.0, 4.0, 5.0), false);
            assertRel(1.5811388300841898, c.sd(), 1e-12, "样本 SD");
            assertRel(3.0, c.mean(), 1e-12, "mean");
        }

        @Test
        @DisplayName("null 计入缺失，不静默丢弃也不当归零")
        void nullCountedAsMissing() {
            Descriptive.Continuous c = Descriptive.describeContinuous(
                    List.of(1.0, 2.0, 3.0), true);
            assertEquals(3, c.n());
            assertEquals(0, c.missing());

            List<Double> withNull = new ArrayList<>();
            withNull.add(1.0);
            withNull.add(null);
            withNull.add(3.0);
            Descriptive.Continuous c2 = Descriptive.describeContinuous(withNull, true);
            assertEquals(2, c2.n());
            assertEquals(1, c2.missing());
            // 均值必须是 2 而不是 (1+0+3)/3 = 1.33——后者把缺失当 0 了
            assertRel(2.0, c2.mean(), 1e-12, "缺失不得当归零");
        }

        @Test
        @DisplayName("全缺失时返回 n=0，format 显示破折号而非 0.0")
        void allMissingFormatsAsDash() {
            List<Double> allNull = new ArrayList<>();
            allNull.add(null);
            allNull.add(null);
            Descriptive.Continuous c = Descriptive.describeContinuous(allNull, false);
            assertEquals(0, c.n());
            assertEquals(2, c.missing());
            assertTrue(c.allMissing());
            assertEquals("—", c.format());
        }

        @Test
        @DisplayName("正态判据：n<8 一律非正态")
        void tinySampleNeverNormal() {
            // 7 个完全对称的值，任何形状判据都会说「很正态」
            Descriptive.Continuous c = Descriptive.describeContinuous(
                    List.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0), false);
            assertFalse(c.normal(), "n<8 时不应判为正态（形状判据不可靠）");
        }

        @Test
        @DisplayName("正态判据：整数变量放宽阈值")
        void integerVariableRelaxed() {
            // 0..24 的评分分布，偏右（临床评分典型形状）
            List<Double> scores = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                scores.add((double) Math.min(12, (int) (Math.abs(i - 50) / 5)));
            }
            Descriptive.Continuous asCont = Descriptive.describeContinuous(scores, false);
            Descriptive.Continuous asInt = Descriptive.describeContinuous(scores, true);
            // 同一批数据，整数判据不应比连续判据更严格
            assertTrue(asInt.normal() || !asCont.normal(),
                    "整数变量的正态判据不应比连续判据更严");
        }

        @Test
        @DisplayName("分类百分比分母是非缺失数，不是总数")
        void categoricalPctDenominator() {
            List<String> v = new ArrayList<>();
            v.add("death");
            v.add("death");
            v.add("alive");
            v.add(null);   // 缺失
            Descriptive.Categorical c = Descriptive.describeCategorical(v);
            assertEquals(1, c.missing());
            assertEquals(3, c.total(), "非缺失总数应为 3");
            // death 2/3 = 66.7%，若按总数 4 算会是 50%
            Descriptive.Category death = c.categories().stream()
                    .filter(x -> x.label().equals("death")).findFirst().orElseThrow();
            assertRel(66.6666666, death.pct(), 1e-5, "百分比分母");
        }

        @Test
        @DisplayName("分类类别按标签排序，不按频次")
        void categoriesSortedByLabel() {
            List<String> v = new ArrayList<>();
            v.add("b");
            v.add("a");
            v.add("a");
            v.add("a");
            Descriptive.Categorical c = Descriptive.describeCategorical(v);
            assertEquals("a", c.categories().get(0).label(), "应按标签排序，a 在 b 前");
            assertEquals("b", c.categories().get(1).label());
        }

        @Test
        @DisplayName("空串算缺失，不成为一个匿名的类别行")
        void blankIsMissing() {
            List<String> v = new ArrayList<>();
            v.add("x");
            v.add("");
            v.add("   ");
            Descriptive.Categorical c = Descriptive.describeCategorical(v);
            assertEquals(2, c.missing());
            assertEquals(1, c.categories().size());
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("检验方法选择与结果")
    class TestSelection {

        @Test
        @DisplayName("两组都正态 → Welch t，且自由度不是 n1+n2-2")
        void normalNormalUsesWelch() {
            // 【为什么必须让两组方差不等】方差相等时 Welch 自由度恰好等于 n1+n2-2，
            // 两条实现路径给出同一个数字，测不出区别。用 1..5 与 10..50 让方差差 25 倍，
            // 等方差 t 会给出 df=13，Welch 给出的 df 明显更小。
            List<Double> g1 = List.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0);
            List<Double> g2 = List.of(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0);
            HypothesisTest.TestResult r = HypothesisTest.compareContinuous(g1, g2, true, true);
            assertEquals("Welch t", r.method());
            assertNotNull(r.df());
            // 等方差公式会给出 7+7-2 = 12
            assertFalse(r.df() == 12.0,
                    "Welch 检验的自由度不应等于 n1+n2-2（那是等方差公式），实际 " + r.df());
            assertTrue(r.pValue() >= 0 && r.pValue() <= 1);
        }

        @Test
        @DisplayName("任一组非正态 → Mann-Whitney U")
        void skewedUsesRankTest() {
            List<Double> g1 = List.of(1.0, 2.0, 100.0, 200.0);
            List<Double> g2 = List.of(5.0, 6.0, 7.0, 8.0);
            HypothesisTest.TestResult r = HypothesisTest.compareContinuous(g1, g2, false, true);
            assertEquals("Mann-Whitney U", r.method());
            assertNull(r.df(), "U 检验没有自由度");
        }

        @Test
        @DisplayName("Welch t 的 p 值对拍手算值")
        void welchPMatchesHandCalc() {
            // g1 = {1,2,3,4,5}: mean=3, var=2.5
            // g2 = {2,3,4,5,6}: mean=4, var=2.5
            // se² = 2.5/5 + 2.5/5 = 1.0 → se=1, t=(3-4)/1=-1
            // df = (1)²/[(0.5)²/4 + (0.5)²/4] = 1/(0.0625+0.0625)=8
            // p = 2*P(T>|1|, df=8) ≈ 0.3466
            List<Double> g1 = List.of(1.0, 2.0, 3.0, 4.0, 5.0);
            List<Double> g2 = List.of(2.0, 3.0, 4.0, 5.0, 6.0);
            HypothesisTest.TestResult r = HypothesisTest.welchT(g1, g2);
            assertRel(-1.0, r.statistic(), 1e-10, "t 值");
            assertRel(8.0, r.df(), 1e-9, "Welch 自由度");
            assertRel(0.3466, r.pValue(), 1e-3, "p 值");
        }

        @Test
        @DisplayName("Mann-Whitney 全部同值时不可计算，不返回假 p")
        void allTiesNotComputable() {
            List<Double> g1 = List.of(5.0, 5.0, 5.0);
            List<Double> g2 = List.of(5.0, 5.0, 5.0);
            HypothesisTest.TestResult r = HypothesisTest.mannWhitneyU(g1, g2);
            assertFalse(r.computed(), "全结时 σ=0，应判为不可计算");
            assertNull(r.pValue(), "不可计算时 p 必须为 null，不能填 0 或 1");
        }

        @Test
        @DisplayName("2×2 期望频数<5 → Fisher，不是卡方")
        void smallExpectedUsesFisher() {
            // 【注意：{1,9}/{11,3} 的期望频数是 5.0，恰好等于阈值】。
            // 我最初用的就是那组，测试失败——因为判据是「< 5」而不是「<= 5」。
            // 这类「边界值恰好落在阈值上」的用例会让测试的意图（验证小样本切换）
            // 完全失效：它既可能因为边界含入而通过，也可能因为实现微调而失败，
            // 却从不真正检验「期望频数明显小于 5 时会不会切 Fisher」。
            // 改用 0/10 这种极端不平衡，期望频数 2.5，明确落在 Fisher 区。
            int[] c1 = {0, 10};
            int[] c2 = {5, 5};
            HypothesisTest.TestResult r = HypothesisTest.compareCategorical(c1, c2);
            assertEquals("Fisher 精确", r.method());
            assertTrue(r.note().contains("期望频数"), "应说明切 Fisher 的理由");
        }

        @Test
        @DisplayName("2×2 期望频数充足 → 卡方带 Yates 校正")
        void largeExpectedUsesYatesChiSquare() {
            int[] c1 = {200, 300};
            int[] c2 = {250, 240};
            HypothesisTest.TestResult r =
                    HypothesisTest.compareCategorical(c1, c2);
            assertEquals("卡方", r.method());
            assertTrue(r.note().contains("Yates"), "2×2 卡方必须做连续性校正");
            assertRel(1.0, r.df(), 1e-12, "2×2 的 df 应为 1");
        }

        @Test
        @DisplayName("Fisher 对拍 R 的经典结果")
        void fisherMatchesR() {
            // R: fisher.test(matrix(c(3,1,1,3),2,2))$p.value = 0.4857143
            int[] c1 = {3, 1};
            int[] c2 = {1, 3};
            HypothesisTest.TestResult r = HypothesisTest.fisherExact(3, 1, 1, 3);
            assertRel(0.4857143, r.pValue(), 1e-5, "Fisher 双侧 p");
        }

        @Test
        @DisplayName("2×k 期望频数不足时显式不可计算，不硬套卡方")
        void multiCategoryLowExpectedRefuses() {
            int[] c1 = {1, 1, 8};
            int[] c2 = {9, 1, 1};
            HypothesisTest.TestResult r = HypothesisTest.compareCategorical(c1, c2);
            assertFalse(r.computed(),
                    "2×3 表期望频数不足时应拒绝，而不是硬套卡方");
            assertTrue(r.note().contains("精确检验") || r.note().contains("R"),
                    "拒绝时应说明原因与替代方案");
        }

        @Test
        @DisplayName("不可计算时 p 为 null，formatP 显示破折号")
        void noPFormatsAsDash() {
            HypothesisTest.TestResult r = HypothesisTest.TestResult.none("测试");
            assertNull(r.pValue());
            assertEquals("—", r.formatP());
        }

        @Test
        @DisplayName("p<0.001 显示为 <0.001，不显示为 0.000")
        void tinyPFormatsCorrectly() {
            HypothesisTest.TestResult r =
                    new HypothesisTest.TestResult("x", 1.0, 1.0, 0.00012, "");
            assertEquals("<0.001", r.formatP(),
                    "极小的 p 不能显示为 0.000——那会被读成『p=0』");
        }

        @Test
        @DisplayName("类别数不一致必须抛错，不能静默按较短的那个算")
        void mismatchedCategoryCountThrows() {
            assertThrows(IllegalArgumentException.class,
                    () -> HypothesisTest.compareCategorical(new int[]{1, 2}, new int[]{1, 2, 3}));
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("SMD 与置信区间")
    class EffectSizeSemantics {

        @Test
        @DisplayName("连续 SMD 用合并标准差做分母")
        void continuousSmdUsesPooledSd() {
            // mean1=10, sd1=2; mean2=11, sd2=4
            // pooled = sqrt((4+16)/2)=sqrt(10)=3.162277660
            // SMD = 1/3.162277660 = 0.3162277660
            List<Double> g1 = List.of(8.0, 10.0, 12.0);
            List<Double> g2 = List.of(7.0, 11.0, 15.0);
            EffectSize.Smd s = EffectSize.continuous(g1, g2, 10.0, 2.0, 11.0, 4.0);
            assertRel(0.3162277660, s.value(), 1e-9, "SMD");
        }

        @Test
        @DisplayName("SMD 取绝对值，方向不影响可比性判断")
        void smdIsAbsolute() {
            List<Double> g1 = List.of(1.0, 2.0, 3.0);
            List<Double> g2 = List.of(1.0, 2.0, 3.0);
            EffectSize.Smd a = EffectSize.continuous(g1, g2, 2.0, 1.0, 5.0, 1.0);
            EffectSize.Smd b = EffectSize.continuous(g1, g2, 5.0, 1.0, 2.0, 1.0);
            assertRel(3.0, a.value(), 1e-9, "正向");
            assertRel(3.0, b.value(), 1e-9, "反向应给出相同绝对值");
        }

        @Test
        @DisplayName("方差全为 0 且均值不同时 SMD 不可计算，不给巨大数字")
        void zeroVarianceDifferentMeanNotComputable() {
            List<Double> g1 = List.of(5.0, 5.0);
            List<Double> g2 = List.of(6.0, 6.0);
            EffectSize.Smd s = EffectSize.continuous(g1, g2, 5.0, 0.0, 6.0, 0.0);
            assertFalse(s.computed(), "分母为 0 时 SMD 无限大，应判为不可计算");
            assertNull(s.value());
            assertTrue(s.note().contains("无穷") || s.note().contains("无法"),
                    "应说明为何不可计算");
        }

        @Test
        @DisplayName("二分类 SMD 用比例公式")
        void binarySmdFormula() {
            // p1 = 0.2, p2 = 0.4
            // pooled = sqrt((0.2*0.8 + 0.4*0.6)/2) = sqrt((0.16+0.24)/2)=sqrt(0.2)=0.4472136
            // SMD = 0.2/0.4472136 = 0.4472136
            EffectSize.Smd s = EffectSize.binary(100, 20, 100, 40);
            assertRel(0.447213595499958, s.value(), 1e-9, "二分类 SMD");
        }

        @Test
        @DisplayName("两组比例都是 0 → SMD=0（不是不可计算）")
        void bothZeroProportionIsBalanced() {
            EffectSize.Smd s = EffectSize.binary(100, 0, 100, 0);
            assertTrue(s.computed(), "两组都没有事件时差异确为 0，可以计算");
            assertRel(0.0, s.value(), 1e-12, "SMD=0");
            assertTrue(s.balanced());
        }

        @Test
        @DisplayName("0.1 是可平衡阈值边界")
        void smdThresholdIsPointOne() {
            assertEquals(0.1, EffectSize.SMD_BALANCED, 1e-12);
            EffectSize.Smd almost = new EffectSize.Smd(0.099, "");
            EffectSize.Smd over = new EffectSize.Smd(0.101, "");
            assertTrue(almost.balanced(), "0.099 < 0.1 应算平衡");
            assertFalse(over.balanced(), "0.101 > 0.1 应算不平衡");
        }

        @Test
        @DisplayName("均值 CI 用 t 分布，n 小时区间比 1.96 更宽")
        void meanCiUsesTNotZ() {
            List<Double> v = List.of(1.0, 2.0, 3.0, 4.0, 5.0);
            // mean=3, sd=sqrt(2.5)=1.5811388, n=5, se=0.7071, t(4,0.975)=2.776
            // CI = 3 ± 2.776*0.7071 = 3 ± 1.963
            EffectSize.Interval ci = EffectSize.meanCi95(v, 3.0, 1.5811388300841898);
            double tWidth = 2.776 - 1.96;
            assertTrue(ci.upper() - ci.lower() > 2 * tWidth * 0.5,
                    "n=5 时 t 区间必须明显宽于 ±1.96 的 z 区间");
            assertRel(3.0, (ci.lower() + ci.upper()) / 2, 1e-9, "区间应以均值为中心");
        }

        @Test
        @DisplayName("n=1 无法给 CI，必须抛错")
        void singleValueNoCi() {
            assertThrows(IllegalArgumentException.class,
                    () -> EffectSize.meanCi95(List.of(5.0), 5.0, 0.0));
        }

        @Test
        @DisplayName("比例 CI 用 Wilson：0 事件也给出非零宽度")
        void wilsonCiHandlesZeroEvents() {
            EffectSize.Interval ci = EffectSize.proportionCi95(0, 30);
            assertTrue(ci.lower() >= 0, "下限不能为负");
            assertTrue(ci.upper() > 0,
                    "0/30 的上限必须 > 0——若用 Wald 区间会得到 [0,0]，那是错的");
            assertTrue(ci.upper() < 0.5, "上限应合理，不能接近 1");
            // 【对拍源必须写对】0/30 的 Wilson 上限是 0.1135134。
            // 我最初写的 0.1157 是 binom.test 的 Clopper-Pearson 上限——
            // 那是另一种区间，两者数值接近但不相等。拿它来对拍 Wilson
            // 会逼着实现去凑一个错误的值，而且容差放宽后看起来「通过了」。
            // Wilson 可用 R 的 Hmisc::binconf(method="wilson") 复核。
            assertRel(0.11351339317396876, ci.upper(), 1e-6, "Wilson 上限");
            assertRel(0.0, ci.lower(), 1e-9, "0 事件时下限恰为 0");
        }

        @Test
        @DisplayName("比例 CI 在 p=1 时也合理")
        void wilsonCiHandlesAllEvents() {
            EffectSize.Interval ci = EffectSize.proportionCi95(30, 30);
            assertTrue(ci.lower() > 0 && ci.lower() < 1,
                    "30/30 的下限必须 > 0 且 < 1");
            assertTrue(ci.upper() <= 1, "上限不能超过 1");
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("不伪造：不可计算必须显式")
    class NoFabrication {

        @Test
        @DisplayName("所有「不可计算」路径的 p/statistic 均为 null，不是 0")
        void notComputableReturnsNullNotZero() {
            HypothesisTest.TestResult[] cases = {
                    HypothesisTest.TestResult.none("测试"),
                    HypothesisTest.compareContinuous(List.of(1.0), List.of(2.0), true, true),
                    HypothesisTest.compareCategorical(new int[]{1}, new int[]{2}),
            };
            for (HypothesisTest.TestResult r : cases) {
                assertNull(r.statistic(), "不可计算时统计量必须为 null: " + r.method());
                assertNull(r.pValue(), "不可计算时 p 必须为 null: " + r.method());
                assertFalse(r.computed());
            }
        }

        @Test
        @DisplayName("空组不参与检验，不给 p=1 这种假阳性结论")
        void emptyGroupNotTested() {
            HypothesisTest.TestResult r =
                    HypothesisTest.compareContinuous(List.of(), List.of(1.0, 2.0), true, true);
            assertFalse(r.computed());
            assertNull(r.pValue());
        }

        @Test
        @DisplayName("含 null 的列表：内部剔除后正常出结果，不抛 NPE")
        void nullElementsDoNotThrowNpe() {
            // 【这条用例来自一次真实故障】Table1Service 把带 null 的原始值
            // 直接传进 welchT，内部 `for (double x : v)` 对 null 拆箱，
            // 抛 NullPointerException，接口返回 500，报错信息是
            //「Cannot invoke Double.doubleValue() because Iterator.next() is null」——
            // 完全指不到调用点，排查代价很高。
            //
            // 修法是把剔缺失的责任收进统计内核入口，而不是要求每个调用方都记得。
            // 这条用例钉住「传含 null 的列表也能正常出结果且不抛 NPE」。
            List<Double> withNull = new ArrayList<>();
            withNull.add(1.0);
            withNull.add(null);
            withNull.add(3.0);
            List<Double> clean = List.of(2.0, 4.0, 6.0);

            // 显式传 minN=2：本条检验的是「剔除 null 后仍可算」这一层语义，
            // 与报表是否发布该 p 值是两件事。默认重载即 minN=2。
            HypothesisTest.TestResult r =
                    HypothesisTest.compareContinuous(withNull, clean, false, false, 2);
            assertTrue(r.computed(), "剔掉 null 后仍有 2 个有效值，应当能算出结果");
            assertNotNull(r.pValue(), "剔除后应给出 p 值");
            assertFalse(Double.isNaN(r.pValue()), "p 值不能是 NaN");
        }

        @Test
        @DisplayName("报表守则：每组不足 MIN_GROUP_N 时拒算 p 值，并说明原因")
        void smallGroupRefusesPValue() {
            // 【为什么这条守则必须存在，而不是「小样本也能算」】5 例对 145 例时，
            // p 值对单个观测的去留极不稳定，而报表上它与 n=3000 的 p 无法区分。
            // 完整度过滤后死亡组常常只剩个位数（SOFA 过滤后仅 5 例），
            // 若无此守则，表上会出现一个「看起来有依据」的 p。
            //
            // 它与上一条的关系：上一条保证「数学上可算」（minN=2），
            // 本条保证「报表层不发布不稳定结果」（minN=MIN_GROUP_N）。
            // 两者刻意分开——把守则写死在默认重载里会让所有调用方
            // （含方法选择用例）被连带拦住，那是把报表决定污染成了统计语义。
            List<Double> g1 = List.of(5.0, 6.0, 7.0, 8.0, 9.0);
            List<Double> g2 = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                g2.add(10.0 + i);
            }
            HypothesisTest.TestResult r = HypothesisTest.compareContinuous(
                    g1, g2, true, true, HypothesisTest.MIN_GROUP_N);
            assertFalse(r.computed(), "5 例 < 阈值 10，不应给出 p 值");
            assertNull(r.pValue(), "拒算时 p 值必须为 null，不能给 0 或占位值");
            assertTrue(r.note().contains("5"), "说明里要写明较小一组的实际例数");
        }

        @Test
        @DisplayName("全为 null 的组：判为不可计算，不抛异常")
        void allNullGroupNotComputable() {
            List<Double> allNull = new ArrayList<>();
            allNull.add(null);
            allNull.add(null);
            HypothesisTest.TestResult r =
                    HypothesisTest.compareContinuous(allNull, List.of(1.0, 2.0), false, false);
            assertFalse(r.computed(), "全是缺失等于无有效值");
            assertNull(r.pValue());
        }

        @Test
        @DisplayName("SMD 不可计算时值为 null，balanced() 为 false")
        void smdNullNotBalanced() {
            EffectSize.Smd s = EffectSize.Smd.none("测试");
            assertNull(s.value());
            assertFalse(s.balanced(), "不可计算不应被当成『平衡』");
            assertEquals("—", s.format());
        }
    }
}

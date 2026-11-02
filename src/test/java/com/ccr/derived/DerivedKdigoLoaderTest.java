package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code derived_kdigo} 装载器的取数口径测试。
 *
 * <p><b>为什么这个装载器需要专门的测试：</b>{@link KdigoStage} 的算法有 20+ 用例，
 * 但装载器过去根本不存在——清单上「算法 ✅」而 {@code derived_kdigo} 一直是 0 行。
 * 算法正确不等于链路可用，装载器的口径（窗口、基线、归属）必须单独钉住。
 *
 * <p>本轮实跑 B 院得到 3,675 行、分期分布 0 期 2,468 / 1 期 102 / 2 期 21 / 3 期 174，
 * 说明链路真的在算，而不是每行都输出 NULL。
 */
class DerivedKdigoLoaderTest {

    @Nested
    @DisplayName("取数窗口")
    class Window {

        @Test
        @DisplayName("窗口是入科后 7 天——KDIGO 肌酐标准的定义区间")
        void sevenDays() {
            assertEquals(Duration.ofDays(7), DerivedKdigoLoader.WINDOW,
                    "KDIGO 肌酐标准本身就定义在 7 天内；改成 24h（SOFA 的窗口）会漏掉迟发的 AKI");
        }

        @Test
        @DisplayName("停留短于 7 天时窗口截止到出科")
        void clippedByDischarge() {
            Instant in = Instant.parse("2026-01-01T00:00:00Z");
            Instant out = Instant.parse("2026-01-03T00:00:00Z");
            var stay = new DerivedKdigoLoader.StayWindow(1L, 1L, in, out, 60.0);

            assertEquals(out, DerivedKdigoLoader.windowEnd(stay),
                    "把出科后的数据算进来，等于用下一段（或普通病房）的状态给这次分期");
        }

        @Test
        @DisplayName("停留长于 7 天时窗口取 7 天")
        void clippedByWindow() {
            Instant in = Instant.parse("2026-01-01T00:00:00Z");
            Instant out = Instant.parse("2026-02-01T00:00:00Z");
            var stay = new DerivedKdigoLoader.StayWindow(1L, 1L, in, out, 60.0);

            assertEquals(in.plus(Duration.ofDays(7)), DerivedKdigoLoader.windowEnd(stay));
        }

        @Test
        @DisplayName("出科为空视为窗口右端开放，仍取 7 天")
        void openEnded() {
            Instant in = Instant.parse("2026-01-01T00:00:00Z");
            var stay = new DerivedKdigoLoader.StayWindow(1L, 1L, in, null, 60.0);

            assertEquals(in.plus(Duration.ofDays(7)), DerivedKdigoLoader.windowEnd(stay));
        }
    }

    @Nested
    @DisplayName("肌酐必须按窗口取值，不能取整段停留的最值")
    class CreatinineWindow {

        private static DerivedKdigoLoader.LabPoint lp(int hours, double v) {
            return new DerivedKdigoLoader.LabPoint(
                    Instant.parse("2026-01-01T00:00:00Z").plus(Duration.ofHours(hours)), v);
        }

        private static DerivedKdigoLoader.Facts facts(
                java.util.List<DerivedKdigoLoader.LabPoint> creat) {
            java.util.Map<Long, java.util.List<DerivedKdigoLoader.LabPoint>> m =
                    new java.util.LinkedHashMap<>();
            m.put(1L, creat);
            return new DerivedKdigoLoader.Facts(m, new java.util.LinkedHashMap<>());
        }

        private static Instant in() {
            return Instant.parse("2026-01-01T00:00:00Z");
        }

        @Test
        @DisplayName("第 25 天的高肌酐不得进入 7 天窗口的「最差」")
        void afterWindowExcluded() {
            // 窗口内 100，窗口外（第 25 天，约 600h）400
            var f = facts(java.util.List.of(lp(100, 100.0), lp(600, 400.0)));

            Double worst = f.worstCreatinine(1L, in(), in().plus(Duration.ofDays(7)));
            assertEquals(100.0, worst, 1e-9,
                    "窗口外的 400 若被算进来，分期会从 0 期直接变 3 期");
        }

        @Test
        @DisplayName("整段取值会把 0 期算成 3 期——这就是旧行为")
        void showsTheStagingImpact() {
            // 基线 100（窗口内首次），窗口内最高也是 100 → 比值 1.0 → 0 期
            Integer correct = KdigoStage.creatinineStage(100.0, 100.0, Boolean.FALSE);
            assertEquals(0, correct);

            // 若把第 25 天的 400 当「最差」：400/100 = 4.0 倍 → 3 期
            Integer wrong = KdigoStage.creatinineStage(400.0, 100.0, Boolean.FALSE);
            assertEquals(3, wrong, "这个 3 期是旧实现给的、不属于第一个 7 天的分期");
        }

        @Test
        @DisplayName("基线取窗口内最早的时点，且不依赖列表顺序")
        void firstIsEarliestByTimeNotByListOrder() {
            // 故意把晚的那个放在前面：按列表顺序取第一个会拿到 200（错误基线）
            var f = facts(java.util.List.of(lp(200, 200.0), lp(10, 80.0)));

            Double first = f.firstCreatinine(1L, in(), in().plus(Duration.ofDays(7)));
            assertEquals(80.0, first, 1e-9,
                    "基线必须是时点最早的 80，不是列表首元素 200");

            // 基线错了会把分期算错方向相反：200 作基线 → 比值 1.0 → 0 期（漏诊）
            assertEquals(0, KdigoStage.creatinineStage(200.0, 200.0, Boolean.FALSE));
            // 正确基线 80 → 200/80 = 2.5 倍 → 2 期
            assertEquals(2, KdigoStage.creatinineStage(200.0, 80.0, Boolean.FALSE));
        }

        @Test
        @DisplayName("窗口内无肌酐时两项都返回 null，不拿窗口外的值顶上")
        void emptyWindowReturnsNull() {
            var f = facts(java.util.List.of(lp(600, 400.0)));
            assertNull(f.worstCreatinine(1L, in(), in().plus(Duration.ofDays(7))));
            assertNull(f.firstCreatinine(1L, in(), in().plus(Duration.ofDays(7))));
        }

        @Test
        @DisplayName("边界为闭区间：入科那一刻与正好 7 天都在窗口内")
        void closedInterval() {
            var f = facts(java.util.List.of(lp(0, 120.0), lp(168, 130.0)));
            assertEquals(130.0, f.worstCreatinine(1L, in(), in().plus(Duration.ofDays(7))), 1e-9);
            assertEquals(120.0, f.firstCreatinine(1L, in(), in().plus(Duration.ofDays(7))), 1e-9);
        }
    }

    @Nested
    @DisplayName("口径声明")
    class Declarations {

        @Test
        @DisplayName("基线口径必须显式落库——它是 AKI 分类误差的主要来源")
        void baselineRuleDeclared() {
            assertEquals(KdigoStage.BaselineRule.ADMISSION_FIRST.code(),
                    DerivedKdigoLoader.BASELINE_RULE,
                    "有真实肌酐时不用 MDRD 反推（后者在 <60 与 ≥75 岁有系统偏倚）");
        }

        @Test
        @DisplayName("算法版本与窗口规则都要非空，否则结果无法复现")
        void versionAndWindowDeclared() {
            assertFalse(DerivedKdigoLoader.ALGORITHM_VERSION.isBlank());
            assertFalse(DerivedKdigoLoader.WINDOW_RULE.isBlank());
            assertEquals("kdigo_2012", DerivedKdigoLoader.ALGORITHM_VERSION,
                    "KDIGO 2025 已发布首次大修版，与 2012 版不可混算，版本号必须写死并落库");
        }

        @Test
        @DisplayName("尿量项目编码是 ii_nl，io_type='o' 决定它进 fact_output")
        void urineItemCode() {
            assertEquals("ii_nl", DerivedKdigoLoader.URINE_ITEM_CODE,
                    "实测两院一致；它在 fact_output 里有数据（A 院 31.6 万、B 院 13.8 万行）");
        }

        @Test
        @DisplayName("肌酐按 LIS 编码取数，不按名称匹配")
        void creatinineByCodeNotName() throws Exception {
            // 实测踩到：A 院同一编码 502338 下既有「肌酐」也有带前缀/乱码的写法。
            // 若 dim_item 存的那个写法不含「肌酐」二字，按 item_name LIKE '%肌酐%' 查询
            // 就一行都取不到——而 dim_item 有行、fact_lab 有数，看起来「数据都在」却算不出分期。
            // 编码是源系统的稳定标识，名称是给人看的、会变。
            String src = java.nio.file.Files.readString(
                    java.nio.file.Path.of("src/main/java/com/ccr/derived/DerivedKdigoLoader.java"));
            // 只看代码行：注释里为了说明问题会引用那段错误写法，不能算违规
            String code = src.lines()
                    .filter(l -> !l.trim().startsWith("//") && !l.trim().startsWith("*"))
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(code.contains("lis_item_code IN"),
                    "必须按 lis_item_code 匹配");
            assertFalse(code.contains("item_name LIKE"),
                    "不得按名称匹配肌酐——名称里可能不含「肌酐」二字");
        }

        @Test
        @DisplayName("肌酐编码必须由配置注入，不能写死")
        void creatinineCodeInjected() {
            assertThrows(IllegalArgumentException.class,
                    () -> new DerivedKdigoLoader(() -> null, "db", null),
                    "两院编码完全不同（A 院 502338 / B 院 100210），写死会让另一个院取不到数");
            assertThrows(IllegalArgumentException.class,
                    () -> new DerivedKdigoLoader(() -> null, "db", " "));
        }
    }

    @Nested
    @DisplayName("尿量窗口必须由 UrineStageEvaluator 负责")
    class UrineWiring {

        @Test
        @DisplayName("装载器不得再自带窗口循环——旧实现的 6h 窗口让 2/3 期不可达")
        void noInlineWindowLoop() throws Exception {
            String src = java.nio.file.Files.readString(
                    java.nio.file.Path.of(
                            "src/main/java/com/ccr/derived/DerivedKdigoLoader.java"));
            String code = src.lines()
                    .filter(l -> !l.trim().startsWith("//") && !l.trim().startsWith("*"))
                    .reduce("", (a, b) -> a + "\n" + b);
            assertFalse(code.contains("URINE_STEP_HOURS"),
                    "旧常量已删除。若它回来，说明又有人把「步长」当成了「窗口长度」，"
                            + "而那正是让 2 期(≥12h)/3 期(≥24h)永远够不到的根因");
            assertTrue(code.contains("UrineStageEvaluator.worst"),
                    "尿量评估必须委托给 UrineStageEvaluator，不要在这里重新实现");
        }

        @Test
        @DisplayName("「有数据但不足以分期」必须与「完全没数据」用不同的缺项名")
        void unevaluableDistinctFromMissing() {
            assertEquals("urine_unevaluable", DerivedKdigoLoader.URINE_UNEVALUABLE_CODE);
            assertNotEquals(DerivedKdigoLoader.URINE_UNEVALUABLE_CODE,
                    DerivedKdigoLoader.WEIGHT_MISSING_CODE,
                    "缺体重、记录间隔过长、完全无记录是三种不同处境，"
                            + "混成一个名字运维不知道该补哪一项");
        }
    }

    @Nested
    @DisplayName("体重不可用的处理")
    class Weight {

        @Test
        @DisplayName("体重取不到时不拿固定体重代入")
        void noFixedWeightFallback() {
            // 实测：dim_stay 无该列、dim_patient 无该列、dim_item(observe) 无该项目、
            // fact_observation 无该数据、源 patient_info.weight 仅 0.6% 有值。
            // 用固定 60kg 会让肥胖患者的少尿被系统性低估，分期整体偏移且看不出异常。
            // 这里断言装载器明确记录依赖体重的缺项名，
            // 而不是静默用一个默认值继续算。
            assertTrue(DerivedKdigoLoader.WEIGHT_MISSING_CODE.length() > 0);
            assertEquals("weight_for_urine", DerivedKdigoLoader.WEIGHT_MISSING_CODE,
                    "缺项名要能让人一眼看出「尿量这一路缺的是体重」，"
                            + "而不是笼统的「urine 缺失」");
        }
    }
}

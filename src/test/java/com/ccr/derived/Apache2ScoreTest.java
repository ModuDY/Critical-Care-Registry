package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * APACHE II 边界值（任务 T4.2，方案 §5.2）。
 * <p>
 * 这套评分有 12 项生理、每项 5 档，共约 60 个阈值。
 * <b>阈值一多，最典型的错误不是算错，而是漏档或错位</b>——
 * 比如钠 150–154 的 1 分档被跳过，整段病人就掉进 0 分。
 * 因此每个方法都测「每档取一个值」+「相邻档的边界成对」。
 */
class Apache2ScoreTest {

    /** 取分便于断言 */
    private static int p(Apache2Score.Band b) {
        assertNotNull(b);
        return b.points();
    }

    @Nested
    @DisplayName("体温：非等距分档，低温危害大于轻度发热")
    class Temperature {

        @Test
        @DisplayName("每档取一个代表值")
        void everyBand() {
            assertEquals(4, p(Apache2Score.temperature(41.5)));
            assertEquals(3, p(Apache2Score.temperature(39.5)));
            assertEquals(1, p(Apache2Score.temperature(38.7)));
            assertEquals(0, p(Apache2Score.temperature(37.0)));
            assertEquals(2, p(Apache2Score.temperature(35.0)));
            assertEquals(3, p(Apache2Score.temperature(33.0)));
            assertEquals(4, p(Apache2Score.temperature(31.0)));
            assertEquals(4, p(Apache2Score.temperature(29.0)));
        }

        @Test
        @DisplayName("边界成对：38.5/38.4、36.0/35.9")
        void boundaries() {
            assertEquals(1, p(Apache2Score.temperature(38.5)), "38.5 属 1 分档");
            assertEquals(0, p(Apache2Score.temperature(38.4)), "38.4 落回 0 分档");
            assertEquals(0, p(Apache2Score.temperature(36.0)));
            assertEquals(2, p(Apache2Score.temperature(35.9)), "35.9 已进入 2 分档");
        }

        @Test
        @DisplayName("38.5–38.9 只给 1 分而 34–35.9 给 2 分——按偏离中心简化实现会算错")
        void lowTempScoresHigherThanMildFever() {
            assertTrue(p(Apache2Score.temperature(35.0)) > p(Apache2Score.temperature(38.7)),
                    "35.0 度的分值应高于 38.7 度");
        }

        @Test
        void missing() {
            assertNull(Apache2Score.temperature(null));
        }
    }

    @Nested
    @DisplayName("平均动脉压 / 心率 / 呼吸频率")
    class Vitals {

        @Test
        void map() {
            assertEquals(4, p(Apache2Score.meanArterialPressure(160.0)));
            assertEquals(2, p(Apache2Score.meanArterialPressure(130.0)));
            assertEquals(1, p(Apache2Score.meanArterialPressure(110.0)));
            assertEquals(0, p(Apache2Score.meanArterialPressure(70.0)));
            assertEquals(2, p(Apache2Score.meanArterialPressure(50.0)));
            assertEquals(4, p(Apache2Score.meanArterialPressure(49.9)));
        }

        @Test
        void heartRate() {
            assertEquals(4, p(Apache2Score.heartRate(180.0)));
            assertEquals(3, p(Apache2Score.heartRate(140.0)));
            assertEquals(2, p(Apache2Score.heartRate(110.0)));
            assertEquals(0, p(Apache2Score.heartRate(70.0)));
            assertEquals(2, p(Apache2Score.heartRate(55.0)));
            assertEquals(3, p(Apache2Score.heartRate(40.0)));
            assertEquals(4, p(Apache2Score.heartRate(39.9)));
        }

        @Test
        void respiratoryRate() {
            assertEquals(4, p(Apache2Score.respiratoryRate(50.0)));
            assertEquals(3, p(Apache2Score.respiratoryRate(35.0)));
            assertEquals(1, p(Apache2Score.respiratoryRate(25.0)));
            assertEquals(0, p(Apache2Score.respiratoryRate(12.0)));
            assertEquals(1, p(Apache2Score.respiratoryRate(10.0)));
            assertEquals(3, p(Apache2Score.respiratoryRate(6.0)));
            assertEquals(4, p(Apache2Score.respiratoryRate(5.0)));
        }
    }

    @Nested
    @DisplayName("氧合：FiO2 ≥0.5 与 <0.5 用不同判据")
    class Oxygenation {

        @Test
        @DisplayName("FiO2 <0.5 时按 PaO2 绝对值分档")
        void lowFio2() {
            assertEquals(0, p(Apache2Score.oxygenation(71.0, 0.21)));
            assertEquals(1, p(Apache2Score.oxygenation(65.0, 0.21)));
            assertEquals(3, p(Apache2Score.oxygenation(58.0, 0.21)));
            assertEquals(4, p(Apache2Score.oxygenation(50.0, 0.21)));
        }

        @Test
        @DisplayName("FiO2 ≥0.5 时按 P/F 分档，band 标注为近似口径")
        void highFio2() {
            Apache2Score.Band b = Apache2Score.oxygenation(60.0, 1.0);
            assertEquals(4, b.points());
            assertTrue(b.band().contains("近似"), "须标明是 A-a 梯度的近似替代：" + b.band());

            assertEquals(4, p(Apache2Score.oxygenation(90.0, 1.0)), "P/F=90 <100 得 4 分");
            assertEquals(3, p(Apache2Score.oxygenation(150.0, 1.0)), "P/F=150 落在 100-199，得 3 分");
            assertEquals(2, p(Apache2Score.oxygenation(200.0, 1.0)), "P/F=200 落在 200-349，得 2 分");
            assertEquals(1, p(Apache2Score.oxygenation(400.0, 1.0)));
        }

        @Test
        @DisplayName("0.5 是分界：0.5 走 P/F，0.49 走绝对值")
        void fio2Boundary() {
            // PaO2 100：绝对值档（>70）0 分；P/F(100/0.5=200) 走 200-349 档 2 分。
            // 用 200 这个正好落在区间左端点的值，能同时验证分界与档位归属。
            assertEquals(2, p(Apache2Score.oxygenation(100.0, 0.50)));
            assertEquals(0, p(Apache2Score.oxygenation(100.0, 0.49)));
        }

        @Test
        void missing() {
            assertNull(Apache2Score.oxygenation(null, 0.5));
            assertNull(Apache2Score.oxygenation(80.0, null));
        }
    }

    @Nested
    @DisplayName("pH / 钠 / 钾")
    class Electrolytes {

        @Test
        void ph() {
            assertEquals(4, p(Apache2Score.ph(7.70)));
            assertEquals(3, p(Apache2Score.ph(7.60)));
            assertEquals(1, p(Apache2Score.ph(7.50)));
            assertEquals(0, p(Apache2Score.ph(7.33)));
            assertEquals(2, p(Apache2Score.ph(7.25)));
            assertEquals(3, p(Apache2Score.ph(7.15)));
            assertEquals(4, p(Apache2Score.ph(7.10)));
        }

        @Test
        @DisplayName("钠：150–154 的 1 分档容易被漏掉")
        void sodium() {
            assertEquals(4, p(Apache2Score.sodium(180.0)));
            assertEquals(3, p(Apache2Score.sodium(160.0)));
            assertEquals(2, p(Apache2Score.sodium(155.0)));
            assertEquals(1, p(Apache2Score.sodium(150.0)), "150–154 必须是 1 分，不能落回 0");
            assertEquals(0, p(Apache2Score.sodium(130.0)));
            assertEquals(2, p(Apache2Score.sodium(120.0)));
            assertEquals(3, p(Apache2Score.sodium(111.0)));
            assertEquals(4, p(Apache2Score.sodium(110.0)));
        }

        @Test
        void potassium() {
            assertEquals(4, p(Apache2Score.potassium(7.0)));
            assertEquals(3, p(Apache2Score.potassium(6.0)));
            assertEquals(2, p(Apache2Score.potassium(5.5)));
            assertEquals(0, p(Apache2Score.potassium(3.5)));
            assertEquals(1, p(Apache2Score.potassium(3.0)));
            assertEquals(2, p(Apache2Score.potassium(2.5)));
            assertEquals(4, p(Apache2Score.potassium(2.4)));
        }
    }

    @Nested
    @DisplayName("肌酐：<0.6 也是 2 分，ARF 时加倍")
    class Creatinine {

        @Test
        void bands() {
            assertEquals(4, p(Apache2Score.creatinine(3.5)));
            assertEquals(3, p(Apache2Score.creatinine(2.0)));
            assertEquals(2, p(Apache2Score.creatinine(1.5)));
            assertEquals(0, p(Apache2Score.creatinine(0.6)));
            assertEquals(0, p(Apache2Score.creatinine(1.4)));
        }

        @Test
        @DisplayName("<0.6 是 2 分——低肌酐同样是异常，归入 0 分会漏档")
        void lowCreatinineIsAbnormal() {
            assertEquals(2, p(Apache2Score.creatinine(0.59)));
            assertEquals(2, p(Apache2Score.creatinine(0.3)));
        }

        @Test
        @DisplayName("急性肾衰时肌酐分 ×2")
        void arfDoubles() {
            assertEquals(0, p(Apache2Score.creatininePoints(1.0, false)));
            assertEquals(0, p(Apache2Score.creatininePoints(1.0, true)));
            assertEquals(2, p(Apache2Score.creatininePoints(1.5, false)));
            assertEquals(4, p(Apache2Score.creatininePoints(1.5, true)));
            assertEquals(4, p(Apache2Score.creatininePoints(4.0, false)));
            assertEquals(8, p(Apache2Score.creatininePoints(4.0, true)), "4 分加倍后为 8");
            assertTrue(Apache2Score.creatininePoints(4.0, true).band().contains("ARF"),
                    "band 须标明加倍原因，便于复核");
        }

        @Test
        @DisplayName("ARF 状态未知时按缺项，不默认 false")
        void arfUnknown() {
            assertNull(Apache2Score.creatininePoints(1.5, null),
                    "ARF 未知就无法确定是否加倍，不能猜");
        }
    }

    @Nested
    @DisplayName("红细胞压积 / 白细胞 / GCS")
    class Others {

        @Test
        void hematocrit() {
            assertEquals(4, p(Apache2Score.hematocrit(60.0)));
            assertEquals(2, p(Apache2Score.hematocrit(50.0)));
            assertEquals(1, p(Apache2Score.hematocrit(46.0)));
            assertEquals(0, p(Apache2Score.hematocrit(30.0)));
            assertEquals(2, p(Apache2Score.hematocrit(20.0)));
            assertEquals(4, p(Apache2Score.hematocrit(19.9)));
        }

        @Test
        void wbc() {
            assertEquals(4, p(Apache2Score.whiteBloodCell(40.0)));
            assertEquals(2, p(Apache2Score.whiteBloodCell(20.0)));
            assertEquals(1, p(Apache2Score.whiteBloodCell(15.0)));
            assertEquals(0, p(Apache2Score.whiteBloodCell(3.0)));
            assertEquals(2, p(Apache2Score.whiteBloodCell(1.0)));
            assertEquals(4, p(Apache2Score.whiteBloodCell(0.9)));
        }

        @Test
        @DisplayName("GCS 项是 15−GCS 线性映射，不是 SOFA 那种 5 档")
        void gcsIsLinearNotBanded() {
            assertEquals(0, p(Apache2Score.gcs(15)));
            assertEquals(3, p(Apache2Score.gcs(12)));
            assertEquals(12, p(Apache2Score.gcs(3)), "GCS 3 分得 12 分，与 SOFA 的 4 分不同");
        }

        @Test
        @DisplayName("GCS 越界立即失败")
        void gcsRange() {
            assertThrows(IllegalArgumentException.class, () -> Apache2Score.gcs(2));
            assertThrows(IllegalArgumentException.class, () -> Apache2Score.gcs(16));
        }
    }

    @Nested
    @DisplayName("年龄与慢性健康")
    class AgeAndChronic {

        @Test
        void ageBands() {
            assertEquals(0, p(Apache2Score.age(44)));
            assertEquals(2, p(Apache2Score.age(45)));
            assertEquals(2, p(Apache2Score.age(54)));
            assertEquals(3, p(Apache2Score.age(55)));
            assertEquals(3, p(Apache2Score.age(64)));
            assertEquals(5, p(Apache2Score.age(65)));
            assertEquals(5, p(Apache2Score.age(74)));
            assertEquals(6, p(Apache2Score.age(75)));
            assertEquals(6, p(Apache2Score.age(90)));
        }

        @Test
        @DisplayName("慢性健康：只有「有器官不全 + 非择期」才是 5 分")
        void chronic() {
            assertEquals(0, p(Apache2Score.chronicHealth(false, false)));
            assertEquals(0, p(Apache2Score.chronicHealth(false, true)));
            assertEquals(2, p(Apache2Score.chronicHealth(true, true)), "择期术后只给 2 分");
            assertEquals(5, p(Apache2Score.chronicHealth(true, false)));
        }
    }

    @Nested
    @DisplayName("汇总：缺项、总分、死亡率")
    class Summarize {

        private static Apache2Score.Band b(int points) {
            return new Apache2Score.Band(points, "x");
        }

        /** 12 项全 0 分 */
        private static List<Apache2Score.Band> zeros() {
            List<Apache2Score.Band> l = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                l.add(b(0));
            }
            return l;
        }

        private static Apache2Score.Result result(List<Apache2Score.Band> phys) {
            return Apache2Score.summarize(phys, Apache2Score.age(40),
                    Apache2Score.chronicHealth(false, false), "apache2_1985", "first_24h_worst");
        }

        @Test
        @DisplayName("12 项必须齐全，少一项就是漏掉整个生理项")
        void requiresTwelve() {
            assertThrows(IllegalArgumentException.class,
                    () -> Apache2Score.summarize(new ArrayList<>(), b(0), b(0), "v", "w"));
            assertThrows(IllegalArgumentException.class,
                    () -> Apache2Score.summarize(Arrays.asList(b(0), b(0)), b(0), b(0), "v", "w"));
        }

        @Test
        @DisplayName("全 0 项 + 年龄 0 + 慢性 0 = 总分 0")
        void zeroTotal() {
            assertEquals(0, result(zeros()).total());
            assertTrue(result(zeros()).complete());
        }

        @Test
        @DisplayName("缺项不计入总分，且 complete=false")
        void missingNotCounted() {
            List<Apache2Score.Band> phys = zeros();
            phys.set(0, null);
            phys.set(4, null);

            Apache2Score.Result r = result(phys);

            assertEquals(0, r.total(), "缺失项不参与求和");
            assertFalse(r.complete());
            assertEquals(List.of("temp", "oxygenation"), r.missingItems());
        }

        @Test
        @DisplayName("缺项时不给死亡率——不完整评分代入原式会系统性低估")
        void noMortalityWhenIncomplete() {
            List<Apache2Score.Band> phys = zeros();
            phys.set(0, null);

            assertNull(result(phys).predictedMortality(0, false),
                    "缺项时总分只是下界，任何死亡率数字都会误导");
        }

        @Test
        @DisplayName("完整评分可算死亡率，且随分数单调上升")
        void mortalityIncreases() {
            Apache2Score.Result low = result(zeros());
            Double mLow = low.predictedMortality(0, false);

            List<Apache2Score.Band> high = zeros();
            for (int i = 0; i < 12; i++) {
                high.set(i, b(4));
            }
            Double mHigh = result(high).predictedMortality(0, false);

            assertNotNull(mLow);
            assertNotNull(mHigh);
            assertTrue(mHigh > mLow, "分值越高死亡率越高：" + mLow + " vs " + mHigh);
            assertTrue(mLow > 0 && mLow < 1);
            assertTrue(mHigh > 0 && mHigh < 1);
        }

        @Test
        @DisplayName("急诊术后加成 0.603 会抬高死亡率")
        void emergencyBonus() {
            Apache2Score.Result r = result(zeros());
            assertTrue(r.predictedMortality(0, true) > r.predictedMortality(0, false));
        }

        @Test
        @DisplayName("死亡率声明必须点明「院内死亡」与「不得宣称为原模型校准」")
        void mortalityNoteIsExplicit() {
            String note = Apache2Score.Result.mortalityNote();

            assertTrue(note.contains("院内死亡"), "须说明原模型终点是院内死亡：" + note);
            assertTrue(note.contains("本地再校准"), "须说明未经校准不得宣称原模型：" + note);
        }
    }
}

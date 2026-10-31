package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CORE 三层维表规划（T2.3 / T2.4 的落库前段）。
 *
 * <p><b>这组用例守的是「源行数守恒」与「哪一列是哪一层」</b>。
 * 这两件事出错时都不会抛异常：
 * <ul>
 *   <li>患者键用错 → 样本量翻倍或腰斩，dim_patient 行数「看起来正常」；</li>
 *   <li>住院键用错 → 住院次数与再入院率全错，dim_encounter 行数也正常；</li>
 *   <li>排除项不记录 → 对账等式不成立，但没人知道少了什么。</li>
 * </ul>
 */
class CoreDimPlannerTest {

    private static final Instant IN_DEPART = Instant.parse("2026-03-01T02:00:00Z");
    private static final Instant OUT_DEPART = Instant.parse("2026-03-05T02:00:00Z");
    private static final Instant BIRTH = Instant.parse("1960-07-15T00:00:00Z");

    /** 便捷构造：一条完整的停留 */
    private static CoreDimPlanner.StgRow row(String id, String hisNo, String serialNo,
                                             String outVestType) {
        return new CoreDimPlanner.StgRow(
                id, serialNo, serialNo, hisNo,
                "男", "66", "岁", BIRTH,
                "ICU-1", "重症医学科",
                Instant.parse("2026-02-28T10:00:00Z"),
                Instant.parse("2026-03-20T10:00:00Z"),
                IN_DEPART, OUT_DEPART, outVestType);
    }

    @Nested
    @DisplayName("源行数守恒")
    class Conservation {

        @Test
        @DisplayName("每条源停留要么进停留层，要么进排除清单，不能凭空消失")
        void everySourceRowAccountedFor() {
            List<CoreDimPlanner.StgRow> rows = List.of(
                    row("1", "H1", "S1", "2"),                  // 正常
                    row("2", "H1", "S2", "3"),                  // 同一患者另一次住院
                    noDepartTime("3", "H2", "S3", "2"),         // 入科时间缺失 → 排除
                    missingKeys("4", null, "S4"));              // 缺患者号 → 排除

            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(rows);

            assertEquals(rows.size(), plan.sourceRows(),
                    "源行数必须等于 停留 + 排除；差额会直接表现为对账不平");
            assertEquals(2, plan.stays().size());
            assertEquals(2, plan.excluded().size());
        }

        @Test
        @DisplayName("排除项必须带原因，且能落到 map_stay.match_detail")
        void excludedRowsCarryReason() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    noDepartTime("9", "H9", "S9", "2")));

            assertEquals(1, plan.excluded().size());
            CoreDimPlanner.Excluded ex = plan.excluded().get(0);
            assertEquals("9", ex.srcStayId());
            assertFalse(ex.reason().isBlank(), "没写原因的排除等于丢数据");
            assertTrue(ex.reason().contains("in_depart_time"), ex.reason());
        }
    }

    @Nested
    @DisplayName("三层粒度")
    class Granularity {

        @Test
        @DisplayName("同一患者多次住院：dim_patient 一行、dim_encounter 多行")
        void onePatientManyEncounters() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),
                    row("2", "H1", "S2", "2"),
                    row("3", "H1", "S3", "2")));

            assertEquals(1, plan.patients().size(),
                    "同一注册号的多次住院必须归到同一患者；否则样本量按住院次数膨胀");
            assertEquals(3, plan.encounters().size(),
                    "每次住院必须各成一行；否则再入院率永远算成 0");
            assertEquals(3, plan.stays().size());
        }

        @Test
        @DisplayName("同一住院多次入 ICU：dim_encounter 一行、dim_stay 多行")
        void oneEncounterManyStays() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),
                    row("2", "H1", "S1", "2")));

            assertEquals(1, plan.encounters().size(),
                    "同一住院流水号只算一次住院");
            assertEquals(2, plan.stays().size(),
                    "同一住院的两次 ICU 停留必须各成一行（方案 §1.1 注 4）");
        }

        @Test
        @DisplayName("不同患者绝不能合并——患者键取 his_no 而不是任何住院级列")
        void differentPatientsStaySeparate() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),
                    row("2", "H2", "S2", "2")));

            assertEquals(2, plan.patients().size(),
                    "两个注册号就是两个患者；合成一个是无法从数据本身发现的错误");
        }
    }

    @Nested
    @DisplayName("患者层聚合")
    class PatientAggregation {

        @Test
        @DisplayName("任一次停留死亡即标记该患者死亡")
        void deceasedIfAnyStayDied() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),    // 出院
                    row("2", "H1", "S2", "3")));  // 死亡

            assertTrue(plan.patients().get(0).deceased(),
                    "同一患者只要有一次死亡结局，就应标记为死亡");
        }

        @Test
        @DisplayName("无死亡结局的患者不标记")
        void notDeceasedWithoutDeathOutcome() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),
                    row("2", "H1", "S2", "1")));

            assertFalse(plan.patients().get(0).deceased());
        }

        @Test
        @DisplayName("birth_year 从 birthday 取年，不因时区偏移而差一年")
        void birthYearFromBirthday() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2")));

            assertEquals(1960, plan.patients().get(0).birthYear(),
                    "生日是日期精度，任何时区换算都只会引入 ±1 年偏差");
        }

        @Test
        @DisplayName("性别/生日不一致时记录冲突，不静默挑一条")
        void recordsConflictsInsteadOfPicking() {
            CoreDimPlanner.StgRow a = row("1", "H1", "S1", "2");
            CoreDimPlanner.StgRow b = new CoreDimPlanner.StgRow(
                    "2", "S2", "S2", "H1", "女", "66", "岁",
                    Instant.parse("1961-01-01T00:00:00Z"),
                    "ICU-1", "重症医学科", null, null,
                    IN_DEPART, OUT_DEPART, "2");

            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(a, b));

            CoreDimPlanner.PatientRow p = plan.patients().get(0);
            assertFalse(p.conflicts().isEmpty(),
                    "冲突必须留痕。悄悄取第一条会让一个性别/生日被毫无依据地选中，"
                            + "而且从 dim_patient 里完全看不出来");
            assertTrue(p.conflicts().stream().anyMatch(c -> c.contains("性别")), p.conflicts().toString());
            assertTrue(p.conflicts().stream().anyMatch(c -> c.contains("生日")), p.conflicts().toString());
        }

        @Test
        @DisplayName("性别与生日一致时不产生噪音冲突记录")
        void noConflictWhenConsistent() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),
                    row("2", "H1", "S2", "2")));

            assertTrue(plan.patients().get(0).conflicts().isEmpty(),
                    "没有冲突却报冲突，会让真正的问题淹没在噪音里");
        }
    }

    @Nested
    @DisplayName("住院层聚合")
    class EncounterAggregation {

        @Test
        @DisplayName("入院取最早、出院取最晚——同一住院的多次停留跨了时间")
        void admitEarliestDischargeLatest() {
            CoreDimPlanner.StgRow early = new CoreDimPlanner.StgRow(
                    "1", "HOSP-1", "S1", "H1", "男", "66", "岁", BIRTH,
                    "ICU-1", "重症医学科",
                    Instant.parse("2026-02-28T10:00:00Z"),
                    Instant.parse("2026-03-10T10:00:00Z"),
                    IN_DEPART, OUT_DEPART, "2");
            CoreDimPlanner.StgRow late = new CoreDimPlanner.StgRow(
                    "2", "HOSP-1", "S1", "H1", "男", "66", "岁", BIRTH,
                    "ICU-1", "重症医学科",
                    Instant.parse("2026-03-01T10:00:00Z"),
                    Instant.parse("2026-03-25T10:00:00Z"),
                    Instant.parse("2026-03-10T10:00:00Z"),
                    Instant.parse("2026-03-20T10:00:00Z"), "2");

            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(early, late));
            CoreDimPlanner.EncounterRow e = plan.encounters().get(0);

            assertEquals(Instant.parse("2026-02-28T10:00:00Z"), e.admitTime(),
                    "入院时间取最早，否则会把住院时长算短");
            assertEquals(Instant.parse("2026-03-25T10:00:00Z"), e.dischargeTime(),
                    "出院时间取最晚，否则会把住院时长算短");
        }

        @Test
        @DisplayName("出院时间为空时保持 null，不拿 ICU 出科时间顶替")
        void missingDischargeStaysNull() {
            CoreDimPlanner.StgRow r = new CoreDimPlanner.StgRow(
                    "1", "HOSP-1", "S1", "H1", "男", "66", "岁", BIRTH,
                    "ICU-1", "重症医学科",
                    Instant.parse("2026-02-28T10:00:00Z"), null,
                    IN_DEPART, OUT_DEPART, "2");

            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(r));

            assertNull(plan.encounters().get(0).dischargeTime(),
                    "拿 out_depart_time 顶替会把「转普通病房后再住 10 天」的时长整体算短。"
                            + "A 院实测 out_hospital_time 非空率仅 64.6%，B 院 21.4%——"
                            + "缺就是缺，不能编");
        }

        @Test
        @DisplayName("住院流水号为空的停留已被 crosswalk 判 UNMATCHED，不会产生住院行")
        void noEncounterWithoutSerial() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    missingKeys("1", "H1", null)));

            assertTrue(plan.encounters().isEmpty());
            assertEquals(1, plan.excluded().size());
        }
    }

    @Nested
    @DisplayName("停留层")
    class StayLayer {

        @Test
        @DisplayName("LOS 按小时两位小数，与 DimStayRow 同口径")
        void losMatchesDimStayRow() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2")));

            // 3/1 02:00 → 3/5 02:00 = 96 小时
            assertEquals(new java.math.BigDecimal("96.00"),
                    plan.stays().get(0).stay().losHours());
        }

        @Test
        @DisplayName("结局未知的停留仍入库，但标记未结算")
        void unknownOutcomeStoredNotFinalized() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", null)));

            DimStayRow s = plan.stays().get(0).stay();
            assertEquals(StayOutcome.UNKNOWN, s.outcome());
            assertFalse(s.finalized(), "结局未知不得计入存活分母");
        }

        @Test
        @DisplayName("仍在院（无出科时间）：LOS 为 null，不计为已结算")
        void stillAdmitted() {
            CoreDimPlanner.StgRow r = new CoreDimPlanner.StgRow(
                    "1", "HOSP-1", "S1", "H1", "男", "66", "岁", BIRTH,
                    "ICU-1", "重症医学科", null, null, IN_DEPART, null, "2");

            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(r));

            assertNull(plan.stays().get(0).stay().losHours());
            assertFalse(plan.stays().get(0).stay().finalized());
        }

        @Test
        @DisplayName("停留行保留源主键，供 map_stay 与上游追溯")
        void keepsSourceStayId() {
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("STAY-42", "H1", "S1", "2")));

            assertEquals("STAY-42", plan.stays().get(0).srcStayId());
            assertEquals("STAY-42", plan.stays().get(0).stay().srcStayId());
        }
    }

    @Nested
    @DisplayName("实测规模回归")
    class ScaleRegression {

        @Test
        @DisplayName("A 院形态（一人多住院、一住院多停留）应产生 患者 < 住院 < 停留")
        void aHospitalShape() {
            // 2 个患者、3 次住院（H1 有 S1/S2 两次，H2 有 S3 一次）、4 条停留（S1 内有 2 次）
            CoreDimPlanner.Plan plan = CoreDimPlanner.plan(List.of(
                    row("1", "H1", "S1", "2"),
                    row("2", "H1", "S1", "2"),
                    row("3", "H1", "S2", "2"),
                    row("4", "H2", "S3", "2")));

            assertEquals(2, plan.patients().size());
            assertEquals(3, plan.encounters().size());
            assertEquals(4, plan.stays().size());

            List<String> keys = plan.encounters().stream()
                    .map(e -> e.patientKey() + "/" + e.serialNo())
                    .collect(Collectors.toList());
            assertEquals(List.of("H1/S1", "H1/S2", "H2/S3"), keys,
                    "住院键必须是 (患者, 流水号)；用 in_hospital_no 会把 S1/S2 合成一次");
        }
    }

    // ---------- 构造辅助 ----------

    private static CoreDimPlanner.StgRow noDepartTime(String id, String hisNo, String serialNo,
                                                      String vest) {
        return new CoreDimPlanner.StgRow(
                id, serialNo, serialNo, hisNo, "男", "66", "岁", BIRTH,
                "ICU-1", "重症医学科",
                Instant.parse("2026-02-28T10:00:00Z"), null,
                null, OUT_DEPART, vest);
    }

    private static CoreDimPlanner.StgRow missingKeys(String id, String hisNo, String serialNo) {
        return new CoreDimPlanner.StgRow(
                id, serialNo, serialNo, hisNo, "男", "66", "岁", BIRTH,
                "ICU-1", "重症医学科",
                Instant.parse("2026-02-28T10:00:00Z"), null,
                IN_DEPART, OUT_DEPART, "2");
    }
}

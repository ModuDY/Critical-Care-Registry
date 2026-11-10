package com.ccr.core;

import com.ccr.derived.ScoreParseStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FactScoreMapper} 的用例。
 *
 * <p>本类的重点不在"能映射出几行"，而在三处会悄悄丢数据的口径：
 * <b>住院归属靠时间窗而非流水号</b>、<b>六种评分形态各不相同</b>、
 * <b>越界与缺项必须分开标</b>。
 */
class FactScoreMapperTest {

    private static final Instant IN = Instant.parse("2025-01-01T08:00:00Z");
    private static final Instant OUT = Instant.parse("2025-01-05T08:00:00Z");
    private static final Instant LOADED = Instant.parse("2026-11-01T00:00:00Z");
    private static final String SRC_PATIENT_STR = "1845642951340900353";
    private static final Long SRC_PATIENT_ID = Long.parseLong(SRC_PATIENT_STR);

    private static FactScoreMapper mapper() {
        FactScoreMapper.StayWindow w = new FactScoreMapper.StayWindow(
                1001L, 2001L, 3001L, IN, OUT);
        return new FactScoreMapper(Map.of(SRC_PATIENT_ID, List.of(w)), "batch-1");
    }

    private static FactScoreMapper.Outcome mapAt(String docCode, String value, Instant at) {
        return mapper().map(new FactScoreMapper.SourceRow(
                SRC_PATIENT_STR, docCode, at, value, null, "rec-1"), LOADED);
    }

    private static FactScoreMapper.Outcome mapMid(String docCode, String value) {
        return mapAt(docCode, value, Instant.parse("2025-01-03T00:00:00Z"));
    }

    @Nested
    @DisplayName("六种评分形态")
    class Kinds {

        @Test
        @DisplayName("GCS 编码串解析成总分，原文留在 score_text")
        void gcsCoded() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "E4VTM3");
            assertEquals(FactScoreMapper.Status.ACCEPTED, o.status());
            FactScoreMapper.FactRow f = o.fact();
            assertEquals(0, new BigDecimal("8").compareTo(f.scoreValue()), "E4+V(插管1分)+M3=8");
            assertEquals("E4VTM3", f.scoreText(), "原文必须保留，否则无法复核怎么算出的 8");
            assertEquals(ScoreParseStatus.CODED, f.parseStatus());
        }

        @Test
        @DisplayName("RASS 负号必须保留——-4 与 +4 临床含义相反")
        void rassKeepsSign() {
            FactScoreMapper.Outcome neg = mapMid("Z_ICU_RASS", "-4");
            FactScoreMapper.Outcome pos = mapMid("Z_ICU_RASS", "4");
            assertEquals(0, new BigDecimal("-4").compareTo(neg.fact().scoreValue()),
                    "-4 是深镇静，符号丢了就与躁动混淆");
            assertEquals(0, new BigDecimal("4").compareTo(pos.fact().scoreValue()),
                    "+4 是躁动攻击性");
        }

        @Test
        @DisplayName("CPOT 的 0 是合法值，不是缺失")
        void cpotZeroIsValid() {
            // CPOT 0 = 无表情/无体动，是完全正常的评估结论。
            // 若把 0 当"没填"，会把 186,592 条（91.9%）的评估判成缺失。
            FactScoreMapper.Outcome o = mapMid("Z_ICU_SCORE_CPOT", "0");
            assertEquals(0, BigDecimal.ZERO.compareTo(o.fact().scoreValue()));
            assertEquals(ScoreParseStatus.NUMERIC, o.fact().parseStatus());
        }

        @Test
        @DisplayName("CAM 中文文本存 text、value 为 NULL——强行转数值会丢 67,237 条")
        void camTextKept() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_ZWPF_CAM", "无谵妄");
            assertEquals(FactScoreMapper.Status.ACCEPTED, o.status());
            assertNull(o.fact().scoreValue(), "文本结论没有数值形态");
            assertEquals("无谵妄", o.fact().scoreText());
            assertEquals(ScoreParseStatus.TEXT, o.fact().parseStatus());
        }

        @Test
        @DisplayName("APACHE/SOFA 纯数值直接入 value")
        void apacheNumeric() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_SCORE_APACHE", "15");
            assertEquals(0, new BigDecimal("15").compareTo(o.fact().scoreValue()));
            assertEquals(ScoreParseStatus.NUMERIC, o.fact().parseStatus());
        }

        @Test
        @DisplayName("非白名单 doc_code 被过滤，不静默入仓")
        void unknownDocCodeFiltered() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_SCORE_OTHER", "5");
            assertEquals(FactScoreMapper.Status.FILTERED, o.status());
            assertTrue(o.reason().contains("非评分白名单"));
        }
    }

    @Nested
    @DisplayName("GCS 越界与缺项分开标")
    class GcsEdge {

        @Test
        @DisplayName("16 存真值并标 OUT_OF_RANGE，不夹紧成 15")
        void sixteenNotClamped() {
            // 实测 3 条，json {"item1":"4","item2":"6","item3":"6"}。
            // 夹紧成 15 会把源数据错误变成看起来正常的值，从此没人去查。
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "16");
            assertEquals(0, new BigDecimal("16").compareTo(o.fact().scoreValue()),
                    "必须存真值 16，不能夹紧");
            assertEquals(ScoreParseStatus.OUT_OF_RANGE, o.fact().parseStatus(),
                    "打标而不是改值，交 DQ 报告");
        }

        @Test
        @DisplayName("缺项的 E4V5 存 text、value 为 NULL、标 CODED_PARTIAL")
        void partialNotScored() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "E4V5");
            assertNull(o.fact().scoreValue(), "缺项算不出总分，不能当 9 分");
            assertEquals("E4V5", o.fact().scoreText());
            assertEquals(ScoreParseStatus.CODED_PARTIAL, o.fact().parseStatus());
        }

        @Test
        @DisplayName("EundefinedMundefined 标 MALFORMED")
        void malformedTagged() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "EundefinedMundefined");
            assertEquals(ScoreParseStatus.MALFORMED, o.fact().parseStatus());
            assertNull(o.fact().scoreValue());
        }

        @Test
        @DisplayName("GCS 纯数值形态也认（源库有 28 条）")
        void gcsNumericForm() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "15");
            assertEquals(0, new BigDecimal("15").compareTo(o.fact().scoreValue()));
            assertEquals(ScoreParseStatus.NUMERIC, o.fact().parseStatus());
        }
    }

    @Nested
    @DisplayName("装不进 DECIMAL(12,4) 的评分值")
    class ValueOverflow {

        @Test
        @DisplayName("数值装不下：数值列置空、原文留 score_text、仍标 OUT_OF_RANGE")
        void hugeNumericKeptAsTextOnly() {
            // 「保留真值交 DQ」对普通越界（如 GCS 16）成立，但装不进列的值
            // 没有「真值」可留——硬写会让 executeBatch 报 Error 1264 整批回滚。
            // 三列分工照旧：value 空、text 有、status 说明原因。
            FactScoreMapper.Outcome o = mapMid("Z_ICU_SCORE_APACHE", "12345678901");

            assertEquals(FactScoreMapper.Status.ACCEPTED, o.status(), o.reason());
            assertNull(o.fact().scoreValue(), "装不下的值不能硬写进 DECIMAL(12,4)");
            assertEquals("12345678901", o.fact().scoreText(), "原文必须留，否则无从回溯");
            assertEquals(ScoreParseStatus.OUT_OF_RANGE, o.fact().parseStatus());
        }

        @Test
        @DisplayName("边界值 99999999.9999 照常算数值，不误判越界")
        void boundaryStillNumeric() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_SCORE_APACHE", "99999999.9999");

            assertEquals(0, new BigDecimal("99999999.9999").compareTo(o.fact().scoreValue()));
            assertEquals(ScoreParseStatus.NUMERIC, o.fact().parseStatus());
        }
    }

    @Nested
    @DisplayName("住院归属靠时间窗")
    class StayAttribution {

        @Test
        @DisplayName("窗口内接受，写入停留三层键")
        void insideWindow() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "E4V5M6");
            FactScoreMapper.FactRow f = o.fact();
            assertEquals(1001L, f.stayId());
            assertEquals(2001L, f.patientId());
            assertEquals(3001L, f.encounterId());
            assertEquals("doc", f.sourceType());
        }

        @Test
        @DisplayName("早于入科被过滤，不挪到该停留")
        void beforeAdmissionFiltered() {
            // 挪动等于伪造临床时点，且掩盖"文书时点错位"这个真实问题。
            FactScoreMapper.Outcome o = mapAt("Z_ICU_GCS", "E4V5M6",
                    Instant.parse("2024-12-20T00:00:00Z"));
            assertEquals(FactScoreMapper.Status.FILTERED, o.status());
            assertTrue(o.reason().contains("停留窗口"), "原因须说明是时点不在窗口内");
        }

        @Test
        @DisplayName("晚于出科被过滤")
        void afterDischargeFiltered() {
            FactScoreMapper.Outcome o = mapAt("Z_ICU_GCS", "E4V5M6",
                    Instant.parse("2025-02-01T00:00:00Z"));
            assertEquals(FactScoreMapper.Status.FILTERED, o.status());
        }

        @Test
        @DisplayName("未出科（out 为 null）时窗口右端开放")
        void openEndedWindow() {
            // 实测 29,812 条（13.0%）评分的患者在院未出科，出科时间为空。
            // 若要求 out 非空，这 13% 会被整体过滤掉。
            FactScoreMapper.StayWindow open = new FactScoreMapper.StayWindow(
                    1002L, 2002L, 3002L, IN, null);
            FactScoreMapper m = new FactScoreMapper(Map.of(SRC_PATIENT_ID, List.of(open)), "batch-1");
            FactScoreMapper.Outcome o = m.map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS", Instant.parse("2026-01-01T00:00:00Z"),
                    "E4V5M6", null, "rec-2"), LOADED);
            assertEquals(FactScoreMapper.Status.ACCEPTED, o.status(),
                    "未出科的患者，其后的评分仍应归属当前停留");
        }

        @Test
        @DisplayName("患者无停留记录被过滤，不猜测归属")
        void noStayFiltered() {
            FactScoreMapper.Outcome o = mapper().map(new FactScoreMapper.SourceRow(
                    "999", "Z_ICU_GCS", IN, "E4V5M6", null, "rec-3"), LOADED);
            assertEquals(FactScoreMapper.Status.FILTERED, o.status());
        }

        @Test
        @DisplayName("UUID 形态的 patient_id 隔离，且原因与「为空」区分开")
        void uuidPatientIdQuarantined() {
            // 实测源库 patient_id 两种形态混存：APACHE 7,512 行里 3,287 条是 UUID。
            // 最初探针把 UUID 转 long 失败后当成"为空"，导致 3,298 条被误报成
            // "patient_id 为空"——实际一个都不为空。两者排查方向完全不同：
            // 「为空」要查源系统写入，「UUID 形态」要查主键生成规则。
            FactScoreMapper.Outcome o = mapper().map(new FactScoreMapper.SourceRow(
                    "000921204d7711efaaf0bfbf4f4b3f44", "Z_ICU_SCORE_APACHE",
                    IN, "15", null, "rec-uuid"), LOADED);
            assertEquals(FactScoreMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("UUID 形态"), "原因必须点明形态，不能笼统说为空");
            assertFalse(o.reason().contains("为空"), "不能与真空值混为一谈");
        }

        @Test
        @DisplayName("同一患者多次入 ICU，评分各自归到正确的那次停留")
        void multipleStaysRoutedCorrectly() {
            // 实测 3,328 人只有 1 次停留，但 2 人有 4 次以上。
            // 用单个窗口会让第二次入科的评分全落到第一次停留上——
            // 行数对得上、归属错，这类错最难发现。
            FactScoreMapper.StayWindow first = new FactScoreMapper.StayWindow(
                    1001L, 2001L, 3001L,
                    Instant.parse("2025-01-01T00:00:00Z"),
                    Instant.parse("2025-01-10T00:00:00Z"));
            FactScoreMapper.StayWindow second = new FactScoreMapper.StayWindow(
                    1002L, 2001L, 3002L,
                    Instant.parse("2025-03-01T00:00:00Z"),
                    Instant.parse("2025-03-10T00:00:00Z"));

            FactScoreMapper m = new FactScoreMapper(
                    Map.of(SRC_PATIENT_ID, List.of(first, second)), "batch-1");

            FactScoreMapper.Outcome a = m.map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS",
                    Instant.parse("2025-01-05T00:00:00Z"), "E4V5M6", null, "rec-a"), LOADED);
            FactScoreMapper.Outcome b = m.map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS",
                    Instant.parse("2025-03-05T00:00:00Z"), "E4V5M6", null, "rec-b"), LOADED);

            assertEquals(1001L, a.fact().stayId(), "1 月的评分属于第一次停留");
            assertEquals(1002L, b.fact().stayId(), "3 月的评分属于第二次停留");
        }

        @Test
        @DisplayName("两次停留窗口重叠时时点落在两者内，隔离而非猜一个")
        void overlappingStaysQuarantined() {
            // 重叠说明维表口径有问题（或源数据时点错），选最早/最晚都是猜。
            // 猜错的后果是归属错误但不报错，故这里必须隔离。
            FactScoreMapper.StayWindow a = new FactScoreMapper.StayWindow(
                    1001L, 2001L, 3001L,
                    Instant.parse("2025-01-01T00:00:00Z"),
                    Instant.parse("2025-01-20T00:00:00Z"));
            FactScoreMapper.StayWindow b = new FactScoreMapper.StayWindow(
                    1002L, 2001L, 3002L,
                    Instant.parse("2025-01-10T00:00:00Z"),
                    Instant.parse("2025-02-01T00:00:00Z"));

            FactScoreMapper m = new FactScoreMapper(
                    Map.of(SRC_PATIENT_ID, List.of(a, b)), "batch-1");
            FactScoreMapper.Outcome o = m.map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS",
                    Instant.parse("2025-01-15T00:00:00Z"), "E4V5M6", null, "rec-ov"), LOADED);

            assertEquals(FactScoreMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("归属歧义"));
        }

        @Test
        @DisplayName("两次停留之间的空档，评分被过滤而非塞进邻近停留")
        void gapBetweenStaysFiltered() {
            FactScoreMapper.StayWindow a = new FactScoreMapper.StayWindow(
                    1001L, 2001L, 3001L,
                    Instant.parse("2025-01-01T00:00:00Z"),
                    Instant.parse("2025-01-10T00:00:00Z"));
            FactScoreMapper.StayWindow b = new FactScoreMapper.StayWindow(
                    1002L, 2001L, 3002L,
                    Instant.parse("2025-03-01T00:00:00Z"),
                    Instant.parse("2025-03-10T00:00:00Z"));

            FactScoreMapper m = new FactScoreMapper(
                    Map.of(SRC_PATIENT_ID, List.of(a, b)), "batch-1");
            FactScoreMapper.Outcome o = m.map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS",
                    Instant.parse("2025-02-01T00:00:00Z"), "E4V5M6", null, "rec-gap"), LOADED);

            assertEquals(FactScoreMapper.Status.FILTERED, o.status(),
                    "两次 ICU 之间的普通病房时段不属 ICU 白名单");
        }

        @Test
        @DisplayName("19 位雪花 ID 正常关联，不被形态判定误伤")
        void snowflakeAccepted() {
            assertTrue(FactScoreMapper.isSnowflakeId("1845642951340900353"));
            assertTrue(FactScoreMapper.isSnowflakeId("999"));
            assertFalse(FactScoreMapper.isSnowflakeId("000921204d7711efaaf0bfbf4f4b3f44"));
            assertFalse(FactScoreMapper.isSnowflakeId("18456429513409003531"),
                    "20 位超出 long 范围，须拒绝");
        }
    }

    @Nested
    @DisplayName("必填项缺失隔离")
    class RequiredFields {

        @Test
        @DisplayName("record_time 为空必须隔离，不能伪造 now()")
        void nullTimeQuarantined() {
            FactScoreMapper.Outcome o = mapper().map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS", null, "E4V5M6", null, "rec-4"), LOADED);
            assertEquals(FactScoreMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("不能伪造临床时点"));
        }

        @Test
        @DisplayName("src_record_id 为空必须隔离")
        void nullSrcIdQuarantined() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_GCS", "E4V5M6");
            FactScoreMapper.Outcome q = mapper().map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS", IN, "E4V5M6", null, ""), LOADED);
            assertEquals(FactScoreMapper.Status.QUARANTINED, q.status());
            assertNotNull(o.fact());
        }

        @Test
        @DisplayName("超长 score_json 隔离，不截断")
        void longJsonQuarantined() {
            String big = "x".repeat(800);
            FactScoreMapper.Outcome o = mapper().map(new FactScoreMapper.SourceRow(
                    SRC_PATIENT_STR, "Z_ICU_GCS", IN, "E4V5M6", big, "rec-5"), LOADED);
            assertEquals(FactScoreMapper.Status.QUARANTINED, o.status());
        }

        @Test
        @DisplayName("空值标 EMPTY，不丢行")
        void blankValueMarkedEmpty() {
            FactScoreMapper.Outcome o = mapMid("Z_ICU_RASS", "");
            assertEquals(FactScoreMapper.Status.ACCEPTED, o.status(),
                    "空值也要入仓并标 EMPTY，丢掉就看不出该院填表率");
            assertEquals(ScoreParseStatus.EMPTY, o.fact().parseStatus());
            assertNull(o.fact().scoreValue());
        }
    }
}

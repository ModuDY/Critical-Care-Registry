package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FactObservationMapperTest {

    private static final Instant LOADED_AT = Instant.parse("2026-11-01T00:00:00Z");
    private static final long OBS_ITEM_ID = 701L;
    private static final long SRC_PATIENT = 1845642951340900353L;

    private static final Map<String, Long> ITEMS = Map.of("oi_abp", OBS_ITEM_ID);

    private static FactObservationMapper mapper(Stays shape) {
        FactScoreMapper.StayWindow w = new FactScoreMapper.StayWindow(
                1001L, 2001L, 3001L,
                Instant.parse("2025-01-01T00:00:00Z"),
                Instant.parse("2025-01-31T00:00:00Z"));
        Map<Long, List<FactScoreMapper.StayWindow>> stays = switch (shape) {
            case SINGLE -> Map.of(SRC_PATIENT, List.of(w));
            case EMPTY -> Map.of();
        };
        return new FactObservationMapper(stays, ITEMS, "batch-1");
    }

    private enum Stays {
        SINGLE, EMPTY
    }

    private static FactObservationMapper.SourceRow row(String code, String value,
                                                       String json, String isAuto, Instant at) {
        return new FactObservationMapper.SourceRow("src-1", Long.toString(SRC_PATIENT), code,
                value, json, "mmHg", at, isAuto);
    }

    @Test
    @DisplayName("is_auto=1 映射为 device，is_auto=0 映射为 nurse")
    void mapsSourceType() {
        FactObservationMapper.SourceRow device = row("oi_abp", "95", null, "1",
                Instant.parse("2025-01-10T00:00:00Z"));
        FactObservationMapper.SourceRow nurse = row("oi_abp", "95", null, "0",
                Instant.parse("2025-01-10T00:00:00Z"));

        assertEquals(FactObservationMapper.SOURCE_DEVICE, FactObservationMapper.sourceTypeOf("1"));
        assertEquals(FactObservationMapper.SOURCE_NURSE, FactObservationMapper.sourceTypeOf("0"));
        // 带空白的源值同样要正确折叠，否则同一来源会分裂成两类
        assertEquals(FactObservationMapper.SOURCE_DEVICE, FactObservationMapper.sourceTypeOf(" 1 "));

        FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(device, LOADED_AT);
        assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
        assertEquals(FactObservationMapper.SOURCE_DEVICE, o.fact().sourceType());

        FactObservationMapper.Outcome n = mapper(Stays.SINGLE).map(nurse, LOADED_AT);
        assertEquals(FactObservationMapper.Status.ACCEPTED, n.status());
        assertEquals(FactObservationMapper.SOURCE_NURSE, n.fact().sourceType());
    }

    @Test
    @DisplayName("is_auto 为空或越界时隔离，不猜 source_type")
    void unknownIsAutoQuarantined() {
        Instant at = Instant.parse("2025-01-10T00:00:00Z");

        // null / 空 / 其它取值一律不能猜——它是主键的一部分，也是两条 DQ 的分组依据
        for (String bad : new String[]{null, "", "2", "device"}) {
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE)
                    .map(row("oi_abp", "95", null, bad, at), LOADED_AT);

            assertEquals(FactObservationMapper.Status.QUARANTINED, o.status(),
                    "is_auto=" + bad + " 必须隔离，实际 " + o.status());
            assertTrue(o.reason().contains("source_type"),
                    "原因须点明 source_type，实得: " + o.reason());
            assertNull(o.fact());
        }
    }

    @Test
    @DisplayName("非白名单 item_code 计入过滤，不隔离也不入仓")
    void nonWhitelistFiltered() {
        FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                row("oi_not_in_dict", "95", null, "1", Instant.parse("2025-01-10T00:00:00Z")),
                LOADED_AT);

        assertEquals(FactObservationMapper.Status.FILTERED, o.status());
        assertTrue(o.reason().contains("非观测白名单"));
    }

    @Test
    @DisplayName("白名单项正常入仓，item_id 走 dim_item(observe) 代理键")
    void acceptsWhitelistedItem() {
        FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                row("oi_abp", "95", null, "1", Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

        assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
        assertNotNull(o.fact());
        assertEquals(OBS_ITEM_ID, o.fact().itemId());
        assertEquals(1001L, o.fact().stayId());
        assertEquals(new BigDecimal("95"), o.fact().itemValue());
    }

    @Test
    @DisplayName("数值解析不出但有源 item_json_value 时入仓，文本值不丢")
    void keepsJsonValueWhenNotNumeric() {
        // 观测有大量编码串（如 GCS 形态），没有文本列就会整批丢掉
        FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                row("oi_abp", "E3V2M4", "{\"gcs\":\"E3V2M4\"}", "0",
                        Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

        assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
        assertNull(o.fact().itemValue(), "解析不出数值时数值列应为空，不硬转");
        assertEquals("{\"gcs\":\"E3V2M4\"}", o.fact().itemJsonValue());
    }

    @Test
    @DisplayName("非数值形态的合法观测值（呼吸模式/吸呼比）回退落文本列并入仓")
    void nonNumericClinicalValuesKept() {
        Instant at = Instant.parse("2025-01-10T00:00:00Z");

        // 实测 8.6 万行样本里有 8,688 行是这类值：呼吸模式 SIMV(PC)+PS / PC、
        // 吸呼比 1:1.1 / 1:2.0、压力比 60/120。
        // 它们没有 item_json_value，若只认数值就会整批隔离，
        // 而机械通气课题正要用这些字段。
        for (String clinical : new String[]{"SIMV(PC)+PS", "PC", "1:1.1", "1:2.0", "60/120"}) {
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE)
                    .map(row("oi_abp", clinical, null, "1", at), LOADED_AT);

            assertEquals(FactObservationMapper.Status.ACCEPTED, o.status(),
                    "合法非数值观测 " + clinical + " 必须入仓，实际 " + o.status()
                            + "：" + o.reason());
            assertNull(o.fact().itemValue(), "非数值不应被硬转成数字");
            assertEquals(clinical, o.fact().itemJsonValue(),
                    "原始值必须原样保留在文本列，否则信息丢失");
        }
    }

    @Test
    @DisplayName("数值与文本都为空时隔离，不写一条无内容的事实行")
    void emptyValueQuarantined() {
        FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                row("oi_abp", "  ", null, "1", Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

        assertEquals(FactObservationMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("均为空"), "原因须说明两列都空：" + o.reason());
    }

    @Test
    @DisplayName("item_time 缺失时隔离，不伪造临床时点")
    void missingItemTimeQuarantined() {
        FactObservationMapper.Outcome o = mapper(Stays.SINGLE)
                .map(row("oi_abp", "95", null, "1", null), LOADED_AT);

        assertEquals(FactObservationMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("item_time"));
    }

    @Test
    @DisplayName("无停留记录的患者计入过滤，不算隔离")
    void noStayFiltered() {
        FactObservationMapper.Outcome o = mapper(Stays.EMPTY).map(
                row("oi_abp", "95", null, "1", Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

        assertEquals(FactObservationMapper.Status.FILTERED, o.status());
        assertTrue(o.reason().contains("无 ICU 停留"));
    }

    @Test
    @DisplayName("时点落在停留窗外计入过滤")
    void outsideStayWindowFiltered() {
        FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                row("oi_abp", "95", null, "1", Instant.parse("2025-03-01T00:00:00Z")), LOADED_AT);

        assertEquals(FactObservationMapper.Status.FILTERED, o.status());
        assertTrue(o.reason().contains("停留窗口"));
    }

    @Test
    @DisplayName("同一时点落在两段停留内时隔离，不让 SQL 静默复制")
    void ambiguousStayQuarantined() {
        FactScoreMapper.StayWindow a = new FactScoreMapper.StayWindow(1001L, 2001L, 3001L,
                Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2025-01-20T00:00:00Z"));
        FactScoreMapper.StayWindow b = new FactScoreMapper.StayWindow(1002L, 2001L, 3002L,
                Instant.parse("2025-01-10T00:00:00Z"), Instant.parse("2025-01-31T00:00:00Z"));
        FactObservationMapper m = new FactObservationMapper(
                Map.of(SRC_PATIENT, List.of(a, b)), ITEMS, "batch-1");

        FactObservationMapper.Outcome o = m.map(
                row("oi_abp", "95", null, "1", Instant.parse("2025-01-15T00:00:00Z")), LOADED_AT);

        assertEquals(FactObservationMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("归属歧义"));
    }

    @Test
    @DisplayName("UUID 形态 patient_id 与为空分开报，原因不同")
    void patientIdFormsReportedSeparately() {
        FactObservationMapper m = mapper(Stays.SINGLE);
        FactObservationMapper.SourceRow uuidRow = new FactObservationMapper.SourceRow(
                "src-1", "0f8e2b1a-3c4d-4e5f-9a8b-1c2d3e4f5a6b", "oi_abp", "95", null, "mmHg",
                Instant.parse("2025-01-10T00:00:00Z"), "1");
        FactObservationMapper.SourceRow emptyRow = new FactObservationMapper.SourceRow(
                "src-2", "", "oi_abp", "95", null, "mmHg",
                Instant.parse("2025-01-10T00:00:00Z"), "1");

        FactObservationMapper.Outcome uuid = m.map(uuidRow, LOADED_AT);
        FactObservationMapper.Outcome empty = m.map(emptyRow, LOADED_AT);

        assertEquals(FactObservationMapper.Status.QUARANTINED, uuid.status());
        assertEquals(FactObservationMapper.Status.QUARANTINED, empty.status());
        assertTrue(uuid.reason().contains("UUID"), "UUID 形态须报 UUID：" + uuid.reason());
        assertTrue(empty.reason().contains("为空"), "空值须报为空：" + empty.reason());
        assertTrue(!uuid.reason().equals(empty.reason()),
                "两种原因必须不同，否则排查方向会被混淆");
    }

    @Nested
    @DisplayName("越界值：入仓前挡掉，不交给数据库")
    class OutOfRangeValues {

        /**
         * 这一组对应 2026-11-10 那次失败的补数：fact_observation 装到 2,652,361 行
         * 时因两行脏值（oi_cvp=22222222222222222 等）报 Error 1264，整批回滚，
         * 跑了 64 分钟才死。判据放在 mapper 里，坏值在入仓前就被识别，批次继续跑。
         */
        @Test
        @DisplayName("17 位脏值：行照常入仓，数值列置空，原文留在文本列")
        void rangeOverflowKeepsRowWithText() {
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row("oi_abp", "22222222222222222", null, "1",
                            Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

            assertEquals(FactObservationMapper.Status.ACCEPTED, o.status(),
                    "一条越界值不该把整行吞掉，更不该拖垮整批");
            assertNull(o.fact().itemValue(), "DECIMAL(12,4) 装不下，数值列必须为空");
            assertEquals("22222222222222222", o.fact().itemJsonValue(),
                    "原文必须留着：它是唯一还能追溯的形态");
            assertNotNull(o.reason(), "必须有 DQ 说明，否则这次置空是静默的");
            assertTrue(o.reason().contains("item_value=22222222222222222"), o.reason());
            assertTrue(o.reason().contains("DECIMAL(12,4)"), o.reason());
        }

        @Test
        @DisplayName("200 位数字：数值装不下但文本列放得下 → 入仓并置空数值")
        void veryLongDigitsStillStored() {
            String longDigits = "9".repeat(200);
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row("oi_abp", longDigits, null, "1", Instant.parse("2025-01-10T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
            assertNull(o.fact().itemValue());
            assertEquals(longDigits, o.fact().itemJsonValue());
            assertTrue(o.reason().length() < 400, "报文长度 " + o.reason().length());
            assertTrue(o.reason().contains("200 字符"), "长值要截短显示，实得: " + o.reason());
        }

        @Test
        @DisplayName("超过 255 字符：连文本列都放不下，隔离而不是截断")
        void tooLongEvenForTextColumn() {
            // 这是既有口径（item_json_value 上限 255），与本轮的数值判据是两道独立的闸：
            // 数值判据管「能不能存成数」，长度判据管「能不能存成文本」。
            // 两条都过不去时，隔离是唯一不丢信息的诚实选择——截断会静默改值。
            String huge = "9".repeat(320);
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row("oi_abp", huge, null, "1", Instant.parse("2025-01-10T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactObservationMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("255"), o.reason());
        }

        @Test
        @DisplayName("边界值 99999999.9999 照常入仓，不得误伤")
        void boundaryStillStored() {
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row("oi_abp", "99999999.9999", null, "1",
                            Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

            assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
            assertEquals(new BigDecimal("99999999.9999"), o.fact().itemValue());
            assertNull(o.reason(), "没越界就不该有 DQ 说明");
        }

        @Test
        @DisplayName("小数位超 4 位：不四舍五入改值，数值列置空、原文保留")
        void scaleOverflowNotRounded() {
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row("oi_abp", "0.123456", null, "1", Instant.parse("2025-01-10T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
            assertNull(o.fact().itemValue(), "静默四舍五入等于改了测量值，故不存");
            assertEquals("0.123456", o.fact().itemJsonValue());
            assertTrue(o.reason().contains("四舍五入"), o.reason());
        }

        @Test
        @DisplayName("尾随零不算超精度：5.0000 必须照常入仓")
        void trailingZerosStillStored() {
            FactObservationMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row("oi_abp", "5.0000", null, "1", Instant.parse("2025-01-10T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactObservationMapper.Status.ACCEPTED, o.status());
            assertNotNull(o.fact().itemValue(), "LIS 把 5 补成 5.0000 是常态，不能当成越界");
            assertNull(o.reason());
        }
    }

    @Nested
    @DisplayName("数值解析")
    class NumberParsing {

        @Test
        @DisplayName("空白与非法字符串解析为 null，不抛异常")
        void parseFallbacks() {
            assertNull(FactObservationMapper.parseNumber(null));
            assertNull(FactObservationMapper.parseNumber("  "));
            assertNull(FactObservationMapper.parseNumber("abc"));
            assertEquals(new BigDecimal("95"), FactObservationMapper.parseNumber(" 95 "));
            assertEquals(new BigDecimal("-5"), FactObservationMapper.parseNumber("-5"));
        }
    }
}

package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FactLabMapperTest {

    private static final Instant CHECK_TIME = Instant.parse("2026-10-31T01:02:03Z");
    private static final Instant LOADED_AT = Instant.parse("2026-11-01T02:03:04Z");
    private static final FactLabMapper.EncounterLink ICU =
            new FactLabMapper.EncounterLink(11L, 22L);

    @Test
    @DisplayName("唯一 ICU 住院与 lab 字典映射为完整事实行")
    void mapsNumericFact() {
        FactLabMapper.Outcome out = mapper().map(
                row("src-1", " serial-1 ", " creatinine ", " 12.3400 ", "μmol/L", CHECK_TIME),
                LOADED_AT);

        assertEquals(FactLabMapper.Status.ACCEPTED, out.status());
        FactLabMapper.FactRow fact = out.row();
        assertEquals(11L, fact.patientId());
        assertEquals(22L, fact.encounterId());
        assertEquals(33L, fact.itemId());
        assertEquals(CHECK_TIME, fact.checkTime());
        assertEquals(LOADED_AT, fact.storeTime());
        assertEquals(new BigDecimal("12.3400"), fact.itemValue());
        assertEquals(" 12.3400 ", fact.rawValue());
        assertEquals("μmol/L", fact.itemUnit());
        assertEquals("creatinine", fact.lisItemCode());
        assertEquals(LabParseStatus.NUMERIC, fact.parseStatus());
        assertNull(fact.comparator());
        assertNull(fact.itemJsonValue());
        assertEquals("lis", fact.sourceType());
        assertEquals("0", fact.delFlag());
        assertEquals("20261101", fact.loadBatch());
    }

    @Test
    @DisplayName("有界值同时保留原值、边界数值、方向与状态")
    void keepsBoundedValue() {
        FactLabMapper.FactRow fact = accepted(row("src-1", "serial-1", "creatinine",
                "<0.01", "mg/L", CHECK_TIME));

        assertEquals(new BigDecimal("0.01"), fact.itemValue());
        assertEquals(LabComparator.LT, fact.comparator());
        assertEquals(LabParseStatus.BELOW_LIMIT, fact.parseStatus());
        assertEquals("<0.01", fact.rawValue());
    }

    @Test
    @DisplayName("文本结果不是脏行：进入 fact_lab 并保留原文")
    void keepsTextResult() {
        FactLabMapper.FactRow fact = accepted(row("src-1", "serial-1", "creatinine",
                "阴性", null, CHECK_TIME));

        assertEquals(LabParseStatus.TEXT, fact.parseStatus());
        assertEquals("阴性", fact.itemJsonValue());
        assertEquals("阴性", fact.rawValue());
        assertNull(fact.itemValue());
    }

    @Test
    @DisplayName("空结果保留为 empty，不静默过滤")
    void keepsEmptyResult() {
        FactLabMapper.FactRow fact = accepted(row("src-1", "serial-1", "creatinine",
                "  ", null, CHECK_TIME));

        assertEquals(LabParseStatus.EMPTY, fact.parseStatus());
        assertEquals("  ", fact.rawValue());
        assertNull(fact.itemValue());
        assertNull(fact.itemJsonValue());
    }

    @Test
    @DisplayName("精度溢出仍入仓但数值为 NULL，绝不让数据库截断")
    void keepsOverflowWithoutWritingUnstorableNumber() {
        FactLabMapper.FactRow fact = accepted(row("src-1", "serial-1", "creatinine",
                "0.123456", null, CHECK_TIME));

        assertEquals(LabParseStatus.OVERFLOW_SCALE, fact.parseStatus());
        assertEquals("0.123456", fact.rawValue());
        assertNull(fact.itemValue());
    }

    @Test
    @DisplayName("非白名单与空住院流水号属于明确过滤")
    void filtersNonIcuRows() {
        FactLabMapper.Outcome nonIcu = mapper().map(
                row("src-1", "other", "creatinine", "1", null, CHECK_TIME), LOADED_AT);
        FactLabMapper.Outcome blank = mapper().map(
                row("src-2", " ", "creatinine", "1", null, CHECK_TIME), LOADED_AT);

        assertEquals(FactLabMapper.Status.FILTERED, nonIcu.status());
        assertEquals(FactLabMapper.Status.FILTERED, blank.status());
        assertTrue(nonIcu.reason().contains("白名单"));
    }

    @Test
    @DisplayName("住院流水号一对多必须隔离，不能任取患者或住院")
    void quarantinesAmbiguousEncounter() {
        FactLabMapper mapper = new FactLabMapper(
                Map.of("serial-1", List.of(ICU, new FactLabMapper.EncounterLink(44L, 55L))),
                Map.of("creatinine", 33L), "20261101");

        FactLabMapper.Outcome out = mapper.map(
                row("src-1", "serial-1", "creatinine", "1", null, CHECK_TIME), LOADED_AT);

        assertEquals(FactLabMapper.Status.QUARANTINED, out.status());
        assertTrue(out.reason().contains("多个"));
    }

    @Test
    @DisplayName("同一住院映射的重复副本去重后可入仓，不误报一对多")
    void deduplicatesIdenticalEncounterLinks() {
        FactLabMapper mapper = new FactLabMapper(
                Map.of("serial-1", List.of(ICU, ICU)), Map.of("creatinine", 33L), "20261101");

        assertEquals(FactLabMapper.Status.ACCEPTED, mapper.map(
                row("src-1", "serial-1", "creatinine", "1", null, CHECK_TIME), LOADED_AT).status());
    }

    @Test
    @DisplayName("流水号去空格后出现不同住院仍按一对多隔离")
    void preservesAmbiguityAfterSerialNormalization() {
        FactLabMapper mapper = new FactLabMapper(
                Map.of("serial-1", List.of(ICU), " serial-1 ",
                        List.of(new FactLabMapper.EncounterLink(44L, 55L))),
                Map.of("creatinine", 33L), "20261101");

        FactLabMapper.Outcome out = mapper.map(
                row("src-1", "serial-1", "creatinine", "1", null, CHECK_TIME), LOADED_AT);

        assertEquals(FactLabMapper.Status.QUARANTINED, out.status());
    }

    @Test
    @DisplayName("小字典是科研白名单：非白名单项目明确过滤而非数据缺陷")
    void filtersUnknownItem() {
        FactLabMapper.Outcome out = mapper().map(
                row("src-1", "serial-1", "unknown", "1", null, CHECK_TIME), LOADED_AT);

        assertEquals(FactLabMapper.Status.FILTERED, out.status());
        assertTrue(out.reason().contains("白名单"));
        assertEquals(FactLabMapper.Status.FILTERED, mapper().map(
                row("src-2", "serial-1", " ", "1", null, CHECK_TIME), LOADED_AT).status());
        assertEquals(FactLabMapper.Status.FILTERED, mapper().map(
                row("src-3", "serial-1", "x".repeat(65), "1", null, CHECK_TIME),
                LOADED_AT).status());
    }

    @Test
    @DisplayName("缺临床时间与缺源主键均明确隔离")
    void quarantinesMissingRequiredFields() {
        FactLabMapper.Outcome noTime = mapper().map(
                row("src-1", "serial-1", "creatinine", "1", null, null), LOADED_AT);
        FactLabMapper.Outcome noId = mapper().map(
                row(" ", "serial-1", "creatinine", "1", null, CHECK_TIME), LOADED_AT);

        assertEquals(FactLabMapper.Status.QUARANTINED, noTime.status());
        assertTrue(noTime.reason().contains("check_time"));
        assertEquals(FactLabMapper.Status.QUARANTINED, noId.status());
        assertTrue(noId.reason().contains("src_record_id"));
    }

    @Test
    @DisplayName("白名单内目标字段宽度溢出先隔离，禁止数据库静默截断")
    void rejectsLengthOverflow() {
        assertQuarantined(row("x".repeat(33), "serial-1", "creatinine", "1", null, CHECK_TIME));
        assertQuarantined(row("src-1", "serial-1", "creatinine", "1", "u".repeat(33), CHECK_TIME));
        assertQuarantined(row("src-1", "serial-1", "creatinine", "x".repeat(501), null, CHECK_TIME));
        assertQuarantined(row("src-1", "serial-1", "creatinine", "阴".repeat(256), null, CHECK_TIME));
    }

    @Test
    @DisplayName("空批次和非法上下文在初始化时失败")
    void rejectsInvalidContext() {
        assertThrows(IllegalArgumentException.class,
                () -> new FactLabMapper(Map.of(), Map.of(), " "));
        assertThrows(IllegalArgumentException.class,
                () -> new FactLabMapper(Map.of(" ", List.of(ICU)), Map.of(), "20261101"));
        assertThrows(IllegalArgumentException.class,
                () -> new FactLabMapper(Map.of(), Map.of("creatinine", 0L), "20261101"));
        assertThrows(IllegalArgumentException.class,
                () -> new FactLabMapper(Map.of(),
                        Map.of("creatinine", 33L, " creatinine ", 44L), "20261101"));
        assertThrows(IllegalArgumentException.class,
                () -> new FactLabMapper.EncounterLink(0L, 1L));
    }

    private void assertQuarantined(FactLabMapper.StgRow row) {
        assertEquals(FactLabMapper.Status.QUARANTINED, mapper().map(row, LOADED_AT).status());
    }

    private static FactLabMapper.FactRow accepted(FactLabMapper.StgRow row) {
        FactLabMapper.Outcome out = mapper().map(row, LOADED_AT);
        assertEquals(FactLabMapper.Status.ACCEPTED, out.status(), out.reason());
        return out.row();
    }

    private static FactLabMapper mapper() {
        return new FactLabMapper(Map.of("serial-1", List.of(ICU)),
                Map.of("creatinine", 33L), "20261101");
    }

    private static FactLabMapper.StgRow row(String id, String serial, String code,
                                            String result, String unit, Instant checkTime) {
        return new FactLabMapper.StgRow(id, serial, code, result, unit, checkTime);
    }
}

package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出入量映射的共享行为（经入量/出量两个薄子类各跑一遍核心路径）。
 *
 * <p>方向分流是本模块的独有逻辑：同一 item_code 对一张表是白名单、对另一张是
 * 「非本方向白名单」过滤。测试必须同时验证两侧，只测一侧会让「方向接反」
 * （入量表收了出量项）这类错误测不出来。
 */
class FactIoMapperTest {

    private static final Instant LOADED_AT = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant T = Instant.parse("2025-01-10T12:00:00Z");
    private static final long SRC_PATIENT = 1845642951340900353L;

    // 入量白名单含「静滴」，出量白名单含「尿量/超滤」——各管各的
    private static final Map<String, Long> INPUT_ITEMS = Map.of("ii_mg_jmsy", 801L);
    private static final Map<String, Long> OUTPUT_ITEMS = Map.of(
            "ii_nl", 901L, "ii_cll", 902L);

    private static Map<Long, List<FactScoreMapper.StayWindow>> stays() {
        FactScoreMapper.StayWindow w = new FactScoreMapper.StayWindow(
                1001L, 2001L, 3001L,
                Instant.parse("2025-01-01T00:00:00Z"),
                Instant.parse("2025-01-31T00:00:00Z"));
        return Map.of(SRC_PATIENT, List.of(w));
    }

    private static FactInputMapper inputMapper() {
        return new FactInputMapper(stays(), INPUT_ITEMS, "batch-1");
    }

    private static FactOutputMapper outputMapper() {
        return new FactOutputMapper(stays(), OUTPUT_ITEMS, "batch-1");
    }

    private static FactIoMapper.SourceRow row(String code, String value,
                                              String recordType, Instant at) {
        return new FactIoMapper.SourceRow("src-1", Long.toString(SRC_PATIENT), code,
                value, null, "ml", at, recordType);
    }

    @Test
    @DisplayName("入量项被入量表接受、被出量表判为非本方向过滤（方向分流）")
    void directionSplit() {
        FactIoMapper.Outcome in = inputMapper().map(row("ii_mg_jmsy", "500", "input", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.ACCEPTED, in.status());
        assertEquals(801L, in.fact().itemId());

        FactIoMapper.Outcome out = outputMapper().map(row("ii_mg_jmsy", "500", "input", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.FILTERED, out.status());
        assertTrue(out.reason().contains("非出量白名单"), out.reason());
    }

    @Test
    @DisplayName("出量项（尿量 ii_nl）被出量表接受、被入量表判为非本方向过滤")
    void outputSplit() {
        FactIoMapper.Outcome out = outputMapper().map(row("ii_nl", "120", "input", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.ACCEPTED, out.status());
        assertEquals(901L, out.fact().itemId());

        FactIoMapper.Outcome in = inputMapper().map(row("ii_nl", "120", "input", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.FILTERED, in.status());
        assertTrue(in.reason().contains("非入量白名单"), in.reason());
    }

    @Test
    @DisplayName("数值写入 item_value，原始字符串同时保留在文本列，record_type 如实保留")
    void numericValueAndRecordType() {
        FactIoMapper.Outcome o = outputMapper().map(row("ii_cll", "1500.5", "refresh", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.ACCEPTED, o.status());
        assertEquals(new BigDecimal("1500.5"), o.fact().itemValue());
        // 与观测同一口径：原始值始终保留在文本列，数值列是解析结果（见 FactObservationMapper）
        assertEquals("1500.5", o.fact().itemJsonValue());
        assertEquals("refresh", o.fact().recordType());
    }

    @Test
    @DisplayName("非数值出量（-、范围值）回退到 item_json_value，不整批隔离")
    void nonNumericOutputKept() {
        for (String v : new String[]{"-", "100-200", "少量"}) {
            FactIoMapper.Outcome o = outputMapper().map(row("ii_nl", v, "input", T), LOADED_AT);
            assertEquals(FactIoMapper.Status.ACCEPTED, o.status(), "值=" + v);
            assertNull(o.fact().itemValue(), "值=" + v);
            assertEquals(v, o.fact().itemJsonValue());
        }
    }

    @Test
    @DisplayName("item_time 为空即隔离（本模块已知可空，不伪造时点）")
    void nullTimeQuarantined() {
        FactIoMapper.Outcome o = outputMapper().map(row("ii_nl", "120", "input", null), LOADED_AT);
        assertEquals(FactIoMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("item_time 为空"), o.reason());
    }

    @Test
    @DisplayName("item_value 与 item_json_value 均空时隔离，无内容可入仓")
    void emptyValueQuarantined() {
        FactIoMapper.Outcome o = outputMapper().map(row("ii_nl", "  ", "input", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("均为空"), o.reason());
    }

    @Test
    @DisplayName("record_type 超长隔离，不静默截断")
    void longRecordTypeQuarantined() {
        FactIoMapper.Outcome o = outputMapper().map(
                row("ii_nl", "120", "a".repeat(17), T), LOADED_AT);
        assertEquals(FactIoMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("record_type"), o.reason());
    }

    @Test
    @DisplayName("时点不在停留窗口内过滤")
    void timeOutsideStayFiltered() {
        Instant outside = Instant.parse("2025-03-01T00:00:00Z");
        FactIoMapper.Outcome o = outputMapper().map(row("ii_nl", "120", "input", outside), LOADED_AT);
        assertEquals(FactIoMapper.Status.FILTERED, o.status());
        assertTrue(o.reason().contains("不在患者"), o.reason());
    }

    @Test
    @DisplayName("UUID 形态 patient_id 隔离，不与雪花形态混淆")
    void uuidPatientQuarantined() {
        FactIoMapper.SourceRow uuid = new FactIoMapper.SourceRow("src-1",
                "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4", "ii_nl", "120", null, "ml", T, "input");
        FactIoMapper.Outcome o = outputMapper().map(uuid, LOADED_AT);
        assertEquals(FactIoMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("UUID"), o.reason());
    }

    @Test
    @DisplayName("无停留患者过滤，不归属")
    void noStayFiltered() {
        FactOutputMapper empty = new FactOutputMapper(Map.of(), OUTPUT_ITEMS, "batch-1");
        FactIoMapper.Outcome o = empty.map(row("ii_nl", "120", "input", T), LOADED_AT);
        assertEquals(FactIoMapper.Status.FILTERED, o.status());
        assertTrue(o.reason().contains("无 ICU 停留记录"), o.reason());
    }

    // ---- 装不进 DECIMAL(14,4) 的值 ----
    // 出量列比观测宽两位（按 ml 计，单日累计可到万级），判据必须跟着列宽走：
    // 若照抄观测的 8 位整数上限，10 位的合法出量会被误判越界、数值静默变空。

    @Test
    @DisplayName("整数位超出 DECIMAL(14,4)：数值置空、原文留文本列、行照常入仓")
    void rangeOverflowKeepsRowWithRawText() {
        FactIoMapper.Outcome o = outputMapper().map(
                row("ii_nl", "12345678901", "input", T), LOADED_AT);

        assertEquals(FactIoMapper.Status.ACCEPTED, o.status(),
                "一条脏值不该让整批出入量回滚");
        assertNull(o.fact().itemValue(), "硬写会让 executeBatch 报 Error 1264");
        assertEquals("12345678901", o.fact().itemJsonValue(), "原文必须可回溯");
        assertTrue(o.reason().contains("item_value=12345678901"), o.reason());
        assertTrue(o.reason().contains("DECIMAL(14,4)"),
                "报文须报出真正的列宽，否则运维会去改错列: " + o.reason());
    }

    @Test
    @DisplayName("边界 9999999999.9999 可存：判据按列宽，不按数值感觉")
    void boundaryStillStored() {
        FactIoMapper.Outcome o = outputMapper().map(
                row("ii_nl", "9999999999.9999", "input", T), LOADED_AT);

        assertEquals(new BigDecimal("9999999999.9999"), o.fact().itemValue());
        assertNull(o.reason(), "边界值不该带任何越界说明");
    }

    @Test
    @DisplayName("小数位超标：置空而不四舍五入")
    void scaleOverflowNotRounded() {
        FactIoMapper.Outcome o = outputMapper().map(
                row("ii_nl", "120.123456", "input", T), LOADED_AT);

        assertNull(o.fact().itemValue(), "不得悄悄存成 120.1235");
        assertEquals("120.123456", o.fact().itemJsonValue());
        assertTrue(o.reason().contains("四舍五入"), o.reason());
    }
}

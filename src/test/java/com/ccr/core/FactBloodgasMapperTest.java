package com.ccr.core;

import com.ccr.derived.SofaItemCodes;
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

class FactBloodgasMapperTest {

    private static final Instant LOADED_AT = Instant.parse("2026-11-01T00:00:00Z");
    private static final long PAO2_ID = 501L;
    private static final long FIO2_ID = 502L;
    private static final long LAC_ID = 503L;

    private static final Map<String, Long> ITEMS = Map.of(
            SofaItemCodes.PAO2, PAO2_ID,
            SofaItemCodes.FIO2_BLOODGAS, FIO2_ID,
            "505845", LAC_ID);

    private static final long SRC_PATIENT = 1845642951340900353L;

    private static FactBloodgasMapper mapper(Stays shape) {
        return new FactBloodgasMapper(stays(shape), ITEMS, "batch-1");
    }

    private static Map<Long, List<FactScoreMapper.StayWindow>> stays(Stays shape) {
        FactScoreMapper.StayWindow w = new FactScoreMapper.StayWindow(
                1001L, 2001L, 3001L,
                Instant.parse("2025-01-01T00:00:00Z"),
                Instant.parse("2025-01-31T00:00:00Z"));
        return switch (shape) {
            case SINGLE -> Map.of(SRC_PATIENT, List.of(w));
            case EMPTY -> Map.of();
        };
    }

    private enum Stays {
        SINGLE, EMPTY
    }

    private static FactBloodgasMapper.StgRow row(String code, String value, Instant at) {
        return new FactBloodgasMapper.StgRow("src-1", Long.toString(SRC_PATIENT), 1,
                "rec-no-1", code, value, "mmHg", at);
    }

    @Test
    @DisplayName("PaO2 正常入仓，item_id 走 dim_item(abs) 白名单")
    void acceptsPao2() {
        FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(
                row(SofaItemCodes.PAO2, "95", Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

        assertEquals(FactBloodgasMapper.Status.ACCEPTED, o.status());
        assertNotNull(o.row());
        assertEquals(PAO2_ID, o.row().itemId());
        assertEquals(1001L, o.row().stayId());
        assertEquals(new BigDecimal("95"), o.row().itemValue());
        assertNull(o.reason(), "正常值不应带 DQ 标记");
    }

    @Test
    @DisplayName("三项都接受；面板外的项明确过滤")
    void panelBoundary() {
        FactBloodgasMapper m = mapper(Stays.SINGLE);
        Instant at = Instant.parse("2025-01-10T00:00:00Z");

        assertEquals(FactBloodgasMapper.Status.ACCEPTED, m.map(
                row(SofaItemCodes.FIO2_BLOODGAS, "40", at), LOADED_AT).status());
        assertEquals(FactBloodgasMapper.Status.ACCEPTED, m.map(
                row("505845", "2.1", at), LOADED_AT).status());

        // 面板 14 项里的其他项：我们主动不收，属过滤不是隔离
        FactBloodgasMapper.Outcome ph = m.map(row("502844", "7.4", at), LOADED_AT);
        assertEquals(FactBloodgasMapper.Status.FILTERED, ph.status());
        assertTrue(ph.reason().contains("非 SOFA/Lac"));
    }

    @Test
    @DisplayName("dim_item 缺该编码时隔离，不写进空维度")
    void missingDimItemQuarantined() {
        FactBloodgasMapper m = new FactBloodgasMapper(stays(Stays.SINGLE),
                Map.of(SofaItemCodes.PAO2, PAO2_ID), "batch-1");

        FactBloodgasMapper.Outcome o = m.map(
                row(SofaItemCodes.FIO2_BLOODGAS, "40",
                        Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

        assertEquals(FactBloodgasMapper.Status.QUARANTINED, o.status());
        assertTrue(o.reason().contains("etl_dim_abs_items"));
    }

    @Nested
    @DisplayName("跨患者共用单号（实测 114/114 患者不一致）")
    class SharedRecordNo {

        @Test
        @DisplayName("abs_patient_count>1 必须隔离，不能挑 MAX(patient_id)")
        void quarantined() {
            FactBloodgasMapper.StgRow r = new FactBloodgasMapper.StgRow(
                    "src-1", Long.toString(SRC_PATIENT), 3, "rec-no-shared",
                    SofaItemCodes.PAO2, "95", "mmHg",
                    Instant.parse("2025-01-10T00:00:00Z"));

            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(r, LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.QUARANTINED, o.status(),
                    "挑一个患者就是「把 A 的化验挂到 B 名下」，且行数对得上不报错");
            assertTrue(o.reason().contains("3 个不同患者"));
        }

        @Test
        @DisplayName("abs_patient_count=1 或是 NULL（单患者）时正常入仓")
        void singlePatientAccepted() {
            FactBloodgasMapper.StgRow one = new FactBloodgasMapper.StgRow(
                    "src-1", Long.toString(SRC_PATIENT), 1, "rec-1",
                    SofaItemCodes.PAO2, "95", "mmHg",
                    Instant.parse("2025-01-10T00:00:00Z"));
            assertEquals(FactBloodgasMapper.Status.ACCEPTED,
                    mapper(Stays.SINGLE).map(one, LOADED_AT).status());

            FactBloodgasMapper.StgRow unknown = new FactBloodgasMapper.StgRow(
                    "src-2", Long.toString(SRC_PATIENT), null, "rec-2",
                    SofaItemCodes.PAO2, "95", "mmHg",
                    Instant.parse("2025-01-10T00:00:00Z"));
            assertEquals(FactBloodgasMapper.Status.ACCEPTED,
                    mapper(Stays.SINGLE).map(unknown, LOADED_AT).status());
        }
    }

    @Nested
    @DisplayName("采样时间缺失")
    class MissingSampleTime {

        @Test
        @DisplayName("隔离而非用报告时间顶替（实测最长滞后 13.7 小时）")
        void quarantined() {
            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row(SofaItemCodes.PAO2, "95", null), LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("报告时间"));
            assertTrue(o.reason().contains("13.7"),
                    "原因须给出量化依据，否则下一个人会以为用报告时间没问题");
        }
    }

    @Nested
    @DisplayName("患者标识形态")
    class PatientIdShape {

        @Test
        @DisplayName("UUID 形态隔离，原因与「为空」不同")
        void uuidQuarantined() {
            FactBloodgasMapper.StgRow r = new FactBloodgasMapper.StgRow(
                    "src-1", "0f8b3a1c9d2e4f5a8b7c6d5e4f3a2b1c", 1, "rec-1",
                    SofaItemCodes.PAO2, "95", "mmHg",
                    Instant.parse("2025-01-10T00:00:00Z"));

            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(r, LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("UUID"));
        }

        @Test
        @DisplayName("为空隔离，原因点明源系统未写入")
        void emptyQuarantined() {
            FactBloodgasMapper.StgRow r = new FactBloodgasMapper.StgRow(
                    "src-1", "  ", 1, "rec-1", SofaItemCodes.PAO2, "95", "mmHg",
                    Instant.parse("2025-01-10T00:00:00Z"));

            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(r, LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.QUARANTINED, o.status());
            assertTrue(o.reason().contains("为空"));
            assertTrue(!o.reason().contains("UUID"), "两种情况排查方向不同，原因不能混");
        }
    }

    @Nested
    @DisplayName("停留归属")
    class StayAttribution {

        @Test
        @DisplayName("时点落在停留外时过滤，不挪到最近停留")
        void outsideWindowFiltered() {
            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row(SofaItemCodes.PAO2, "95", Instant.parse("2024-12-01T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.FILTERED, o.status());
            assertTrue(o.reason().contains("停留窗口"));
        }

        @Test
        @DisplayName("无停留记录时过滤为「非 ICU 白名单」")
        void noStayFiltered() {
            FactBloodgasMapper.Outcome o = mapper(Stays.EMPTY).map(
                    row(SofaItemCodes.PAO2, "95", Instant.parse("2025-01-10T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.FILTERED, o.status());
            assertTrue(o.reason().contains("ICU 白名单"));
        }
    }

    @Nested
    @DisplayName("临床合理性：打标不拦截")
    class Implausible {

        @Test
        @DisplayName("FiO2 填成小数形态（0.4）时入仓但打标")
        void fio2AsFractionFlagged() {
            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row(SofaItemCodes.FIO2_BLOODGAS, "0.4",
                            Instant.parse("2025-01-10T00:00:00Z")), LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.ACCEPTED, o.status(),
                    "可能是真实吸纯氧外的低浓度，也可能是填错形态；ETL 无权丢数据");
            assertTrue(o.reason().contains("小数形态"));
        }

        @Test
        @DisplayName("PaO2=900 越界时入仓并打标，存真值不夹紧")
        void outOfRangePao2FlaggedNotDropped() {
            // 界限取 700：吸纯氧下 PaO2 可达 600 以上，500 属真实可能值不该打标。
            // 900 才是没有临床情形能解释的数（多为单位或录入错误）。
            FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(
                    row(SofaItemCodes.PAO2, "900", Instant.parse("2025-01-10T00:00:00Z")),
                    LOADED_AT);

            assertEquals(FactBloodgasMapper.Status.ACCEPTED, o.status());
            assertTrue(o.reason().contains("超出可记录范围"));
            assertEquals(new BigDecimal("900"), o.row().itemValue(), "存真值不夹紧");
        }
    }

    @Test
    @DisplayName("非数值原值保留在 item_json_value，不丢文本")
    void textValueKeptRaw() {
        FactBloodgasMapper.Outcome o = mapper(Stays.SINGLE).map(
                row(SofaItemCodes.PAO2, "<20", Instant.parse("2025-01-10T00:00:00Z")),
                LOADED_AT);

        assertEquals(FactBloodgasMapper.Status.ACCEPTED, o.status());
        assertNull(o.row().itemValue(), "非数值无法解析为 DECIMAL");
        assertEquals("<20", o.row().itemJsonValue(), "原值必须留，否则无法回溯");
    }
}

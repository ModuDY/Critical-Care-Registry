package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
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
 * {@link FactMedicationMapper} 的口径守护。
 *
 * <p>这组用例全部来自真库实测出来的坑，不是假想的边界：
 * <ol>
 *   <li>「一条 drug 明细」与「一次给药」是 1:N（实测最多 1:13），
 *       主键必须用 drug 行 id；</li>
 *   <li>{@code item_id} 允许为空——{@code drug_code} 行级命中只有 97%，
 *       剩下 3% 是配方串，强制非空会丢弃或填 0；</li>
 *   <li>{@code speed} 是体积泵速 {@code ml/h}，不是剂量速率；
 *       能否折算由 {@code speed_derivable} 单独标记；</li>
 *   <li>{@code start_time} 为空时必须隔离，不能拿 {@code create_time} 顶替。</li>
 * </ol>
 */
class FactMedicationMapperTest {

    private static final Instant IN = Instant.parse("2026-01-05T08:00:00Z");
    private static final Instant OUT = Instant.parse("2026-01-10T08:00:00Z");
    private static final Instant AT = Instant.parse("2026-01-06T10:00:00Z");
    private static final Instant LOADED = Instant.parse("2026-11-01T00:00:00Z");
    private static final String PATIENT = "1846000000000000001";
    private static final String BATCH = "t-20261101";

    private static Map<Long, List<FactScoreMapper.StayWindow>> stays() {
        return Map.of(Long.valueOf(PATIENT),
                List.of(new FactScoreMapper.StayWindow(11L, 22L, 33L, IN, OUT)));
    }

    private static FactMedicationMapper mapper(Map<String, Long> items,
                                               Map<String, FactMedicationMapper.ExecuteInfo> exec) {
        return new FactMedicationMapper(stays(), items, exec, BATCH);
    }

    private static FactMedicationMapper.ExecuteInfo execute(Instant at, String speed) {
        return new FactMedicationMapper.ExecuteInfo(at, speed, "ml/h", "去甲肾上腺素", "g-1");
    }

    private static FactMedicationMapper.SourceRow row(String srcId, String executeId,
                                                      String code, String name, String dose,
                                                      String doseUnit, Double liquid) {
        return new FactMedicationMapper.SourceRow(srcId, executeId, PATIENT, code, name,
                dose, doseUnit, liquid, 0);
    }

    @Test
    @DisplayName("正常行：时点取自 execute 的 start_time，剂量与泵速各自入列")
    void mapsNormalRow() {
        FactMedicationMapper m = mapper(Map.of("2201260040", 7L),
                Map.of("e-1", execute(AT, "4.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-1", "e-1", "2201260040", "重酒石酸去甲肾上腺素注射液",
                        "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status(), out.reason());
        FactMedicationMapper.FactRow f = out.fact();
        assertEquals(11L, f.stayId());
        assertEquals(22L, f.patientId());
        assertEquals(33L, f.encounterId());
        assertEquals(7L, f.itemId(), "在字典里的编码必须带出 item_id");
        assertEquals(AT, f.executeTime(), "时点必须取 execute 的 start_time，不是入库时间");
        assertEquals(new BigDecimal("4"), f.drugDose());
        assertEquals("mg", f.drugDoseUnit());
        assertEquals(new BigDecimal("4.0"), f.speed());
        assertEquals("ml/h", f.speedUnit(), "泵速单位必须如实保留 ml/h");
        assertEquals("g-1", f.groupId(), "group_id 用于把溶媒与主药归为一组");
        assertEquals("e-1", f.executeId());
    }

    @Test
    @DisplayName("药品编码不在字典里：仍入仓，item_id 为 null——不能丢弃也不能填 0")
    void unknownDrugCodeKeepsRowWithNullItemId() {
        // 实测 drug_code 行级命中 97%，未命中的 3% 是「NS48ml+多巴胺2mg」这类配方串
        FactMedicationMapper m = mapper(Map.of("2201260040", 7L),
                Map.of("e-1", execute(AT, "5.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-2", "e-1", "NS48ml+多巴胺2mg", "NS48ml+多巴胺2mg",
                        "2", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status(), out.reason());
        assertNull(out.fact().itemId(), "未命中字典必须留空，填 0 会与 dim_item 左连接出「未知项目」");
        assertEquals("NS48ml+多巴胺2mg", out.fact().drugCode(), "原始编码必须保留以可追溯");
        assertEquals("NS48ml+多巴胺2mg", out.fact().drugName());
    }

    @Test
    @DisplayName("同一 execute 的多条明细必须各自成行——不能被聚合成一行")
    void multipleDrugsOfSameExecuteStaySeparate() {
        // 实测一个 execute 最多挂 13 条明细；聚合会让组分互相覆盖、只剩最后一个
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, "4.0")));
        FactMedicationMapper.Outcome a = m.map(
                row("d-3", "e-1", null, "0.9%NS 48ml", "48", "ml", 48.0), LOADED);
        FactMedicationMapper.Outcome b = m.map(
                row("d-4", "e-1", null, "去甲肾上腺素 4mg", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.ACCEPTED, a.status());
        assertEquals(FactMedicationMapper.Status.ACCEPTED, b.status());
        assertEquals("d-3", a.fact().srcRecordId());
        assertEquals("d-4", b.fact().srcRecordId());
        assertEquals("ml", a.fact().drugDoseUnit());
        assertEquals("mg", b.fact().drugDoseUnit());
    }

    @Test
    @DisplayName("execute 的 start_time 为空：隔离，不得用入库时间顶替")
    void missingStartTimeIsQuarantined() {
        // 实测 5,089 行属此情形。若拿 create_time 顶替，时点整体偏移后
        // 仍落在停留窗内，看起来完全正常——这是最隐蔽的一类错
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(null, "4.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-5", "e-1", null, "去甲肾上腺素 4mg", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
        assertTrue(out.reason().contains("start_time"),
                "原因必须点明是 start_time 缺失，实际: " + out.reason());
    }

    @Test
    @DisplayName("execute 不存在：隔离而不是过滤——18.8% 的孤儿要能被看见")
    void orphanExecuteIsQuarantined() {
        // 实测 B 院 179,927 行（18.8%）的 execute_id 在 execute 表里找不到上级。
        // 记为过滤会与「非 ICU 白名单」混成同一个数字，而前者是院方要修的源问题
        FactMedicationMapper m = mapper(Map.of(), Map.of());
        FactMedicationMapper.Outcome out = m.map(
                row("d-6", "e-missing", null, "去甲肾上腺素 4mg", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
        assertTrue(out.reason().contains("e-missing"));
    }

    @Test
    @DisplayName("孤儿原因必须说「上级记录缺失」，不能含糊地说「或已作废」")
    void orphanReasonNamesMissingParentNotDeletion() {
        // 【实测订正】原文案写「源数据缺陷或上级已作废」——一个含糊的并列，
        // 读者无法判断该找院方修数据还是接受现状。回源库逐个核对 B 院那
        // 179,927 个 id 得到明确答案：
        //   药品明细自己的 del_flag = 0        179,927 / 179,927
        //   上级在 patient_advice_execute 存在  0 / 179,927
        // 即一条都不在源库，不是「存在但被作废」。文案必须陈述这个事实。
        FactMedicationMapper m = mapper(Map.of(), Map.of());
        FactMedicationMapper.Outcome out = m.map(
                row("d-7", "e-ghost", null, "去甲肾上腺素 4mg", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
        assertTrue(out.reason().contains("不存在"),
                "必须明说上级记录不存在，实际: " + out.reason());
        assertFalse(out.reason().contains("或上级已作废"),
                "不能保留「或已作废」这种含糊并列——实测一条都不是作废，"
                        + "而是压根不存在。实际: " + out.reason());
    }

    @Test
    @DisplayName("给药时点不在停留窗内：过滤，且原因里有时点与停留数")
    void outsideStayIsFiltered() {
        FactMedicationMapper m = mapper(Map.of(),
                Map.of("e-1", execute(Instant.parse("2025-06-01T00:00:00Z"), "4.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-7", "e-1", null, "去甲肾上腺素 4mg", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.FILTERED, out.status());
        assertTrue(out.reason().contains("停留窗口"), out.reason());
    }

    @Test
    @DisplayName("时点同时落在两个停留窗内：隔离，不猜归属")
    void ambiguousStayIsQuarantined() {
        Map<Long, List<FactScoreMapper.StayWindow>> two = Map.of(
                Long.valueOf(PATIENT), List.of(
                        new FactScoreMapper.StayWindow(11L, 22L, 33L, IN, OUT),
                        new FactScoreMapper.StayWindow(12L, 22L, 33L, IN, OUT)));
        FactMedicationMapper m = new FactMedicationMapper(two, Map.of(),
                Map.of("e-1", execute(AT, "4.0")), BATCH);
        FactMedicationMapper.Outcome out = m.map(
                row("d-8", "e-1", null, "去甲肾上腺素 4mg", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
        assertTrue(out.reason().contains("歧义"), out.reason());
    }

    @Test
    @DisplayName("source_record_id 超过 32 字符：隔离，禁止截断")
    void tooLongSrcIdIsQuarantined() {
        String longId = "18460000000000000000000000000000"; // 32 位，正好边界
        FactMedicationMapper accepted = mapper(Map.of(), Map.of("e-1", execute(AT, "4.0")));
        assertEquals(FactMedicationMapper.Status.ACCEPTED,
                accepted.map(row(longId, "e-1", null, "药", "4", "mg", 48.0), LOADED).status());

        FactMedicationMapper.Outcome out = accepted.map(
                row(longId + "9", "e-1", null, "药", "4", "mg", 48.0), LOADED);
        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
    }

    @Test
    @DisplayName("drug_code 与 drug_name 都为空：隔离——无法标识药品")
    void bothCodeAndNameEmptyIsQuarantined() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, "4.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-9", "e-1", "  ", "  ", "4", "mg", 48.0), LOADED);
        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
    }

    @Test
    @DisplayName("能否折算剂量速率：溶媒量为 0 或空时判 n，不判 0 速率")
    void derivableRequiresPositiveLiquidAmount() {
        // 实测 liquid_amount 13.3% 为空或 0；为 0 时除法无意义，
        // 但与「速率确实是 0」是两件事，必须能区分
        assertEquals(FactMedicationMapper.DERIVABLE_YES,
                FactMedicationMapper.derivable(new BigDecimal("4"), 48.0));
        assertEquals(FactMedicationMapper.DERIVABLE_NO,
                FactMedicationMapper.derivable(new BigDecimal("4"), 0.0));
        assertEquals(FactMedicationMapper.DERIVABLE_NO,
                FactMedicationMapper.derivable(new BigDecimal("4"), null));
        assertEquals(FactMedicationMapper.DERIVABLE_NO,
                FactMedicationMapper.derivable(null, 48.0),
                "没有 drug_dose 就无从折算");
    }

    @Test
    @DisplayName("剂量超出 DECIMAL 刻度：按 4 位四舍五入，不靠数据库静默截断")
    void doseScaleIsRoundedExplicitly() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, "4.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-10", "e-1", null, "药", "3.14159265", "mg", 48.0), LOADED);
        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status());
        assertEquals(new BigDecimal("3.1416"), out.fact().drugDose());
    }

    @Test
    @DisplayName("泵速为空但剂量有值：item_value 取剂量，speed 为 null")
    void missingSpeedFallsBackToDose() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, null)));
        FactMedicationMapper.Outcome out = m.map(
                row("d-11", "e-1", null, "药", "4", "mg", 48.0), LOADED);
        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status());
        assertEquals(new BigDecimal("4"), out.fact().itemValue());
        assertEquals("mg", out.fact().itemUnit());
        assertNull(out.fact().speed());
    }

    @Test
    @DisplayName("剂量与泵速都为空：落 item_json_value 保留原文，不丢行")
    void bothMissingFallsBackToRawText() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, null)));
        FactMedicationMapper.Outcome out = m.map(
                row("d-12", "e-1", null, "药", "不详", "mg", 48.0), LOADED);
        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status());
        assertNull(out.fact().itemValue());
        assertEquals("不详", out.fact().itemJsonValue(), "非数值原文必须保留，不能因解析失败丢行");
    }

    @Test
    @DisplayName("UUID 形态的 patient_id：隔离并说明形态，不当作空值")
    void uuidPatientIsQuarantined() {
        FactMedicationMapper m = new FactMedicationMapper(Map.of(), Map.of(),
                Map.of("e-1", execute(AT, "4.0")), BATCH);
        FactMedicationMapper.Outcome out = m.map(
                new FactMedicationMapper.SourceRow("d-13", "e-1",
                        "2c91808498cf91c30198d0eb5bca1ba7", null, "药", "4", "mg", 48.0, 0),
                LOADED);
        assertEquals(FactMedicationMapper.Status.QUARANTINED, out.status());
        assertTrue(out.reason().contains("UUID"), out.reason());
    }

    @Test
    @DisplayName("已入仓的行必须带 load_batch 与 del_flag=0")
    void acceptedRowCarriesBatchAndDelFlag() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, "4.0")));
        FactMedicationMapper.FactRow f = m.map(
                row("d-14", "e-1", null, "药", "4", "mg", 48.0), LOADED).fact();
        assertNotNull(f);
        assertEquals(BATCH, f.loadBatch());
        assertEquals("0", f.delFlag());
        assertEquals(LOADED, f.storeTime(), "store_time 是入库时间，与 execute_time 区分");
    }

    // ---- 装不进 DECIMAL(14,4) 的剂量/泵速 ----
    // 原来这里只判了小数位（超了显式四舍五入），整数位完全没判。
    // 11 位整数直接写进去，报错点在 executeBatch()，一次 Error 1264 整批回滚。

    @Test
    @DisplayName("剂量整数位装不下：数值置空，原文仍落 item_json_value")
    void doseRangeOverflowKeepsRawText() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, null)));
        FactMedicationMapper.Outcome out = m.map(
                row("d-15", "e-1", null, "药", "12345678901", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status(), out.reason());
        assertNull(out.fact().drugDose(), "装不下的剂量必须置空，不能硬写");
        assertNull(out.fact().itemValue());
        assertEquals("12345678901", out.fact().itemJsonValue(),
                "原文必须留在文本列，否则这个剂量从此查不到");
        assertTrue(out.reason().contains("drug_dose=12345678901"), out.reason());
        assertTrue(out.reason().contains("DECIMAL(14,4)"), out.reason());
    }

    @Test
    @DisplayName("剂量装不下但泵速正常：item_value 取泵速，原文仍要留")
    void doseOverflowKeepsRawEvenWhenSpeedUsable() {
        // 这一条是最容易做错的：只按「item_value 有没有值」决定要不要落原文，
        // 就会因为泵速补了位而认为「这行有值」，把装不下的剂量彻底丢掉。
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, "4.0")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-16", "e-1", null, "药", "12345678901", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status(), out.reason());
        assertNull(out.fact().drugDose());
        assertEquals(new BigDecimal("4.0"), out.fact().itemValue(), "泵速正常就照常用");
        assertEquals("ml/h", out.fact().itemUnit());
        assertEquals("12345678901", out.fact().itemJsonValue(),
                "否则这行只剩泵速，那个装不下的剂量连原文都查不到");
        assertTrue(out.reason().contains("drug_dose"), out.reason());
    }

    @Test
    @DisplayName("泵速整数位越界只置空泵速，剂量照旧入 item_value")
    void speedRangeOverflowNullsSpeedOnly() {
        FactMedicationMapper m = mapper(Map.of(), Map.of("e-1", execute(AT, "12345678901")));
        FactMedicationMapper.Outcome out = m.map(
                row("d-17", "e-1", null, "药", "4", "mg", 48.0), LOADED);

        assertEquals(FactMedicationMapper.Status.ACCEPTED, out.status(), out.reason());
        assertNull(out.fact().speed());
        assertEquals(new BigDecimal("4"), out.fact().itemValue(), "剂量没越界就不该受牵连");
        assertEquals("mg", out.fact().itemUnit());
        assertTrue(out.reason().contains("speed=12345678901"), out.reason());
    }
}

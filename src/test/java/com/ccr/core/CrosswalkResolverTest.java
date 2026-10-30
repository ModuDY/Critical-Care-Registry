package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * crosswalk 解析。
 * <p>
 * 核心守住一条：<b>任何歧义都不得被"聪明"地猜成一个结果</b>。
 * 一次被猜错的停留归属，在论文里就是一个错分类的病人，且无法事后发现。
 */
class CrosswalkResolverTest {

    private static final String UUID_A = "a1b2c3d4-1111-2222-3333-444455556666";
    private final CrosswalkResolver resolver = new CrosswalkResolver();

    @Test
    @DisplayName("三级键齐全时匹配成功")
    void matchedWhenAllKeysPresent() {
        List<StayMapping> m = resolver.resolve(List.of(
                new SrcStay("1001", "P001", "H001")));

        assertEquals(1, m.size());
        assertEquals(MatchStatus.MATCHED, m.get(0).status());
        assertEquals("P001", m.get(0).patientKey());
        assertEquals("H001", m.get(0).encounterKey());
        assertFalse(m.get(0).excludedFromFact());
    }

    @Test
    @DisplayName("缺患者注册号 → UNMATCHED，且不进入事实层")
    void unmatchedWithoutPatientKey() {
        StayMapping m = resolver.resolve(List.of(new SrcStay("1002", null, "H002"))).get(0);

        assertEquals(MatchStatus.UNMATCHED, m.status());
        assertNull(m.patientKey());
        assertTrue(m.excludedFromFact());
    }

    @Test
    @DisplayName("缺住院流水号 → UNMATCHED；停留能追到患者但追不到住院")
    void unmatchedWithoutEncounterKey() {
        StayMapping m = resolver.resolve(List.of(new SrcStay("1003", "P003", ""))).get(0);

        assertEquals(MatchStatus.UNMATCHED, m.status());
        assertEquals("P003", m.patientKey());
        assertNull(m.encounterKey());
        assertTrue(m.excludedFromFact());
    }

    @Test
    @DisplayName("同一住院流水号出现在两个患者下 → AMBIGUOUS，绝不按第一个患者分配")
    void ambiguousWhenSerialSharedAcrossPatients() {
        List<StayMapping> m = resolver.resolve(List.of(
                new SrcStay("1004", "P004", "H999"),
                new SrcStay("1005", "P005", "H999")));

        for (StayMapping x : m) {
            assertEquals(MatchStatus.AMBIGUOUS, x.status(), x.srcStayId());
            assertNull(x.encounterKey(), "冲突时不得给出住院键，否则下游会当真");
            assertTrue(x.excludedFromFact());
        }
        assertTrue(m.get(0).detail().contains("H999"), m.get(0).detail());
    }

    @Test
    @DisplayName("同一患者多次入 ICU 是正常现象，不算歧义（方案 §1.1 注 4）")
    void repeatedStayForSamePatientIsNormal() {
        List<StayMapping> m = resolver.resolve(List.of(
                new SrcStay("2001", "P010", "H010"),
                new SrcStay("2002", "P010", "H010")));

        assertEquals(2, m.size(), "两次停留必须各自成行，不能按住院号去重");
        for (StayMapping x : m) {
            assertEquals(MatchStatus.MATCHED, x.status());
            assertEquals("H010", x.encounterKey());
        }
    }

    @Test
    @DisplayName("多个患者多个住院的混合批次逐条独立判定")
    void mixedBatch() {
        List<StayMapping> m = resolver.resolve(List.of(
                new SrcStay("3001", "P100", "H100"),   // ok
                new SrcStay("3002", "P101", null),      // 缺住院
                new SrcStay("3003", null, "H103"),      // 缺患者
                new SrcStay("3004", "P104", "H104"),    // ok
                new SrcStay("3005", "P100", "H105")));  // 同患者换住院，正常

        assertEquals(5, m.size());
        assertEquals(MatchStatus.MATCHED, m.get(0).status());
        assertEquals(MatchStatus.UNMATCHED, m.get(1).status());
        assertEquals(MatchStatus.UNMATCHED, m.get(2).status());
        assertEquals(MatchStatus.MATCHED, m.get(3).status());
        assertEquals(MatchStatus.MATCHED, m.get(4).status());
    }

    @Test
    @DisplayName("停留主键必须唯一可用：重复 src_stay_id 由唯一键拦截，本类不改写 id")
    void keepsSourceStayIdVerbatim() {
        StayMapping m = resolver.resolve(List.of(new SrcStay("9999", "P9", "H9"))).get(0);

        assertEquals("9999", m.srcStayId(), "不得用 serial_no 或 id 拼接生成新键");
    }

    @Test
    @DisplayName("同一患者混用 UUID 与纯数字住院号时，对账能列出该患者")
    void detectsMixedSerialFormats() {
        List<SrcStay> stays = List.of(
                new SrcStay("4001", "P200", UUID_A),
                new SrcStay("4002", "P200", "12345"));

        Map<String, Set<String>> mixed = resolver.mixedSerialFormats(stays);

        assertTrue(mixed.containsKey("P200"), "方案 §1.4 结论四：按流水号 join 只会匹配上新格式那一半");
        assertEquals(Set.of("uuid", "numeric"), mixed.get("P200"));
    }

    @Test
    @DisplayName("格式一致的患者不出现在混用清单里，避免噪音掩盖真问题")
    void noMixedWhenFormatConsistent() {
        List<SrcStay> stays = List.of(
                new SrcStay("5001", "P300", "11111"),
                new SrcStay("5002", "P300", "22222"));

        assertTrue(resolver.mixedSerialFormats(stays).isEmpty());
    }

    @Test
    @DisplayName("流水号格式判定：uuid / numeric / empty / other")
    void serialFormatDetection() {
        assertEquals("uuid", new SrcStay("1", "P", UUID_A).serialFormat());
        assertEquals("numeric", new SrcStay("1", "P", "12345").serialFormat());
        assertEquals("empty", new SrcStay("1", "P", "  ").serialFormat());
        assertEquals("other", new SrcStay("1", "P", "H-001").serialFormat());
    }

    @Test
    @DisplayName("空停留主键在构造期即拒绝")
    void rejectsBlankStayId() {
        assertThrows(IllegalArgumentException.class, () -> new SrcStay("", "P1", "H1"));
        assertThrows(IllegalArgumentException.class, () -> new SrcStay(null, "P1", "H1"));
    }

    @Test
    @DisplayName("匹配状态与事实层准入：只有 matched 允许进入")
    void matchStatusGate() {
        assertTrue(MatchStatus.MATCHED.entersFact());
        assertFalse(MatchStatus.UNMATCHED.entersFact());
        assertFalse(MatchStatus.AMBIGUOUS.entersFact());
        assertEquals("ambiguous", MatchStatus.AMBIGUOUS.code());
        assertThrows(IllegalArgumentException.class, () -> MatchStatus.from("MERGED"));
    }
}

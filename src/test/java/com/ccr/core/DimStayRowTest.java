package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** dim_stay 行构建：准入校验与 LOS 计算。 */
class DimStayRowTest {

    private static final Instant IN = Instant.parse("2026-10-01T08:00:00Z");
    private static final StayMapping OK =
            new StayMapping("1001", "P1", "H1", MatchStatus.MATCHED, "ok");

    @Test
    @DisplayName("MATCHED 映射可构建，LOS 按小时两位小数")
    void buildsFromMatched() {
        DimStayRow row = DimStayRow.from(OK, IN, IN.plusSeconds(3600 * 30), "2");

        assertEquals("1001", row.srcStayId());
        assertEquals(StayOutcome.DISCHARGE, row.outcome());
        assertTrue(row.finalized());
        assertEquals(new BigDecimal("30.00"), row.losHours());
    }

    @Test
    @DisplayName("非 MATCHED 映射一律拒绝写入——否则会产生归属不明却看似正常的停留")
    void rejectsUnmatchedAndAmbiguous() {
        StayMapping unmatched = new StayMapping("1002", "P2", null, MatchStatus.UNMATCHED, "缺住院号");
        StayMapping ambiguous = new StayMapping("1003", "P3", null, MatchStatus.AMBIGUOUS, "流水号冲突");

        for (StayMapping m : new StayMapping[]{unmatched, ambiguous}) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> DimStayRow.from(m, IN, IN.plusSeconds(60), "2"));
            assertTrue(ex.getMessage().contains(m.status().code()), ex.getMessage());
        }
    }

    @Test
    @DisplayName("仍在院（无出科时间）：LOS 为 null，且不计为已结算")
    void stillInIcu() {
        DimStayRow row = DimStayRow.from(OK, IN, null, "2");

        assertNull(row.losHours(), "仍在院不能算出停留时长");
        assertFalse(row.finalized(), "未结算不得计入存活分母");
        assertNotNull(row.outcome());
    }

    @Test
    @DisplayName("负 LOS 原样保留并标记，不修正为 0（方案 §4.6.2 要求核实前不纳入）")
    void negativeLosIsPreserved() {
        Instant out = IN.minusSeconds(3600 * 5);
        DimStayRow row = DimStayRow.from(OK, IN, out, "2");

        assertEquals(new BigDecimal("-5.00"), row.losHours());
        assertTrue(row.hasNegativeLos(),
                "改成 0 会让明显的数据错误变成看起来正常的 0 小时停留，从此没人查");
    }

    @Test
    @DisplayName("正常 LOS 不标记异常")
    void normalLosNotFlagged() {
        DimStayRow row = DimStayRow.from(OK, IN, IN.plusSeconds(3600 * 48), "2");

        assertFalse(row.hasNegativeLos());
    }

    @Test
    @DisplayName("入科时间缺失时拒绝——它是 dim_stay 的 NOT NULL 列")
    void rejectsMissingInDepartTime() {
        assertThrows(IllegalArgumentException.class,
                () -> DimStayRow.from(OK, null, IN, "2"));
    }

    @Test
    @DisplayName("结局未知的停留仍可入库，但标记为未结算")
    void unknownOutcomeStillStoredButNotFinalized() {
        DimStayRow row = DimStayRow.from(OK, IN, IN.plusSeconds(3600), null);

        assertEquals(StayOutcome.UNKNOWN, row.outcome());
        assertFalse(row.finalized());
        assertNotNull(row.losHours(), "LOS 仍可计算，未知的是结局不是时长");
    }
}

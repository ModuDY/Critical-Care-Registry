package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 结局映射：方案 §4.5 的编码语义与结算规则。 */
class StayOutcomeTest {

    @Test
    @DisplayName("out_vest_type 编码映射：1 转科 / 2 出院 / 3 死亡 / 4 临终 / 5 自动转院")
    void mapsKnownCodes() {
        assertEquals(StayOutcome.TRANSFER_WARD, StayOutcome.fromOutVestType("1"));
        assertEquals(StayOutcome.DISCHARGE, StayOutcome.fromOutVestType("2"));
        assertEquals(StayOutcome.DEATH, StayOutcome.fromOutVestType("3"));
        assertEquals(StayOutcome.HOSPICE, StayOutcome.fromOutVestType("4"));
        assertEquals(StayOutcome.TRANSFER_HOSPITAL, StayOutcome.fromOutVestType("5"));
    }

    @Test
    @DisplayName("null 或未知编码落到 unknown，绝不猜测")
    void unknownForNullOrUnrecognized() {
        assertEquals(StayOutcome.UNKNOWN, StayOutcome.fromOutVestType(null));
        assertEquals(StayOutcome.UNKNOWN, StayOutcome.fromOutVestType(""));
        assertEquals(StayOutcome.UNKNOWN, StayOutcome.fromOutVestType("9"));
        assertEquals(StayOutcome.UNKNOWN, StayOutcome.fromOutVestType("death"));
    }

    @Test
    @DisplayName("B 院实测 87 条 null：必须保留为 unknown，不能当作出院")
    void nullIsNotDischarge() {
        StayOutcome o = StayOutcome.fromOutVestType(null);

        assertNotEquals(StayOutcome.DISCHARGE, o,
                "把结局未知算成出院会系统性低估死亡率");
        assertEquals("unknown", o.code());
    }

    @Test
    @DisplayName("结算规则：有结局且有出科时间才算已结算")
    void finalizedRequiresOutcomeAndOutTime() {
        assertTrue(StayOutcome.DEATH.finalized(true));
        assertTrue(StayOutcome.DISCHARGE.finalized(true));
        assertFalse(StayOutcome.UNKNOWN.finalized(true), "结局未知不得算已结算");
        assertFalse(StayOutcome.DEATH.finalized(false), "仍在院不得算已结算");
    }

    @Test
    @DisplayName("编码取值为小写英文，与 dim_stay.outcome 的 CHECK 口径一致")
    void codesAreLowercase() {
        for (StayOutcome o : StayOutcome.values()) {
            assertEquals(o.code(), o.code().toLowerCase());
        }
        assertEquals("transfer_ward", StayOutcome.TRANSFER_WARD.code());
    }
}

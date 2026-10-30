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

    /**
     * DDL 里 {@code dim_stay.outcome} 的列宽必须容得下最长的取值。
     * <p>
     * 这不是形式检查。曾经 MySQL 侧定成 {@code VARCHAR(16)}，而
     * {@code transfer_hospital} 是 17 字符——严格模式报 1406，
     * 非严格模式截断成 {@code transfer_hospita}。
     * 截断后 DQ {@code outcome_mapping_error} 拿截断值与 CASE 结果比对恒不相等，
     * 于是这条 blocking 检查每次 ETL 后都稳定命中，看起来像"映射逻辑写错了"，
     * 实际是列宽不够。把最长取值钉死在测试里，改 DDL 时会立刻被这条挡下。
     */
    @Test
    @DisplayName("最长 outcome 取值 17 字符，dim_stay.outcome 列宽必须容得下")
    void longestOutcomeFitsColumn() {
        int longest = 0;
        String longestCode = null;
        for (StayOutcome o : StayOutcome.values()) {
            if (o.code().length() > longest) {
                longest = o.code().length();
                longestCode = o.code();
            }
        }

        assertEquals("transfer_hospital", longestCode);
        assertEquals(17, longest, "列宽下限由最长的 outcome 取值决定");

        // 两库 DDL 的实际列宽。DM 侧 LENGTH_IN_CHAR=0 按字节计，故要求 ×3。
        assertTrue(columnChars("deploy/sql/mysql/004_p1_dims.sql", "outcome") >= longest,
                "MySQL 的 dim_stay.outcome 容不下 " + longestCode + "（" + longest + " 字符）");
        int dmBytes = columnChars("deploy/sql/dm/004_p1_dims.sql", "outcome");
        assertTrue(dmBytes >= longest * 3,
                "DM 的 dim_stay.outcome 按字节计，" + longest + " 字符需要 " + (longest * 3) + " 字节");
    }

    /** 从 DDL 里取某列声明中 VARCHAR 的长度数字 */
    private static int columnChars(String relativePath, String column) {
        java.nio.file.Path p = java.nio.file.Path.of(relativePath);
        String sql;
        try {
            sql = java.nio.file.Files.readString(p);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读不到 DDL: " + relativePath, e);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^\\s*" + column + "\\s+VARCHAR\\((\\d+)\\)", java.util.regex.Pattern.MULTILINE)
                .matcher(sql);
        if (!m.find()) {
            throw new IllegalStateException(relativePath + " 中找不到 " + column + " 的 VARCHAR 定义");
        }
        return Integer.parseInt(m.group(1));
    }

    /** DM 侧 VARCHAR 按字节计（LENGTH_IN_CHAR=0），MySQL 侧按字符计 */
    private static int dmWidthRatio() {
        return 3;
    }
}

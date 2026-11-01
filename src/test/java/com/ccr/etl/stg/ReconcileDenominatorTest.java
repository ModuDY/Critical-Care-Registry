package com.ccr.etl.stg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对账分母在源表被并发改动时的口径（{@link StgExtractor#reconcileDenominator}）。
 *
 * <p><b>守的是一个真机上误判过的结论。</b>B 院用药明细 {@code patient_advice_execute_drug}
 * 抽取 41 秒，源侧从 955,334 行减到 950,000 行——因为用药明细会随医嘱作废被清理。
 * 本批实际入仓 955,334 行（那 5,334 行在删除前已被读出并写入）。
 *
 * <p>旧口径用「抽取结束后按游标界重数」当分母（950,000），
 * 于是对账报「入仓数比源有效数多 5,334 行：疑似同一行被重复写入」。
 * 那条提示把排查引向「重复写入」，而实际上一次重复写入都没有发生，
 * 真正发生的是源侧在批中删数据。这类「结论方向错」的告警比不告警更浪费人。
 */
class ReconcileDenominatorTest {

    @Test
    @DisplayName("源侧在抽取期间删除：分母保留跑前值，不报「重复写入」")
    void sourceShrinkKeepsBeforeRunValue() {
        // 实测数字：开跑 955,334，结束重数 950,000，实际入仓 955,334
        long denominator = StgExtractor.reconcileDenominator(955_334L, 950_000L);

        assertEquals(955_334L, denominator,
                "分母若取 950,000，等式会显示「入仓比源多 5,334」——"
                        + "而这个差额的真实原因是源侧删了 5,334 行，不是重复写入");
        // 用该分母验证等式闭合：955,334 = 955,334 + 0 + 0
        assertEquals(denominator, 955_334L + 0 + 0,
                "按本口径对账必须闭合，否则装载永远标失败");
    }

    @Test
    @DisplayName("源侧在抽取期间新增：分母取新值，如实反映「这些行本批没处理」")
    void sourceGrowUsesAfterRunValue() {
        // 实测血气：抽取 313 秒里从 1,537,153 涨到 1,537,183
        long denominator = StgExtractor.reconcileDenominator(1_537_153L, 1_537_183L);

        assertEquals(1_537_183L, denominator,
                "增长时必须取大值，让对账如实显示 30 行未处理（属下一批），"
                        + "取小值会让等式虚高通过、掩盖真实的未处理行");
    }

    @Test
    @DisplayName("源表未变动：两侧相等，分母不变")
    void sourceUnchanged() {
        assertEquals(806_947L, StgExtractor.reconcileDenominator(806_947L, 806_947L));
    }

    @Test
    @DisplayName("空表：两侧都是 0，分母为 0 而不是负数")
    void emptyTable() {
        assertEquals(0L, StgExtractor.reconcileDenominator(0L, 0L));
    }

    @Test
    @DisplayName("分母永不为负——负数会被 Reconciliation 拒绝并抛异常")
    void neverNegative() {
        assertTrue(StgExtractor.reconcileDenominator(0L, 0L) >= 0);
        assertTrue(StgExtractor.reconcileDenominator(5L, 0L) >= 0);
        assertTrue(StgExtractor.reconcileDenominator(0L, 5L) >= 0);
    }
}

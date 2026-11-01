package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对账等式的守护测试（任务 T2.5，方案 §6.1）。
 * <p>
 * 这里守的不是「能不能算出差额」，而是<b>判定方向</b>：
 * 差异必须被逐行解释，不允许用阈值放过。下面每个用例都对应一种真实的退化写法。
 */
class ReconciliationTest {

    private static Reconciliation of(long source, long loaded, long filtered, long quarantined) {
        return new Reconciliation("stg_observation", "20261030",
                source, loaded, filtered, quarantined, List.of());
    }

    @Test
    @DisplayName("差额为零时通过对账")
    void balancesWhenNothingIsUnexplained() {
        // 1000 行进来，900 入仓，80 明确过滤，20 明确隔离
        Reconciliation r = of(1000, 900, 80, 20);
        assertTrue(r.balanced());
        assertEquals(0, r.unexplainedCount());
        assertEquals(100, r.explainedCount());
        assertTrue(r.describeImbalance().contains("对账通过"));
    }

    @Test
    @DisplayName("差额为一也要拒绝——不允许任何阈值放行")
    void rejectsEvenOneUnexplainedRow() {
        // 这是最容易被"宽容化"的一格：只差 1 行，1000 行里占 0.1%，
        // 用「差异率 < 1% 即通过」的写法会放过它。方案 §6.1 不允许：
        // 无法解释的差异不得通过。丢的那一行可能是某个病人的唯一一次血气。
        Reconciliation r = of(1000, 899, 80, 20);
        assertFalse(r.balanced());
        assertEquals(1, r.unexplainedCount());
        assertTrue(r.describeImbalance().contains("去向不明"));
    }

    @Test
    @DisplayName("入仓数多于源有效数也要拒绝——重复写入比丢数据更隐蔽")
    void rejectsWhenLoadedExceedsSource() {
        // 入仓 1001 > 源有效 1000，差额 -1。
        // 若实现写成 Math.abs(diff) 或只判 diff > 0，这种重复写入会被判为通过。
        Reconciliation r = of(1000, 1001, 0, 0);
        assertFalse(r.balanced());
        assertEquals(-1, r.unexplainedCount());
        assertTrue(r.describeImbalance().contains("重复写入"));
    }

    @Test
    @DisplayName("过滤与隔离的归因也计入已解释量")
    void countsBothFilteredAndQuarantined() {
        // 只把 filteredCount 计入、漏掉 quarantinedCount 是常见疏漏。
        // 隔离是本项目的既定动作（结构级错误入仓即拦截，隔离而非丢弃），
        // 漏算它会让每个有隔离的批次都误报对账失败。
        Reconciliation r = of(500, 300, 50, 150);
        assertEquals(200, r.explainedCount());
        assertEquals(0, r.unexplainedCount());
        assertTrue(r.balanced());
    }

    @Test
    @DisplayName("源有效数为零且无入仓时通过对账")
    void balancesOnEmptyBatch() {
        // 夜间窗口可能整批没有新数据。若把 0 当成"未执行"而报错，
        // 会让空批次也触发告警，久而久之对账告警被习惯性忽略。
        Reconciliation r = of(0, 0, 0, 0);
        assertTrue(r.balanced());
        assertEquals(0, r.unexplainedCount());
    }

    @Test
    @DisplayName("负数计数在构造时即被拒绝")
    void rejectsNegativeCounts() {
        // 负计数只可能来自统计口径本身写错（例如 COUNT 查错了表）。
        // 放任它参与运算，unexplainedCount 会出现负数差额而误判为"已解释"。
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> of(-1, 0, 0, 0));
        assertTrue(ex.getMessage().contains("不能为负"));
    }

    @Test
    @DisplayName("缺少 taskCode 或 loadBatch 时拒绝构造")
    void requiresTaskAndBatch() {
        // 对账结果必须能归因到「哪个通道、哪个批次」，否则出现差异时无从排查。
        assertThrows(IllegalArgumentException.class,
                () -> new Reconciliation(null, "20261030", 1, 1, 0, 0, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Reconciliation("stg_observation", "  ", 1, 1, 0, 0, List.of()));
    }

    @Test
    @DisplayName("追加原因不改原对象，且原因不可变")
    void withReasonIsImmutable() {
        Reconciliation base = new Reconciliation("stg_observation", "20261030",
                100, 90, 0, 0, List.of("源侧过滤 status<>1"));
        Reconciliation added = base.withReason("排除测试患者");

        // withReason 若直接改原 List，两处引用会看到同一份内容，
        // 调用方在别处 add 就会污染已发出的结果。
        assertEquals(1, base.reasons().size());
        assertEquals(2, added.reasons().size());
        assertNotEquals(base, added);
    }

    @Test
    @DisplayName("空白原因被忽略，不产生空条目")
    void ignoresBlankReason() {
        Reconciliation base = of(1, 1, 0, 0);
        assertEquals(base, base.withReason("   "));
        assertEquals(base, base.withReason(null));
    }

    @Test
    @DisplayName("原因列表不可被外部修改")
    void reasonsListIsUnmodifiable() {
        Reconciliation r = new Reconciliation("stg_observation", "20261030",
                1, 1, 0, 0, List.of("a"));
        assertThrows(UnsupportedOperationException.class,
                () -> r.reasons().add("b"));
    }

    /**
     * 分母绝不能由分子之和反推。
     *
     * <p>本轮曾写成 {@code sourceTotal = loaded + filtered + quarantined}。
     * 代入判据：
     * <pre>
     *   unexplained = sourceValid - loaded - explained
     *               = (loaded+filtered+quarantined) - loaded - (filtered+quarantined)
     *               ≡ 0
     * </pre>
     * 于是对账<b>永远通过</b>：无论丢多少行、写入被吞多少次。
     * 这个类存在的唯一目的就是抓这类差额（历史上「少搬 88%」正是它抓出来的），
     * 一旦分母来自分子之和，它就退化为一句必然成立的废话。
     *
     * <p>本测试用「分母恰等于分子之和」这个具体输入钉住语义：
     * 这种输入在正常抽取里不该出现（分母必须来自独立测量），
     * 但若有人再把分母写成分子求和，这里会立刻暴露它检测不出任何丢失。
     */
    @Test
    @DisplayName("分母等于分子之和时差额恒为 0——这正是必须禁止的写法")
    void denominatorFromNumeratorIsTautological() {
        long filtered = 10;
        long quarantined = 5;

        // 分母跟着入仓数一起缩小时，差额永远为 0：丢数据也照样「通过」。
        for (long loaded : new long[]{100, 50, 0}) {
            long denominator = loaded + filtered + quarantined;
            Reconciliation r = new Reconciliation("stg_lis", "b", denominator,
                    loaded, filtered, quarantined, List.of());
            assertEquals(0, r.unexplainedCount(),
                    "分母由分子求和时差额必然为 0，无法检测丢失");
            assertTrue(r.balanced());
        }

        // 对照：分母来自独立测量（固定 100），入仓只有 50 时应当明显不通过。
        Reconciliation measured = new Reconciliation("stg_lis", "b", 100, 50,
                filtered, quarantined, List.of());
        assertEquals(35, measured.unexplainedCount(),
                "独立测量的分母才能暴露丢失：100 − 50 − 15 = 35");
        assertFalse(measured.balanced());
    }
}

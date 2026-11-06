package com.ccr.etl.stg;

import com.ccr.etl.Reconciliation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对账在「抽取期间源侧删除」时的口径（P0 现场缺陷，2026-11-06 实跑抓出）。
 *
 * <p><b>守的是实跑里报出来的一句话：</b>
 * <pre>
 *   etl_stg_io_module_item_record/20261106
 *   入仓数比源有效数多 3 行：疑似同一行被重复写入，或源侧统计漏算
 *   etl_stg_observe_module_item_record/20261106
 *   入仓数比源有效数多 543 行
 * </pre>
 *
 * <p><b>根因不是真的重复写入，而是删除量被漏掉。</b>旧写法把删除量算成
 * {@code max(0, loaded - bounded)}，而 {@code bounded} 是「区间内<b>全部</b>现存行」，
 * 它已经包含了被过滤的行。于是只要删掉的是 {@code del_flag=0} 的行、
 * 而区间里还存在被过滤的行，这个差值就会被它们抵掉、算成 0 ——
 * 删除量丢了，可 {@code filterLoss} 仍按现存行数扣减，等式立刻变成负差额。
 *
 * <p>正确口径是<b>两个现存量相减</b>：删除量 = 入仓数 − 区间内满足过滤的现存行数，
 * 因为只有「满足过滤」的行才可能被搬进来。被过滤的行永远进不了仓，
 * 拿它们当分子去抵删除量，在数学上就没有依据。
 */
class ReconcileDeletedDuringRunTest {

    @Test
    @DisplayName("删掉的行恰好与过滤行同数时，旧口径把删除量算成 0 —— 泄漏出负差额")
    void oldFormulaHidesDeletionWhenFilteredRowsMaskIt() {
        // 区间原有 1,000 行；其中 10 行 del_flag<>0（不会入仓），入仓 990。
        // 抽取期间源侧删掉 5 行 del_flag=0 的行。
        long loaded = 990L;
        long boundedAfter = 995L;   // 1,000 − 删掉的 5（10 行过滤的仍在区间内）

        // 旧写法：max(0, loaded - bounded) = max(0, -5) = 0 → 删除量丢失
        long oldGone = Math.max(0, loaded - boundedAfter);
        assertEquals(0L, oldGone,
                "旧口径算出 0，而真实删了 5 行——这正是不平衡的来源，本断言让它显形");

        // 旧 filterLoss = bounded − (满足 filter 的现存行 + 删除量)
        long presentWithFilter = 985L;  // 1,000 − 10 过滤 − 5 删除
        long oldFilterLoss = Math.max(0, boundedAfter - (presentWithFilter + oldGone));
        // 旧分母 = max(bounded, loaded) = 995
        long oldSource = StgExtractor.reconcileDenominator(boundedAfter, loaded);

        Reconciliation oldRec = new Reconciliation("t", "20261106",
                oldSource, loaded, oldFilterLoss, 0L, List.of());
        assertEquals(-5L, oldRec.unexplainedCount(),
                "旧口径的差额恰好是 −5：报「比源多 5 行」，指向一个不存在的重复写入");
        assertFalse(oldRec.balanced());
    }

    @Test
    @DisplayName("正确口径：删除量由「入仓 − 满足过滤的现存行」得出，等式闭合")
    void newFormulaClosesTheGap() {
        long loaded = 990L;
        long boundedAfter = 995L;
        long presentWithFilter = 985L;

        // 删除量 = 入仓数 − 区间内满足过滤的现存行数（只有这类行可能被搬）
        long gone = Math.max(0, loaded - presentWithFilter);
        assertEquals(5L, gone, "删除了 5 行，必须被如实算出");

        // 分母 = 现存区间行数 + 读取后被删的行数（它们已合法入仓）
        long sourceTotal = boundedAfter + gone;
        // filterLoss 只看现存行，不再掺入删除量（删除量已整体加进分母）
        long filterLoss = boundedAfter - presentWithFilter;

        Reconciliation rec = new Reconciliation("t", "20261106",
                sourceTotal, loaded, filterLoss, 0L, List.of());
        assertTrue(rec.balanced(), rec.describeImbalance());
        assertEquals(1_000L, rec.sourceValidCount(),
                "分母回到区间原有行数：995（现存）+ 5（已删但已入仓）");
        assertEquals(10L, rec.filteredCount(), "被过滤的 10 行仍如实计入");
    }

    @Test
    @DisplayName("错误信息必须带四个计数——否则现场只看到「多 543 行」无法定位")
    void imbalanceMessageCarriesAllCounts() {
        Reconciliation rec = new Reconciliation("etl_stg_observe_module_item_record",
                "20261106", 100L, 643L, 0L, 0L, List.of());

        String msg = rec.describeImbalance();
        assertTrue(msg.contains("源 100"), msg);
        assertTrue(msg.contains("入仓 643"), msg);
        assertTrue(msg.contains("过滤 0"), msg);
        assertTrue(msg.contains("隔离 0"), msg);
        assertTrue(msg.contains("543"), "差额本身仍要说清: " + msg);
    }

    @Test
    @DisplayName("无删除时口径退化为原行为：分母=区间行数，过滤数照旧")
    void noDeletionDegradesToOldBehavior() {
        long loaded = 400L;
        long boundedAfter = 400L;
        long presentWithFilter = 400L;

        long gone = Math.max(0, loaded - presentWithFilter);
        assertEquals(0L, gone);

        Reconciliation rec = new Reconciliation("t", "20261106",
                boundedAfter + gone, loaded, boundedAfter - presentWithFilter, 0L, List.of());
        assertTrue(rec.balanced());
        assertEquals(400L, rec.sourceValidCount());
    }
}

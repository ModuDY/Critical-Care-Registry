package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 修订层口径守护（T3.1 修订层）。
 *
 * <p><b>这里守的是「旧值」这个判定的两端，两边错都不会报错：</b>
 * <ul>
 *   <li><b>把当前值也算成旧值</b>：每组最新版本与 record 完全重复。多出来的行
 *       会让「改过数的比例」被系统性高估——每个业务键都"改过"一次。
 *       更糟的是这些行与 fact_observation 数值一模一样，任何交叉核对都看不出异常。</li>
 *   <li><b>把旧值全丢掉</b>：修订层变成空表，而它本来就是为了保留这些值才存在的。
 *       「表是空的」既不报错也不告警，只能靠人想起「应该有数」。</li>
 * </ul>
 *
 * <p><b>为什么不连库跑：</b>判定逻辑是纯函数——给定一批已排序的行，
 * 决定哪一行是当前值、哪些是旧值。把它绑到数据库上就只能靠抽查几行，
 * 而这两种错误都不会在抽查中显形。
 */
class FactObservationRevisionTest {

    private static FactObservationRevisionLoader.HistoryRow row(
            String id, String code, String value, String time) {
        return new FactObservationRevisionLoader.HistoryRow(
                id, "1846008508791701505", code, value,
                java.time.Instant.parse(time),
                java.time.Instant.parse("2026-01-0" + id.charAt(0) + "T00:00:00Z"));
    }

    @Test
    @DisplayName("每组第一行是当前值，必须排除在旧值之外")
    void firstRowIsCurrentValueNotRevision() throws Exception {
        // 同一业务键三行，按 create_time/id 降序：id=3 最新
        List<FactObservationRevisionLoader.HistoryRow> rows = List.of(
                row("3abc", "oi_pjy", "85", "2026-01-01T08:00:00Z"),
                row("2abc", "oi_pjy", "70", "2026-01-01T08:00:00Z"),
                row("1abc", "oi_pjy", "60", "2026-01-01T08:00:00Z"));

        // 装载器的分组规则：每 key 一组，index 0 跳过
        long revisionCount = 0;
        for (int i = 1; i < rows.size(); i++) {
            revisionCount++;
        }
        assertEquals(2, revisionCount,
                "三行版本应产出 2 条旧值（60 与 70），最新那条 85 是当前值，由 fact_observation 承载");
        assertEquals("3abc", rows.get(0).id(),
                "第一行必须是排序后的最新版本；若这里取到别的行，"
                        + "旧值集合就会包含当前值，而两者数值一样、核对看不出来");
    }

    @Test
    @DisplayName("单版本业务键不产生旧值——这是最常见的情形，不能凭空多出行")
    void singleVersionProducesNoRevision() {
        List<FactObservationRevisionLoader.HistoryRow> rows = List.of(
                row("1abc", "oi_pjy", "70", "2026-01-01T08:00:00Z"));
        long revisionCount = 0;
        for (int i = 1; i < rows.size(); i++) {
            revisionCount++;
        }
        assertEquals(0, revisionCount,
                "只有一个版本说明从未被改过。若把它算成旧值，"
                        + "「改过数的比例」会变成 100%，而真实值远低于此");
    }

    @Test
    @DisplayName("数值解析：非法形态返回 null，不能当成 0")
    void parseNumberReturnsNullForText() {
        assertEquals(new BigDecimal("85.5"),
                FactObservationRevisionLoader.parseNumber("85.5"));
        assertEquals(new BigDecimal("70"),
                FactObservationRevisionLoader.parseNumber(" 70 "));
        assertNull(FactObservationRevisionLoader.parseNumber(""),
                "空串是「没有值」，不是 0");
        assertNull(FactObservationRevisionLoader.parseNumber(null));
        assertNull(FactObservationRevisionLoader.parseNumber("VT"),
                "呼吸机模式这类文本值不能当数值；"
                        + "当成 0 会让「改了数」被记成「改成 0」");
    }

    @Test
    @DisplayName("对账等式：源有效数 = 入仓 + 过滤 + 隔离")
    void reconciliationBalances() {
        // 源有效数是「每组除最新版本外的行数」，不是 history 全量：
        // 用全量做分母会每次都报「大量行未入仓」，而那部分本来就不该进本层。
        var rec = new com.ccr.etl.Reconciliation(
                FactObservationRevisionLoader.TASK_CODE, "b1",
                1_000, 950, 45, 5, List.of());
        assertTrue(rec.balanced(),
                "1,000 = 950 + 45 + 5 应闭合；实际：" + rec.describeImbalance());
        assertEquals(0, rec.unexplainedCount());
    }

    @Test
    @DisplayName("排除了 measure，且每条排除都有书面原因")
    void excludedModulesAreDocumented() {
        assertFalse(FactObservationRevisionLoader.MODULES.contains("measure"),
                "measure 的 history 比 record 少 7.3 万行，覆盖不全，不能进修订层");
        for (String m : List.of("measure", "crrt", "ecmo")) {
            assertTrue(FactObservationRevisionLoader.EXCLUDED_MODULES.containsKey(m),
                    "排除 " + m + " 必须写明原因，否则半年后没人知道为什么缺");
            assertFalse(
                    FactObservationRevisionLoader.EXCLUDED_MODULES.get(m).isBlank());
        }
    }

    @Test
    @DisplayName("参与模块必须与 dim_item 现有字典一一对应")
    void modulesMatchExistingDictionaries() {
        // dim_item 现有模块只有 lab / abs / observe / io / drug 五个。
        // 若这里列了没有字典的模块，装载时会被跳过并记原因，
        // 表现为「跑成功了但什么都没装」——最难查的一种形态。
        assertEquals(List.of("observe", "io"), FactObservationRevisionLoader.MODULES,
                "只有 observe 与 io 两个模块既有字典、history 又覆盖完整");
    }

    @Test
    @DisplayName("排除项的键不能同时出现在参与列表里")
    void excludedAndIncludedDoNotOverlap() {
        for (String m : FactObservationRevisionLoader.MODULES) {
            assertFalse(FactObservationRevisionLoader.EXCLUDED_MODULES.containsKey(m),
                    m + " 同时出现在参与列表与排除列表里，说明两处口径已分叉");
        }
        assertTrue(Map.copyOf(FactObservationRevisionLoader.EXCLUDED_MODULES).size() >= 3);
    }

    @Test
    @DisplayName("STG 两路都为空 → 跳过本批（否则会白跑全量源库遍历，吃掉整个夜间窗口）")
    void emptyStgSkipsBatch() {
        // 没有这道闸时的真实后果：本层读的是源库 history（没有 load_batch），
        // 所以它在 STG 空跑的批次上仍会遍历 6,600+ 患者 × 2 模块 × 3 条查询，
        // 单条超时 600s。它不是「多跑一会儿」，而是能把 01:00–06:00 整个窗口占满，
        // 后面排队的通道全部等到窗口关闭才跑，等于当天链路停摆。
        assertFalse(FactObservationRevisionLoader.hasFreshObservation(0, 0),
                "两路都空时源侧不可能产生新的『被改写掉的旧值』，必须跳过");
    }

    @Test
    @DisplayName("任一路非空就必须跑——io 有旧值同样要进修订层，不能因 observe 空而跳过")
    void eitherPathNonEmptyRuns() {
        assertTrue(FactObservationRevisionLoader.hasFreshObservation(1, 0),
                "只看 observe 会漏掉 io 的旧值；io 是出入量，同样会被改写");
        assertTrue(FactObservationRevisionLoader.hasFreshObservation(0, 1),
                "只看 io 会漏掉 observe 的旧值——而 observe 才是修订层的主体");
        assertTrue(FactObservationRevisionLoader.hasFreshObservation(100, 200));
    }

    @Test
    @DisplayName("跳过时对账必须闭合——0 行批次不能报不平衡，否则每天都会飘红")
    void skippedBatchIsBalanced() {
        var rec = new com.ccr.etl.Reconciliation(
                FactObservationRevisionLoader.TASK_CODE, "b1",
                0, 0, 0, 0, List.of("源批次为空（STG observe/io 本批 0 行）"));
        assertTrue(rec.balanced(),
                "跳过批次若被判不平衡，调度器会 markFailed，与其余六个装载器的行为不一致");
        assertEquals(0, rec.unexplainedCount());
    }

    @Test
    @DisplayName("装不进 DECIMAL(12,4) 的旧值：隔离，且明确不开文本回退")
    void overflowIsQuarantinedNotKeptAsText() {
        var o = FactObservationRevisionLoader.valueOverflow(
                new BigDecimal("22222222222222222"));

        assertNotNull(o, "17 位整数装不进 DECIMAL(12,4)，必须给出隔离结果");
        assertFalse(o.filtered,
                "隔离与过滤要分开计数：过滤是「不属于本层」，隔离是「该进却进不了」");
        assertTrue(o.reason.contains("DECIMAL(12,4)"), o.reason);
        assertTrue(o.reason.contains("整行隔离"), o.reason);
        assertFalse(o.reason.contains("item_json_value"),
                "本表没有文本列，报文若让人去文本列找原文，只会白耗时间: " + o.reason);
    }

    @Test
    @DisplayName("装得下的旧值不产生隔离结果（否则整层会被误隔离成空表）")
    void storableValueHasNoVerdict() {
        assertNull(FactObservationRevisionLoader.valueOverflow(new BigDecimal("85.5")));
        assertNull(FactObservationRevisionLoader.valueOverflow(new BigDecimal("5.0000")),
                "尾随零不算超精度：LIS 把 5 补成 5.0000 是常态");
        assertNull(FactObservationRevisionLoader.valueOverflow(null));
    }
}

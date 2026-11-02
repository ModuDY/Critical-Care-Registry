package com.ccr.etl.stg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 观测取数口径的语义守护（T3.1 离线推进）。
 *
 * <p><b>为什么要用「检查生成的 SQL 形态」而不是跑数据：</b>
 * 这段逻辑有两个失败模式，两者对账都能平衡、都不报错：
 * <ul>
 *   <li>去重键错 → 行数变少，但少得不多（业务键重复率约 0.1%），
 *       对账只看「源 vs 入仓」总量时会被判成「隔离/过滤」，一路绿灯；</li>
 *   <li>「最新」判据错 → 行数完全正确，只是取到了<b>旧值</b>。
 *       这最隐蔽：护士把血压从 60 改成 85，取旧值会让 SOFA 心血管项虚高。</li>
 * </ul>
 * 这两条只能靠把 SQL 钉死在测试里，改坏就红。
 */
class ObserveSqlTest {

    private static final String T = "zing_icu_db_prod.patient_crrt_module_item";
    private static final List<String> COLS =
            List.of("id", "patient_id", "item_code", "item_value", "item_time");

    @Test
    @DisplayName("去重键必须是 (computer_record_id, item_code, item_time)——方案 §1.8 实测结论")
    void dedupKeyIsBusinessKey() {
        assertEquals(List.of("computer_record_id", "item_code", "item_time"),
                ObserveSql.DEDUP_KEY);
        String sql = ObserveSql.latestPerBusinessKey(T, COLS, "");
        assertTrue(sql.contains("PARTITION BY computer_record_id, item_code, item_time"),
                "分区键必须是业务键，不能用 id：_history 与 _record 的 id 交集为 0，"
                        + "id 在 history 里是另一次写入，不代表同一条业务记录");
    }

    @Test
    @DisplayName("「最新」先按 update_time 再退回 create_time，且都以 DESC 排序")
    void latestOrderingPrefersUpdateTime() {
        String sql = ObserveSql.latestPerBusinessKey(T, COLS, "");
        assertTrue(sql.contains("ORDER BY update_time DESC, create_time DESC"),
                "改值会刷新 update_time；首次写入的 update_time 可能为空，须退回 create_time");
        assertTrue(sql.contains("id DESC"),
                "同秒多版本必须再加确定性 tie-breaker，"
                        + "否则「保留哪条」取决于物理扫描顺序，重跑结果会变");
    }

    @Test
    @DisplayName("外层必须只取 rn=1，否则去重等于没做")
    void filtersToLatestRowOnly() {
        String sql = ObserveSql.latestPerBusinessKey(T, COLS, "");
        assertTrue(sql.endsWith("WHERE t.rn = 1"),
                "没有 rn=1 过滤，窗口函数只是给每行标了号，全部行照样插入");
    }

    @Test
    @DisplayName("过滤条件只进内层：先按有效行去重，再取最新")
    void filterGoesInner() {
        String sql = ObserveSql.latestPerBusinessKey(T, COLS, "del_flag = 0");
        int inner = sql.indexOf("FROM " + T);
        int filterAt = sql.indexOf("WHERE del_flag = 0");
        int outerWhere = sql.lastIndexOf("WHERE t.rn = 1");
        assertTrue(filterAt > 0 && filterAt < inner + 200,
                "del_flag 过滤必须在内层：若放外层，被作废的最新版本会挡住更早的"
                        + "有效版本，导致该业务键整条消失");
        assertTrue(outerWhere > filterAt, "外层那个 WHERE 只用于 rn=1");
    }

    @Test
    @DisplayName("空过滤条件不应生成残缺的 WHERE")
    void blankFilterProducesNoWhere() {
        String sql = ObserveSql.latestPerBusinessKey(T, COLS, "  ");
        assertFalse(sql.contains("WHERE  WHERE") || sql.contains("WHERE )"),
                "空过滤必须干净地不拼 WHERE，否则语法错误会让整批失败");
        assertTrue(sql.contains("WHERE t.rn = 1"));
    }

    @Test
    @DisplayName("源表名由口径决定：A 院取 history，B 院取 record")
    void sourceTableFollowsFlavor() {
        assertEquals("patient_observe_module_item_history",
                ObserveSql.sourceTable("patient_observe_module_item", ObserveSource.HISTORY_DEDUP));
        assertEquals("patient_observe_module_item_record",
                ObserveSql.sourceTable("patient_observe_module_item", ObserveSource.RECORD));
    }

    @Test
    @DisplayName("只有 history 口径需要去重；record 口径不能去重")
    void onlyHistoryNeedsDedup() {
        assertTrue(ObserveSource.HISTORY_DEDUP.needsDedup());
        assertFalse(ObserveSource.RECORD.needsDedup(),
                "B 院 _record 已是当前值。对它按业务键去重会误删同一时点的"
                        + "不同项目，也会把合法重复测量压成一行");
    }

    @Test
    @DisplayName("未配置口径必须报错，不能给默认值")
    void parseRejectsBlank() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ObserveSource.parse("  "));
        assertTrue(e.getMessage().contains("必须显式选择"),
                "给默认值等于「悄悄按某一院口径跑」，这正是要防的事");
    }

    @Test
    @DisplayName("口径取值应宽容常见写法，但拒绝未知值")
    void parseAcceptsKnownSpellings() {
        assertEquals(ObserveSource.RECORD, ObserveSource.parse("record"));
        assertEquals(ObserveSource.RECORD, ObserveSource.parse(" RECORD "));
        assertEquals(ObserveSource.HISTORY_DEDUP, ObserveSource.parse("history"));
        assertEquals(ObserveSource.HISTORY_DEDUP, ObserveSource.parse("history-dedup"));
        assertThrows(IllegalArgumentException.class, () -> ObserveSource.parse("records"));
    }

    @Test
    @DisplayName("去重口径不得按 id 分批——切开后每批各留一行，对账还不报错")
    void dedupRefusesChunkedCursor() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ObserveSql.requireFullScanForDedup(ObserveSource.HISTORY_DEDUP, 50_000,
                        "stg_observe_module_item_record"));
        assertTrue(e.getMessage().contains("不能按 id 分批"),
                "必须点明是「分批」这个具体原因，否则排查会去查去重键写错");
        assertTrue(e.getMessage().contains("不报错"),
                "还要说明它不报错——否则会有人以为跑通了就没问题");
    }

    @Test
    @DisplayName("record 口径不受分批限制——本身就是当前值，无版本可去重")
    void recordAllowsChunkedCursor() {
        assertDoesNotThrow(
                () -> ObserveSql.requireFullScanForDedup(ObserveSource.RECORD, 50_000,
                        "stg_observe_module_item_record"));
    }
}

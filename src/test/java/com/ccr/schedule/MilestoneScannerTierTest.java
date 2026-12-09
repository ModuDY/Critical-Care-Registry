package com.ccr.schedule;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 里程碑临期提醒的分档逻辑。
 *
 * <p><b>为什么这个测试重要</b>：分档前「还有 7 天」与「明天到期」是同一个事件
 * （{@code MILESTONE_DUE}）同一级别（WARN），紧迫度没有梯度 ——
 * 用户对前者不会动作、对后者必须动作，却看不出区别。
 * 而分档写错时的症状是「看起来正常」：通知照发，只是全发在同一档，
 * 没有任何异常会提示。
 *
 * <p><b>边界值为什么必须逐个断言</b>：{@code daysLeft <= 0} 与 {@code daysLeft <= 3}
 * 两个条件的边界（0/1/3/4/7）若写反，表现是「今天到期的被当成还有 3 天」——
 * 提醒照发、级别照给，只是紧迫度错了，验收时数一数通知条数是发现不了的。
 */
class MilestoneScannerTierTest {

    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 9);

    private static Map<String, Object> row(String planDate) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("projectCode", "P001");
        r.put("stepKey", "cohort");
        r.put("planDate", planDate);
        return r;
    }

    // ------------------------------------------------------------------
    // 分档边界
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4-7 天 → MILESTONE_DUE（INFO，最弱档）")
    void sevenToFourDays() {
        assertEquals(MilestoneScanner.EVENT_DUE,
                MilestoneScanner.tierOf(row("2026-12-16"), TODAY), "7 天");
        assertEquals(MilestoneScanner.EVENT_DUE,
                MilestoneScanner.tierOf(row("2026-12-13"), TODAY), "4 天");
    }

    @Test
    @DisplayName("1-3 天 → MILESTONE_DUE_SOON（WARN）")
    void threeToOneDays() {
        assertEquals(MilestoneScanner.EVENT_DUE_SOON,
                MilestoneScanner.tierOf(row("2026-12-12"), TODAY), "3 天");
        assertEquals(MilestoneScanner.EVENT_DUE_SOON,
                MilestoneScanner.tierOf(row("2026-12-11"), TODAY), "2 天");
        assertEquals(MilestoneScanner.EVENT_DUE_SOON,
                MilestoneScanner.tierOf(row("2026-12-10"), TODAY), "1 天");
    }

    @Test
    @DisplayName("今天到期 → MILESTONE_DUE_TODAY（不是 SOON）")
    void todayDue() {
        assertEquals(MilestoneScanner.EVENT_DUE_TODAY,
                MilestoneScanner.tierOf(row("2026-12-09"), TODAY),
                "daysLeft=0 必须归今天到期档，而不是 SOON —— "
                        + "「今天不做」明天就是逾期。");
    }

    @Test
    @DisplayName("边界 3/4 必须分属两档（写反了症状是「看起来正常」）")
    void boundaryThreeFour() {
        assertNotEquals(
                MilestoneScanner.tierOf(row("2026-12-12"), TODAY),
                MilestoneScanner.tierOf(row("2026-12-13"), TODAY),
                "3 天与 4 天必须落在不同档。若同档，紧迫度梯度就塌了，"
                        + "而通知条数不变、级别也不报错 —— 验收时发现不了。");
        assertEquals(MilestoneScanner.SOON_THRESHOLD_DAYS, 3, "阈值应为 3 天");
    }

    @Test
    @DisplayName("日期解析失败归最弱档，不抛异常")
    void unparseableDateFallsBackToDue() {
        assertEquals(MilestoneScanner.EVENT_DUE,
                MilestoneScanner.tierOf(row("not-a-date"), TODAY));
        assertEquals(MilestoneScanner.EVENT_DUE,
                MilestoneScanner.tierOf(row(null), TODAY));
        assertEquals(MilestoneScanner.EVENT_DUE,
                MilestoneScanner.tierOf(row(""), TODAY));
        assertEquals(MilestoneScanner.EVENT_DUE,
                MilestoneScanner.tierOf(null, TODAY), "row 为 null 也不能 NPE");
    }

    @Test
    @DisplayName("三档 eventType 互不相同 —— 去重键是 eventType + bizCode")
    void tiersAreDistinctEventTypes() {
        assertNotEquals(MilestoneScanner.EVENT_DUE, MilestoneScanner.EVENT_DUE_SOON);
        assertNotEquals(MilestoneScanner.EVENT_DUE_SOON, MilestoneScanner.EVENT_DUE_TODAY);
        assertNotEquals(MilestoneScanner.EVENT_DUE, MilestoneScanner.EVENT_DUE_TODAY);
        assertNotEquals(MilestoneScanner.EVENT_OVERDUE, MilestoneScanner.EVENT_DUE_TODAY);

        // 三档 + 逾期共四种，去重键是 eventType + bizCode（NotifyEngine:363-385），
        // eventType 不同即天然隔离，不会被 1440 分钟窗口互相吞掉。
        assertEquals(4, java.util.Set.of(
                MilestoneScanner.EVENT_DUE,
                MilestoneScanner.EVENT_DUE_SOON,
                MilestoneScanner.EVENT_DUE_TODAY,
                MilestoneScanner.EVENT_OVERDUE).size());
    }

    // ------------------------------------------------------------------
    // 结构守卫
    // ------------------------------------------------------------------

    @Test
    @DisplayName("只有逾期与今天到期挂 receiverFallback，1 天以上的临期不挂")
    void fallbackOnlyForOverdueAndToday() throws IOException {
        String src = Files.readString(
                ROOT.resolve("src/main/java/com/ccr/schedule/MilestoneScanner.java"),
                StandardCharsets.UTF_8);

        int emitIdx = src.indexOf("private EmitOutcome emit(");
        assertTrue(emitIdx > 0, "找不到 emit 方法");
        String body = src.substring(emitIdx);

        int fbIdx = body.indexOf("ctx.put(\"receiverFallback\"");
        assertTrue(fbIdx > 0, "emit 里必须有 receiverFallback 分支");
        // 取「包住这行 ctx.put 的 if 条件」：向上找到最近的 if (，而不是固定取 N 字符 ——
        // 固定窗口会随注释长度漂移，注释一改测试就假红。
        int ifIdx = body.lastIndexOf("if (", fbIdx);
        assertTrue(ifIdx > 0, "receiverFallback 必须包在 if 条件里");
        int closeIdx = body.indexOf(") {", ifIdx);
        assertTrue(closeIdx > ifIdx, "找不到 if 条件的结束");
        String cond = body.substring(ifIdx, closeIdx);

        assertTrue(cond.contains("EVENT_OVERDUE") && cond.contains("EVENT_DUE_TODAY"),
                "receiverFallback 的条件必须同时覆盖逾期与今天到期。"
                        + "今天到期要兜底：「今天不做」明天就是逾期。");

        // 1 天以上的临期不能挂：否则没配成员的课题每周给全体管理员发一轮临期提醒，
        // 两周后管理员就不再点开这个通知了（MilestoneScanner 既有注释的判断）
        assertFalse(cond.contains("EVENT_DUE_SOON"),
                "MILESTONE_DUE_SOON 不该挂 receiverFallback —— 临期是提醒，"
                        + "发不出去不该升级成全员打扰。");
        assertFalse(cond.contains("EVENT_DUE)"),
                "MILESTONE_DUE（4-7 天）不该挂 receiverFallback。");
    }

    @Test
    @DisplayName("runOnce 必须用 tierOf 分档，不能写死 MILESTONE_DUE")
    void runOnceUsesTierOf() throws IOException {
        String src = Files.readString(
                ROOT.resolve("src/main/java/com/ccr/schedule/MilestoneScanner.java"),
                StandardCharsets.UTF_8);

        int runOnceIdx = src.indexOf("public Map<String, Object> runOnce(");
        assertTrue(runOnceIdx > 0);
        String body = src.substring(runOnceIdx, src.indexOf("private List<Map<String, Object>> scan("));

        assertTrue(body.contains("tierOf("),
                "runOnce 的临期循环必须调用 tierOf 分档。"
                        + "若仍写死 emit(\"MILESTONE_DUE\", ...)，分档规则永远命中不到。");
        // 逾期仍走固定事件，不能被分档逻辑影响
        assertTrue(body.contains("emit(EVENT_OVERDUE"),
                "逾期必须仍走 EVENT_OVERDUE —— 分档只作用于临期区间。");
    }

    // ------------------------------------------------------------------
    // 049 规则种子
    // ------------------------------------------------------------------

    @Test
    @DisplayName("049 双方言：两条新规则 + DUE 降级为 INFO + 存量 UPDATE")
    void tierRulesPresentInBothDialects() throws IOException {
        for (String file : new String[]{
                "deploy/sql/dm/049_milestone_tiers.sql",
                "deploy/sql/mysql/049_milestone_tiers.sql"}) {
            Path p = ROOT.resolve(file);
            assertTrue(Files.exists(p), file + " 不存在");
            String sql = Files.readString(p, StandardCharsets.UTF_8);

            assertTrue(sql.contains("'RULE-MILESTONE-DUE-SOON'"), file + " 缺 DUE-SOON");
            assertTrue(sql.contains("'RULE-MILESTONE-DUE-TODAY'"), file + " 缺 DUE-TODAY");
            assertTrue(sql.contains("'MILESTONE_DUE_SOON'"), file + " 缺事件类型 MILESTONE_DUE_SOON");
            assertTrue(sql.contains("'MILESTONE_DUE_TODAY'"), file + " 缺事件类型 MILESTONE_DUE_TODAY");

            // 事件类型必须与 Java 侧一致，否则规则永不命中
            assertEquals("MILESTONE_DUE_SOON", MilestoneScanner.EVENT_DUE_SOON);
            assertEquals("MILESTONE_DUE_TODAY", MilestoneScanner.EVENT_DUE_TODAY);

            // 存量库迁移：INSERT WHERE NOT EXISTS 只对全新库生效
            assertTrue(sql.contains("UPDATE zing_ccr_db_prod.job_notify_rule"),
                    file + " 缺存量库 UPDATE。030/034 的种子对已部署库不生效，"
                            + "只写 INSERT 等于「新库分档、老库照旧单档」。");

            // DUE 降级：分档前 4-7 天也是 WARN，与 1-3 天没区别
            assertTrue(sql.contains("level       = 'INFO'"),
                    file + " 必须把 RULE-MILESTONE-DUE 从 WARN 降到 INFO —— "
                            + "否则 4-7 天与 1-3 天同级，紧迫度梯度没建立起来。");

            // 三档 dedup 一律 1440：分档靠 eventType，不靠去重窗口
            assertFalse(sql.contains("dedup_minutes = 240"),
                    file + " 不应用 dedup 表达提醒频率 —— 概念混用，"
                            + "半年后没人说得清 dedup 是防刷屏还是加密提醒。");
        }
    }

    @Test
    @DisplayName("049 不能含 || 拼接（MySQL 的 || 是逻辑或）")
    void noOracleConcat() throws IOException {
        for (String file : new String[]{
                "deploy/sql/dm/049_milestone_tiers.sql",
                "deploy/sql/mysql/049_milestone_tiers.sql"}) {
            String sql = Files.readString(ROOT.resolve(file), StandardCharsets.UTF_8);
            String code = sql.lines()
                    .filter(l -> !l.trim().startsWith("--"))
                    .reduce("", (a, b) -> a + "\n" + b);
            assertFalse(code.contains("||"),
                    file + " 的语句里出现了 ||。MySQL 的 || 是逻辑或，字符串拼接要用 CONCAT。");
        }
    }
}

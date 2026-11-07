package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 取数快照的守卫：{@link PackSnapshot} 的两条纪律。
 *
 * <p><b>纪律一：同一个对象引用，不是「两次取数结果相等」。</b>
 * {@code fetch} → {@code withFingerprint} → {@code check} → {@code build}
 * 全程同一个 {@code PackSnapshot}。{@code with*} 只替换一个字段，
 * <b>其余字段必须引用不变</b>——若复制一份新的 {@code table1} Map，
 * 就又变成「两个对象装同一批数」，而两个副本必然在某人只改一处时分叉。
 *
 * <p><b>纪律二：{@code requireClean} 的三种 error 按 {@code errorCode} 分派，
 * 不按文案。</b>文案改一个字判定就静默失效，且失效方式是「把 0 例队列报成超上限」——
 * 用户收到「请缩小队列」，而他本来就没有病例。
 */
class PackSnapshotGuardTest {

    // ================================================================
    @Nested
    @DisplayName("同一对象引用")
    class SameReference {

        @Test
        @DisplayName("withFingerprint 只换指纹，其余字段引用不变")
        void fingerprintKeepsOtherReferences() {
            Map<String, Object> table1 = table1(3849, 12);
            PackSnapshot s = snapshot(table1, funnel(6623, 3849, true), List.of(dictRow("drug")));
            PackSnapshot t = s.withFingerprint("abc123");
            assertAll(
                    () -> assertEquals("abc123", t.computeFingerprint()),
                    () -> assertSame(s.table1(), t.table1(),
                            "table1 必须是同一个 Map 引用：复制一份就是「两个对象装同一批数」"),
                    () -> assertSame(s.manifest(), t.manifest()),
                    () -> assertSame(s.filter(), t.filter()),
                    () -> assertSame(s.funnel(), t.funnel()),
                    () -> assertSame(s.dictionaryRows(), t.dictionaryRows()),
                    () -> assertEquals(s.datasetRowCount(), t.datasetRowCount()));
        }

        @Test
        @DisplayName("withContentHash 只换哈希，其余字段引用不变")
        void contentHashKeepsOtherReferences() {
            PackSnapshot s = snapshot(table1(3849, 12), funnel(6623, 3849, true),
                    List.of(dictRow("drug")));
            PackSnapshot t = s.withContentHash("h1", "为什么没算");
            assertAll(
                    () -> assertEquals("h1", t.contentHashNow()),
                    () -> assertEquals("为什么没算", t.contentHashWhy()),
                    () -> assertSame(s.table1(), t.table1()),
                    () -> assertNull(t.computeFingerprint(), "指纹尚未算，不能凭空给值"),
                    () -> assertEquals(s.computeFingerprint(), t.computeFingerprint()));
        }

        @Test
        @DisplayName("with* 可叠加：指纹与内容哈希都不丢")
        void transformationsCompose() {
            // 顺序是固定的：先重算哈希（checking 阶段），再算指纹（它要读哈希之后的状态）。
            // 若某个 with* 把另一个字段清掉，「指纹对应的那批数」就无从说起
            PackSnapshot s = snapshot(table1(3849, 12), funnel(6623, 3849, true),
                    List.of(dictRow("drug")));
            PackSnapshot t = s.withContentHash("h1", null).withFingerprint("fp1");
            assertAll(
                    () -> assertEquals("h1", t.contentHashNow()),
                    () -> assertEquals("fp1", t.computeFingerprint()),
                    () -> assertSame(s.table1(), t.table1()));
        }

        @Test
        @DisplayName("空条件判据来自 filter 对象，不从 manifest 字符串反推")
        void filterEmptyComesFromFilter() {
            // manifest 里「编译失败」与「真的没条件」落成同一个字面量
            // 「(无附加条件)」，字符串层面不可区分。故判据必须是 filter 对象
            PackSnapshot s = snapshot(table1(3849, 12), funnel(6623, 3849, true),
                    List.of(dictRow("drug")));
            assertAll(
                    () -> assertTrue(s.filterEmpty()),
                    () -> assertEquals(WhereCheck.NO_CONDITION, s.manifest().get("cohortWhereSql"),
                            "manifest 这一列正是那个「两种情形同形」的字面量"));
        }

        @Test
        @DisplayName("null 入参被折成安全默认值，而不是留 null 到下游")
        void nullsBecomeSafeDefaults() {
            // 下游 requireClean / evaluate 会直接解引用，留 null 会让一处
            // 缺省变成 NPE —— 而 NPE 的报错指向判定代码，不指向「谁没给这个字段」
            PackSnapshot s = new PackSnapshot("DS-1", "t", Map.of("available", true),
                    // dbEngine 故意传 null：本用例验的是「其余字段折成安全默认值」，
                    // 而 dbEngine **不**折默认值——缺它必须让出包失败（见 engineJson），
                    // 写一个「未知」会让包声称「本案与方言无关」，而复现者会把两族库上的
                    // 数字差异当成数据问题
                    null, null, null, null, null, null, null, null,
                    0L, 0L, null, null, null, null, null, null);
            assertAll(
                    () -> assertEquals(CohortFilter.empty(), s.filter()),
                    () -> assertTrue(s.dictionaryRows().isEmpty()),
                    () -> assertTrue(s.dictionaryCounts().isEmpty()),
                    () -> assertTrue(s.params().isEmpty()),
                    () -> assertEquals("", s.whereClause()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("requireClean 按 errorCode 分派")
    class ErrorCodeDispatch {

        @Test
        @DisplayName("maxRows → 「请缩小队列」")
        void maxRowsAsksToNarrow() {
            Map<String, Object> t1 = table1(0, 0);
            t1.put("errorCode", PackSnapshot.Table1ErrorCodes.MAX_ROWS);
            t1.put("error", "取数行数超过上限 50000");
            String msg = refusedMessage(t1);
            assertAll(
                    () -> assertTrue(msg.contains("缩小队列"), msg),
                    () -> assertTrue(msg.contains("50000"), msg));
        }

        @Test
        @DisplayName("emptyCohort → 「包没有任何可交付基线表」，绝不说「缩小队列」")
        void emptyCohortDoesNotAskToNarrow() {
            // 【这是本项要拦的最坏形态】文案匹配失效时，0 例队列会被报成「超上限」。
            // 用户收到「请缩小队列」，而他本来就没有病例 —— 他做什么都不会好
            Map<String, Object> t1 = table1(0, 0);
            t1.put("errorCode", PackSnapshot.Table1ErrorCodes.EMPTY_COHORT);
            t1.put("error", "队列为空，无法生成 Table 1");
            String msg = refusedMessage(t1);
            assertAll(
                    () -> assertTrue(msg.contains("队列为空"), msg),
                    () -> assertFalse(msg.contains("缩小队列"),
                            "队列本来就是空的，让他缩小队列是无效建议：" + msg));
        }

        @Test
        @DisplayName("sqlError → 「请稍后重试／联系管理员」，也是技术问题的去处")
        void sqlErrorIsTechnical() {
            Map<String, Object> t1 = table1(0, 0);
            t1.put("errorCode", PackSnapshot.Table1ErrorCodes.SQL);
            t1.put("error", "数据库查询失败：connection refused");
            String msg = refusedMessage(t1);
            assertAll(
                    () -> assertTrue(msg.contains("稍后重试"), msg),
                    () -> assertTrue(msg.contains("管理员"), msg),
                    () -> assertFalse(msg.contains("缩小队列"), msg));
        }

        @Test
        @DisplayName("errorCode 缺失时保守按 sqlError，绝不按 maxRows")
        void missingCodeFallsBackToSqlError() {
            // 【保守方向是「技术问题」而不是「用户该改条件」】猜成 maxRows 会让用户
            // 去做一个无效动作（缩小队列），而真因可能是库挂了
            Map<String, Object> t1 = table1(0, 0);
            t1.put("error", "某条没有 errorCode 的错误");
            String msg = refusedMessage(t1);
            assertAll(
                    () -> assertTrue(msg.contains("稍后重试"), msg),
                    () -> assertFalse(msg.contains("缩小队列"),
                            "没有码时不得猜成超上限：" + msg));
        }

        @Test
        @DisplayName("errorCode 取值必须与 Table1Service 的常量一致")
        void errorCodesMatchServiceConstants() throws IOException {
            String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "src/main/java/com/ccr/web/stats/Table1Service.java"));
            assertAll(
                    () -> assertTrue(src.contains("ERROR_MAX_ROWS = \"" + PackSnapshot.Table1ErrorCodes.MAX_ROWS + "\"")),
                    () -> assertTrue(src.contains("ERROR_EMPTY_COHORT = \""
                            + PackSnapshot.Table1ErrorCodes.EMPTY_COHORT + "\"")),
                    () -> assertTrue(src.contains("ERROR_SQL = \"" + PackSnapshot.Table1ErrorCodes.SQL + "\""),
                            "两份常量必须一致：不一致时出包侧的判据会落到默认分支，"
                                    + "而默认分支是「技术问题」——症状是「队列超限却说稍后重试」"));
        }

        @Test
        @DisplayName("Table 1 上限常量与 PackSnapshot 同源（50000 / 50001）")
        void maxRowsConstantMatches() throws IOException {
            // Table1Service 用 setMaxRows(MAX_ROWS + 1) 与 rows.size() > MAX_ROWS 判定，
            // 故阈值是 50001；PackSnapshot 的文案必须写 50000（那是用户看到的「上限」）
            String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "src/main/java/com/ccr/web/stats/Table1Service.java"));
            assertAll(
                    () -> assertTrue(src.contains("MAX_ROWS = 50000")),
                    () -> assertTrue(src.contains("setMaxRows(MAX_ROWS + 1)"),
                            "必须多读一行来判断「已超」：恰好 50000 行是合法的"),
                    () -> assertTrue(src.contains("rows.size() > MAX_ROWS")),
                    () -> assertEquals(50000, PackSnapshot.TABLE1_MAX_ROWS));
        }

        @Test
        @DisplayName("三图的 error 与 placeholder 一律阻断，不进渲染")
        void chartsMustBeClean() {
            // placeholder 也要拦：Table1 版 placeholder 时 rows 非空、无 error，
            // 一路绿灯产出「占位数据」的论文材料 —— 这比报错危险得多
            com.ccr.web.stats.export.ChartExportService.Built placeholder =
                    new com.ccr.web.stats.export.ChartExportService.Built(
                    "los", null, "停留时长分布", "strobe-flow.csv", "", Map.of("placeholder", true));
            PackRefused e = assertThrows(PackRefused.class, () ->
                    snapshotWithChart(placeholder).requireClean());
            assertTrue(e.getMessage().contains("占位"), e.getMessage());
        }

        @Test
        @DisplayName("空字典一律拒绝（空字典与库坏了在出包侧无法区分）")
        void emptyDictionaryRefused() {
            PackSnapshot s = snapshot(table1(3849, 12), funnel(6623, 3849, true), List.of());
            PackRefused e = assertThrows(PackRefused.class, s::requireClean);
            assertAll(
                    () -> assertTrue(e.getMessage().contains("字典"),
                            "文案必须指向字典，而不是笼统的「取数失败」：" + e.getMessage()),
                    () -> assertFalse(e.getMessage().contains("缩小队列")));
        }

        @Test
        @DisplayName("manif.available=false 一律拒绝")
        void unavailableManifestRefused() {
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("available", false);
            manifest.put("note", "manifest 表在 021 之前建立");
            PackSnapshot s = new PackSnapshot("DS-1", "t", manifest, CohortFilter.empty(),
                    table1(3849, 12), funnel(6623, 3849, true),
                    cleanChart("los"), cleanChart("outcome"), cleanChart("score"),
                    List.of(dictRow("drug")), Map.of("drug", 1L), 3849, 24,
                    "", List.of(), null, null, null, MARIADB);
            PackRefused e = assertThrows(PackRefused.class, s::requireClean);
            assertTrue(e.getMessage().contains("manifest"), e.getMessage());
            assertTrue(!e.diagnosis().isEmpty() || !e.missingFiles().isEmpty(),
                    "必须给出可复核的诊断依据");
        }
    }

    // ---------------------------------------------------------------- 工具

    static Map<String, Object> table1(int total, int rows) {
        Map<String, Object> t1 = new LinkedHashMap<>();
        t1.put("placeholder", false);
        t1.put("total", total);
        t1.put("rows", rowsOf(rows));
        return t1;
    }

    private static List<Map<String, Object>> rowsOf(int n) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(Map.of("key", "v" + i, "label", "变量 " + i));
        }
        return out;
    }

    static Map<String, Object> funnel(long base, long fin, boolean consistent) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("baseAvailable", base);
        f.put("finalCount", fin);
        f.put("consistent", consistent);
        f.put("steps", List.of());
        return f;
    }

    static Map<String, Object> dictRow(String module) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("module", module);
        r.put("code", module + "_1");
        return r;
    }

    /**
     * 本测试的默认方言：<b>与 {@code FakePackDb.metaData()} 一致</b>。
     *
     * <p>替身对 {@code getDatabaseProductName()} 只实现 MariaDB 一侧，
     * 故这里的 fixture 也必须是 MariaDB——两边不同值时，会出现
     * 「包里写 dm、替身按 mysql 拼 SQL」这种只对着源码读才发现的错位。
     */
    static final DbEngine MARIADB = new DbEngine(DbEngine.FAMILY_MARIADB, 10);

    static com.ccr.web.stats.export.ChartExportService.Built cleanChart(String key) {
        return new com.ccr.web.stats.export.ChartExportService.Built(key, null, key + " 标题",
                key + ".csv", "a,b\n1,2\n", Map.of("cohortTotal", 3849L, "total", 3849L,
                "counted", 3741L, "settled", 3741L, "cohortScored", 3849L, "n", 94L));
    }

    private static PackSnapshot snapshotWithChart(
            com.ccr.web.stats.export.ChartExportService.Built chart) {
        return new PackSnapshot("DS-1", "t", Map.of("available", true),
                CohortFilter.empty(), table1(3849, 12), funnel(6623, 3849, true),
                chart, cleanChart("outcome"), cleanChart("score"),
                List.of(dictRow("drug")), Map.of("drug", 1L), 3849, 24,
                "", List.of(), null, null, null, MARIADB);
    }

    static PackSnapshot snapshot(Map<String, Object> table1, Map<String, Object> funnel,
                                 List<Map<String, Object>> dictRows) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("available", true);
        manifest.put("baseRowCount", 6623L);
        manifest.put("contentHash", "a".repeat(64));
        manifest.put("cohortWhereSql", WhereCheck.NO_CONDITION);
        manifest.put("cohortParams", WhereCheck.EMPTY_PARAMS);
        return new PackSnapshot("DS-1", "t", manifest, CohortFilter.empty(),
                table1, funnel, cleanChart("los"), cleanChart("outcome"), cleanChart("score"),
                dictRows, Map.of("drug", (long) dictRows.size()), 3849, 24,
                "", List.of(), null, null, null, MARIADB);
    }

    private static String refusedMessage(Map<String, Object> table1) {
        PackRefused e = assertThrows(PackRefused.class,
                () -> snapshot(table1, funnel(6623, 3849, true), List.of(dictRow("drug")))
                        .requireClean());
        return e.getMessage();
    }
}

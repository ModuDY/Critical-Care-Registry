package com.ccr.web.stats.pack;

import com.ccr.web.PackController;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.export.ChartFigure;
import com.ccr.web.stats.export.Figure;
import com.ccr.web.stats.pack.PackSpec.ExtraFigureSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4「自助可视化图入研究包」的逻辑守卫（无真库）。
 *
 * <p>本类只验证<strong>件数与一致性判定</strong>：取数、方言与 PDF 字节是否可被真实
 * 期刊系统打开，必须另在真库环境实测（见交付报告）。所有 {@code Built} 都是假的，
 * 但走的完全是生产构建器与生产校验器，不是替身逻辑。
 */
class PackExtraFigureGuardTest {

    private static final String FP =
            "f0e1d2c3b4a5968778695a4b3c2d1e0ff0e1d2c3b4a5968778695a4b3c2d1e0f";
    private static final String FP16 = FP.substring(0, 16);
    private static final String FILTER_JSON = "{\"losDaysMin\":3}";

    @Test
    @DisplayName("默认包：无附加图仍是 24 件 / 22 被校验，两次同快照构建逐字节相同")
    void defaultPackIsByteIdentical() {
        PackSnapshot s = snapshot();
        PackSpec spec = spec(List.of());
        PackBuilder.Built a = build(s, spec);
        PackBuilder.Built b = build(snapshot(), spec);

        assertEquals(24, a.fileCount(), "无附加图的总件数必须仍是 24");
        assertEquals(22, a.verifiedCount(), "无附加图的被校验件数必须仍是 22");
        assertEquals(PackFile.FILE_TOTAL, a.fileCount());
        assertEquals(PackFile.VERIFIED_TOTAL, a.verifiedCount());
        assertEquals(PackBuilder.allPaths(), a.files().stream().map(PackFile::path).toList());
        assertArrayEquals(a.zip(), b.zip(), "同一快照两次出包的 ZIP 必须逐字节相同");
        assertEquals(22, sumLines(a), "SHA256SUMS.txt 仍覆盖 22 行");
        assertTrue(PackConsistencyChecker.checkExtraFigures(spec, s).isEmpty(),
                "无附加图时不得往校验记录里塞任何行");
    }

    @Test
    @DisplayName("一件附加图：28 件 / 26 被校验，四件为 GENERATED，SHA256SUMS 覆盖 26 行")
    void oneExtraFigureProducesFourGeneratedFiles() {
        ExtraFigureSpec extra = new ExtraFigureSpec(
                "sofa-bar", "lab", "sofa", "bar", "用户随手写的摘要", "extra-sofa-bar");
        PackSpec spec = spec(List.of(extra));
        PackSnapshot s = snapshot();
        PackBuilder.Built built = build(s, spec);

        assertEquals(PackFile.fileTotalWith(1), built.fileCount(), "有 1 张附加图应为 28 件");
        assertEquals(PackFile.verifiedTotalWith(1), built.verifiedCount(), "被校验应为 26 件");
        assertEquals(28, built.fileCount());
        assertEquals(26, built.verifiedCount());
        assertEquals(26, sumLines(built), "SHA256SUMS.txt 必须覆盖 26 行，否则 sha256sum -c 漏检");

        List<String> expected = PackExtraFigures.paths(extra);
        assertEquals(4, expected.size());
        for (String path : expected) {
            PackFile f = built.file(path);
            assertNotNull(f, "缺附加图件：" + path);
            assertTrue(f.verified(), path + " 必须进 SHA256SUMS.txt 与指纹");
            assertEquals(PackFile.Kind.GENERATED, f.kind(),
                    path + " 是包内生成件，不得冒充页面导出的复用字节");
        }
        assertEquals(expected, built.files().stream().map(PackFile::path)
                .filter(expected::contains).toList(), "四件的顺序必须 png/svg/pdf/csv");

        String csv = new String(built.file(expected.get(3)).bytes(), StandardCharsets.UTF_8);
        assertTrue(csv.contains("# 分母,100"), "CSV 必须带分母");
        assertTrue(csv.contains("# 进图,80"), "CSV 必须带进图");
        assertTrue(csv.contains("# 排除,20"), "CSV 必须带排除");
        assertTrue(csv.contains("# 计算指纹," + FP16), "CSV 必须带本包指纹前 16 位");
        // 口径三件套必须与图里的柱高同源：这里只验证 CSV 内部自洽，真库实测另行覆盖
        PackExtraFigures.Metrics m = PackExtraFigures.metrics(s);
        assertTrue(m.coherent());
        assertEquals(100L, m.denominator());
        assertEquals(80L, m.included());
        assertEquals(20L, m.excluded());
    }

    @Test
    @DisplayName("附加图校验：三件套 / filter 同源 / 入清单三项全 PASS，且不阻断出包")
    void extraFigureChecksAreNonBlockingAndUseSnapshotFilter() throws Exception {
        CohortFilter filter = CohortFilterParser.parse(FILTER_JSON);
        String echo = String.join("；", filter.describe());
        assertTrue(echo.contains("3"), "夹具条件必须真的带一个值，否则同源校验没有覆盖");

        ExtraFigureSpec extra = new ExtraFigureSpec(
                "x", "lab", "sofa", "bar", "这个摘要与真实条件无关", "extra-x");
        PackSpec spec = new PackSpec("DS-TEST", FILTER_JSON, filter, "deceased",
                "统计科", "论文", null, "alice", "192.0.2.10", List.of(extra));
        List<ConsistencyItem> items = PackConsistencyChecker.checkExtraFigures(spec, snapshot(filter));

        assertEquals(3, items.size(), "每张附加图恰好三项校验");
        for (ConsistencyItem it : items) {
            assertEquals(ConsistencyItem.Verdict.PASS, it.verdict(), it.key() + " 应 PASS");
            assertFalse(it.blocks(), "附加图三项均为标注项，不得阻断出包：" + it.key());
            assertNotNull(it.explain());
            assertFalse(it.explain().isBlank());
        }
        assertEquals("extra.x.filter", items.get(1).key());
        assertTrue(String.valueOf(items.get(1).aValue()).equals(echo)
                        || echo.equals(String.valueOf(items.get(1).aValue())),
                "A 侧必须取快照的 filter，不取规格里的 filterSummary");
        assertFalse(String.valueOf(items.get(1).bValue()).contains("这个摘要与真实条件无关"),
                "CSV 回显不得来自规格摘要");

        // 整个包也要能出得来（逻辑层）：附加图项并入后没有阻断
        PackBuilder.Built built = build(snapshot(filter), spec);
        assertEquals(28, built.fileCount());
    }

    @Test
    @DisplayName("件数派生只有 PackFile 一个真相来源，非法规格在入口处拒绝")
    void countDerivationAndSpecValidation() {
        assertEquals(22, PackFile.verifiedTotalWith(0));
        assertEquals(24, PackFile.fileTotalWith(0));
        assertEquals(26, PackFile.verifiedTotalWith(1));
        assertEquals(28, PackFile.fileTotalWith(1));
        assertEquals(21, PackBuilder.fingerprintCoveredWith(0));
        assertEquals(25, PackBuilder.fingerprintCoveredWith(1));
        assertThrows(IllegalArgumentException.class, () -> PackFile.verifiedTotalWith(-1));

        assertTrue(spec(List.of()).extraFigureSpecs().isEmpty(), "旧 9 参构造器默认无附加图");
        assertThrows(IllegalArgumentException.class,
                () -> new ExtraFigureSpec("k", "m", "c", "bar", "", "../escape"));
        assertThrows(IllegalArgumentException.class,
                () -> new ExtraFigureSpec("k", "m", "c", "bar", "", "los"));
        ExtraFigureSpec one = new ExtraFigureSpec("k", "m", "c", "bar", "", "a");
        assertThrows(IllegalArgumentException.class,
                () -> spec(List.of(one, new ExtraFigureSpec("k2", "m", "c", "bar", "", "a"))),
                "重复 fileBase 会产生同名 ZIP entry，必须在入口拒绝");
    }

    @Test
    @DisplayName("往返：body 解析 → 任务行落库 → 重放还原，extraFigureSpecs 逐字段相等")
    void extraFiguresRoundTripThroughTaskRow() {
        List<Map<String, Object>> bodySpecs = List.of(
                specMap("sofa-bar", "lab", "sofa", "bar", "用户摘要", "extra-sofa"),
                specMap("age-dist", "demo", "age", "hist", "", "extra-age"));
        List<ExtraFigureSpec> parsed = PackController.extraFigureSpecsOf(bodySpecs);
        assertEquals(2, parsed.size());
        assertEquals("sofa-bar", parsed.get(0).key());
        assertEquals("extra-sofa", parsed.get(0).fileBase());
        assertEquals("(未指定)", parsed.get(1).filterSummary(), "空格摘要回落为 (未指定)");

        PackSpec spec = new PackSpec("DS-TEST", FILTER_JSON, snapshotFilter(), "deceased",
                "统计科", "论文", null, "alice", "192.0.2.10", parsed);
        FakePackDb db = new FakePackDb();
        com.ccr.config.DataSourceProperties props = new com.ccr.config.DataSourceProperties();
        props.getResearch().getSchemas().setResearch("zing_ccr_db_prod");
        PackTaskStore store = new PackTaskStore(db.registry(), props);

        long id = store.create(spec, "PK20261107080000000001", PackFile.fileTotalWith(2));
        PackTaskStore.PackTaskRow row = store.find(id).orElseThrow();
        assertNotNull(row.extraFiguresJson(), "规格必须真的落进任务行");
        assertEquals(PackFile.fileTotalWith(2), row.totalCount(), "28 件的预期数要写进任务行");

        List<ExtraFigureSpec> restored = PackService.specOf(row).extraFigureSpecs();
        assertEquals(parsed.size(), restored.size());
        for (int i = 0; i < parsed.size(); i++) {
            ExtraFigureSpec a = parsed.get(i);
            ExtraFigureSpec b = restored.get(i);
            assertEquals(a.key(), b.key());
            assertEquals(a.module(), b.module());
            assertEquals(a.code(), b.code());
            assertEquals(a.chartType(), b.chartType());
            assertEquals(a.filterSummary(), b.filterSummary());
            assertEquals(a.fileBase(), b.fileBase());
        }
        assertEquals(parsed, restored);

        // 老任务行（19 参构造器 = extra_figures_json 为 NULL）仍走 24 件路径
        PackTaskStore.PackTaskRow oldRow = new PackTaskStore.PackTaskRow(
                1L, "DS-TEST", "{}", "deceased", null, "PKOLD", null, "接收方", "用途",
                PackStatus.QUEUED, 0, 24, 0, 0L, null, null, null, "alice", "ip", null);
        assertTrue(PackService.specOf(oldRow).extraFigureSpecs().isEmpty());
        assertEquals(24, PackFile.fileTotalWith(
                PackService.specOf(oldRow).extraFigureSpecs().size()));
    }

    @Test
    @DisplayName("非法图规格一律 400：非数组 / 缺字段 / fileBase 非法")
    void invalidFigureSpecsAreBadRequest() {
        assertBadRequest("not-an-array");
        assertBadRequest(List.of("not-an-object"));
        assertBadRequest(List.of(specMap("", "lab", "sofa", "bar", "", "extra-sofa")));
        assertBadRequest(List.of(specMap("k", "lab", "sofa", "bar", "", "../escape")));
        // 重名由 PackSpec 构造器拒绝（已在 countDerivationAndSpecValidation 覆盖），
        // specOf 把它翻成 400，不静默少一件
    }

    private static void assertBadRequest(Object raw) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> PackController.extraFigureSpecsOf(raw));
        assertEquals(HttpStatus.BAD_REQUEST, e.getStatusCode());
    }

    private static Map<String, Object> specMap(String key, String module, String code,
                                               String chartType, String filterSummary,
                                               String fileBase) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("module", module);
        m.put("code", code);
        m.put("chartType", chartType);
        m.put("filterSummary", filterSummary);
        m.put("fileBase", fileBase);
        return m;
    }

    // ---------------------------------------------------------------- 夹具

    private static PackSnapshot snapshot() {
        try {
            return snapshot(CohortFilterParser.parse(FILTER_JSON));
        } catch (CohortFilterParser.InvalidFilterException e) {
            throw new AssertionError(e);
        }
    }

    private static PackSnapshot snapshot(CohortFilter filter) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("available", true);
        manifest.put("algorithmVersions", "v1");
        manifest.put("dictionaryVersion", "d1");
        manifest.put("appVersion", "1.0");
        manifest.put("hashColumns", "a,b");

        Map<String, Object> table1 = new LinkedHashMap<>();
        table1.put("total", 80L);
        table1.put("rows", List.of());
        table1.put("groupKey", "deceased");

        Map<String, Object> funnel = new LinkedHashMap<>();
        funnel.put("baseAvailable", 100L);
        funnel.put("finalCount", 80L);
        funnel.put("consistent", true);
        funnel.put("steps", List.of());

        Map<String, Object> dictRow = new LinkedHashMap<>();
        dictRow.put("module", "lab");
        dictRow.put("name", "sofa");

        return new PackSnapshot("DS-TEST", "research_ds_test", manifest, filter,
                table1, funnel, chart("los"), chart("outcome"), chart("score"),
                List.of(dictRow), Map.of("lab", 1L), 80L, 2L,
                "(los_days >= ?)", List.of(3), null, null, FP,
                new DbEngine(DbEngine.FAMILY_MARIADB, 10));
    }

    private static ChartExportService.Built chart(String key) {
        Figure figure = ChartFigure.bars(key, null, List.of("a"), List.of(1.0),
                List.of("1"), "note");
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("cohortTotal", 80L);
        source.put("total", 80L);
        source.put("counted", 78L);
        source.put("settled", 80L);
        source.put("cohortScored", 70L);
        source.put("n", 60L);
        String csv = "# 计算指纹," + FP16 + "\n类别,值\na,1\n";
        return new ChartExportService.Built(key, figure, key, key + "-data.csv", csv, source);
    }

    private static PackSpec spec(List<ExtraFigureSpec> extras) {
        return new PackSpec("DS-TEST", FILTER_JSON,
                snapshotFilter(), "deceased", "统计科", "论文", null,
                "alice", "192.0.2.10", extras);
    }

    private static CohortFilter snapshotFilter() {
        try {
            return CohortFilterParser.parse(FILTER_JSON);
        } catch (CohortFilterParser.InvalidFilterException e) {
            throw new AssertionError(e);
        }
    }

    private static PackBuilder builder() {
        return new PackBuilder(
                code -> List.<String[]>of(new String[]{"数据集编码", code}),
                (built, stamp) -> built);
    }

    private static PackBuilder.Built build(PackSnapshot s, PackSpec spec) {
        return builder().build(s, List.of(), PackMeasures.fromSnapshot(s),
                new PackBuilder.ChartFigures(s.los(), s.outcome(), s.score()),
                spec, "PKTEST0000000001", "2026-01-01 00:00:00");
    }

    private static int sumLines(PackBuilder.Built built) {
        PackFile sums = built.file(PackBuilder.P_SUMS);
        int n = 0;
        for (String line : new String(sums.bytes(), StandardCharsets.UTF_8).split("\n", -1)) {
            if (!line.isBlank() && !line.startsWith("#")) {
                n++;
            }
        }
        return n;
    }
}

package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生产库护栏（{@code tools/dm-probe/ProdGuard}）的源码约束。
 *
 * <p><b>为什么这组用例要存在：</b>2026-11-01 发生过一次真实事故——
 * 全量装载在业务时段启动、连续跑了数小时，把院方 128MB buffer pool 的实例
 * IO 占满，直接影响到科室使用。根因不是某个工具的 bug，而是
 * <b>手工工具绕过了生产调度器的夜间窗口闸门</b>：
 * {@code EtlScheduler} 在窗口外会 skip，而 {@code java ObsOnly ...}
 * 想跑就跑。
 *
 * <p>修法的价值不在于「改一次代码」，而在于<b>以后不会再犯</b>。
 * 因此这里扫源码钉住两件事：
 * <ol>
 *   <li>所有重度装载/抽取工具都必须调用 {@code ProdGuard.check}；</li>
 *   <li>新增的同类工具（文件名含 Only / Full / Shard / Pipeline）也必须调用，
 *       防止有人复制一个工具却忘了加护栏。</li>
 * </ol>
 * 这属于「规则型约束」，用源码扫描比行为测试更可靠——
 * 行为测试只能覆盖到已存在的工具，而源码扫描能管住未来新增的。
 */
class ProdGuardCoverageTest {

    private static final Path PROBE_DIR = Path.of("tools/dm-probe");

    /** 名称含这些片段的一律视为重度工具，必须有护栏 */
    private static final List<String> HEAVY_HINTS =
            List.of("Only", "FullLoad", "Full", "Shard", "Pipeline");

    /** 豁免清单：只读或极轻量的工具，不需护栏 */
    private static final List<String> EXEMPT = List.of(
            "ProdGuard.java",              // 护栏本体

            // ---- 只读探针 + 限行/带超时：不产生写入压力，白天可跑 ----
            // 这些探针的存在意义就是「快速看一眼真实情况」，
            // 一律要求夜间窗口会让排查完全无法进行。
            // 它们必须满足两条：只 SELECT、且语句带 LIMIT 或走索引点查。
            "DmReadOnlyStateProbe.java", "DmSessionReadOnlyProbe.java",
            "MyAutoCommitReadOnlyProbe.java", "MyReadOnlyOptionProbe.java",
            "MyTxReadOnlyProbe.java", "ReadOnlyDetectProbe.java",
            "ReadOnlyE2E.java", "ReadOnlyProbe.java",

            // ---- 估算类：只做小样本采样，不扫全表 ----
            "FullExtractEstimate.java",

            // ---- 计时测量探针：单批有限行（千级），不构成负载 ----
            "GcsFullScan.java", "LisShardTimingProbe.java"
    );

    @Test
    @DisplayName("ProdGuard 必须同时覆盖「业务时段拒绝」与「--yes 确认」两道关")
    void guardHasBothGates() throws IOException {
        String src = Files.readString(PROBE_DIR.resolve("ProdGuard.java"));

        assertTrue(src.contains("BUSINESS_START") && src.contains("BUSINESS_END"),
                "必须定义业务时段边界，否则无法判断什么时候该拒绝");
        assertTrue(src.contains("\"--yes\""),
                "必须支持 --yes 显式确认——用环境变量放行会一次设置长期生效，"
                        + "下次忘了取消就再也没有护栏");
        assertTrue(src.contains("System.exit(2)"),
                "拒绝时必须真的终止进程，而不是打印后继续跑");
    }

    @Test
    @DisplayName("所有重度装载/抽取工具都必须调用 ProdGuard.check")
    void allHeavyToolsCallGuard() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.list(PROBE_DIR)) {
            for (Path f : files.toList()) {
                String name = f.getFileName().toString();
                if (!name.endsWith(".java") || EXEMPT.contains(name)) {
                    continue;
                }
                boolean heavy = HEAVY_HINTS.stream().anyMatch(name::contains);
                if (!heavy) {
                    continue;
                }
                String src = Files.readString(f);
                // 必须出现在 main 里、且早于任何 Class.forName（即早于建连）
                int guardAt = src.indexOf("ProdGuard.check(");
                int connectAt = src.indexOf("Class.forName(");
                if (guardAt < 0) {
                    violations.add(name + "（完全没有护栏）");
                } else if (connectAt >= 0 && guardAt > connectAt) {
                    violations.add(name + "（护栏写在建连之后，等于没拦）");
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "以下重度工具缺少或错放了生产库护栏，会重演「业务时段跑全量"
                        + "拖垮科室系统」的事故：" + violations);
    }

    @Test
    @DisplayName("已知的重度工具逐个点名，防止文件名改动后漏检")
    void knownHeavyToolsAreGuarded() throws IOException {
        // 这些是本轮实际在业务时段跑过、直接造成事故的工具，必须点名确认
        List<String> known = List.of(
                "ObsOnly.java", "LabOnly.java", "MedOnly.java", "FactOnly.java",
                "StgPick.java", "LisOneShard.java", "LisFullLoad.java",
                "FullLoadPipeline.java");
        for (String name : known) {
            Path p = PROBE_DIR.resolve(name);
            assertTrue(Files.exists(p), "工具不存在，清单需更新: " + name);
            String src = Files.readString(p);
            assertTrue(src.contains("ProdGuard.check("),
                    name + " 必须在 main 首行调用 ProdGuard.check——"
                            + "它曾在业务时段跑全量装载，把院方实例 IO 占满、影响科室使用");
        }
    }

    @Test
    @DisplayName("样本模式白名单只能列出真正实现了 --limit 的工具")
    void sampleWhitelistOnlyListsRealSampleTools() throws IOException {
        String guard = Files.readString(PROBE_DIR.resolve("ProdGuard.java"));

        int at = guard.indexOf("SAMPLE_CAPABLE");
        assertTrue(at >= 0,
                "ProdGuard 必须有样本模式白名单——按「有 --limit 就放行」判断的话，"
                        + "给 LabOnly 加个 --limit 1 就能在白天跑全量，护栏形同虚设");
        assertTrue(guard.contains("Set.of("),
                "白名单必须是显式列举，不能是空集合或通配");

        // 逐个核实白名单里的工具真的会解析 --limit，否则放行等于放开全量
        for (String tool : List.of("ObsOnly")) {
            Path p = PROBE_DIR.resolve(tool + ".java");
            assertTrue(Files.exists(p), "白名单里的工具不存在: " + tool);
            String src = Files.readString(p);
            assertTrue(src.contains("\"--limit\""),
                    tool + " 被列为样本模式工具，但源码里没有解析 --limit——"
                            + "护栏会放行它，而它照样跑全量");
        }
    }

    @Test
    @DisplayName("白天放行只针对样本模式，全量仍然被拒")
    void businessHoursOnlyAllowSampleMode() throws IOException {
        String src = Files.readString(PROBE_DIR.resolve("ProdGuard.java"));
        int guardAt = src.indexOf("if (heavy && inBusiness");
        assertTrue(guardAt >= 0, "业务时段判断仍须保留");
        String gate = src.substring(guardAt, Math.min(src.length(), guardAt + 200));
        assertTrue(gate.contains("!sample"),
                "业务时段拒绝必须带 !sample 例外，否则拒绝提示里「白天用 --limit 验证」"
                        + "这条建议永远走不通，人就会去绕过护栏");
    }
}

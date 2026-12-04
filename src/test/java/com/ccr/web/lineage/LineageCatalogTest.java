package com.ccr.web.lineage;

import com.ccr.core.DimItemEtlConfig;
import com.ccr.etl.stg.StgMapping;
import com.ccr.etl.stg.StgMappings;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 血缘目录的漂移防护。
 *
 * <p>血缘图的边分两路：源→STG 直出 {@link StgMappings}（代码即事实），
 * STG→核心→派生来自 {@link LineageCatalog} 的人工注解。注解的最大风险是
 * 「加了新通道忘了补声明」——这类漂移不会让页面报错，只会让新链路
 * 在图上凭空消失，与「映射忘了加列，新列永远为空」是同一类失效方式。
 * 因此用测试在构建期拦截：
 *
 * <ul>
 *   <li>每张 STG 映射都必须出现在图里（节点 + 抽取边 + 逐列明细）；</li>
 *   <li>每个声明的通道都必须有节点，且每条边两端都是已声明节点（无悬空）；</li>
 *   <li>每条 load/derive 边必须有加工说明（P1 注解不许留空）；</li>
 *   <li>研究视图的粒度声明（VariableCatalog）每张事实表都必须有节点。</li>
 * </ul>
 */
class LineageCatalogTest {

    private final LineageService service = new LineageService();

    @Test
    void everyStgMappingAppearsWithColumns() {
        Map<String, Object> g = service.graph();
        List<Map<String, Object>> nodes = nodes(g);
        List<Map<String, Object>> edges = edges(g);
        Set<String> nodeIds = ids(nodes);

        for (StgMapping m : StgMappings.all()) {
            assertTrue(nodeIds.contains("src:" + m.srcTable()),
                    "源表节点缺失: " + m.srcTable());
            assertTrue(nodeIds.contains("stg:" + m.stgTable()),
                    "STG 节点缺失: " + m.stgTable());
            Map<String, Object> e = edges.stream()
                    .filter(x -> ("src:" + m.srcTable()).equals(x.get("from"))
                            && ("stg:" + m.stgTable()).equals(x.get("to")))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "抽取边缺失: " + m.srcTable() + " → " + m.stgTable()));
            @SuppressWarnings("unchecked")
            List<Map<String, String>> cols =
                    (List<Map<String, String>>) e.get("columns");
            assertNotNull(cols, "抽取边缺逐列明细: " + m.stgTable());
            assertEquals(m.columns().size(), cols.size(),
                    "列数不一致（映射改了、血缘没跟上）: " + m.stgTable());
            // 逐列比对，不只是数个数——防止「映射改了目标列、血缘照抄旧值」
            for (int i = 0; i < cols.size(); i++) {
                assertEquals(m.columns().get(i).stgColumn(), cols.get(i).get("target"),
                        m.stgTable() + " 第 " + i + " 列目标列漂移");
                assertEquals(m.columns().get(i).srcExpr(), cols.get(i).get("source"),
                        m.stgTable() + " 第 " + i + " 列源表达式漂移");
            }
        }
    }

    @Test
    void noDanglingEdges() {
        Map<String, Object> g = service.graph();
        Set<String> nodeIds = ids(nodes(g));
        for (Map<String, Object> e : edges(g)) {
            assertTrue(nodeIds.contains(String.valueOf(e.get("from"))),
                    "悬空边起点: " + e.get("from") + " → " + e.get("to"));
            assertTrue(nodeIds.contains(String.valueOf(e.get("to"))),
                    "悬空边终点: " + e.get("from") + " → " + e.get("to"));
        }
    }

    @Test
    void everyLoadAndDeriveEdgeHasNote() {
        for (Map<String, Object> e : edges(service.graph())) {
            String kind = String.valueOf(e.get("kind"));
            if ("load".equals(kind) || "derive".equals(kind)) {
                String note = String.valueOf(e.get("note"));
                assertFalse(note.isBlank(),
                        "加工说明为空（P1 注解缺失）: "
                                + e.get("from") + " → " + e.get("to"));
            }
        }
    }

    @Test
    void allDeclaredChannelsProduceEdges() {
        List<Map<String, Object>> edges = edges(service.graph());
        // 字典通道：每个都有一条 config 源 → dim_item 的边
        for (LineageCatalog.DictChannel dc : LineageCatalog.DICT_CHANNELS) {
            assertTrue(edges.stream().anyMatch(e ->
                            ("src:" + dc.srcTable()).equals(e.get("from"))
                                    && "core:dim_item".equals(e.get("to"))),
                    "字典通道未入图: " + dc.channel());
        }
        // 事实通道：每条 STG→事实边都在
        for (LineageCatalog.LoadChannel lc : LineageCatalog.LOAD_CHANNELS) {
            for (String stg : lc.stgSources()) {
                assertTrue(edges.stream().anyMatch(e ->
                                ("stg:" + stg).equals(e.get("from"))
                                        && ("core:" + lc.target()).equals(e.get("to"))),
                        "事实装载边缺失: " + lc.channel() + "（" + stg + "）");
            }
        }
        // 派生通道：每条事实→派生边都在
        for (LineageCatalog.DeriveChannel dc : LineageCatalog.DERIVE_CHANNELS) {
            for (String fact : dc.factSources()) {
                assertTrue(edges.stream().anyMatch(e ->
                                ("core:" + fact).equals(e.get("from"))
                                        && ("derived:" + dc.target()).equals(e.get("to"))),
                        "派生边缺失: " + dc.channel() + "（" + fact + "）");
            }
        }
    }

    @Test
    void everyGrainFactTableHasNode() {
        Set<String> nodeIds = ids(nodes(service.graph()));
        for (com.ccr.web.VariableCatalog.Grain g : com.ccr.web.VariableCatalog.grains()) {
            assertTrue(nodeIds.contains("core:" + g.factTable()),
                    "研究视图引用了不存在的事实表节点: " + g.factTable());
        }
    }

    @Test
    void sourceSystemLabelsCoverAllMappings() {
        for (StgMapping m : StgMappings.all()) {
            assertTrue(LineageCatalog.SOURCE_SYSTEM.containsKey(m.srcTable()),
                    "源系统标签缺失（图上会显示成「源系统」兜底）: " + m.srcTable());
        }
        for (LineageCatalog.DictChannel dc : LineageCatalog.DICT_CHANNELS) {
            assertTrue(LineageCatalog.SOURCE_SYSTEM.containsKey(dc.srcTable()),
                    "源系统标签缺失: " + dc.srcTable());
        }
    }

    @Test
    void dictTaskCodesMatchConfigConstants() {
        // 通道标识必须引用 DimItemEtlConfig 常量而不是手写字面量——
        // 字面量改名不联动，历史批次前置判定会失效（DimItemEtlConfig 头部注释）
        Set<String> declared = new HashSet<>();
        for (LineageCatalog.DictChannel dc : LineageCatalog.DICT_CHANNELS) {
            declared.add(dc.channel());
        }
        assertEquals(Set.of(DimItemEtlConfig.LAB_TASK_CODE, DimItemEtlConfig.ABS_TASK_CODE,
                        DimItemEtlConfig.OBSERVE_TASK_CODE, DimItemEtlConfig.IO_TASK_CODE,
                        DimItemEtlConfig.DRUG_TASK_CODE),
                declared,
                "字典通道集合与 DimItemEtlConfig 不一致（漏声明或重复）");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> nodes(Map<String, Object> g) {
        return (List<Map<String, Object>>) g.get("nodes");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> edges(Map<String, Object> g) {
        return (List<Map<String, Object>>) g.get("edges");
    }

    private Set<String> ids(List<Map<String, Object>> nodes) {
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> n : nodes) {
            ids.add(String.valueOf(n.get("id")));
        }
        return ids;
    }
}

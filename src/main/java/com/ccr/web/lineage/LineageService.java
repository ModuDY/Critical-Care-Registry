package com.ccr.web.lineage;

import com.ccr.etl.stg.StgMapping;
import com.ccr.etl.stg.StgMappings;
import com.ccr.etl.gateway.ObservationGateway;
import com.ccr.etl.gateway.ObservationMapping;
import com.ccr.web.VariableCatalog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 血缘图组装：端到端「源系统 → STG → 核心 → 派生 → 研究视图」。
 *
 * <p><b>数据来源分两类：</b>
 * <ul>
 *   <li>源 → STG 段：直出自 {@link StgMappings#all()}——逐列映射、过滤、
 *       JOIN、取数范围、隔离规则全是声明式的，代码即事实。</li>
 *   <li>STG → 核心 → 派生段：来自 {@link LineageCatalog} 的人工注解
 *       （加工逻辑在 Java mapper 里，机械扫描还原不了），
 *       漂移由 {@code LineageCatalogTest} 在构建期拦截。</li>
 * </ul>
 *
 * <p><b>研究视图段</b>（变量模块 → 事实表）直出自
 * {@link VariableCatalog} 的粒度声明——变量字典页与血缘页看到
 「这个模块的数据在哪张事实表」是同一份事实。
 *
 * <p>静态目录在科研库不可读时仍可显示，已发布的网关配置和运行情况由科研库补充。
 */
@Service
public class LineageService {

    private ObservationGateway gateway;

    @Autowired
    void setGateway(ObservationGateway gateway) { this.gateway = gateway; }

    /** 图层顺序即渲染顺序（从左到右）。 */
    public List<Map<String, String>> layers() {
        return List.of(
                Map.of("id", "source", "label", "源系统"),
                Map.of("id", "stg", "label", "STG 层"),
                Map.of("id", "core", "label", "核心层"),
                Map.of("id", "derived", "label", "派生层"),
                Map.of("id", "view", "label", "研究视图"));
    }

    /**
     * 完整血缘图。
     *
     * @return nodes（含详情）+ edges（extract 边带逐列映射）+ layers
     */
    public Map<String, Object> graph() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> nodeIds = new LinkedHashSet<>();

        // ---------------- 源 → STG：直出，列级 ----------------
        List<ObservationGateway.Channel> channels = List.of();
        boolean gatewayUnavailable = false;
        if (gateway != null) {
            try { channels = gateway.lineage(); }
            catch (DataAccessException | IllegalStateException e) { gatewayUnavailable = true; }
        }
        boolean replacement = gateway != null && gateway.enabled();
        List<StgMapping> mappings = StgMappings.all();
        // 同一源表可能被多个映射引用（理论上），节点去重但边各画各的
        Set<String> srcSeen = new LinkedHashSet<>();
        for (StgMapping m : mappings) {
            String srcId = "src:" + m.srcTable();
            boolean switched = replacement && ObservationMapping.TARGET.equals(m.stgTable());
            if (!switched && srcSeen.add(m.srcTable())) {
                Map<String, Object> n = node(srcId, "source",
                        m.srcTable(),
                        LineageCatalog.SOURCE_SYSTEM.getOrDefault(m.srcTable(), "源系统"));
                nodeIds.add(srcId);
                nodes.add(n);
            }
            String stgId = "stg:" + m.stgTable();
            if (nodeIds.add(stgId)) {
                Map<String, Object> n = node(stgId, "stg", m.stgTable(),
                        "通道 etl_" + m.stgTable());
                // STG 节点的详情放在节点上：游标、批量、范围
                n.put("detail", switched ? Map.of("channel", ObservationMapping.TASK_CODE,
                        "note", "抽取入口由已发布的网关通道配置提供") : stgDetail(m));
                nodes.add(n);
            }
            if (switched) continue;
            Map<String, Object> e = edge(srcId, stgId, "extract",
                    extractNote(m));
            List<Map<String, String>> cols = new ArrayList<>();
            for (StgMapping.Column c : m.columns()) {
                cols.add(Map.of("target", c.stgColumn(), "source", c.srcExpr()));
            }
            e.put("columns", cols);
            edges.add(e);
        }
        for (var channel : channels) {
            var m = channel.mapping();
            String sourceId = "gateway:" + m.channelCode();
            var source = node(sourceId, "source", m.sourceTable(), channel.sourceName());
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("channel", m.channelCode());
            detail.put("revision", channel.revision());
            detail.put("cursor", m.cursorTime() + " + " + m.recordId());
            detail.put("schedule", channel.scheduled() ? "当前调度入口" : "已发布，待部署选用");
            var last = channel.latestRun();
            if (last != null) {
                detail.put("batch", last.batch());
                detail.put("runRevision", last.revision());
                detail.put("runStatus", "SUCCESS".equals(last.status()) ? "成功" : "失败");
                if (last.count() != null) detail.put("rowCount", last.count());
                detail.put("factStatus", switch (last.factStatus()) {
                    case "success" -> "成功";
                    case "failed" -> "失败";
                    case "ready" -> "待执行";
                    case "running" -> "执行中";
                    case "paused" -> "暂停";
                    case "skipped" -> "跳过";
                    case null, default -> "无同批任务状态";
                });
                if (last.more()) detail.put("backlog", "本批未抽完，下一批续抽");
            }
            source.put("detail", detail);
            source.put("gatewayChannel", m.channelCode());
            nodes.add(source);
            nodeIds.add(sourceId);
            var configured = edge(sourceId, "stg:" + ObservationMapping.TARGET,
                    channel.scheduled() ? "extract" : "configured",
                    channel.scheduled() ? "当前抽取通道" : "已发布的映射，尚未选为调度入口");
            configured.put("columns", m.fields());
            edges.add(configured);
        }

        // ---------------- 字典通道：源 config 表 → dim_item ----------------
        String dimItemId = "core:dim_item";
        Map<String, Object> dimItem = node(dimItemId, "core", "dim_item",
                "项目字典（检验/血气/观测/出入量/药品）");
        dimItem.put("detail", Map.of("note",
                "五本源字典按 source_module 统一沉淀。LIS 字典不完整时"
                        + "按站点取数编码补缺项（见各通道加工说明）。"));
        nodeIds.add(dimItemId);
        nodes.add(dimItem);
        for (LineageCatalog.DictChannel dc : LineageCatalog.DICT_CHANNELS) {
            String cfgId = "src:" + dc.srcTable();
            if (nodeIds.add(cfgId)) {
                nodes.add(node(cfgId, "source", dc.srcTable(),
                        LineageCatalog.SOURCE_SYSTEM.getOrDefault(dc.srcTable(), "源系统")));
            }
            edges.add(edge(cfgId, dimItemId, "dict", dc.note()));
        }
        // LIS 字典补丁：STG 检验明细也是字典的取数来源之一
        edges.add(edge("stg:stg_patient_info_lis_item", dimItemId, "dict",
                "站点取数编码补丁：config_lis_item 缺总胆红素/肌酐时，"
                        + "从本 STG 表实际取到的编码补入字典"));

        // ---------------- 核心维表 ----------------
        String dimId = "core:" + LineageCatalog.CORE_DIM_TARGET;
        Map<String, Object> dim = node(dimId, "core",
                LineageCatalog.CORE_DIM_LABEL,
                "通道 " + LineageCatalog.CORE_DIM_CHANNEL);
        dim.put("detail", Map.of("note", LineageCatalog.CORE_DIM_NOTE,
                "tables", "dim_patient / dim_encounter / dim_stay"));
        nodeIds.add(dimId);
        nodes.add(dim);
        edges.add(edge("stg:stg_patient_info", dimId, "load",
                LineageCatalog.CORE_DIM_NOTE));

        // ---------------- STG → 事实 ----------------
        for (LineageCatalog.LoadChannel lc : LineageCatalog.LOAD_CHANNELS) {
            String factId = "core:" + lc.target();
            if (nodeIds.add(factId)) {
                Map<String, Object> n = node(factId, "core", lc.target(),
                        lc.label() + " · 通道 " + lc.channel());
                n.put("detail", Map.of("note", lc.note()));
                nodes.add(n);
            }
            for (String stg : lc.stgSources()) {
                edges.add(edge("stg:" + stg, factId, "load", lc.note()));
            }
        }

        // ---------------- 事实 → 派生 ----------------
        for (LineageCatalog.DeriveChannel dc : LineageCatalog.DERIVE_CHANNELS) {
            String derId = "derived:" + dc.target();
            Map<String, Object> n = node(derId, "derived", dc.target(),
                    dc.label() + " · 通道 " + dc.channel());
            n.put("detail", Map.of("note", dc.note()));
            nodeIds.add(derId);
            nodes.add(n);
            for (String fact : dc.factSources()) {
                edges.add(edge("core:" + fact, derId, "derive", dc.note()));
            }
        }

        // ---------------- 核心 → 研究视图（变量模块） ----------------
        // 与变量字典页同一份粒度声明：模块在哪些事实表、按什么粒度统计。
        // io 模块有入量/出量两条粒度声明，合并成一个视图节点、两条边。
        Map<String, Map<String, Object>> viewNodes = new LinkedHashMap<>();
        for (VariableCatalog.Grain g : VariableCatalog.grains()) {
            String viewId = "view:" + g.module();
            viewNodes.computeIfAbsent(viewId, id -> {
                Map<String, Object> n = node(id, "view",
                        VariableCatalog.label(g.module()) + "变量",
                        "变量字典模块 " + g.module());
                n.put("detail", Map.of("note",
                        "变量字典按 source_module 归组；统计粒度见变量字典页"));
                return n;
            });
            edges.add(edge("core:" + g.factTable(), viewId, "grain",
                    "粒度列 " + g.grainColumn()
                            + (g.ioType() == null ? ""
                            : "（" + ("i".equals(g.ioType()) ? "入量" : "出量") + "）")));
        }
        nodes.addAll(viewNodes.values());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layers", layers());
        out.put("nodes", nodes);
        out.put("edges", edges);
        out.put("total", nodes.size());
        if (gatewayUnavailable && replacement) out.put("gatewayWarning", "网关映射暂不可读，观测通道血缘可能不完整");
        else if (replacement && channels.stream().noneMatch(ObservationGateway.Channel::scheduled)) {
            out.put("gatewayWarning", "部署指定的观测通道尚未发布");
        }
        return out;
    }

    private Map<String, Object> node(String id, String layer, String label, String sub) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("layer", layer);
        n.put("label", label);
        n.put("sub", sub);
        return n;
    }

    private Map<String, Object> edge(String from, String to, String kind, String note) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("from", from);
        e.put("to", to);
        e.put("kind", kind);
        e.put("note", note);
        return e;
    }

    /** STG 节点详情：游标/批量/取数范围——「怎么抽」比「抽到哪」更需要解释 */
    private Map<String, Object> stgDetail(StgMapping m) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("channel", "etl_" + m.stgTable());
        d.put("cursor", m.compositeCursor()
                ? m.cursorColumn() + " + id（复合游标）" : m.cursorColumn());
        d.put("chunkSize", m.chunkSize());
        if (m.hasScope()) {
            d.put("scope", m.scopeFilter());
        }
        if (m.hasShards()) {
            d.put("shards", m.scopeShards().size());
        }
        return d;
    }

    /** 抽取边的说明：过滤/JOIN/范围/隔离规则压缩成一句话 */
    private String extractNote(StgMapping m) {
        List<String> parts = new ArrayList<>();
        if (!m.sourceFilter().isEmpty()) {
            parts.add("过滤 " + m.sourceFilter());
        }
        if (m.hasJoin()) {
            parts.add("含 JOIN");
        }
        if (m.hasScope()) {
            parts.add("取数范围限定");
        }
        if (m.hasShards()) {
            parts.add(m.scopeShards().size() + " 个分片");
        }
        long quarantined = m.unmatchedRules().stream().filter(StgMapping.Unmatched::quarantined).count();
        long filtered = m.unmatchedRules().size() - quarantined;
        if (quarantined > 0) {
            parts.add(quarantined + " 条隔离规则");
        }
        if (filtered > 0) {
            parts.add(filtered + " 条过滤规则");
        }
        return parts.isEmpty() ? "全表抽取" : String.join("，", parts);
    }
}

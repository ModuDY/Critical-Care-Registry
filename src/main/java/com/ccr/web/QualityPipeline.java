package com.ccr.web;

import com.ccr.etl.stg.StgMappings;
import com.ccr.web.cohort.DerivedSnapshot;
import com.ccr.web.lineage.LineageCatalog;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 只公开调度器已知的状态、对账差额和前置通道，不向科研页面传递异常原文。 */
final class QualityPipeline {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern PREDECESSOR = Pattern.compile("(etl_[a-z0-9_]+)（[^）]*）");
    private static final Pattern DIFFERENCE = Pattern.compile("^(有 |入仓数比源有效数多 )([0-9]{1,18}) 行");
    private static final Pattern COUNTS = Pattern.compile(
            "（源 ([0-9]{1,19}) / 入仓 ([0-9]{1,19}) / 过滤 ([0-9]{1,19}) / 隔离 ([0-9]{1,19})）");
    private static final Set<String> STATES = Set.of("success", "running", "paused", "ready", "skipped", "failed");
    private static final Map<String, String> LABELS = labels();
    private static final Map<String, String> MODULES = Map.of(
            "fact_observation", "observe", "fact_lab", "lab", "fact_bloodgas", "abs",
            "fact_medication", "drug", "fact_diagnosis", "diagnosis", "fact_score", "score");

    private QualityPipeline() {}

    record Task(String label, String status, String ended, String detail, String counts) {}
    record Source(String module, String label, List<String> extracts, String load) {}

    private static Map<String, String> labels() {
        Map<String, String> labels = new LinkedHashMap<>();
        for (var mapping : StgMappings.all()) {
            labels.put("etl_" + mapping.stgTable(),
                    LineageCatalog.SOURCE_SYSTEM.getOrDefault(mapping.srcTable(), mapping.stgTable()) + "抽取");
        }
        labels.put(LineageCatalog.CORE_DIM_CHANNEL, "核心维表");
        LineageCatalog.DICT_CHANNELS.forEach(d -> labels.put(d.channel(), d.label()));
        LineageCatalog.LOAD_CHANNELS.forEach(l -> labels.put(l.channel(), l.label() + "装载"));
        LineageCatalog.DERIVE_CHANNELS.forEach(d -> labels.put(d.channel(), d.label()));
        return Map.copyOf(labels);
    }

    static Map<String, Object> read(Connection connection, String db) throws SQLException {
        // 按登记顺序取批次，避免手工批号按字典序排在日批之前。先限批次，再取整批任务。
        String table = db + ".job_etl_task";
        String recent = QueryDialect.limit("SELECT load_batch, MAX(id) AS batch_id FROM " + table
                + " WHERE del_flag='0' GROUP BY load_batch ORDER BY MAX(id) DESC", 5, QueryDialect.isMysql(connection));
        String sql = "SELECT t.load_batch,t.task_code,t.run_status,t.end_time,"
                + " CASE WHEN t.run_status='failed' AND (t.last_error LIKE '前置通道未成功，跳过执行%'"
                + " OR t.last_error LIKE '对账未通过（%') THEN t.last_error END"
                + " FROM " + table + " t JOIN (" + recent + ") b ON t.load_batch=b.load_batch"
                + " WHERE t.del_flag='0' ORDER BY b.batch_id DESC,t.id";
        Map<String, Map<String, Task>> batches = new LinkedHashMap<>();
        try (var ps = connection.prepareStatement(sql)) {
            ps.setQueryTimeout(4);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String batch = rs.getString(1);
                    String code = rs.getString(2);
                    if (!DerivedSnapshot.isSafeBatch(batch) || !LABELS.containsKey(code)) continue;
                    var tasks = batches.computeIfAbsent(batch, ignored -> new LinkedHashMap<>());
                    tasks.put(code, task(code, batch, rs.getString(3), rs.getTimestamp(4), rs.getString(5)));
                }
            }
        }
        Map<String, String> successes = new LinkedHashMap<>();
        try (var ps = connection.prepareStatement("SELECT task_code, MAX(end_time) FROM " + table
                + " WHERE del_flag='0' AND run_status='success' AND end_time IS NOT NULL GROUP BY task_code")) {
            ps.setQueryTimeout(4);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString(1);
                    if (LABELS.containsKey(code)) successes.put(code, TIME.format(rs.getTimestamp(2).toLocalDateTime()));
                }
            }
        }
        List<Source> sources = new ArrayList<>();
        for (var channel : LineageCatalog.LOAD_CHANNELS) {
            String module = MODULES.get(channel.target());
            if (module == null) continue;
            sources.add(new Source(module, channel.label().replace("事实", ""),
                    channel.stgSources().stream().map(name -> "etl_" + name).toList(), channel.channel()));
        }
        return Map.of("batches", batches.entrySet().stream()
                        .map(e -> Map.of("batch", e.getKey(), "tasks", e.getValue())).toList(),
                "sources", sources, "core", LineageCatalog.CORE_DIM_CHANNEL, "lastSuccess", successes);
    }

    private static Task task(String code, String batch, String state, Timestamp end, String reason) {
        String label = LABELS.get(code);
        String ended = end == null ? null : TIME.format(end.toLocalDateTime());
        String status = state != null && STATES.contains(state) ? state : "unknown";
        String detail = "";
        String counts = "";
        if ("failed".equals(status) && reason != null) {
            String blocked = "前置通道未成功，跳过执行（批次 " + batch + "）：";
            String imbalance = "对账未通过（" + code + "/" + batch + "）：";
            if (reason.startsWith(blocked)) {
                status = "blocked";
                var matcher = PREDECESSOR.matcher(reason.substring(blocked.length()));
                List<String> dependencies = new ArrayList<>();
                while (matcher.find()) {
                    String known = LABELS.get(matcher.group(1));
                    if (known != null) dependencies.add(known);
                }
                detail = dependencies.isEmpty() ? "前置任务未成功" : "执行时未成功 · " + String.join("、", dependencies);
            } else if (reason.startsWith(imbalance)) {
                status = "imbalance";
                var diff = DIFFERENCE.matcher(reason.substring(imbalance.length()));
                var evidence = COUNTS.matcher(reason);
                if (evidence.find()) {
                    counts = "源有效 " + evidence.group(1) + " · 入仓 " + evidence.group(2)
                            + " · 过滤 " + evidence.group(3) + " · 隔离 " + evidence.group(4);
                }
                detail = "对账未通过";
                if (diff.find()) {
                    detail = (diff.group(1).equals("有 ") ? "未解释差额 " : "入仓超出源有效数 ") + diff.group(2) + " 行";
                }
            }
        }
        return new Task(label, status, ended, detail, counts);
    }
}

package com.ccr.web.stats;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/** 宽表输出范围。翻页不改变数据范围，勾选仅作用于已选出的代表停留。 */
public record WideScope(LocalDateTime enrollment, boolean includeTime, boolean diagnosis, List<Long> selected) {
    public static final WideScope DEFAULT = new WideScope(null, false, false, List.of());
    private static final ObjectMapper JSON = new ObjectMapper();

    public static WideScope parse(Object raw, boolean building) {
        if (raw == null) return DEFAULT;
        JsonNode node = JSON.valueToTree(raw);
        if (!node.isObject()) throw new IllegalArgumentException("宽表设置无效");
        LocalDateTime time = null;
        String text = node.path("enrollment").asText("");
        if (!text.isBlank()) {
            try {
                time = LocalDateTime.parse(text);
                if (time.getYear() < 1900 || time.getYear() > 9999 || time.getNano() != 0) {
                    throw new IllegalArgumentException("入组时间须精确到秒");
                }
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("入组时间格式无效");
            }
        }
        List<Long> ids = new ArrayList<>();
        if (node.has("selected")) {
            JsonNode chosen = node.get("selected");
            if (!building || !chosen.isArray() || chosen.isEmpty() || chosen.size() > 500) {
                throw new IllegalArgumentException("请勾选 1–500 条记录，或选择全部查询结果");
            }
            for (JsonNode value : chosen) {
                try {
                    long id = Long.parseLong(value.asText());
                    if (id <= 0 || ids.contains(id)) throw new IllegalArgumentException("重复或无效的停留键");
                    ids.add(id);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("无效的停留键");
                }
            }
        }
        return new WideScope(time, time != null || node.path("includeTime").asBoolean(),
                node.path("diagnosis").asBoolean(), List.copyOf(ids));
    }

    String anchor() {
        if (enrollment == null) return "s.in_depart_time";
        // 仅格式化解析成功的日期，避免将客户端原文嵌入表达式。
        return "TIMESTAMP '" + enrollment.format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")) + "'";
    }

    public String definition() {
        return enrollment + "|" + includeTime + "|" + diagnosis;
    }

    public List<String> headers() {
        var labels = new ArrayList<>(List.of("停留键", "患者研究编号"));
        if (includeTime) labels.add("入组时间");
        if (diagnosis) labels.add("住院推断主诊断");
        return labels;
    }
}

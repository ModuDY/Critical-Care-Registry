package com.ccr.etl.gateway;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record ObservationMapping(String channelCode, String sourceCode, String sourceTable,
                                 String recordId, String patientId, String itemCode, String itemValue,
                                 String itemUnit, String itemTime, String isAuto,
                                 String cursorTime, LocalDateTime startTime) {
    public static final String TARGET = "stg_observe_module_item_record";
    public static final String TASK_CODE = "etl_" + TARGET;

    public ObservationMapping {
        if (channelCode == null || !channelCode.matches("[a-z][a-z0-9-]{0,39}")) {
            throw new IllegalArgumentException("通道编码须以小写字母开头，最多 40 位小写字母、数字或连字符");
        }
        if (sourceCode == null || !sourceCode.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("请选择已登记的数据源");
        }
        for (String name : new String[]{sourceTable, recordId, patientId, itemCode, itemValue,
                itemUnit, itemTime, isAuto, cursorTime}) identifier(name);
        if (startTime == null) throw new IllegalArgumentException("请填写增量起始时间");
        if (startTime.getNano() % 1_000 != 0) throw new IllegalArgumentException("增量起始时间最多支持六位小数");
    }

    static String identifier(String value) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("表、视图或字段名称只能使用字母、数字和下划线");
        }
        return value;
    }

    public List<Map<String, String>> fields() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("src_record_id", recordId);
        columns.put("src_patient_id", patientId);
        columns.put("item_code", itemCode);
        columns.put("item_value", itemValue);
        columns.put("item_unit", itemUnit);
        columns.put("item_time", itemTime);
        columns.put("is_auto", isAuto);
        List<Map<String, String>> fields = new ArrayList<>();
        columns.forEach((target, source) -> fields.add(Map.of("target", target, "source", source)));
        return fields;
    }

    boolean sameCursor(ObservationMapping prior) {
        return sourceCode.equals(prior.sourceCode) && sourceTable.equals(prior.sourceTable)
                && recordId.equals(prior.recordId) && cursorTime.equals(prior.cursorTime)
                && startTime.equals(prior.startTime);
    }
}

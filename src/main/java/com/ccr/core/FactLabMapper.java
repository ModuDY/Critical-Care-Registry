package com.ccr.core;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将 STG 检验明细映射为住院级 {@code fact_lab} 行。
 *
 * <p>检验不直接分配 ICU 停留；只有唯一匹配 ICU 住院白名单的记录才能入仓。
 * 无法安全入仓的记录必须明确分类为过滤或隔离，不能静默丢弃。
 */
public final class FactLabMapper {

    public static final String SOURCE_TYPE = "lis";
    private static final int MAX_SRC_RECORD_ID_LENGTH = 32;
    private static final int MAX_ITEM_CODE_LENGTH = 64;
    private static final int MAX_ITEM_UNIT_LENGTH = 32;
    private static final int MAX_RAW_VALUE_LENGTH = 500;

    private final Map<String, List<EncounterLink>> encountersBySerial;
    private final Map<String, Long> itemIdsByCode;
    private final String loadBatch;

    /**
     * @param encountersBySerial 住院流水号到候选患者/住院代理键的映射；一对多必须隔离
     * @param itemIdsByCode      {@code dim_item(source_module='lab')} 的编码到代理键映射
     * @param loadBatch          本批标识
     */
    public FactLabMapper(Map<String, List<EncounterLink>> encountersBySerial,
                         Map<String, Long> itemIdsByCode, String loadBatch) {
        Objects.requireNonNull(encountersBySerial, "encountersBySerial");
        Objects.requireNonNull(itemIdsByCode, "itemIdsByCode");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        this.loadBatch = loadBatch;
        this.encountersBySerial = copyEncounters(encountersBySerial);
        this.itemIdsByCode = copyItems(itemIdsByCode);
    }

    /**
     * 映射一条源记录。
     *
     * @param row      STG 原始行，允许包含脏数据
     * @param loadedAt 本次入库时间，写入 {@code store_time}
     */
    public Outcome map(StgRow row, Instant loadedAt) {
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(loadedAt, "loadedAt");

        if (row.srcRecordId() == null || row.srcRecordId().isBlank()) {
            return quarantined("src_record_id 为空，无法形成事实表主键");
        }
        if (row.srcRecordId().length() > MAX_SRC_RECORD_ID_LENGTH) {
            return quarantined("src_record_id 超过 32 字符，禁止静默截断");
        }

        String serial = key(row.inHospitalSerialNo());
        if (serial.isEmpty()) {
            return filtered("住院流水号为空，不属于可确定的 ICU 住院白名单");
        }
        List<EncounterLink> links = encountersBySerial.getOrDefault(serial, List.of());
        if (links.isEmpty()) {
            return filtered("非 ICU 住院白名单");
        }
        if (links.size() != 1) {
            return quarantined("住院流水号对应多个患者/住院，拒绝猜测归属");
        }

        String itemCode = key(row.lisItemCode());
        if (itemCode.isEmpty()) {
            return quarantined("lis_item_code 为空，无法关联检验项目");
        }
        if (itemCode.length() > MAX_ITEM_CODE_LENGTH) {
            return quarantined("lis_item_code 超过 64 字符，禁止静默截断");
        }
        Long itemId = itemIdsByCode.get(itemCode);
        if (itemId == null) {
            return quarantined("dim_item 缺少 source_module=lab 的项目: " + itemCode);
        }
        if (row.checkTime() == null) {
            return quarantined("check_time 为空，不能伪造临床时点");
        }
        if (row.itemUnit() != null && row.itemUnit().length() > MAX_ITEM_UNIT_LENGTH) {
            return quarantined("item_unit 超过 32 字符，禁止静默截断");
        }
        if (row.lisItemResult() != null && row.lisItemResult().length() > MAX_RAW_VALUE_LENGTH) {
            return quarantined("检验原值超过 500 字符，禁止静默截断");
        }

        LabValue parsed = LabValue.parse(row.lisItemResult());
        BigDecimal storable = parsed.storableValue();
        String text = parsed.textValue();
        if (text != null && text.length() > 255) {
            return quarantined("文本检验结果超过 item_json_value 的 255 字符上限");
        }

        EncounterLink encounter = links.get(0);
        FactRow fact = new FactRow(encounter.patientId(), encounter.encounterId(), itemId,
                row.checkTime(), loadedAt, storable, text, row.itemUnit(), row.lisItemResult(),
                parsed.comparator(), parsed.parseStatus(), itemCode, SOURCE_TYPE, "0",
                row.srcRecordId(), loadBatch);
        return new Outcome(Status.ACCEPTED, fact, null);
    }

    private Outcome filtered(String reason) {
        return new Outcome(Status.FILTERED, null, reason);
    }

    private Outcome quarantined(String reason) {
        return new Outcome(Status.QUARANTINED, null, reason);
    }

    private static String key(String value) {
        return value == null ? "" : value.trim();
    }

    private static Map<String, List<EncounterLink>> copyEncounters(
            Map<String, List<EncounterLink>> source) {
        Map<String, List<EncounterLink>> merged = new LinkedHashMap<>();
        source.forEach((rawSerial, rawLinks) -> {
            String serial = key(rawSerial);
            if (serial.isEmpty()) {
                throw new IllegalArgumentException("住院白名单包含空流水号");
            }
            Objects.requireNonNull(rawLinks, "住院白名单候选不能为 null: " + serial);
            rawLinks.forEach(link -> Objects.requireNonNull(link, "住院白名单候选行不能为 null"));
            merged.computeIfAbsent(serial, k -> new ArrayList<>()).addAll(rawLinks);
        });

        Map<String, List<EncounterLink>> copy = new LinkedHashMap<>();
        merged.forEach((serial, links) -> copy.put(serial,
                List.copyOf(new java.util.LinkedHashSet<>(links))));
        return Map.copyOf(copy);
    }

    private static Map<String, Long> copyItems(Map<String, Long> source) {
        Map<String, Long> copy = new LinkedHashMap<>();
        source.forEach((rawCode, itemId) -> {
            String code = key(rawCode);
            if (code.isEmpty() || itemId == null || itemId <= 0) {
                throw new IllegalArgumentException("检验项目字典包含空编码或非法代理键: " + rawCode);
            }
            Long previous = copy.putIfAbsent(code, itemId);
            if (previous != null && !previous.equals(itemId)) {
                throw new IllegalArgumentException("检验项目编码规范化后对应多个代理键: " + code);
            }
        });
        return Map.copyOf(copy);
    }

    public record EncounterLink(long patientId, long encounterId) {
        public EncounterLink {
            if (patientId <= 0 || encounterId <= 0) {
                throw new IllegalArgumentException("患者与住院代理键必须为正数");
            }
        }
    }

    /** STG 中与事实映射有关的列；其他原始列仍留在 STG，不在此复制。 */
    public record StgRow(String srcRecordId, String inHospitalSerialNo, String lisItemCode,
                         String lisItemResult, String itemUnit, Instant checkTime) {
    }

    /** 与 {@code fact_lab} 列顺序一一对应。 */
    public record FactRow(long patientId, long encounterId, long itemId,
                          Instant checkTime, Instant storeTime,
                          BigDecimal itemValue, String itemJsonValue, String itemUnit,
                          String rawValue, LabComparator comparator, LabParseStatus parseStatus,
                          String lisItemCode, String sourceType, String delFlag,
                          String srcRecordId, String loadBatch) {
    }

    public enum Status {
        ACCEPTED,
        FILTERED,
        QUARANTINED
    }

    /** accepted 时 row 非空；其余状态必须给出可审计原因。 */
    public record Outcome(Status status, FactRow row, String reason) {
        public Outcome {
            Objects.requireNonNull(status, "status");
            if (status == Status.ACCEPTED) {
                Objects.requireNonNull(row, "accepted 结果必须包含 fact_lab 行");
                if (reason != null) {
                    throw new IllegalArgumentException("accepted 结果不应包含排除原因");
                }
            } else {
                if (row != null || reason == null || reason.isBlank()) {
                    throw new IllegalArgumentException("过滤/隔离结果必须只有明确原因");
                }
            }
        }
    }
}

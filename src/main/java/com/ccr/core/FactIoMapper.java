package com.ccr.core;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 出入量明细 → {@code fact_input} / {@code fact_output} 的共享映射（T3.2）。
 *
 * <p><b>为什么出入量共用一个映射器，而观测/评分各自独立：</b>
 * {@code fact_input} 与 {@code fact_output} 来自<b>同一张</b>源表
 * {@code patient_io_module_item_record}、同一套列、同一种归属规则，
 * 唯一差别是「收哪一批 item_code」——由 {@code dim_item(source_module='io').io_type}
 * 决定（i→入量，o→出量）。复制两份映射器等于把同一份归属/隔离口径写两遍，
 * 改一处忘另一处就会让同一条液体记录在两表间归属不一致。
 * 因此本类做成方向无关，由两个薄子类注入各自的白名单。
 *
 * <p><b>方向不靠前缀猜：</b>实测出量项 {@code ii_nl}（尿量）、{@code ii_cll}（超滤）
 * 仍以 {@code ii_} 开头，前缀不可靠；唯一权威是字典 {@code io_type}。
 * 本类收到的白名单已经是「某方向」的子集，方向判定在装载器读维度时完成。
 *
 * <p><b>与观测的实质差异——没有 source_type：</b>
 * 源表没有 {@code is_auto} 列（出入量只有手工录入/刷新同步两种模式，
 * 没有设备/护士之分）。{@code record_type} 仅作来源标注，不进主键、不参与 DQ。
 *
 * <p><b>{@code item_time} 可空是本模块的已知脏点：</b>
 * DM 侧 STG 注释明确警告该列可空（与观测表 NOT NULL 不同）。
 * 空时点无法归属停留，必须显式隔离计数——这正是 {@code loaded+filtered+quarantined}
 * 对账要暴露的「源数据缺陷」，不能静默丢弃。
 */
abstract class FactIoMapper {

    private static final int MAX_SRC_RECORD_ID_LENGTH = 32;
    private static final int MAX_RAW_VALUE_LENGTH = 500;
    private static final int MAX_JSON_VALUE_LENGTH = 255;
    private static final int MAX_ITEM_UNIT_LENGTH = 32;

    /**
     * {@code fact_io.item_value} 的列定义：DECIMAL(14,4)。
     *
     * <p>比观测/血气宽两位——液体按 ml 计，超滤/引流量可上数千（见 005_p2_facts.sql
     * 第 230 行的说明），但再宽也有上限，脏值同样会以 Error 1264 拖垮整批。
     */
    private static final int VALUE_PRECISION = 14;
    private static final int VALUE_SCALE = 4;
    private static final int MAX_RECORD_TYPE_LENGTH = 16;

    private final Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId;
    private final Map<String, Long> itemIdsByCode;
    private final String loadBatch;

    /**
     * @param staysByPatientId 源 {@code patient_info.id} → 该患者的全部停留窗口
     * @param itemIdsByCode    本方向的 {@code dim_item(source_module='io', io_type=?)}
     *                         编码到代理键；入量子类传 i 集、出量子类传 o 集
     * @param loadBatch        本批标识
     */
    FactIoMapper(Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId,
                 Map<String, Long> itemIdsByCode, String loadBatch) {
        Objects.requireNonNull(staysByPatientId, "staysByPatientId");
        Objects.requireNonNull(itemIdsByCode, "itemIdsByCode");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        Map<Long, List<FactScoreMapper.StayWindow>> copy = new LinkedHashMap<>();
        staysByPatientId.forEach((k, v) ->
                copy.put(k, v == null ? List.of() : List.copyOf(v)));
        this.staysByPatientId = Map.copyOf(copy);
        this.itemIdsByCode = Map.copyOf(itemIdsByCode);
        this.loadBatch = loadBatch;
    }

    /**
     * 源侧一行出入量。
     *
     * @param srcRecordId    源 {@code id}
     * @param patientId      源 {@code patient_id}（实测雪花 / UUID 两种形态混存）
     * @param itemCode       源 {@code item_code}
     * @param itemValue      源 {@code item_value}（字符串形态；出量实测含 {@code -}、范围值）
     * @param itemJsonValue  源 {@code item_json_value}（文本值）
     * @param itemUnit       源 {@code item_unit}
     * @param itemTime       源 {@code item_time}（临床时点，<b>可空</b>）
     * @param recordType     源 {@code record_type}（input=手工 / refresh=刷新）
     */
    public record SourceRow(String srcRecordId, String patientId, String itemCode,
                            String itemValue, String itemJsonValue, String itemUnit,
                            Instant itemTime, String recordType) {
    }

    /** 一条 {@code fact_input}/{@code fact_output} 行。 */
    public record FactRow(long stayId, long patientId, long encounterId, long itemId,
                          Instant itemTime, Instant storeTime, BigDecimal itemValue,
                          String itemJsonValue, String itemUnit, String recordType,
                          String delFlag, String srcRecordId, String loadBatch) {
    }

    /** 映射结论状态 */
    public enum Status {
        ACCEPTED,
        FILTERED,
        QUARANTINED
    }

    /**
     * 映射结论。
     *
     * @param status 结论
     * @param fact   接受时的目标行，其余为 {@code null}
     * @param reason 过滤/隔离原因，直接落对账明细
     */
    public record Outcome(Status status, FactRow fact, String reason) {
    }

    /** 方向标签，仅用于对账原因可读性（如「非入量白名单」「非出量白名单」）。 */
    abstract String directionLabel();

    /**
     * 映射一行。
     *
     * @param row      STG 原始行，允许包含脏数据
     * @param loadedAt 本次入库时间，写入 {@code store_time}
     */
    public Outcome map(SourceRow row, Instant loadedAt) {
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(loadedAt, "loadedAt");

        if (row.srcRecordId() == null || row.srcRecordId().isBlank()) {
            return quarantined("src_record_id 为空，无法形成事实表主键");
        }
        if (row.srcRecordId().length() > MAX_SRC_RECORD_ID_LENGTH) {
            return quarantined("src_record_id 超过 32 字符，禁止静默截断");
        }

        String code = trim(row.itemCode());
        if (code == null || code.isEmpty()) {
            return quarantined("item_code 为空，无法判定出入量项目");
        }
        Long itemId = itemIdsByCode.get(code);
        if (itemId == null) {
            // 不在本方向白名单里：对入量表而言出量项就是「非白名单」，反之亦然。
            // 这是主动不收（方向分流），不是脏数据，记 FILTERED。
            return filtered("非" + directionLabel() + "白名单 item_code: " + code);
        }

        // 时点：本模块已知可空，缺失即隔离，不伪造
        if (row.itemTime() == null) {
            return quarantined("item_time 为空，不能伪造临床时点");
        }

        // 患者：雪花 / UUID 两种形态，UUID 与为空必须分开报
        String patientRaw = trim(row.patientId());
        if (patientRaw == null || patientRaw.isEmpty()) {
            return quarantined("patient_id 为空，源系统未写入患者标识");
        }
        Long patientKey = FactScoreMapper.parseStayKey(patientRaw);
        if (patientKey == null) {
            return quarantined("patient_id 为 UUID 形态（" + patientRaw
                    + "），与 patient_info.id 的雪花形态不同域，无法关联住院");
        }

        // 归属：与评分/血气/观测同一套时间窗口径
        List<FactScoreMapper.StayWindow> stays = staysByPatientId.get(patientKey);
        if (stays == null || stays.isEmpty()) {
            return filtered("患者 " + patientKey + " 无 ICU 停留记录，不属于 ICU 白名单");
        }
        List<FactScoreMapper.StayWindow> hits = new ArrayList<>();
        for (FactScoreMapper.StayWindow s : stays) {
            if (s.contains(row.itemTime())) {
                hits.add(s);
            }
        }
        if (hits.isEmpty()) {
            return filtered("出入量时点 " + row.itemTime() + " 不在患者 " + patientKey
                    + " 的任何停留窗口内（共 " + stays.size() + " 个停留）");
        }
        if (hits.size() > 1) {
            return quarantined("出入量时点 " + row.itemTime() + " 同时落在 " + hits.size()
                    + " 个停留窗口内，归属歧义未裁决（停留 "
                    + hits.stream().map(FactScoreMapper.StayWindow::stayId).toList() + "）");
        }
        FactScoreMapper.StayWindow stay = hits.get(0);

        // 值：数值列 + 文本列互补
        String raw = row.itemValue();
        if (raw != null && raw.length() > MAX_RAW_VALUE_LENGTH) {
            return quarantined("item_value 超过 500 字符，禁止静默截断");
        }
        String sourceJson = trim(row.itemJsonValue());
        BigDecimal value = parseNumber(raw);

        // 出量实测存在非数值形态（如 "-" 占位、范围值）。这些是有内容的记录，
        // 不能因解析不出数字就丢——落入 item_json_value，与观测/血气的文本回退同一做法。
        // 回退前必须 trim：纯空白行会被误判为有内容。
        String rawTrimmed = trim(raw);
        String json = sourceJson != null ? sourceJson
                : (rawTrimmed != null && !rawTrimmed.isEmpty() ? rawTrimmed : null);
        if (json != null && json.length() > MAX_JSON_VALUE_LENGTH) {
            return quarantined("item_json_value 超过 255 字符，禁止静默截断");
        }

        // 越界值在入仓前挡掉（口径与观测/血气一致）：交给数据库判，
        // 报错点在 executeBatch()，一次 Error 1264 会让整批回滚。
        // 数值列置空、原文留在 item_json_value、行照常入仓。
        String valueNote = null;
        DecimalFit.Verdict fit = DecimalFit.check(value, VALUE_PRECISION, VALUE_SCALE);
        if (fit != DecimalFit.Verdict.OK) {
            valueNote = DecimalFit.describe("item_value", value, VALUE_PRECISION, VALUE_SCALE, fit,
                    DecimalFit.KEEP_RAW);
            value = null;
        }

        if (value == null && json == null) {
            return quarantined("item_value 与 item_json_value 均为空，无任何可入仓的值");
        }
        String unit = trim(row.itemUnit());
        if (unit != null && unit.length() > MAX_ITEM_UNIT_LENGTH) {
            return quarantined("item_unit 超过 32 字符，禁止静默截断: " + unit);
        }
        String recordType = trim(row.recordType());
        if (recordType != null && recordType.length() > MAX_RECORD_TYPE_LENGTH) {
            return quarantined("record_type 超过 16 字符，禁止静默截断: " + recordType);
        }

        FactRow factRow = new FactRow(stay.stayId(), stay.patientId(), stay.encounterId(),
                itemId, row.itemTime(), loadedAt, value, json, unit,
                recordType, "0", row.srcRecordId(), loadBatch);
        return accepted(factRow, valueNote);
    }

    /** 数值解析：源为字符串，解析失败返回 {@code null}，由调用方决定走文本列还是隔离。 */
    static BigDecimal parseNumber(String raw) {
        String t = trim(raw);
        if (t == null || t.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private Outcome accepted(FactRow row, String reason) {
        return new Outcome(Status.ACCEPTED, row, reason);
    }

    private Outcome filtered(String reason) {
        return new Outcome(Status.FILTERED, null, reason);
    }

    private Outcome quarantined(String reason) {
        return new Outcome(Status.QUARANTINED, null, reason);
    }
}

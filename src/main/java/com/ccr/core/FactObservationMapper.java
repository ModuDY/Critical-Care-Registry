package com.ccr.core;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 观测明细 → {@code fact_observation} 的映射（T3.1）。
 *
 * <p><b>取数口径：只取 {@code patient_observe_module_item_record}，不取 history。</b>
 * 这是院方确认的口径，也有实测支撑：
 * <pre>
 *   patient_observe_module_item_record  有 is_auto / del_flag / item_json_value / doc_record_id
 *   patient_observe_module_item_history 只有 10 列，上述四列<b>一个都没有</b>
 * </pre>
 * history 是改值历史、不承载实时记录行，缺的正是本层必需的三样：
 * {@code is_auto}（事实表主键的一部分，也是 DQ 区分 device/nurse 的依据）、
 * {@code del_flag}（实时行有效性）、{@code item_json_value}（文本观测值）。
 * 强行用 history 取数只能靠回关 record 补齐，而回关不到的行无法判定来源，
 * 要么造假填一个 source_type，要么整批丢弃——两者都是静默失真。
 *
 * <p><b>为什么 {@code source_type} 必须显式映射而不是留空：</b>
 * 它是 {@code fact_observation} 主键的第五列，也是 {@code obs_out_of_range}
 * 与 {@code device_vs_nurse_divergence} 两条 DQ 的唯一分组依据。
 * 实测 A 院 20 万行样本 {@code is_auto} 只有 0/1 两种取值（57,717 / 142,283），
 * 1=设备自动采集、0=护士手工录入；出现其它值说明源口径变了，必须显式隔离而不是猜。
 */
public class FactObservationMapper {

    /** 事实表 {@code source_type} 取值，与方案 §6.2 的 DQ 口径一致。 */
    public static final String SOURCE_DEVICE = "device";
    public static final String SOURCE_NURSE = "nurse";

    private static final int MAX_SRC_RECORD_ID_LENGTH = 32;
    private static final int MAX_RAW_VALUE_LENGTH = 500;
    private static final int MAX_JSON_VALUE_LENGTH = 255;
    private static final int MAX_ITEM_UNIT_LENGTH = 32;

    /**
     * {@code fact_observation.item_value} 的列定义，与
     * {@code deploy/sql/{mysql,dm}/005_p2_facts.sql} 一一对应。
     *
     * <p>写在代码里是为了让越界值在入仓前就被挡住：交给数据库判，
     * 报错发生在 {@code executeBatch()}，整批回滚、装载任务直接死掉——
     * 2026-11-10 那次补数就是这样在 2,652,361 行处失败的（跑了 64 分钟），
     * 元凶只是两行脏值（{@code oi_cvp=22222222222222222} 等）。
     */
    private static final int VALUE_PRECISION = 12;
    private static final int VALUE_SCALE = 4;

    private final Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId;
    private final Map<String, Long> itemIdsByCode;
    private final String loadBatch;

    /**
     * @param staysByPatientId 源 {@code patient_info.id} → 该患者的全部停留窗口
     * @param itemIdsByCode    {@code dim_item(source_module='observe')} 的编码到代理键
     * @param loadBatch        本批标识
     */
    public FactObservationMapper(Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId,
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
     * 源侧一行观测。
     *
     * @param srcRecordId    源 {@code id}
     * @param patientId      源 {@code patient_id}（实测两种形态混存：雪花 / UUID）
     * @param itemCode       源 {@code item_code}
     * @param itemValue      源 {@code item_value}（字符串形态，可能是数值也可能是编码串）
     * @param itemJsonValue  源 {@code item_json_value}（文本观测值，如 GCS 编码串）
     * @param itemUnit       源 {@code item_unit}；A 院 record 侧实测 100% 为空
     * @param itemTime       源 {@code item_time}（临床时点）
     * @param isAuto         源 {@code is_auto}（0=手工 nurse / 1=设备 device）
     */
    public record SourceRow(String srcRecordId, String patientId, String itemCode,
                            String itemValue, String itemJsonValue, String itemUnit,
                            Instant itemTime, String isAuto) {
    }

    /** 一条 {@code fact_observation} 行。 */
    public record FactRow(long stayId, long patientId, long encounterId, long itemId,
                          Instant itemTime, Instant storeTime, BigDecimal itemValue,
                          String itemJsonValue, String itemUnit, String sourceType,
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
            return quarantined("item_code 为空，无法判定观测项目");
        }
        Long itemId = itemIdsByCode.get(code);
        if (itemId == null) {
            // 不在 dim_item(observe) 里 = 非科研白名单：主动不收，不是脏数据
            return filtered("非观测白名单 item_code: " + code);
        }

        // 时点：缺失即隔离，不伪造
        if (row.itemTime() == null) {
            return quarantined("item_time 为空，不能伪造临床时点");
        }

        // 来源：主键的一部分，缺失或越界都必须隔离而不是猜
        String sourceType = sourceTypeOf(row.isAuto());
        if (sourceType == null) {
            return quarantined("is_auto 无法判定 source_type（实际=" + row.isAuto()
                    + "）；该列是事实表主键与 device/nurse 两条 DQ 的分组依据，不猜");
        }

        // 患者：两种 ID 形态，UUID 与为空必须分开报
        String patientRaw = trim(row.patientId());
        if (patientRaw == null || patientRaw.isEmpty()) {
            return quarantined("patient_id 为空，源系统未写入患者标识");
        }
        Long patientKey = FactScoreMapper.parseStayKey(patientRaw);
        if (patientKey == null) {
            return quarantined("patient_id 为 UUID 形态（" + patientRaw
                    + "），与 patient_info.id 的雪花形态不同域，无法关联住院");
        }

        // 归属：与评分/血气同一套时间窗口径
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
            return filtered("观测时点 " + row.itemTime() + " 不在患者 " + patientKey
                    + " 的任何停留窗口内（共 " + stays.size() + " 个停留）");
        }
        if (hits.size() > 1) {
            // 同一时点落在两段停留内：两条归属都"对"，只能显式隔离让业务裁决
            return quarantined("观测时点 " + row.itemTime() + " 同时落在 " + hits.size()
                    + " 个停留窗口内，归属歧义未裁决（停留 "
                    + hits.stream().map(FactScoreMapper.StayWindow::stayId).toList() + "）");
        }
        FactScoreMapper.StayWindow stay = hits.get(0);

        // 值：数值列 + 文本列，两者互补而非互斥
        String raw = row.itemValue();
        if (raw != null && raw.length() > MAX_RAW_VALUE_LENGTH) {
            return quarantined("item_value 超过 500 字符，禁止静默截断");
        }
        String sourceJson = trim(row.itemJsonValue());
        BigDecimal value = parseNumber(raw);

        // 【文本列必须回退到原始 item_value，这一步不能省】
        // 实测观测表里大量合法值是"非数值形态"：呼吸模式（SIMV(PC)+PS / PC）、
        // 吸呼比（1:1.1 / 1:2.0）、压力比（60/120）。8.6 万行样本中就有 8,688 行。
        // 若只把能解析成数字的部分入仓，这些真实观测会被判成"无内容"整批隔离——
        // 而它们恰恰是机械通气课题要用的字段。
        // 因此：有源 item_json_value 就用它，没有就把原始 item_value 落进文本列，
        // 与 fact_bloodgas 同一做法（那边也是 raw 落 item_json_value）。
        //
        // 回退值必须先 trim：源侧存在纯空白（"  "）的行，原样写入会让
        // 「两列都空」的判定失效，等于把一条无内容的行当成有内容放过去。
        String rawTrimmed = trim(raw);
        String json = sourceJson != null ? sourceJson
                : (rawTrimmed != null && !rawTrimmed.isEmpty() ? rawTrimmed : null);
        if (json != null && json.length() > MAX_JSON_VALUE_LENGTH) {
            return quarantined("item_json_value 超过 255 字符，禁止静默截断");
        }

        // 【越界值必须在入仓前挡掉，不能等数据库报错】
        // 判据见 DecimalFit：报错点在 executeBatch()，一次 Error 1264 会让
        // 整批回滚、装载任务死掉（2026-11-10 补数即因此跑了 64 分钟后失败）。
        //
        // 【处理口径：数值列置空、原始文本留在 item_json_value、行照常入仓】
        // 与检验侧 LabValue 的 OVERFLOW_RANGE 完全一致：源值原文一个字都不丢
        // （它本来就要落进 item_json_value），只是"不可作为数值使用"这件事被
        // 明确下来，不再伪装成 0 或者一个被截断的数。
        // 这里刻意不隔离整行：一条越界不具临床意义的值，不该把同批几十万行一起挡掉。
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

        FactRow factRow = new FactRow(stay.stayId(), stay.patientId(), stay.encounterId(),
                itemId, row.itemTime(), loadedAt, value, json, unit,
                sourceType, "0", row.srcRecordId(), loadBatch);
        return accepted(factRow, valueNote);
    }

    /**
     * {@code is_auto} → {@code source_type}。
     *
     * <p>实测 A 院取值只有 0/1：1 为设备自动采集、0 为护士手工录入。
     * 其它值（含 null）一律返回 {@code null}，由调用方隔离——
     * 猜一个值会让 {@code device_vs_nurse_divergence} 把两类来源混进同一组，
     * 差异分析随之失真，而报表上看不出任何异常。
     */
    static String sourceTypeOf(String isAuto) {
        if (isAuto == null) {
            return null;
        }
        String v = isAuto.trim();
        if ("1".equals(v)) {
            return SOURCE_DEVICE;
        }
        if ("0".equals(v)) {
            return SOURCE_NURSE;
        }
        return null;
    }

    /** 数值解析：源为字符串，解析失败返回 {@code null}，由调用方决定隔离还是走文本列。 */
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

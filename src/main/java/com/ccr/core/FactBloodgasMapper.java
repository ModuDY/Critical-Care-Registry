package com.ccr.core;

import com.ccr.derived.SofaItemCodes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将 STG 血气明细映射为住院级 {@code fact_bloodgas} 行（任务 T3.1）。
 *
 * <p><b>与 {@link FactLabMapper} 的两处结构性差异：</b>
 * <ol>
 *   <li><b>归属靠患者 + 时间窗，不靠住院流水号。</b>血气 STG 表没有
 *       {@code in_hospital_serial_no}（源表结构如此），但上级手术单
 *       {@code patient_abs_record} 有 {@code patient_id}，实测 163,075 行中
 *       163,072 行是 19 位雪花、0 行 UUID、0 行为空——比评分表干净得多。</li>
 *   <li><b>只取血气面板三项，不是全表入仓。</b>实测血气面板 14 项，
 *       单表 153 万行；但 SOFA 呼吸项只用 PaO2/FiO2，循环项用 Lac。
 *       全量入仓会让事实表膨胀十倍而毫无分析价值。</li>
 * </ol>
 *
 * <p><b>本类的核心判断：不做「采样时间缺失 → 用报告时间顶替」。</b>
 * 实测 2,129 张单无 {@code simple_time}，但这些单都有 {@code report_time}。
 * 看似「有替代值可用」，但量化后：报告时间平均滞后采样时间 28 分钟、
 * 最长 820 分钟（13.7 小时）。PaO2/FiO2 靠时间窗与同一时刻的 FiO2 配对，
 * 偏移 13.7 小时会把两个不同时刻的数相除——得到的是假氧合指数，且不报错。
 * 因此这类行隔离而非回退。这一条与 {@code StgMappings.abs()} 里
 * 「取 simple_time 而非 report_time」的结论同源。
 */
public final class FactBloodgasMapper {

    public static final String SOURCE_TYPE = "bloodgas";
    private static final int MAX_SRC_RECORD_ID_LENGTH = 32;
    private static final int MAX_RAW_VALUE_LENGTH = 500;
    private static final int MAX_ITEM_UNIT_LENGTH = 32;

    /** {@code fact_bloodgas.item_value} 的列定义（与 005_p2_facts.sql 对应） */
    private static final int VALUE_PRECISION = 12;
    private static final int VALUE_SCALE = 4;

    /**
     * 入仓的三项血气指标的<b>角色</b>，具体编码由 {@link BloodgasItemResolver} 按院区字典解析。
     *
     * <p><b>只取这三项的理由不是图省事，而是 SOFA 与 Lac 只用它们：</b>
     * 呼吸项要 PaO2 与 FiO2（必须同源配对），循环/灌注要 Lac。
     * 面板其余 11 项（PCO2/PH/K/Na/Ca/TEMP/HCO3/TCO2/BE/Sao2/Cl）
     * 当前没有派生层消费方，纳入只会增加装载时间与存储。
     *
     * <p><b>为什么不再硬编码编码：</b>实测两院血气字典编码体系完全不同——
     * A 院 PaO2=502842 / FiO2=11010272 / Lac=505845，
     * B 院 p02=103 / 无 FiO2 项 / Lac=108。硬编码在 B 院一个都命中不了，
     * 且不报错，只是血气整段为空。
     *
     * <p>若将来要扩项，改这里并同步 DQ 规则即可，不必动装载骨架。
     */
    public static final List<BloodgasItemResolver.Role> PANEL = List.of(
            BloodgasItemResolver.Role.PAO2,
            BloodgasItemResolver.Role.FIO2,
            BloodgasItemResolver.Role.LACTATE);

    private final Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId;
    private final Map<String, Long> itemIdsByCode;
    private final Map<String, BloodgasItemResolver.Role> roleByCode;
    private final String loadBatch;

    /**
     * @param staysByPatientId 源 {@code patient_info.id} → 该患者的全部停留窗口
     * @param itemIdsByCode    {@code dim_item(source_module='abs')} 的编码到代理键
     * @param resolution       本批血气面板的角色解析结果（编码随院区不同）
     * @param loadBatch        本批标识
     */
    public FactBloodgasMapper(Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId,
                              Map<String, Long> itemIdsByCode,
                              BloodgasItemResolver.Resolution resolution, String loadBatch) {
        Objects.requireNonNull(staysByPatientId, "staysByPatientId");
        Objects.requireNonNull(itemIdsByCode, "itemIdsByCode");
        Objects.requireNonNull(resolution, "resolution");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        Map<Long, List<FactScoreMapper.StayWindow>> copy = new LinkedHashMap<>();
        staysByPatientId.forEach((k, v) -> copy.put(k, List.copyOf(v)));
        this.staysByPatientId = Map.copyOf(copy);
        this.itemIdsByCode = Map.copyOf(itemIdsByCode);
        this.roleByCode = resolution.roleByCode();
        this.loadBatch = loadBatch;
    }

    /**
     * 映射一条血气明细。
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

        String code = trim(row.itemCode());
        if (code == null || code.isEmpty()) {
            return quarantined("item_code 为空，无法判定血气指标");
        }
        BloodgasItemResolver.Role role = roleByCode.get(code);
        if (role == null) {
            // 不是脏数据，是我们主动不收：面板其余项无派生层消费方
            return filtered("非 SOFA/Lac 所需的血气指标: " + code);
        }
        Long itemId = itemIdsByCode.get(code);
        if (itemId == null) {
            return quarantined("item_code " + code + "（角色 " + role
                    + "）是本次取数项，但 dim_item(abs) 里没有它；"
                    + "请先跑 etl_dim_abs_items，否则分值会挂到空维度上");
        }

        // 时点：缺失即隔离，不用报告时间顶替（理由见类注释）
        if (row.sampleTime() == null) {
            return quarantined("采样时间为空，且不能用报告时间替（实测最长滞后 13.7 小时，"
                    + "会让 PaO2 与 FiO2 配对错位）");
        }

        // 跨患者共用单号：必须隔离，不能挑一个
        // 实测 114 个重复 record_no 中 114 个（100%）患者不一致，影响 480 条面板明细。
        // STG 只能给出 MAX(patient_id)，若照它归属就是「把 A 的化验挂到 B 名下」，
        // 且行数完全对得上、不报任何错。这类错误只能靠隔离暴露。
        if (row.absPatientCount() != null && row.absPatientCount() > 1) {
            return quarantined("血气单 " + row.srcAbsRecordId() + " 同号对应 "
                    + row.absPatientCount() + " 个不同患者，明细归属歧义未裁决（源数据缺陷）");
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

        List<FactScoreMapper.StayWindow> stays = staysByPatientId.get(patientKey);
        if (stays == null || stays.isEmpty()) {
            return filtered("患者 " + patientKey + " 无 ICU 停留记录，不属于 ICU 白名单");
        }

        // 归属：与评分同一套口径，一个患者可能多次入 ICU
        List<FactScoreMapper.StayWindow> hits = new ArrayList<>();
        for (FactScoreMapper.StayWindow s : stays) {
            if (s.contains(row.sampleTime())) {
                hits.add(s);
            }
        }
        if (hits.isEmpty()) {
            return filtered("采样时点 " + row.sampleTime() + " 不在患者 " + patientKey
                    + " 的任何停留窗口内（共 " + stays.size() + " 个停留）");
        }
        if (hits.size() > 1) {
            return quarantined("采样时点 " + row.sampleTime() + " 同时落在 " + hits.size()
                    + " 个停留窗口内，归属歧义未裁决（停留 "
                    + hits.stream().map(FactScoreMapper.StayWindow::stayId).toList() + "）");
        }
        FactScoreMapper.StayWindow stay = hits.get(0);

        BigDecimal value = parseNumber(row.itemValue());
        String unit = trim(row.itemUnit());
        if (unit != null && unit.length() > MAX_ITEM_UNIT_LENGTH) {
            return quarantined("item_unit 超过 32 字符，禁止静默截断: " + unit);
        }
        String raw = row.itemValue();
        if (raw != null && raw.length() > MAX_RAW_VALUE_LENGTH) {
            return quarantined("item_value 超过 500 字符，禁止静默截断");
        }

        // 生理范围：打标不拦截（方案 §4.3 的两级拦截口径）。
        // 在越界判定之前用原值算——PaO2=123456789 同时「整数位装不下」与
        // 「远超生理范围」，两条说明都成立；若等数值列被置空后再算，
        // 这条记录就只剩「装不下」，读 DQ 报告的人看不出它还是个荒谬值。
        String implausible = implausibleReason(role, value);

        // 越界值在入仓前挡掉：报错点在 executeBatch()，一次 Error 1264 会让整批回滚。
        // 口径与检验/观察项一致——数值列置空、原文留在 item_json_value、行照常入仓。
        String valueNote = null;
        DecimalFit.Verdict fit = DecimalFit.check(value, VALUE_PRECISION, VALUE_SCALE);
        if (fit != DecimalFit.Verdict.OK) {
            valueNote = DecimalFit.describe("item_value", value, VALUE_PRECISION, VALUE_SCALE, fit,
                    DecimalFit.KEEP_RAW);
            value = null;
        }

        FactRow factRow = new FactRow(stay.stayId(), stay.patientId(), stay.encounterId(),
                itemId, row.sampleTime(), loadedAt, value, raw, unit,
                SOURCE_TYPE, "0", row.srcRecordId(), loadBatch);

        // 结构合法但临床不合理时也是入仓并标注，交给 DQ，不丢数据
        String note = joinNotes(valueNote, implausible);
        return accepted(factRow, note);
    }

    /** 两条 DQ 说明同时成立时都要留下：先越界、后生理，用分号接起来。 */
    private static String joinNotes(String first, String second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return first + "；" + second;
    }

    /**
     * 临床合理性检查（打标，不拦截）。
     *
     * <p><b>为什么不拦截：</b>方案 §4.3 把拦截分两级——结构级（主键重复、
     * 孤儿 stay_id、时间倒挂）入仓即拦截，临床合理性（生理值越界、单位异常）
     * 打标交 DQ。PaO2 报 500 mmHg 可能是吸纯氧下的真实值，也可能是录入错误，
     * ETL 没有能力区分，丢掉反而是丢真数据。
     */
    private static String implausibleReason(BloodgasItemResolver.Role role, BigDecimal value) {
        if (value == null || role == null) {
            return null;
        }
        double v = value.doubleValue();
        return switch (role) {
            case PAO2 -> (v < 20 || v > 700)
                    ? "PaO2=" + value + " mmHg 超出可记录范围 [20, 700]，疑似单位或录入错误"
                    : null;
            // 上限 100 是纯氧；下限 21 是室内空气。低于 21 基本是填了小数形态（0.4）
            case FIO2 -> (v < 21 || v > 100)
                    ? "FiO2=" + value + " 超出 [21, 100]，疑似填成了小数形态（如 0.4 而非 40）"
                    : null;
            case LACTATE -> (v < 0 || v > 30)
                    ? "乳酸=" + value + " mmol/L 超出 [0, 30]，疑似单位错误或录入错误"
                    : null;
        };
    }

    private static BigDecimal parseNumber(String raw) {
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

    /**
     * STG 中与血气映射有关的列。
     *
     * @param absPatientCount 上级单同号不同患者数；{@code >1} 表示跨患者共用单号
     * @param srcAbsRecordId  源血气单号，仅用于隔离原因可溯源
     */
    public record StgRow(String srcRecordId, String patientId, Integer absPatientCount,
                         String srcAbsRecordId, String itemCode,
                         String itemValue, String itemUnit, Instant sampleTime) {
    }

    /** 与 {@code fact_bloodgas} 列顺序一一对应。 */
    public record FactRow(long stayId, long patientId, long encounterId, long itemId,
                          Instant itemTime, Instant storeTime, BigDecimal itemValue,
                          String itemJsonValue, String itemUnit, String sourceType,
                          String delFlag, String srcRecordId, String loadBatch) {
    }

    public enum Status {
        ACCEPTED,
        FILTERED,
        QUARANTINED
    }

    /**
     * accepted 时 row 非空；其余状态必须给出可审计原因。
     *
     * <p><b>accepted 允许带 reason</b>——那是临床合理性标记，不是排除原因。
     * 与 {@link FactLabMapper.Outcome} 不同（那里 accepted 必须无原因），
     * 因为血气要区分「正常入仓」与「入仓但需 DQ 关注」。
     */
    public record Outcome(Status status, FactRow row, String reason) {
        public Outcome {
            Objects.requireNonNull(status, "status");
            if (status == Status.ACCEPTED) {
                Objects.requireNonNull(row, "accepted 结果必须包含 fact_bloodgas 行");
            } else if (row != null || reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("过滤/隔离结果必须只有明确原因");
            }
        }
    }

    private static Outcome accepted(FactRow row, String note) {
        return new Outcome(Status.ACCEPTED, row, note);
    }

    private static Outcome filtered(String reason) {
        return new Outcome(Status.FILTERED, null, reason);
    }

    private static Outcome quarantined(String reason) {
        return new Outcome(Status.QUARANTINED, null, reason);
    }
}

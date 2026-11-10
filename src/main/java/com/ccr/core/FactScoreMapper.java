package com.ccr.core;

import com.ccr.derived.GcsCode;
import com.ccr.derived.ScoreParseStatus;
import com.ccr.derived.ScoreValueParser;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将源文书评分映射为 {@code fact_score} 行（任务 T3.1）。
 *
 * <p><b>与 {@link FactLabMapper} 最关键的一处不同：住院归属靠时间窗，不靠流水号。</b>
 * 检验明细自带 {@code in_hospital_serial_no}，可以直接查住院白名单；
 * 而 {@code patient_doc_record} 表**没有任何住院字段**（19 个列里既无 stay_id
 * 也无 encounter_id / visit_id），只有 {@code patient_id}。
 *
 * <p>实测确认了两件事：
 * <ol>
 *   <li>{@code patient_doc_record.patient_id} 与 {@code patient_info.id} 是**同一取值域**，
 *       都是 19 位雪花 ID（抽样 300 个评分患者，296 个能匹配停留，98.7%）</li>
 *   <li>{@code patient_info.patient_api_id} 是 32 位 UUID，与前者完全不同域，
 *       拿它 JOIN 会得到 0 行（实测）</li>
 * </ol>
 * 因此关联必须走 {@code patient_id = patient_info.id}，再按时间窗判定落在哪个停留。
 *
 * <p><b>不做时间窗夹紧。</b>落在停留时段外的评分标记为隔离而不是挪到最近停留——
 * 挪动等于伪造临床时点，且会掩盖"文书时点错位"这个真实数据问题。
 */
public final class FactScoreMapper {

    public static final String SOURCE_TYPE = "doc";

    private static final int MAX_SRC_RECORD_ID_LENGTH = 32;
    private static final int MAX_SCORE_CODE_LENGTH = 32;
    private static final int MAX_SCORE_TEXT_LENGTH = 150;
    private static final int MAX_SCORE_JSON_LENGTH = 760;

    private final Map<Long, List<StayWindow>> staysByPatientId;
    private final String loadBatch;

    /**
     * @param staysByPatientId 源 {@code patient_info.id} → 该患者**全部** ICU 停留时段。
     *                         <b>一个患者可能有多次入 ICU</b>（实测 3,328 人只有 1 次，
     *                         2 人有 4 次以上）。用单个窗口会让多次入科的患者
     *                         全部归到其中一次，把另一段住院的评分记错停留。
     * @param loadBatch        本批标识
     */
    public FactScoreMapper(Map<Long, List<StayWindow>> staysByPatientId, String loadBatch) {
        Objects.requireNonNull(staysByPatientId, "staysByPatientId");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        Map<Long, List<StayWindow>> copy = new LinkedHashMap<>();
        staysByPatientId.forEach((k, v) ->
                copy.put(k, v == null ? List.of() : List.copyOf(v)));
        this.staysByPatientId = Map.copyOf(copy);
        this.loadBatch = loadBatch;
    }

    /**
     * 一个停留的时间窗与代理键。
     *
     * @param stayId       {@code dim_stay.stay_id}
     * @param patientId    {@code dim_patient.patient_id}
     * @param encounterId  {@code dim_encounter.encounter_id}
     * @param inDepartTime 入科时间
     * @param outDepartTime 出科时间；{@code null} 表示尚未出科，视为窗口右端开放
     */
    public record StayWindow(long stayId, long patientId, long encounterId,
                             Instant inDepartTime, Instant outDepartTime) {
        public StayWindow {
            Objects.requireNonNull(inDepartTime, "入科时间不能为 null，否则无法判定归属");
        }

        /** 该时点是否落在窗口内 */
        public boolean contains(Instant at) {
            if (at.isBefore(inDepartTime)) {
                return false;
            }
            return outDepartTime == null || !at.isAfter(outDepartTime);
        }
    }

    /**
     * 源侧一行评分。
     *
     * @param patientId    源 {@code patient_doc_record.patient_id} 原值。
     *                     <b>实测两种形态混存</b>：约一半是 19 位雪花 ID、一半是
     *                     32 位 UUID。雪花形态才能关联停留（{@code patient_info.id}
     *                     同样混存两种），UUID 形态是结构性不可匹配。
     *                     调用方应原样传入字符串，由本类判定形态。
     * @param docCode      源 {@code doc_code}
     * @param recordTime   源 {@code patient_doc_record.record_time}
     * @param scoreValue   源 {@code patient_doc_record_score.score_value}
     * @param scoreJson    源 {@code patient_doc_record_score.score_json_value}
     * @param srcRecordId  源明细主键（{@code patient_doc_record_score.id}）
     */
    public record SourceRow(String patientId, String docCode, Instant recordTime,
                            String scoreValue, String scoreJson, String srcRecordId) {
    }

    /**
     * 一条 {@code fact_score} 行。
     */
    public record FactRow(long stayId, long patientId, long encounterId, Instant scoreTime,
                          String scoreCode, BigDecimal scoreValue, String scoreText,
                          String scoreJson, ScoreParseStatus parseStatus,
                          String sourceType, String delFlag, String srcRecordId, String loadBatch) {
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

        ScoreValueKind kind = ScoreValueKind.of(row.docCode());
        if (kind == null) {
            return filtered("非评分白名单 doc_code: " + row.docCode());
        }
        if (row.docCode().length() > MAX_SCORE_CODE_LENGTH) {
            return filtered("doc_code 超过 32 字符，不按评分入仓");
        }
        if (row.patientId() == null || row.patientId().isBlank()) {
            return quarantined("patient_id 为空，无法关联住院");
        }

        // 实测 patient_id 两种形态混存：19 位雪花（可关联）与 32 位 UUID（不可关联）。
        // 二者隔离原因不同，必须分开报——都写成"patient_id 为空"会让
        // 「填了但填错形态」看起来像「根本没填」，排查方向完全不同。
        if (!isSnowflakeId(row.patientId())) {
            return quarantined("patient_id 为 UUID 形态，与 patient_info.id 的雪花形态不同域，"
                    + "无法关联住院： " + row.patientId());
        }
        long patientId = Long.parseLong(row.patientId().trim());

        if (row.recordTime() == null) {
            // 时点只能来自上级 record_time，明细表 13 列无时间列。
            // 伪造一个 now() 会让所有 DQ 时序规则失真。
            return quarantined("record_time 为空，不能伪造临床时点");
        }
        String json = row.scoreJson();
        if (json != null && json.length() > MAX_SCORE_JSON_LENGTH) {
            return quarantined("score_json 超过 760 字符，禁止静默截断");
        }

        List<StayWindow> stays = staysByPatientId.get(patientId);
        if (stays == null || stays.isEmpty()) {
            return filtered("患者 " + patientId + " 无 ICU 停留记录，不属于 ICU 白名单");
        }

        List<StayWindow> hits = new ArrayList<>();
        for (StayWindow s : stays) {
            if (s.contains(row.recordTime())) {
                hits.add(s);
            }
        }

        if (hits.isEmpty()) {
            // 落在所有停留之外：不入仓，也不挪到最近停留
            return filtered("评分时点 " + row.recordTime() + " 不在患者 " + patientId
                    + " 的任何停留窗口内（共 " + stays.size() + " 个停留）");
        }
        if (hits.size() > 1) {
            // 窗口重叠无法判定归属。猜测会造成「行数对得上、归属错」这类
            // 最难发现的错误，故隔离而不是选最早/最晚那个。
            return quarantined("评分时点 " + row.recordTime() + " 同时落在 " + hits.size()
                    + " 个停留窗口内，归属歧义未裁决（停留 "
                    + hits.stream().map(StayWindow::stayId).toList() + "）");
        }
        StayWindow stay = hits.get(0);

        Parsed parsed = parse(row.scoreValue(), kind);
        String text = parsed.text();
        if (text != null && text.length() > MAX_SCORE_TEXT_LENGTH) {
            return quarantined("score_text 超过 150 字符，禁止静默截断");
        }

        FactRow fact = new FactRow(stay.stayId(), stay.patientId(), stay.encounterId(),
                row.recordTime(), row.docCode(), parsed.value(), text, json,
                parsed.status(), SOURCE_TYPE, "0", row.srcRecordId(), loadBatch);
        return new Outcome(Status.ACCEPTED, fact, null);
    }

    /**
     * 解析结果：三列传给 DDL 的三列。
     */
    record Parsed(BigDecimal value, String text, ScoreParseStatus status) {
    }

    /** {@code fact_score.score_value} 的列定义（与 005_p2_facts.sql 对应） */
    private static final int VALUE_PRECISION = 12;
    private static final int VALUE_SCALE = 4;

    /**
     * 按形态解析源值。
     *
     * <p><b>三列的语义分工：</b>{@code value} 供计算、{@code text} 供展示与复核、
     * {@code status} 供 DQ 分类。三者都不是"另一个的兜底"，缺一个都会失掉一类信息。
     */
    Parsed parse(String raw, ScoreValueKind kind) {
        if (raw == null || raw.isBlank()) {
            return new Parsed(null, raw, ScoreParseStatus.EMPTY);
        }
        String s = raw.trim();

        return switch (kind) {
            case CODED -> parseCoded(s);
            case NUMERIC -> parseNumeric(s, false);
            case NUMERIC_SIGNED -> parseNumeric(s, true);
            case TEXT -> new Parsed(null, s, ScoreParseStatus.TEXT);
        };
    }

    private Parsed parseCoded(String s) {
        GcsCode code = ScoreValueParser.parseGcs(s);
        if (code != null) {
            Integer total = code.total();
            if (total == null) {
                // 缺项：能解析但凑不出完整三元组
                return new Parsed(null, s, ScoreParseStatus.CODED_PARTIAL);
            }
            if (!ScoreValueParser.isGcsTotalInRange(total)) {
                // 实测 3 条 16（4+6+6，语言项被录成 6）。存真值不夹紧，交 DQ 打标
                return new Parsed(BigDecimal.valueOf(total), s, ScoreParseStatus.OUT_OF_RANGE);
            }
            return new Parsed(BigDecimal.valueOf(total), s, ScoreParseStatus.CODED);
        }

        Integer plain = ScoreValueParser.parsePlainInt(s);
        if (plain != null) {
            return ScoreValueParser.isGcsTotalInRange(plain)
                    ? new Parsed(BigDecimal.valueOf(plain), s, ScoreParseStatus.NUMERIC)
                    : new Parsed(BigDecimal.valueOf(plain), s, ScoreParseStatus.OUT_OF_RANGE);
        }

        // 形似编码串但解析不了（EundefinedMundefined），或纯中文「镇静」
        boolean looksCoded = s.chars().anyMatch(ch -> ch == 'E' || ch == 'V' || ch == 'M');
        return new Parsed(null, s,
                looksCoded ? ScoreParseStatus.MALFORMED : ScoreParseStatus.TEXT);
    }

    private Parsed parseNumeric(String s, boolean signed) {
        try {
            BigDecimal v = new BigDecimal(s);
            if (!signed && v.signum() < 0) {
                // 无符号评分出现负值属源数据缺陷，保留真值交 DQ
                return new Parsed(v, s, ScoreParseStatus.OUT_OF_RANGE);
            }
            // 越界值不能「保留真值」——DECIMAL(12,4) 装不下它，硬写会让
            // executeBatch() 报 Error 1264 并整批回滚。原文仍留在 score_text 里，
            // 状态仍是 OUT_OF_RANGE，只是数值列为空：这条记录照样可追、可 DQ，
            // 但不会被误当成一个可计算的分数。
            if (DecimalFit.check(v, VALUE_PRECISION, VALUE_SCALE) != DecimalFit.Verdict.OK) {
                return new Parsed(null, s, ScoreParseStatus.OUT_OF_RANGE);
            }
            return new Parsed(v, s, ScoreParseStatus.NUMERIC);
        } catch (NumberFormatException e) {
            boolean looksCoded = s.chars().anyMatch(ch -> ch == 'E' || ch == 'V' || ch == 'M');
            return new Parsed(null, s,
                    looksCoded ? ScoreParseStatus.MALFORMED : ScoreParseStatus.TEXT);
        }
    }

    /**
     * 把源停留键（{@code dim_stay.src_stay_id}，即源 {@code patient_info.id}）
     * 转成与评分 {@code src_patient_id} 可比的 snowflake 键。
     *
     * <p>两侧都是「19 位雪花 / 32 位 UUID」混存，只有雪花形态能互相比对。
     * UUID 形态返回 {@code null} 表示该停留无法参与关联——
     * 调用方应跳过而不是猜测映射关系。
     */
    static Long parseStayKey(String raw) {
        return isSnowflakeId(raw) ? Long.valueOf(raw.trim()) : null;
    }

    /**
     * 是否为 19 位雪花 ID 形态（纯数字、能转 long）。
     *
     * <p>实测源库两种形态混存：19 位纯数字与 32 位 UUID。
     * 只认 19 位纯数字，UUID 形态一律视为不可关联。
     */
    static boolean isSnowflakeId(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 19) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    private Outcome filtered(String reason) {
        return new Outcome(Status.FILTERED, null, reason);
    }

    private Outcome quarantined(String reason) {
        return new Outcome(Status.QUARANTINED, null, reason);
    }
}

package com.ccr.core;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * STG 诊断行 → {@code fact_diagnosis} 的映射。
 *
 * <p><b>行粒度是「一次住院」，不是「一次 ICU 停留」。</b>
 * 源表 {@code patient_info_diagnosis} 用 {@code patient_info.id}（= 一次 ICU 停留）
 * 做关联，看起来像停留级，实测却是住院级概念被塞进了停留字段：
 * 全表 69,974 条里只有 16,880 条（24.5%）落在该停留的时间窗内，
 * 剩下 75.5% 是出院诊断、他科会诊、入院前门诊诊断、损伤与死亡原因——
 * 它们都属于这次住院，只是不落在 ICU 那段日子里。
 * 因此本类<b>不做任何时间窗判定</b>：由建档停留拿到 {@code encounter_id}，
 * 整次住院的诊断都挂在这个 encounter 上。
 *
 * <p><b>为什么按 {@code src_patient_id} → {@code dim_stay.src_stay_id} 关联，
 * 而不是 {@code in_hospital_no}：</b>
 * A 院的 {@code in_hospital_no} 是<b>病案号，跨住院不变</b>，同一患者多次入院共用一个号。
 * 按它关联会把不同住院的诊断串到一起——那种错误在结果里看不出来（诊断都真实存在），
 * 只是被挂到了错误的住院上，于是同一份病历出现两次入院各一份同样的出院诊断。
 *
 * <p><b>为什么不按停留时间窗过滤：</b>实测按窗过滤后只剩 619 个停留（9.3%），
 * 那不是「更严谨的子集」，那是把 91% 的真实诊断当噪声扔掉。
 *
 * <p><b>两个主要诊断标志，不是冗余：</b>
 * <ul>
 *   <li>{@code is_primary} 原样照搬源 {@code diag_type_name='主要诊断'}，
 *       一次住院可能有多条（修正诊断、补充诊断各一条）；</li>
 *   <li>{@code is_primary_final} 是装载器在<b>每次住院内</b>挑出的唯一一条，
 *       挑选顺序 {@code (diag_time DESC, src_sort_no ASC, src_record_id DESC)}，
 *       由 {@link FactDiagnosisLoader#pickFinalPrimary} 预先算好传进来。
 *       落成列而不是查询时现算，是因为 DM8 不支持 {@code LIMIT}，
 *       而 MySQL 相关子查询里的 {@code LIMIT} 极易写成扇出。</li>
 * </ul>
 *
 * <p><b>为什么不按 {@code diag_level} 判主要诊断：</b>
 * 源注释写「01主要/02次要」，实测 69,974 行<b>无一非空</b>，按它判会得到 0 条主要诊断。
 * {@code diag_level} 仍然搬进事实表，是为了让「源确实为空」这件事可验证——
 * 若在这里就丢掉，将来会有人以为是本平台没映射。
 */
public final class FactDiagnosisMapper {

    /** 源 {@code diag_type_name} 里表示「主要诊断」的唯一取值（实测 4,613 条） */
    public static final String TYPE_NAME_PRIMARY = "主要诊断";

    /** 布尔标志列的取值域，与 026 的 CHECK 约束逐字对齐 */
    public static final String FLAG_YES = "1";
    public static final String FLAG_NO = "0";

    /**
     * {@code del_flag} 的取值。
     *
     * <p>本表写恒为 {@code '0'}：{@code del_flag} 是<b>本平台的</b>逻辑删除标记，
     * 不是源侧 {@code src_del_flag}。把源侧的删除状态抄进这一列，
     * 会让「院方删了这条诊断」和「平台标记这行失效」变成同一个值，
     * 而两者的处置方式完全不同（前者该保留历史，后者该隐藏）。
     */
    public static final String DEL_FLAG_ACTIVE = "0";

    /** 与 026 的列宽逐字对齐；超长一律隔离，禁止静默截断 */
    private static final int MAX_SRC_RECORD_ID_LENGTH = 96;
    private static final int MAX_DIAG_CODE_LENGTH = 60;
    private static final int MAX_DIAG_NAME_LENGTH = 150;
    private static final int MAX_DIAG_TYPE_LENGTH = 150;
    private static final int MAX_DIAG_KIND_NAME_LENGTH = 30;
    private static final int MAX_DIAG_LEVEL_LENGTH = 30;
    private static final int MAX_SRC_STATUS_LENGTH = 16;

    private final Map<Long, StayRef> staysBySrcStayId;
    private final Map<Long, String> finalPrimaryByEncounter;
    private final String loadBatch;

    /**
     * @param staysBySrcStayId        {@code dim_stay.src_stay_id} → 该停留的代理键与住院归属。
     *                                <b>包含逻辑删除的停留</b>：一条被标删的停留仍然是
     *                                真实发生过的住院，把它排除只会让本来能归属的诊断
     *                                变成隔离。
     * @param finalPrimaryByEncounter encounter_id → 该次住院挑出的那一条主要诊断的
     *                                {@code src_record_id}。缺失表示该次住院本批无主要诊断，
     *                                此时全部行的 {@code is_primary_final} 都是 {@code '0'}。
     * @param loadBatch               本批标识
     */
    public FactDiagnosisMapper(Map<Long, StayRef> staysBySrcStayId,
                               Map<Long, String> finalPrimaryByEncounter,
                               String loadBatch) {
        Objects.requireNonNull(staysBySrcStayId, "staysBySrcStayId");
        Objects.requireNonNull(finalPrimaryByEncounter, "finalPrimaryByEncounter");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        this.staysBySrcStayId = Map.copyOf(new LinkedHashMap<>(staysBySrcStayId));
        this.finalPrimaryByEncounter =
                Map.copyOf(new LinkedHashMap<>(finalPrimaryByEncounter));
        this.loadBatch = loadBatch;
    }

    /**
     * 建档停留解析结果。
     *
     * <p>只带三个代理键，<b>不带时间窗</b>：诊断不做时间判定（见类注释），
     * 带上入出科时间只会诱使后来的人顺手加一个「在窗内才收」的判断，
     * 而那正是把 91% 诊断当噪声的那个错误。
     *
     * @param stayId      {@code dim_stay.id}，仅作溯源，可空
     * @param patientId   {@code dim_patient.id}
     * @param encounterId {@code dim_encounter.id}，本表真正的归属单位
     */
    public record StayRef(long stayId, long patientId, long encounterId) {
    }

    /**
     * STG 诊断的一行。
     *
     * @param srcRecordId  源 {@code patient_info_diagnosis.id}
     * @param srcPatientId 源 {@code patient_info_id}（= {@code patient_info.id}
     *                     = 一次 ICU 停留）；可空、可能是 UUID 形态
     * @param diagCode     诊断编码（院内码或 ICD-10，实测长度 ≤ 12）
     * @param diagName     诊断名称
     * @param diagTypeName 诊断类别名称，<b>主要诊断的唯一判据</b>
     * @param diagTypeCode 诊断类别代码（与名称同一取值域的中文串，实测）
     * @param diagKindName 诊断方式名称（西医 / 中医）
     * @param diagLevel    源 {@code diag_level}，实测 100% 为 NULL，仅作可验证性保留
     * @param diagTime     诊断时间；可空，空值在 {@code is_primary_final} 的排序里视为最旧
     * @param srcStatus    源 {@code status}（1 正常 / 0 不启用），原样保留
     */
    public record SourceRow(String srcRecordId, String srcPatientId, String diagCode,
                            String diagName, String diagTypeName, String diagTypeCode,
                            String diagKindName, String diagLevel, Instant diagTime,
                            String srcStatus) {
    }

    /**
     * 一条 {@code fact_diagnosis} 行。字段顺序与 026 的列顺序一一对应，
     * 让「绑定时错一位」这类错误在读代码时就看得出来。
     */
    public record FactRow(long encounterId, long patientId, Long stayId, String diagCode,
                          String diagName, String diagTypeName, String diagTypeCode,
                          String diagKindName, String diagLevel, Instant diagTime,
                          String isPrimary, String isPrimaryFinal, String srcStatus,
                          String delFlag, String srcRecordId, String loadBatch,
                          Instant createTime) {
    }

    /** 映射结论状态 */
    public enum Status {
        ACCEPTED,
        FILTERED,
        QUARANTINED
    }

    /** 映射结论。{@code fact} 仅在 {@link Status#ACCEPTED} 时非空。 */
    public record Outcome(Status status, FactRow fact, String reason) {
    }

    /**
     * 映射一行。
     *
     * <p><b>本表没有 FILTERED：</b>诊断不做时间窗裁剪、不做白名单收窄，
     * 每一行要么能定位住院而入库，要么因源数据缺陷而隔离。
     * 若将来出现「必须主动不收」的情形，务必同时修改
     * {@code FactDiagnosisLoader} 的对账注释，说明为什么那是「主动不收」
     * 而不是「源数据缺陷」——两者混在一起时，院方要修的源问题会永远看不见。
     *
     * @param row      STG 原始行，允许包含脏数据
     * @param loadedAt 本次入库时间，写入 {@code create_time}
     */
    public Outcome map(SourceRow row, Instant loadedAt) {
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(loadedAt, "loadedAt");

        String srcRecordId = trim(row.srcRecordId());
        if (srcRecordId == null || srcRecordId.isEmpty()) {
            return quarantined("src_record_id 为空，无法形成事实表主键");
        }
        if (srcRecordId.length() > MAX_SRC_RECORD_ID_LENGTH) {
            return quarantined("src_record_id 超过 " + MAX_SRC_RECORD_ID_LENGTH
                    + " 字符（实际 " + srcRecordId.length() + "），禁止静默截断");
        }

        // ---------- 建档停留 → 住院。这是本表唯一的归属路径 ----------
        String patientRaw = trim(row.srcPatientId());
        if (patientRaw == null || patientRaw.isEmpty()) {
            return quarantined("src_patient_id 为空，源系统未写入建档停留，无法定位住院");
        }
        Long stayKey = FactScoreMapper.parseStayKey(patientRaw);
        if (stayKey == null) {
            // 与 fact_score 同一实测口径：源库 patient_id 两种形态混存，
            // 19 位雪花可关联 patient_info.id，32 位 UUID 是结构性不可匹配
            return quarantined("src_patient_id 为 UUID 形态（" + patientRaw
                    + "），与 patient_info.id 的雪花形态不同域，无法定位建档停留");
        }
        StayRef stay = staysBySrcStayId.get(stayKey);
        if (stay == null) {
            // 【不静默丢弃，也不塞进「过滤」】
            //
            // 026 的 stay_id 列注释曾设想「停留查不到仍保留行，stay_id 留空，
            // 靠 in_hospital_no 人工追溯」。这条路在 026 的约束下走不通：
            // encounter_id 是 NOT NULL，而没有 dim_stay 就拿不到 encounter_id，
            // 硬造一个占位值会让诊断挂到不存在的住院上——比缺失更难发现。
            // 故计为隔离（源数据缺陷，需人工核对停留入维）。
            return quarantined("src_patient_id=" + stayKey
                    + "：建档停留不存在于 dim_stay，无法定位住院");
        }

        // ---------- 列宽校验：超长隔离，不靠数据库截断 ----------
        String diagCode = trim(row.diagCode());
        if (diagCode != null && diagCode.length() > MAX_DIAG_CODE_LENGTH) {
            return quarantined("diag_code 超过 " + MAX_DIAG_CODE_LENGTH
                    + " 字符，禁止静默截断: " + diagCode);
        }
        String diagName = trim(row.diagName());
        if (diagName != null && diagName.length() > MAX_DIAG_NAME_LENGTH) {
            return quarantined("diag_name 超过 " + MAX_DIAG_NAME_LENGTH
                    + " 字符，禁止静默截断: " + diagName);
        }
        String diagTypeName = trim(row.diagTypeName());
        if (diagTypeName != null && diagTypeName.length() > MAX_DIAG_TYPE_LENGTH) {
            return quarantined("diag_type_name 超过 " + MAX_DIAG_TYPE_LENGTH
                    + " 字符，禁止静默截断: " + diagTypeName);
        }
        String diagTypeCode = trim(row.diagTypeCode());
        if (diagTypeCode != null && diagTypeCode.length() > MAX_DIAG_TYPE_LENGTH) {
            return quarantined("diag_type_code 超过 " + MAX_DIAG_TYPE_LENGTH
                    + " 字符，禁止静默截断: " + diagTypeCode);
        }
        String diagKindName = trim(row.diagKindName());
        if (diagKindName != null && diagKindName.length() > MAX_DIAG_KIND_NAME_LENGTH) {
            return quarantined("diag_kind_name 超过 " + MAX_DIAG_KIND_NAME_LENGTH
                    + " 字符，禁止静默截断: " + diagKindName);
        }
        String diagLevel = trim(row.diagLevel());
        if (diagLevel != null && diagLevel.length() > MAX_DIAG_LEVEL_LENGTH) {
            return quarantined("diag_level 超过 " + MAX_DIAG_LEVEL_LENGTH
                    + " 字符，禁止静默截断: " + diagLevel);
        }
        String srcStatus = trim(row.srcStatus());
        if (srcStatus != null && srcStatus.length() > MAX_SRC_STATUS_LENGTH) {
            return quarantined("src_status 超过 " + MAX_SRC_STATUS_LENGTH
                    + " 字符，禁止静默截断: " + srcStatus);
        }

        // ---------- 主要诊断标志 ----------
        // 判据只有 diag_type_name='主要诊断'。null 走 false 分支，
        // 不抛异常也不借用 diag_level（实测全 NULL，按它判会得到 0 条）
        boolean primary = TYPE_NAME_PRIMARY.equals(diagTypeName);
        String isPrimary = primary ? FLAG_YES : FLAG_NO;

        // is_primary_final 由装载器预先算好（每次住院唯一 winner）。
        // winner 一定落在主要诊断集合里，故这里不需要再与 isPrimary 取交集；
        // 但若 winner 记录缺失（本批该住院无主要诊断），全部为 '0'。
        String winner = finalPrimaryByEncounter.get(stay.encounterId());
        String isPrimaryFinal = srcRecordId.equals(winner) ? FLAG_YES : FLAG_NO;

        FactRow factRow = new FactRow(stay.encounterId(), stay.patientId(), stay.stayId(),
                diagCode, diagName, diagTypeName, diagTypeCode, diagKindName, diagLevel,
                row.diagTime(), isPrimary, isPrimaryFinal, srcStatus, DEL_FLAG_ACTIVE,
                srcRecordId, loadBatch, loadedAt);
        return accepted(factRow);
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private Outcome accepted(FactRow row) {
        return new Outcome(Status.ACCEPTED, row, null);
    }

    private Outcome quarantined(String reason) {
        return new Outcome(Status.QUARANTINED, null, reason);
    }
}

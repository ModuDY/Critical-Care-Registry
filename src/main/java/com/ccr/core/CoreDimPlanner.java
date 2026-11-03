package com.ccr.core;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 由 STG 的 {@code stg_patient_info} 构建 CORE 三层维表的规划器（任务 T2.3 / T2.4 落库前段）。
 *
 * <p><b>本类只做「从源行算出三层结果」，不碰数据库。</b>
 * 理由与 {@link Reconciliation} 相同：分层规则是这个项目里最容易出错、
 * 又最容易被"看起来合理"掩盖的部分，把它从 SQL 里剥出来，
 * 才能用单元测试守住边界，而不是等真库跑完再猜哪里不对。
 * 实际写入由后续的 loader 按本类的产物执行。
 *
 * <p><b>为什么患者层要按 his_no 而住院层按 serial_no：</b>
 * 两院实测这两列的粒度不同（详见 {@link SrcStay} 类注释）。
 * 一个患者（his_no）有多条停留、对应多个住院（serial_no），
 * 这是正常现象，不是数据错误。
 *
 * <p><b>为什么不在这里做去重合并：</b>同一患者的两条停留，
 * 姓名/性别/生日可能因录入差异而不一致。本类<b>不做</b>"取哪一条"的决策，
 * 而是把冲突如实记进 {@link PatientRow#conflicts()}——
 * 由人对账，而不是让程序悄悄挑一个看起来最完整的。
 */
public final class CoreDimPlanner {

    private CoreDimPlanner() {
    }

    /**
     * 一次规划的全部产物。
     *
     * @param patients   患者层（按 his_no 唯一）
     * @param encounters 住院层（按 (patientKey, serialNo) 唯一）
     * @param stays      停留层（每条源停留一行，仅 MATCHED）
     * @param excluded   被排除的源停留，含原因，计入对账的「明确隔离数」
     */
    public record Plan(List<PatientRow> patients,
                       List<EncounterRow> encounters,
                       List<StayRow> stays,
                       List<Excluded> excluded) {

        public Plan {
            patients = List.copyOf(patients);
            encounters = List.copyOf(encounters);
            stays = List.copyOf(stays);
            excluded = List.copyOf(excluded);
        }

        /** 源行数，用于对账：源 = 停留 + 排除 */
        public int sourceRows() {
            return stays.size() + excluded.size();
        }
    }

    /**
     * 患者层的一行。
     *
     * @param patientKey 患者注册号（源 in_hospital_his_no），决定 patient_hash
     * @param gender     性别原文（源只有「男」「女」），冲突时为 null
     * @param birthYear  出生年，取不到时为 null
     * @param deceased   是否死亡（任一停留 out_vest_type=3）
     * @param conflicts  同一患者下各停留的性别/生日不一致时的说明，供人工核查
     */
    public record PatientRow(String patientKey, String gender, Integer birthYear,
                             boolean deceased, List<String> conflicts) {

        public PatientRow {
            if (patientKey == null || patientKey.isBlank()) {
                throw new IllegalArgumentException("患者键不能为空");
            }
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        }
    }

    /**
     * 住院层的一行。
     *
     * @param patientKey 患者注册号
     * @param serialNo   住院流水号（源 in_hospital_serial_no），唯一键的一半
     * @param hospitalNo 病案号/停留号（源 in_hospital_no），仅追溯
     * @param admitTime  入院时间（源 in_hospital_time）
     * @param dischargeTime 出院时间（源 out_hospital_time），可空（A 院 64.6%、B 院 21.4% 非空）
     */
    public record EncounterRow(String patientKey, String serialNo, String hospitalNo,
                               Instant admitTime, Instant dischargeTime) {

        public EncounterRow {
            if (serialNo == null || serialNo.isBlank()) {
                throw new IllegalArgumentException("住院流水号不能为空，否则无法唯一确定一次住院");
            }
        }
    }

    /**
     * 停留层的一行（对应 {@link DimStayRow} 加上维表标识所需的键）。
     *
     * @param stay      已通过 crosswalk 的停留行（含 LOS、outcome、finalized）
     * @param patientKey 患者注册号
     * @param serialNo   住院流水号
     * @param wardCode   病区编码
     * @param wardName   病区名称
     */
    public record StayRow(DimStayRow stay, String patientKey, String serialNo,
                          String wardCode, String wardName, String srcStayId) {
    }

    /**
     * 被排除的源停留。
     *
     * @param srcStayId 源停留主键
     * @param reason    排除原因，直接落 {@code map_stay.match_detail}
     */
    public record Excluded(String srcStayId, MatchStatus status, String reason) {
    }

    /**
     * 一条源停留的输入（STG 行在本层的投影）。
     *
     * <p><b>字段刻意与 stg_patient_info 的列一一对应</b>，
     * 转换（字符串 → Instant / Integer）在读 STG 时完成，
     * 这样本类可以脱离 JDBC 单测。
     */
    public record StgRow(String srcRecordId, String hospitalNo, String serialNo, String hisNo,
                         String gender, String age, String ageUnit, Instant birthTime,
                         String wardCode, String wardName,
                         Instant inHospitalTime, Instant outHospitalTime,
                         Instant inDepartTime, Instant outDepartTime,
                         String outVestType) {

        public SrcStay toSrcStay() {
            return new SrcStay(srcRecordId, hisNo, serialNo);
        }
    }

    /**
     * 执行规划。
     *
     * @param rows 源停留（已从 STG 读出并按需转换类型）
     * @return 三层产物与被排除项
     */
    public static Plan plan(List<StgRow> rows) {
        CrosswalkResolver resolver = new CrosswalkResolver();
        List<SrcStay> srcStays = new ArrayList<>(rows.size());
        for (StgRow r : rows) {
            srcStays.add(r.toSrcStay());
        }
        List<StayMapping> mappings = resolver.resolve(srcStays);

        // 患者层：按 his_no 聚合。用 LinkedHashMap 保持源顺序，便于对账时定位
        Map<String, PatientAcc> byPatient = new LinkedHashMap<>();
        // 住院层：按 (patientKey, serialNo) 去重
        Map<String, EncounterAcc> byEncounter = new LinkedHashMap<>();

        List<StayRow> stays = new ArrayList<>();
        List<Excluded> excluded = new ArrayList<>();

        for (int i = 0; i < rows.size(); i++) {
            StgRow r = rows.get(i);
            StayMapping m = mappings.get(i);

            if (m.excludedFromFact()) {
                excluded.add(new Excluded(r.srcRecordId(), m.status(), m.detail()));
                continue;
            }

            // 入科时间是 dim_stay 的 NOT NULL 列，缺了只能隔离
            if (r.inDepartTime() == null) {
                excluded.add(new Excluded(r.srcRecordId(), MatchStatus.UNMATCHED,
                        "in_depart_time 为空：dim_stay 的入科时间为 NOT NULL，"
                                + "缺它无法确定停留起点"));
                continue;
            }

            // 用 DimStayRow.from 而不是直接 new：它在内部再校验一次
            // 「非 MATCHED 不得入库」「入科时间非空」，与本类的排除逻辑互为冗余。
            // 冗余是刻意的——这段代码的失效方式是「悄悄多写一行归属不明的停留」，
            // 多一道校验的代价远小于一次错分类。
            DimStayRow dim = DimStayRow.from(m, r.inDepartTime(), r.outDepartTime(),
                    r.outVestType());

            stays.add(new StayRow(dim, m.patientKey(), m.encounterKey(),
                    r.wardCode(), r.wardName(), r.srcRecordId()));

            byPatient.computeIfAbsent(m.patientKey(), k -> new PatientAcc(k))
                    .add(r, dim.outcome());

            byEncounter.computeIfAbsent(m.patientKey() + "\u0000" + m.encounterKey(),
                            k -> new EncounterAcc(m.patientKey(), m.encounterKey()))
                    .add(r);
        }

        List<PatientRow> patients = new ArrayList<>(byPatient.size());
        for (PatientAcc acc : byPatient.values()) {
            patients.add(acc.build());
        }
        List<EncounterRow> encounters = new ArrayList<>(byEncounter.size());
        for (EncounterAcc acc : byEncounter.values()) {
            encounters.add(acc.build());
        }
        return new Plan(patients, encounters, stays, excluded);
    }

    // 三层聚合器：患者 / 住院 / 停留，逐层去重并保留源顺序
    /** 患者聚合：同一 his_no 下收集性别、生日、死亡标记与冲突 */
    private static final class PatientAcc {
        private final String key;
        private String gender;
        private Instant birth;
        private boolean deceased;
        private final List<String> conflicts = new ArrayList<>();

        PatientAcc(String key) {
            this.key = key;
        }

        void add(StgRow r, StayOutcome outcome) {
            String g = trim(r.gender());
            if (!g.isEmpty()) {
                if (gender == null) {
                    gender = g;
                } else if (!gender.equals(g)) {
                    conflicts.add("性别不一致: [" + gender + "] vs [" + g
                            + "]，停留 " + r.srcRecordId());
                }
            }
            if (r.birthTime() != null) {
                if (birth == null) {
                    birth = r.birthTime();
                } else if (!birth.equals(r.birthTime())) {
                    conflicts.add("生日不一致: " + birth + " vs " + r.birthTime()
                            + "，停留 " + r.srcRecordId());
                }
            }
            if (outcome == StayOutcome.DEATH) {
                deceased = true;
            }
        }

        PatientRow build() {
            // birth 是从 STG 的 TIMESTAMP 读出的 Instant，按 UTC 取年。
            // 用 UTC 而不是本地时区：本地时区偏移几小时会把 00:00 出生的记录
            // 推到前一年/后一年——生日列本身就是日期精度，任何时区换算都只会引入偏差。
            Integer year = birth == null ? null : birth.atZone(ZoneOffset.UTC).getYear();
            return new PatientRow(key, gender, year, deceased, conflicts);
        }

        private static String trim(String s) {
            return s == null ? "" : s.trim();
        }
    }

    /** 住院聚合：同一 (患者, 流水号) 下取最早入院、最晚出院 */
    private static final class EncounterAcc {
        private final String patientKey;
        private final String serialNo;
        private String hospitalNo;
        private Instant admit;
        private Instant discharge;

        EncounterAcc(String patientKey, String serialNo) {
            this.patientKey = patientKey;
            this.serialNo = serialNo;
        }

        void add(StgRow r) {
            if (hospitalNo == null && r.hospitalNo() != null && !r.hospitalNo().isBlank()) {
                hospitalNo = r.hospitalNo();
            }
            if (r.inHospitalTime() != null
                    && (admit == null || r.inHospitalTime().isBefore(admit))) {
                admit = r.inHospitalTime();
            }
            if (r.outHospitalTime() != null
                    && (discharge == null || r.outHospitalTime().isAfter(discharge))) {
                discharge = r.outHospitalTime();
            }
        }

        EncounterRow build() {
            return new EncounterRow(patientKey, serialNo, hospitalNo, admit, discharge);
        }
    }
}

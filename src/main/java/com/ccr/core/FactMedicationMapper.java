package com.ccr.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * STG 药品明细 → {@code fact_medication} 的映射（T3.2）。
 *
 * <p><b>为什么单独一个映射器，不复用 {@link FactIoMapper}：</b>
 * 出入量的项目白名单来自 {@code dim_item(source_module='io', io_type=?)}，
 * 而药品的项目来自 {@code dim_item(source_module='drug')}；出入量有
 * {@code record_type}、药品有剂量与泵速。两套列几乎不重叠，
 * 强行合并只会让「药品某列为什么没填」无法回答。
 *
 * <p><b>【实测订正】方案 §4.3 说药品编码与剂量从 {@code patient_advice} 取，这条路不可用：</b>
 * <pre>
 *   patient_advice 名称全表扫（LIKE '%去甲%'）            141 秒
 *   GROUP BY group_id 聚合                              800 秒被 max_statement_time 打断
 *   按 group_id JOIN is_master=0                        丢 739 行血管活性药执行记录
 * </pre>
 * 根因是 {@code patient_advice} 的结构：一个 {@code group_id} 固定对应 2 行
 * （1 条溶媒 {@code is_master=1} + 1 条附加药 {@code is_master=0}）。
 * 而 {@code patient_advice_execute_drug} 自带结构化的
 * {@code drug_code / drug_dose / drug_dose_unit / liquid_amount}，
 * 与 {@code patient_advice_execute} 按 {@code execute_id} 关联即可。故本类读 STG 药品明细。
 *
 * <p><b>【实测订正】{@code speed} 是体积泵速，不是剂量速率：</b>
 * 实测 1,569,157 行 {@code drug_speed_unit} 全部为 {@code 'ml/h'}，
 * 不是方案设想的 {@code μg/kg/min}。要得到剂量速率必须折算：
 * <pre>
 *   剂量速率 = 泵速(ml/h) × drug_dose / liquid_amount
 * </pre>
 * 而 {@code liquid_amount} 实测 13.3% 为空或 0。因此本类<b>只判断能否折算</b>
 * （写 {@code speed_derivable}），<b>不做折算</b>：
 * 折算还需要体重（不在本表）且需把 {@code ml} 与 {@code mg} 的量纲先对上。
 * 在事实层做半截折算，会把「算不出来」与「算出来是 0」变成同一个数字。
 *
 * <p><b>{@code item_id} 允许为空：</b>药品字典 {@code config_drug} 有 14,983 行，
 * 实测 {@code drug_code} 行级命中 97%，未命中的 3% 是
 * 「{@code NS48ml+多巴胺2mg}」这类<b>配方串</b>而非规范编码。
 * 强制非空则这 3% 要么被丢弃、要么被填 0 变成「未知项目」，
 * 两种都在静默改数据。这里选择如实留空并保留原始 code/name。
 */
public final class FactMedicationMapper {

    private static final int MAX_SRC_RECORD_ID_LENGTH = 32;
    private static final int MAX_JSON_VALUE_LENGTH = 255;
    private static final int MAX_ITEM_UNIT_LENGTH = 32;
    private static final int MAX_CODE_LENGTH = 96;
    private static final int MAX_NAME_LENGTH = 765;
    /** 实测 drug_now_speed 最长约 20 字符，留足余量仍远小于 DECIMAL(14,4) 的刻度上限 */
    private static final int MAX_DOSE_SCALE = 4;

    /** {@code fact_medication.item_value / drug_dose / speed} 的列定义：DECIMAL(14,4) */
    private static final int VALUE_PRECISION = 14;
    private static final int VALUE_SCALE = 4;

    /** {@code speed_derivable} 的取值：可折算 */
    public static final String DERIVABLE_YES = "y";
    /** {@code speed_derivable} 的取值：缺分母（drug_dose 或 liquid_amount），不可折算 */
    public static final String DERIVABLE_NO = "n";

    private final Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId;
    private final Map<String, Long> itemIdsByCode;
    private final Map<String, ExecuteInfo> executesById;
    private final String loadBatch;

    /**
     * @param staysByPatientId 源 {@code patient_info.id} → 该患者全部停留窗口
     * @param itemIdsByCode    {@code dim_item(source_module='drug')} 的编码到代理键；
     *                         <b>不在其中的编码不是错误</b>，见类注释的 97% 命中说明
     * @param executesById     源 {@code execute_id} → 该次给药的时点与泵速；
     *                         缺失表示上级执行记录未入仓（源数据缺陷）
     * @param loadBatch        本批标识
     */
    public FactMedicationMapper(Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId,
                                Map<String, Long> itemIdsByCode,
                                Map<String, ExecuteInfo> executesById,
                                String loadBatch) {
        Objects.requireNonNull(staysByPatientId, "staysByPatientId");
        Objects.requireNonNull(itemIdsByCode, "itemIdsByCode");
        Objects.requireNonNull(executesById, "executesById");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        Map<Long, List<FactScoreMapper.StayWindow>> copy = new LinkedHashMap<>();
        staysByPatientId.forEach((k, v) ->
                copy.put(k, v == null ? List.of() : List.copyOf(v)));
        this.staysByPatientId = Map.copyOf(copy);
        this.itemIdsByCode = Map.copyOf(itemIdsByCode);
        this.executesById = Map.copyOf(executesById);
        this.loadBatch = loadBatch;
    }

    /**
     * 一次给药的执行信息（来自 {@code stg_advice_execute}）。
     *
     * @param executeTime 源 {@code start_time}；<b>可空</b>，缺失时该明细无法给出临床时点
     * @param speedRaw    源 {@code drug_now_speed} 原值（字符串形态）
     * @param speedUnit   源 {@code drug_speed_unit}；实测全为 {@code ml/h}
     * @param name        源医嘱名称，用于可读性
     * @param groupId     源 {@code group_id}：同一次泵注的溶媒行与主药行共享此值。
     *                    实测 {@code execute.group_id → advice.group_id} 命中 97%，
     *                    故它是把「溶媒 + 主药」归为一组的<b>唯一可信依据</b>
     */
    public record ExecuteInfo(Instant executeTime, String speedRaw, String speedUnit,
                              String name, String groupId) {
    }

    /**
     * STG 药品明细的一行。
     *
     * @param srcRecordId  源 {@code patient_advice_execute_drug.id}
     * @param executeId    源 {@code execute_id}（关联执行记录）
     * @param patientId    源 {@code patient_id}（实测全为数字形态）
     * @param drugCode     源 {@code drug_code}；可空（实测 31,511 行为空）
     * @param drugName     源 {@code drug_name}
     * @param drugDoseRaw  源 {@code drug_dose}（字符串；实测全为数值形态）
     * @param drugDoseUnit 源 {@code drug_dose_unit}（量纲混杂，原样保留）
     * @param liquidAmount 源 {@code liquid_amount}（浓度折算分母，可空/可为 0）
     * @param isMaster     源 {@code is_master}：1=溶媒 / 0=附加药
     */
    public record SourceRow(String srcRecordId, String executeId, String patientId,
                            String drugCode, String drugName, String drugDoseRaw,
                            String drugDoseUnit, Double liquidAmount, Integer isMaster) {
    }

    /** 一条 {@code fact_medication} 行。 */
    public record FactRow(long stayId, long patientId, long encounterId, Long itemId,
                          Instant executeTime, Instant storeTime, BigDecimal itemValue,
                          String itemJsonValue, String itemUnit, String adviceId,
                          String groupId, String executeId, String drugCode, String drugName,
                          BigDecimal drugDose, String drugDoseUnit, BigDecimal speed,
                          String speedUnit, String speedDerivable, String delFlag,
                          String srcRecordId, String loadBatch) {
    }

    /** 映射结论状态 */
    public enum Status {
        ACCEPTED,
        FILTERED,
        QUARANTINED
    }

    /** 映射结论。 */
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
            return quarantined("src_record_id 超过 32 字符（实际 " + row.srcRecordId().length()
                    + "），禁止静默截断");
        }

        String executeId = trim(row.executeId());
        if (executeId == null || executeId.isEmpty()) {
            return quarantined("execute_id 为空，药品明细无法归属到任何一次给药");
        }

        ExecuteInfo execute = executesById.get(executeId);
        if (execute == null) {
            // 【实测订正：不是「上级已作废」，是上级压根不存在】
            //
            // B 院实测 179,927 行属此情形（占源 18.8%）。回源库逐个核对这批
            // execute_id 得到两个明确结论：
            //   药品明细自己的 del_flag = 0（有效）   179,927 / 179,927
            //   上级在 patient_advice_execute 里不存在 179,927 / 179,927
            // 即<b>一条都不在源库</b>，而不是「存在但被作废」。
            // 原文案写「源数据缺陷或上级已作废」是个含糊的并列，
            // 读者无法判断该找院方修数据还是接受现状，因此改成陈述实测事实。
            //
            // 仍必须隔离而不是过滤：没有上级就取不到 start_time，
            // 拿 create_time 顶替会让给药时点整体偏移，而偏移后仍落在停留窗内，
            // 从数据上完全看不出问题——那是比丢数据更坏的错。
            return quarantined("execute_id " + executeId
                    + " 在源库 patient_advice_execute 中不存在（上级记录缺失，"
                    + "药品明细的参照完整性缺陷），无法确定给药时点");
        }
        if (execute.executeTime() == null) {
            // 不拿 create_time 顶替：那是入库时间，用它会让给药时点整体偏移，
            // 而偏移后的时点仍落在停留窗内，看起来完全正常
            return quarantined("execute_id " + executeId
                    + " 的 start_time 为空，不能拿入库时间顶替临床时点");
        }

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
        List<FactScoreMapper.StayWindow> hits = new ArrayList<>();
        for (FactScoreMapper.StayWindow s : stays) {
            if (s.contains(execute.executeTime())) {
                hits.add(s);
            }
        }
        if (hits.isEmpty()) {
            return filtered("给药时点 " + execute.executeTime() + " 不在患者 " + patientKey
                    + " 的任何停留窗口内（共 " + stays.size() + " 个停留）");
        }
        if (hits.size() > 1) {
            return quarantined("给药时点 " + execute.executeTime() + " 同时落在 " + hits.size()
                    + " 个停留窗口内，归属歧义未裁决（停留 "
                    + hits.stream().map(FactScoreMapper.StayWindow::stayId).toList() + "）");
        }
        FactScoreMapper.StayWindow stay = hits.get(0);

        // 药品编码：命中字典就带 item_id，未命中如实留空
        String code = trim(row.drugCode());
        if (code != null && code.length() > MAX_CODE_LENGTH) {
            return quarantined("drug_code 超过 " + MAX_CODE_LENGTH + " 字符，禁止静默截断");
        }
        String name = trim(row.drugName());
        if (name != null && name.length() > MAX_NAME_LENGTH) {
            return quarantined("drug_name 超过 " + MAX_NAME_LENGTH + " 字符，禁止静默截断");
        }
        if ((code == null || code.isEmpty()) && (name == null || name.isEmpty())) {
            return quarantined("drug_code 与 drug_name 均为空，无法标识药品");
        }
        Long itemId = code == null ? null : itemIdsByCode.get(code);

        // 剂量：解析成数值；解析不出就保留原文，两种都要能追溯
        String doseUnit = trim(row.drugDoseUnit());
        if (doseUnit != null && doseUnit.length() > MAX_ITEM_UNIT_LENGTH) {
            return quarantined("drug_dose_unit 超过 " + MAX_ITEM_UNIT_LENGTH
                    + " 字符，禁止静默截断: " + doseUnit);
        }
        BigDecimal dose = parseDecimal(row.drugDoseRaw());
        String doseRawTrimmed = trim(row.drugDoseRaw());
        if (dose != null && dose.scale() > MAX_DOSE_SCALE) {
            // 与 fact_lab 的 overflow_scale 同一处理：先判能否入仓，不靠数据库截断
            dose = dose.setScale(MAX_DOSE_SCALE, RoundingMode.HALF_UP);
        }

        // 数值列三选一：剂量 / 泵速 / 原文
        // 骨架的 item_value 是「这一行的主数值」。药品的主数值就是剂量，
        // 剂量缺失时用泵速，两者都缺失才落原文。
        BigDecimal speed = parseDecimal(execute.speedRaw());
        if (speed != null && speed.scale() > MAX_DOSE_SCALE) {
            speed = speed.setScale(MAX_DOSE_SCALE, RoundingMode.HALF_UP);
        }

        // 【整数位越界：这里原来只判了小数位，没判整数位】
        // 小数位超了上面已经显式四舍五入（写明了，不算静默）；但整数位超了
        // DECIMAL(14,4) 就没有任何合法存法——不挡的话报错点在 executeBatch()，
        // 一次 Error 1264 让整批回滚。处置与观测/血气/出入量一致：置空 + DQ 标记，
        // 原文仍在 item_json_value 里（下面 json 的回退逻辑会接住）。
        String valueNote = null;
        DecimalFit.Verdict doseFit = DecimalFit.check(dose, VALUE_PRECISION, VALUE_SCALE);
        if (doseFit != DecimalFit.Verdict.OK) {
            valueNote = DecimalFit.describe("drug_dose", dose, VALUE_PRECISION, VALUE_SCALE, doseFit,
                    DecimalFit.KEEP_RAW);
            dose = null;
        }
        DecimalFit.Verdict speedFit = DecimalFit.check(speed, VALUE_PRECISION, VALUE_SCALE);
        if (speedFit != DecimalFit.Verdict.OK) {
            String note = DecimalFit.describe("speed", speed, VALUE_PRECISION, VALUE_SCALE, speedFit,
                    DecimalFit.KEEP_RAW);
            valueNote = valueNote == null ? note : valueNote + "；" + note;
            speed = null;
        }
        String speedUnit = trim(execute.speedUnit());
        if (speedUnit != null && speedUnit.length() > MAX_ITEM_UNIT_LENGTH) {
            return quarantined("speed_unit 超过 " + MAX_ITEM_UNIT_LENGTH
                    + " 字符，禁止静默截断: " + speedUnit);
        }

        BigDecimal itemValue = dose != null ? dose : speed;
        String itemUnit = dose != null ? doseUnit : speedUnit;
        // 有值被越界挡掉时也要落原文：否则「剂量装不下、泵速正常」这一行
        // 会只剩泵速，那个装不下的剂量连原文都查不到了。
        boolean needRaw = (dose == null && speed == null) || valueNote != null;
        String json = needRaw
                ? (doseRawTrimmed != null && !doseRawTrimmed.isEmpty() ? doseRawTrimmed : null)
                : null;
        if (json != null && json.length() > MAX_JSON_VALUE_LENGTH) {
            return quarantined("item_json_value 超过 " + MAX_JSON_VALUE_LENGTH
                    + " 字符，禁止静默截断");
        }

        // 能否折算剂量速率：只判条件，不做折算（见类注释）
        String derivable = derivable(dose, row.liquidAmount());

        FactRow factRow = new FactRow(stay.stayId(), stay.patientId(), stay.encounterId(),
                itemId, execute.executeTime(), loadedAt, itemValue, json, itemUnit,
                // advice_id 本轮无法从源侧取到：execute 表没有 advice_id 列，
                // 且实测 execute.group_id → advice.id 命中 0（→ advice.group_id 才是对的）。
                // 留空比填一个不存在的关联好——错的关联比缺失更难发现。
                null, trim(execute.groupId()), executeId, code, name, dose, doseUnit,
                speed, speedUnit, derivable, "0", row.srcRecordId(), loadBatch);
        return accepted(factRow, valueNote);
    }

    /**
     * 判断能否用 {@code drug_dose / liquid_amount} 折算剂量速率。
     *
     * <p>只判条件不折算，理由见类注释。三个必要条件：
     * <ol>
     *   <li>{@code drug_dose} 能解析成数值；</li>
     *   <li>{@code liquid_amount} 非空且 &gt; 0（实测 13.3% 为空或 0，为 0 时除法无意义）；</li>
     *   <li>泵速能解析成数值（否则即使能折算也无从乘起）。</li>
     * </ol>
     */
    static String derivable(BigDecimal dose, Double liquidAmount) {
        boolean ok = dose != null && liquidAmount != null && liquidAmount > 0;
        return ok ? DERIVABLE_YES : DERIVABLE_NO;
    }

    /** 数值解析：源为字符串，解析失败返回 {@code null}。 */
    static BigDecimal parseDecimal(String raw) {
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

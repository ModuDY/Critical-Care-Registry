package com.ccr.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;

/**
 * {@code dim_stay} 的一行（仅在 crosswalk 判定为 MATCHED 时才可能产生）。
 *
 * @param srcStayId     源停留主键（patient_info.id）
 * @param patientKey    患者业务键（注册号）
 * @param encounterKey  住院业务键
 * @param inDepartTime  入科时间
 * @param outDepartTime 出科时间，null 表示仍在院
 * @param outcome       转归
 * @param finalized     结局是否已结算
 * @param losHours      停留小时数，出科时间为空时为 null
 */
public record DimStayRow(
        String srcStayId,
        String patientKey,
        String encounterKey,
        Instant inDepartTime,
        Instant outDepartTime,
        StayOutcome outcome,
        boolean finalized,
        BigDecimal losHours
) {

    /**
     * 由 crosswalk 结论与源时间构建。
     *
     * @throws IllegalArgumentException 映射未通过 MATCHED 时——不允许把未匹配的停留写入维表，
     *                                  否则它会成为一条"看起来正常、实际归属不明"的记录
     */
    public static DimStayRow from(StayMapping mapping, Instant inDepartTime, Instant outDepartTime,
                                  String outVestType) {
        if (mapping.excludedFromFact()) {
            throw new IllegalArgumentException(
                    "crosswalk 判定为 " + mapping.status().code() + "，不得写入 dim_stay: "
                            + mapping.srcStayId() + "（" + mapping.detail() + "）");
        }
        if (inDepartTime == null) {
            throw new IllegalArgumentException("入科时间不能为空: " + mapping.srcStayId());
        }

        StayOutcome outcome = StayOutcome.fromOutVestType(outVestType);
        boolean finalized = outcome.finalized(outDepartTime != null);

        return new DimStayRow(mapping.srcStayId(), mapping.patientKey(), mapping.encounterKey(),
                inDepartTime, outDepartTime, outcome, finalized,
                losHours(inDepartTime, outDepartTime));
    }

    /**
     * 停留小时数。
     * <p>
     * 出科时间为空时返回 null（仍在院）。<b>负值原样保留并置负</b>，
     * 不做"修正为 0"或"取绝对值"——方案 §4.6.2 把负 LOS 定义为结构异常，
     * 需核实前不纳入分析。悄悄改成 0 会让一个明显的数据错误变成一个
     * 看起来正常的 0 小时停留，从此再没人去查。
     */
    static BigDecimal losHours(Instant in, Instant out) {
        if (out == null) {
            return null;
        }
        long minutes = Duration.between(in, out).toMinutes();
        return BigDecimal.valueOf(minutes)
                .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
    }

    /** 是否存在结构异常（负 LOS），供 DQ 检查引用 */
    public boolean hasNegativeLos() {
        return losHours != null && losHours.signum() < 0;
    }
}

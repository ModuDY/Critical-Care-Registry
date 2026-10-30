package com.ccr.core;

/**
 * 一条停留的 crosswalk 结论（对应 {@code map_stay} 的一行）。
 *
 * @param srcStayId   源停留主键
 * @param patientKey  患者级业务键（注册号），未匹配时为 null
 * @param encounterKey 住院级业务键（住院流水号），未匹配时为 null
 * @param status      匹配状态
 * @param detail      判定说明，落 {@code match_detail}，供人工在待确认队列里核查
 */
public record StayMapping(String srcStayId, String patientKey, String encounterKey,
                          MatchStatus status, String detail) {

    /** 不允许进入停留级事实的映射 */
    public boolean excludedFromFact() {
        return !status.entersFact();
    }
}

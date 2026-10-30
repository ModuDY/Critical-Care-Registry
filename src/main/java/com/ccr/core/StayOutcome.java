package com.ccr.core;

/**
 * 停留转归（对应 {@code dim_stay.outcome}，方案 §4.5）。
 * <p>
 * 只由源字段 {@code out_vest_type} 映射，映射表来自方案 §4.5 已确认的语义：
 * {@code 1 转科 / 2 出院 / 3 死亡 / 4 临终 / 5 自动转院}。
 * <p>
 * <b>未识别的源编码一律落到 {@link #UNKNOWN}，不猜含义。</b>
 * 猜错的代价是把一个死亡病例算成出院，反过来也一样——
 * 这类错误在论文里直接改变结论，且无法从数据集本身看出来。
 */
public enum StayOutcome {

    DEATH("death"),
    HOSPICE("hospice"),
    TRANSFER_WARD("transfer_ward"),
    DISCHARGE("discharge"),
    TRANSFER_HOSPITAL("transfer_hospital"),
    /** 源编码无法识别，或 out_vest_type 为空 */
    UNKNOWN("unknown");

    private final String code;

    StayOutcome(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /**
     * 由源字段 {@code out_vest_type} 映射。
     *
     * @param outVestType 源编码，可能为 null（B 院实测 null 有 87 条）
     * @return 映射结果，无法识别时返回 {@link #UNKNOWN}
     */
    public static StayOutcome fromOutVestType(String outVestType) {
        if (outVestType == null) {
            return UNKNOWN;
        }
        return switch (outVestType.trim()) {
            case "1" -> TRANSFER_WARD;
            case "2" -> DISCHARGE;
            case "3" -> DEATH;
            case "4" -> HOSPICE;
            case "5" -> TRANSFER_HOSPITAL;
            default -> UNKNOWN;
        };
    }

    /**
     * 是否已结算（对应 {@code dim_stay.is_finalized}）。
     * <p>
     * 方案 §4.5：{@code outcome <> 'unknown'} 且出科时间有效时才算结算。
     * <b>未结算停留不得计入存活分母</b>——把一个仍在院、结局未知的病人
     * 算成"存活出院"，会系统性低估死亡率。
     *
     * @param outDepartTime 出科时间，null 表示仍在院
     */
    public boolean finalized(boolean hasOutDepartTime) {
        return this != UNKNOWN && hasOutDepartTime;
    }
}

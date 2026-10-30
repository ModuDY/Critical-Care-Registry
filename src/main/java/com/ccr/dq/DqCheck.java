package com.ccr.dq;

/**
 * 6 项 DQ 检查（任务 T3.3，方案 §6.2）。
 * <p>
 * 名称与 {@code check_name} 输出严格一致，便于 DQ 结果表按名聚合，
 * 也便于运维在日志里用同一个词去搜文档。
 * <p>
 * 其中两项<b>必须按方言分叉</b>（§6.2 的函数对照表给了依据）：
 * <ul>
 *   <li>{@link #OBS_TIME_OUTSIDE_STAY}：时间加减。DM 的 {@code TIMESTAMP ± NUMBER} 按<b>天</b>运算，
 *       MySQL 用 {@code DATE_SUB/DATE_ADD}。</li>
 *   <li>{@link #DEVICE_VS_NURSE_DIVERGENCE}：小时分桶。DM 用 {@code TO_CHAR(t,'YYYYMMDDHH24')}，
 *       MySQL 用 {@code DATE_FORMAT(t,'%Y%m%d%H')}。</li>
 * </ul>
 * 其余四项是方言中立写法（{@code CASE}、{@code LEFT JOIN}、{@code AVG}、{@code COUNT}），
 * 按 §11「中立写法能跑就不该分叉」，一律放 {@code common/}。
 */
public enum DqCheck {

    /**
     * 1 结局映射错误。
     * <p>
     * {@code dim_stay.outcome} 必须与源 {@code out_vest_type} 的映射完全一致。
     * blocking：映射错了意味着后续所有结局分析都错，且不会自己恢复。
     * <p>
     * {@code die_time} 只作告警对照，<b>不参与本阻断检查</b>——
     * 两院实测它覆盖 46/168 与 1/20，用它当基准会把正确数据判成错误。
     */
    OUTCOME_MAPPING_ERROR("outcome_mapping_error", CheckLevel.BLOCKING, Scope.STAGED),

    /**
     * 2 观测值超出字典生理区间。
     * warning：越界可能是真实极端病例，不能拦截。
     */
    OBS_OUT_OF_RANGE("obs_out_of_range", CheckLevel.WARNING, Scope.CORE_ONLY),

    /**
     * 3 孤儿观测：{@code stay_id} 找不到对应停留。
     * blocking：孤儿行无法归属任何病人，进了事实表只会污染统计分母。
     */
    OBS_ORPHAN_STAY("obs_orphan_stay", CheckLevel.BLOCKING, Scope.CORE_ONLY),

    /**
     * 4 观测时间落在停留窗外（容忍入科前 6h、出科后 24h）。
     * <p>
     * 为什么要容忍：入科前的急诊检验、出科后的补录都是正常临床流程，
     * 不容忍会产生大量假阳性，最后没人看这个指标。
     */
    OBS_TIME_OUTSIDE_STAY("obs_time_outside_stay", CheckLevel.WARNING, Scope.CORE_ONLY),

    /**
     * 5 设备值与护理值背离（同项目同小时差 &gt; 30%）。
     * warning：背离提示录入或设备标定问题，但不代表数据一定错。
     */
    DEVICE_VS_NURSE_DIVERGENCE("device_vs_nurse_divergence", CheckLevel.WARNING, Scope.CORE_ONLY),

    /**
     * 6 派生指标缺失项占比（SOFA 缺 ≥2 项）。
     * <p>
     * 对应 §6.3 的第一条实测问题：「SOFA 缺失项静默记 0 分」——
     * 84 条记录中 resp/coag/liver 为 null 仍给 0 分，缺 3 项的患者得 3 分，
     * 误跨 Sepsis-3 阈值。这条检查就是抓住这种情况。
     */
    SOFA_MISSING_RATE("sofa_missing_rate", CheckLevel.WARNING, Scope.DERIVED_ONLY);

    /** 检查依赖哪一层已落地，供调度器判断是否可执行 */
    public enum Scope {
        /** 需要 STG 已同步（结局对照要 join stg_patient_info） */
        STAGED,
        /** 只需 CORE 事实层 */
        CORE_ONLY,
        /** 需要 DERIVED 派生层 */
        DERIVED_ONLY
    }

    private final String checkName;
    private final CheckLevel level;
    private final Scope scope;

    DqCheck(String checkName, CheckLevel level, Scope scope) {
        this.checkName = checkName;
        this.level = level;
        this.scope = scope;
    }

    public String checkName() {
        return checkName;
    }

    public CheckLevel level() {
        return level;
    }

    public Scope scope() {
        return scope;
    }
}

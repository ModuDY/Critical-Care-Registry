package com.ccr.etl.stg;

/**
 * 观测类事实的「当前值」取数口径（方案 §1.8 结论二 / §4.3 取数规则 1–2）。
 *
 * <p><b>为什么这不是一个 SQL 细节，而是一个独立决策：</b>
 * 两院的 `record` / `history` 语义相反，取错不会报错，只会让数据静默变化。
 *
 * <pre>
 *              A 院（MariaDB）                    B 院（DM8）
 *   record     当前值，护士改数后<b>原地更新</b>      当前值，带 item_unit 与 del_flag
 *   history    追加写入的改值流水                     缺 item_unit、缺 del_flag
 *   id 交集    与 record 为 <b>0</b>（不是版本表）       —
 * </pre>
 *
 * <p><b>取错两个方向的后果：</b>
 * <ul>
 *   <li><b>A 院只取 record</b>：丢掉改值前的原始记录。实测 crrt 同键多值组 21,461 组、
 *       ecmo 2,449 组——即两万多个「护士改过数」的时点会只剩最后一次值。
 *       这些旧值的 {@code del_flag} 仍是 0，不会被动过滤掉，
 *       所以从数据上看不出「少了东西」。</li>
 *   <li><b>B 院只取 history</b>：丢 {@code item_unit} 与 {@code del_flag}。
 *       前者的后果是所有带单位的指标无法跨患者比较（血压 mmHg 与 kPa 混算），
 *       后者会把已作废的记录当成有效数据。</li>
 * </ul>
 *
 * <p>因此本枚举把口径做成显式选择，由站点配置决定，**不按医院名硬编码**
 * ——同一家医院将来换数据源形态也可能变（方案 §3.4.3 的同类教训）。
 */
public enum ObserveSource {

    /**
     * 取 {@code _record} 并按 {@code del_flag=0} 过滤（B 院口径）。
     *
     * <p>适用条件：{@code _record} 自身带 {@code item_unit} 与 {@code del_flag}。
     */
    RECORD("_record", "当前值，带单位与删除标记"),

    /**
     * 取 {@code _history} 并按业务键保留最新版本（A 院口径）。
     *
     * <p>业务键是 {@code (computer_record_id, item_code, item_time)}，
     * 「最新」按 {@code update_time}、退化到 {@code create_time} 取最大。
     *
     * <p><b>为什么必须去重而不能原样搬：</b>{@code _history} 是追加流水，
     * 同一业务键存在多个历史值。原样搬进 STG 会让同一时点出现多个值，
     * 下游取「最差值」（如 SOFA 的 MAP 取最低）时会把已被护士修正的
     * 错误低值当成真实值——这类错误偏向「病情更重」，不会往安全方向偏。
     */
    HISTORY_DEDUP("_history", "改值流水，按业务键保留最新版本");

    private final String tableSuffix;
    private final String semantics;

    ObserveSource(String tableSuffix, String semantics) {
        this.tableSuffix = tableSuffix;
        this.semantics = semantics;
    }

    /** 源表名后缀，用于拼 {@code patient_observe_module_item + suffix} */
    public String tableSuffix() {
        return tableSuffix;
    }

    /** 该口径是否需要按业务键去重 */
    public boolean needsDedup() {
        return this == HISTORY_DEDUP;
    }

    public String semantics() {
        return semantics;
    }

    /**
     * 从配置值解析，未配置或非法时抛出**明确**的错误。
     *
     * <p>刻意不给默认值：默认值会让「没配」变成「悄悄按某一院的口径跑」，
     * 而那正是本枚举要防止的事。与 {@code lis-sofa-codes} 同一个理由——
     * 静默取错比报错难查得多。
     */
    public static ObserveSource parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "未配置观测取数口径（datasources.icu.observe-source）。"
                    + "必须显式选择 record 或 history-dedup："
                    + "A 院实测取 record 会丢改值前的原始记录（crrt 21,461 组、ecmo 2,449 组），"
                    + "B 院实测取 history 会丢 item_unit 与 del_flag。"
                    + "两者都不会报错，只会让数据静默变化。");
        }
        String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "record" -> RECORD;
            case "history", "history-dedup", "history_dedup" -> HISTORY_DEDUP;
            default -> throw new IllegalArgumentException(
                    "datasources.icu.observe-source=\"" + raw + "\" 不是合法取值，"
                    + "只能是 record 或 history-dedup。");
        };
    }
}

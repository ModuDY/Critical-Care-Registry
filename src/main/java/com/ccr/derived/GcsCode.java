package com.ccr.derived;

/**
 * GCS 分项编码 {@code E4VTM3} 的解析结果。
 *
 * <p><b>为什么需要这个类：</b>文书评分表 {@code patient_doc_record_score.score_value}
 * 在 {@code doc_code='Z_ICU_GCS'} 下存的是分项编码串，不是总分。
 * 实测 A 院 229,093 条中 228,583 条是 {@code E4V5M6} 这种形态，
 * 纯数值只有 31 条。不解析就无法给 {@link SofaCalculator#cns(Integer)}
 * 和 {@link Apache2Score#gcs(int)} 供数——它们要的是 3–15 的 int。
 *
 * <p><b>编码规则（实测锁定，全部有 json 佐证）：</b>
 * <pre>
 *   E4V5M6   → E4 V5 M6          = 15
 *   E4VTM3   → E4 V=<b>T</b><sub>1分</sub> M3  = 8    插管
 *   E4VDM6   → E4 V=<b>D</b><sub>1分</sub> M6  = 11   镇静/昏迷
 *   ECVTM1   → E=<b>C</b><sub>1分</sub> V=T<sub>1分</sub> M1 = 3   无法评估
 * </pre>
 *
 * <p><b>T / D / C 三种文本标记都按 1 分计入总分。</b>依据是同一条记录的
 * {@code score_json_value}——每个编码串里都有两组字段，
 * 一组存文本给界面显示、一组存分值给计算：
 * <pre>
 *   E4VTM3   {"item22":"T",  "item2":"1"}   ← item2 恒为 "1"
 *   E4VDM6   {"item22":"D",  "item2":"1"}   ← item2 恒为 "1"
 *   ECVTM1   {"item1":"1",   "item23":"C"}  ← E 记 1
 *   E4M6     {"item21":"",   ...}           ← V 真的缺失，不是记 1
 * </pre>
 *
 * <p><b>不要把 T/D/C 当成"无法评分"而返回 null。</b>插管和镇静患者恰恰是 ICU 里
 * GCS 最难评估、也最需要记录的那批人；丢掉他们会让神经项系统性缺失，
 * 而 SOFA 缺项按 0 分算，等于把最重的病人算成最轻。
 *
 * <p><b>但也不能把"缺项"当成 1 分。</b>{@code E4M6}（实测 5 条）里 V 是空串
 * {@code item21:""}，那是真的没填，与 D/C 的"填了但不可测"性质相反。
 * 这类按 {@link #partial()} 返回，由调用方决定是否使用。
 *
 * @param eye       睁眼 E，1–4；E 为 C 时按 {@link #TEXT_MARK_SCORE}
 * @param verbal    语言 V，1–5；文本标记时为 {@link #TEXT_MARK_SCORE}
 * @param motor     运动 M，1–6；缺失时为 {@code null}
 * @param verbalMark 语言项的原始文本标记：{@code T} 插管 / {@code D} 镇静昏迷 / {@code C} 无法评估 / {@code null} 无标记
 * @param eyeMark   睁眼项的原始文本标记：{@code C} 无法评估 / {@code null} 无标记
 */
public record GcsCode(int eye, Integer verbal, Integer motor, String verbalMark, String eyeMark) {

    /**
     * 简写构造：睁眼项无文本标记（绝大多数记录属此类）。
     *
     * <p>只为让调用方不必每次都写第 5 个参数 {@code null}。
     */
    public GcsCode(int eye, Integer verbal, Integer motor, String verbalMark) {
        this(eye, verbal, motor, verbalMark, null);
    }

    /**
     * T / D / C 文本标记计入的分值。
     *
     * <p>GCS 原始定义里这些字母不是分值，各家实现也不统一
     * （有的记 1 分、有的单列不给分）。本库实测取 1 分，证据见类注释。
     */
    public static final int TEXT_MARK_SCORE = 1;

    /** GCS 理论下限：E1 + V1 + M1 */
    public static final int MIN_TOTAL = 3;

    /** GCS 理论上限：E4 + V5 + M6 */
    public static final int MAX_TOTAL = 15;

    public GcsCode {
        if (eye < 1 || eye > 4) {
            throw new IllegalArgumentException("GCS 睁眼项必须在 1–4，实际: " + eye);
        }
        if (verbal == null) {
            throw new IllegalArgumentException("语言项不可为 null，缺失请用缺失标记");
        }
        if (verbal < 1 || verbal > 5) {
            throw new IllegalArgumentException("GCS 语言项必须在 1–5，实际: " + verbal);
        }
        if (motor != null && (motor < 1 || motor > 6)) {
            throw new IllegalArgumentException("GCS 运动项必须在 1–6，实际: " + motor);
        }
    }

    /** 语言项是插管 */
    public boolean intubated() {
        return "T".equals(verbalMark);
    }

    /** 语言项是镇静/昏迷 */
    public boolean sedated() {
        return "D".equals(verbalMark);
    }

    /**
     * 睁眼项或语言项为 C（无法评估），整体判读不可靠。
     *
     * <p>两个位置都可能出现 C，实测 {@code ECVTM1}(93 条) 的 C 在睁眼项。
     * 只看语言项会漏掉这一整类，把它们当成正常 GCS 参与 SOFA 打分。
     */
    public boolean unableToAssess() {
        return "C".equals(verbalMark) || "C".equals(eyeMark);
    }

    /** 运动项缺失（如 {@code E4V5}），此时算不出完整总分 */
    public boolean partial() {
        return motor == null;
    }

    /**
     * 总分 3–15，T/D/C 文本标记按 {@link #TEXT_MARK_SCORE} 计入。
     *
     * @return 总分；运动项缺失时返回 {@code null}——宁可给空值，
     *         也不要用 0 顶替，否则 {@code E4V5} 会被算成 9 分而不是"缺一项"
     */
    public Integer total() {
        return motor == null ? null : eye + verbal + motor;
    }

    /** 是否为理论范围内的合法总分（3–15）。运动项缺失时返回 false。 */
    public boolean inRange() {
        Integer t = total();
        return t != null && t >= MIN_TOTAL && t <= MAX_TOTAL;
    }
}

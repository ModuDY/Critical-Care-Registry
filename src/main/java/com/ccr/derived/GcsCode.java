package com.ccr.derived;

/**
 * GCS 分项编码 {@code E4VTM3} 的解析结果。
 *
 * <p><b>为什么需要这个类：</b>文书评分表 {@code patient_doc_record_score.score_value}
 * 在 {@code doc_code='Z_ICU_GCS'} 下存的是分项编码串，不是总分。
 * 实测 A 院 229,093 条中 228,583 条（99.78%）是 {@code E4V5M6} 这种形态，
 * 纯数值只有 31 条。不解析就无法给 {@link SofaCalculator#cns(Integer)}
 * 和 {@link Apache2Score#gcs(int)} 供数——它们要的是 3–15 的 int。
 *
 * <p><b>编码规则（实测锁定）：</b>
 * <pre>
 *   E4V5M6   → 睁眼 4、语言 5、运动 6，总分 15
 *   E4VTM3   → 睁眼 4、语言 T（插管）、运动 3
 *   E1VTM1   → 睁眼 1、语言 T、运动 1
 * </pre>
 * 关键一条：<b>语言项为 {@code T}（插管）时按 1 分计入总分</b>，
 * 不是跳过、也不是按 0 分。依据是同一条记录的 {@code score_json_value}：
 * {@code {"item1":"4","item2":"1","item3":"3","item22":"T","totalScore":"E4VTM3"}}
 * ——文本项 {@code item2} 存 {@code "1"}，而展示项 {@code item22} 存 {@code "T"}。
 * 同一结构的 {@code E4VTM3} 在 {@code item2} 上取值恒为 {@code "1"}，
 * 覆盖 45,216 条，无一例外。
 *
 * <p><b>不要把 {@code T} 当成"无法评分"而返回 null。</b>插管患者恰恰是 ICU 里
 * GCS 最难评估、也最需要记录的那批人；丢掉他们会让神经项系统性缺失，
 * 而 SOFA 缺项会被当成 0 分，等于把最重的病人算成最轻。
 *
 * @param eye      睁眼 E，1–4
 * @param verbal   语言 V，1–5；插管时为 {@link #VERBAL_INTUBATED}
 * @param motor    运动 M，1–6
 * @param intubated 语言项是否因插管记为 {@code T}
 */
public record GcsCode(int eye, int verbal, int motor, boolean intubated) {

    /**
     * 插管时语言项计入的分值。
     *
     * <p>GCS 原始定义里 {@code T} 不是一个分值，各家实现也不统一
     * （有的记 1 分、有的单列 {@code VT} 不给分）。本库实测取 1 分，
     * 见类注释中的 json 证据。
     */
    public static final int VERBAL_INTUBATED = 1;

    /** GCS 理论下限：E1 + V1 + M1 */
    public static final int MIN_TOTAL = 3;

    /** GCS 理论上限：E4 + V5 + M6 */
    public static final int MAX_TOTAL = 15;

    public GcsCode {
        if (eye < 1 || eye > 4) {
            throw new IllegalArgumentException("GCS 睁眼项必须在 1–4，实际: " + eye);
        }
        if (verbal < 1 || verbal > 5) {
            throw new IllegalArgumentException("GCS 语言项必须在 1–5，实际: " + verbal);
        }
        if (motor < 1 || motor > 6) {
            throw new IllegalArgumentException("GCS 运动项必须在 1–6，实际: " + motor);
        }
    }

    /** 总分 3–15，插管时语言项按 {@link #VERBAL_INTUBATED} 计入。 */
    public int total() {
        return eye + verbal + motor;
    }

    /** 是否为理论范围内的合法总分（3–15）。 */
    public boolean inRange() {
        int t = total();
        return t >= MIN_TOTAL && t <= MAX_TOTAL;
    }
}

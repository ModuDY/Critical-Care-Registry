package com.ccr.derived;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把评分表里的 {@code score_value} 解析成可用的数值。
 *
 * <p><b>本类存在的理由：源列名 {@code score_value} 名不副实。</b>
 * 它存的不是总分，而是一个按评分种类形态完全不同的文本列。实测 A 院分布：
 *
 * <table border="1">
 *   <caption>各评分在 score_value 上的真实形态</caption>
 *   <tr><th>doc_code</th><th>形态</th><th>样例</th><th>条数</th></tr>
 *   <tr><td>Z_ICU_GCS</td><td>分项编码串</td><td>{@code E4V5M6}</td><td>228,583</td></tr>
 *   <tr><td>Z_ICU_RASS</td><td>纯数值 −5..4</td><td>{@code -2}</td><td>63,380</td></tr>
 *   <tr><td>Z_ICU_SCORE_CPOT</td><td>纯数值 0..7</td><td>{@code 0}</td><td>202,552</td></tr>
 *   <tr><td>Z_ICU_ZWPF_CAM</td><td>中文文本</td><td>{@code 无谵妄} / {@code 谵妄}</td><td>68,346</td></tr>
 *   <tr><td>Z_ICU_SCORE_YYNSPF</td><td>纯数值 0..6</td><td>{@code 1}</td><td>157,040</td></tr>
 * </table>
 *
 * <p><b>最容易犯的错：把「解析不了」当成「脏数据」。</b>
 * 若不分 {@code doc_code} 直接统计非数值比例，会看到 48 万条 {@code 0}
 * 和 1.6 万条 {@code -1}，误判为 GCS 大范围污染；实际前者是 CPOT、
 * 后者是 RASS，各自都完全合法。所以本类的方法按评分种类分开，
 * 不做"一个正则打天下"。
 *
 * <p><b>第二容易犯的错：只处理最常见的形态。</b>
 * 初版只认 {@code E1-4V(T|1-5)M1-6}，漏掉了 {@code E4VDM6}(237 条)、
 * {@code ECVTM1}(93 条)——当时只看取值 TOP40，而 237 条排不进前 40。
 * D/C 是 ICU 标准 GCS 记法（镇静昏迷 / 无法评估），不是脏数据。
 *
 * <p><b>第三容易犯的错：解析失败时返回 0。</b>
 * 返回 0 会让"未记录"和"已记录且为 0 分"混在一起。所有无法解析的情况
 * 一律返回 {@code null}，由 {@code fact_score.parse_status} 记录原因。
 */
public final class ScoreValueParser {

    /**
     * GCS 编码串。E / V / M 三组都可以缺席，但至少要有一项。
     * <ul>
     *   <li>E 项：1–4；{@code C} 表示无法评估（实测 {@code ECVTM1}）</li>
     *   <li>V 项：1–5；{@code T} 插管 / {@code D} 镇静昏迷 / {@code C} 无法评估</li>
     *   <li>M 项：1–6</li>
     * </ul>
     *
     * <p><b>为什么允许缺 E 或缺 V：</b>全量实测有 47 条"填了一半"的记录，
     * 如 {@code VTM3}(4 条)、{@code E4M6}(5 条)、{@code M1}、{@code E1}。
     * 只允许缺 M 会把前两类判成非法格式，丢掉它们已经填好的分值。
     * 正则尾部用 {@code (?!$)} 保证不会全空匹配。
     */
    private static final Pattern GCS_CODED = Pattern.compile(
            "^(?:E(?<e>[1-4]|C))?(?:V(?<v>[1-5]|T|D|C))?(?:M(?<m>[1-6]))?$");

    /**
     * GCS 的<b>加号分隔</b>形态，如 {@code 4+5+6}、{@code 2+VT+3}、{@code 1+VT+1}。
     *
     * <p><b>为什么必须支持这种写法：</b>实测两院的 GCS 记法完全不同——
     * A 院用编码串 {@code E4V5M6}（45.5 万条，本类原本只认这种），
     * B 院用加号分隔 {@code 4+5+6} / {@code 2+VT+3}（5 万条）。
     * 只认编码串会让 B 院的 GCS <b>整项解析失败</b>：
     * 在 APACHE II 里 GCS 占 0–12 分，丢了它会让总分系统性偏低一大截，
     * 而从「缺项分布」上看只是「多缺了一项」，根本看不出是解析器不认这种写法。
     *
     * <p>三段顺序固定为 眼+语言+运动；语言项允许 {@code VT}/{@code T}/{@code D}/{@code C}
     * 四种标记，与编码串同一套语义（文本标记统一按 1 分计，见 {@link GcsCode}）。
     */
    private static final Pattern GCS_PLUS = Pattern.compile(
            "^([1-4]|C)?\\+([1-5]|VT|T|D|C)(?:\\+([1-6]))?$");

    /** 纯整数（可带负号）。RASS 有 −5..−1，不能只匹配无符号。 */
    private static final Pattern PLAIN_INT = Pattern.compile("^-?[0-9]+$");

    private ScoreValueParser() {
    }

    /**
     * 解析 GCS 编码串。
     *
     * @param raw 源值，如 {@code E4V5M6}、{@code E4VTM1}、{@code E4VDM6}、{@code E4V5}
     * @return 解析结果；形态不符返回 {@code null}（不抛异常——脏值不该中断整批抽取）
     */
    public static GcsCode parseGcs(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        Matcher m = GCS_CODED.matcher(s);
        if (!m.matches()) {
            // 编码串形态不匹配时，再试「加号分隔」形态（B 院用这种记法）
            return parseGcsPlus(s);
        }

        String eRaw = m.group("e");
        String vRaw = m.group("v");
        String mRaw = m.group("m");

        if (eRaw == null && vRaw == null && mRaw == null) {
            return null;
        }

        // E 为 C 时按 1 分计入：json {"item1":"1","item23":"C"} 已证实
        String eyeMark = null;
        Integer eye = null;
        if (eRaw != null) {
            if (Character.isDigit(eRaw.charAt(0))) {
                eye = Integer.valueOf(eRaw);
            } else {
                eyeMark = eRaw;
                eye = GcsCode.TEXT_MARK_SCORE;
            }
        }

        String verbalMark = null;
        Integer verbal = null;
        if (vRaw != null) {
            if (Character.isDigit(vRaw.charAt(0))) {
                verbal = Integer.valueOf(vRaw);
            } else {
                // T / D / C 三种文本标记，json 里对应 item2 恒为 "1"
                verbalMark = vRaw;
                verbal = GcsCode.TEXT_MARK_SCORE;
            }
        }

        Integer motor = mRaw == null ? null : Integer.valueOf(mRaw);
        return new GcsCode(eye, verbal, motor, verbalMark, eyeMark);
    }

    /**
     * 解析「加号分隔」形态的 GCS（B 院记法）。
     *
     * <p>支持 {@code 4+5+6}（完整）、{@code 2+VT+3}（插管）、{@code 1+VT+1}、
     * {@code 4+5}（运动项缺失）四种。
     *
     * <p><b>文本标记按 1 分计入</b>，与编码串形态一致：{@code VT}（插管）
     * 在源侧 item2 记为 1 分，这是 GCS 的标准约定——插管患者无法言语评估，
     * 记最低分而不是补一个「可能正常」的分数。
     *
     * @param s 已 trim 的非空字符串
     * @return 解析结果；形态不符返回 {@code null}
     */
    private static GcsCode parseGcsPlus(String s) {
        Matcher m = GCS_PLUS.matcher(s);
        if (!m.matches()) {
            return null;
        }
        String eRaw = m.group(1);
        String vRaw = m.group(2);
        String mRaw = m.group(3);

        String eyeMark = null;
        Integer eye = null;
        if (eRaw != null) {
            if (Character.isDigit(eRaw.charAt(0))) {
                eye = Integer.valueOf(eRaw);
            } else {
                eyeMark = eRaw;
                eye = GcsCode.TEXT_MARK_SCORE;
            }
        }

        String verbalMark = null;
        Integer verbal = null;
        if (vRaw != null) {
            if (Character.isDigit(vRaw.charAt(0))) {
                verbal = Integer.valueOf(vRaw);
            } else {
                // VT 是两字符标记，归一成 T；其余 D/C 单字符保持原样
                verbalMark = "VT".equals(vRaw) ? "T" : vRaw;
                verbal = GcsCode.TEXT_MARK_SCORE;
            }
        }

        Integer motor = mRaw == null ? null : Integer.valueOf(mRaw);
        return new GcsCode(eye, verbal, motor, verbalMark, eyeMark);
    }

    /**
     * GCS 总分，供 {@link SofaCalculator#cns(Integer)} 与 {@link Apache2Score#gcs(int)} 使用。
     *
     * <p><b>不夹紧到 3–15。</b>实测源库确实存在总分为 16 的记录
     * （{@code score_json_value} 为 {@code {"item1":"4","item2":"6","item3":"6"}}，
     * 即 E4+V6+M6，语言项被录成了 6——语言项上限是 5，这是录入越界）。
     * 这里如实返回 16，越界由 {@link #isGcsTotalInRange(int)} 判定并交 DQ 打标。
     * 若在此处静默改成 15，源数据缺陷会被掩盖成"合法值"。
     *
     * @param raw 源值
     * @return 总分；无法解析或运动项缺失时返回 {@code null}
     */
    public static Integer gcsTotal(String raw) {
        GcsCode code = parseGcs(raw);
        return code == null ? null : code.total();
    }

    /** 总分是否在理论范围 3–15 内 */
    public static boolean isGcsTotalInRange(int total) {
        return total >= GcsCode.MIN_TOTAL && total <= GcsCode.MAX_TOTAL;
    }

    /**
     * 解析纯数值形态（RASS / CPOT / YYNSPF 等）。
     *
     * <p>RASS 取值 −5..4，负号必须保留；用 {@code Integer.parseInt} 而非
     * 先取绝对值，否则 −1 会变成 1，镇静深度直接反向。
     *
     * @param raw 源值
     * @return 数值；非纯整数返回 {@code null}
     */
    public static Integer parsePlainInt(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (!PLAIN_INT.matcher(s).matches()) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            // 超长数字串（如 30 位）会溢出，按无法解析处理
            return null;
        }
    }

    /**
     * CAM-ICU 谵妄评估的布尔结果。
     *
     * <p>实测取值只有三种：{@code 无谵妄}(67,236)、{@code 谵妄}(1,107)、
     * {@code 谵妄存在}(1)、{@code 0}(2)。后两者是把同一个概念换了种写法，
     * 若只认 {@code 谵妄} 两个字，会漏掉那 1 条明确写着"谵妄存在"的记录。
     *
     * @param raw 源值
     * @return {@code TRUE}=谵妄阳性、{@code FALSE}=阴性；无法判定返回 {@code null}
     */
    public static Boolean camDelirium(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.contains("无谵妄") || s.contains("未谵妄")) {
            return Boolean.FALSE;
        }
        if (s.contains("谵妄存在") || s.contains("谵妄")) {
            return Boolean.TRUE;
        }
        // "0" 在源里出现 2 次，既可能表示阴性也可能表示未填，无法判定
        return null;
    }
}

package com.ccr.core;

import java.math.BigDecimal;

/**
 * 一条检验结果的解析产物（对应 {@code fact_lab} 的
 * {@code raw_value / item_value / comparator / parse_status} 四列，方案 §4.4 规则 2/3）。
 * <p>
 * <b>为什么不是一个 {@code BigDecimal}：</b>原始值里的 {@code <0.01} 有两层信息，
 * 「数值 0.01」和「它其实是上界」缺一不可。只留数值等于宣称精确测到 0.01；
 * 只留文本则数值彻底不可用。故本类型同时保留原值、数值、关系符与解析状态，
 * 四者各自独立入库。
 * <p>
 * <b>设计原则：永不抛异常，永不丢弃。</b>无法解析时 {@code itemValue} 为 null、
 * 状态标为非 {@link LabParseStatus#NUMERIC}，而 {@link #rawValue()} 始终是源值原文。
 * 方案 §4.4 规则 3 明确「不在源侧丢弃」——丢弃发生在源侧就无法追回了。
 *
 * @param rawValue   源值原文，未经修剪（审计需要原样），可为 null
 * @param itemValue  数值部分，null 表示没有可用数值
 * @param comparator 关系符，null 表示无符号（精确值或非数值）
 * @param parseStatus 解析状态，永不为 null
 */
public record LabValue(
        String rawValue,
        BigDecimal itemValue,
        LabComparator comparator,
        LabParseStatus parseStatus
) {

    /**
     * {@code fact_lab.item_value} 的目标列是 {@code DECIMAL(12,4)}。
     * <p>
     * 总位数 12、小数 4 位 ⇒ 整数部分最多 8 位。这两个常量是
     * {@link LabParseStatus#OVERFLOW_RANGE} 与 {@link LabParseStatus#OVERFLOW_SCALE}
     * 的判定依据，写在这里而不是散落在解析代码里，是为了让"目标列改宽度"时
     * 只需要改一处，且测试能直接引用同一对常量。
     */
    public static final int MAX_INTEGER_DIGITS = 8;
    public static final int MAX_FRACTION_DIGITS = 4;

    /**
     * 严格十进制格式。
     * <p>
     * <b>刻意不用宽松正则</b>（如 {@code [0-9.]+}）：那会接受 {@code "1.2.3"}，
     * 而 {@code BigDecimal} 只吃掉前半截 {@code 1.2}，剩下 {@code .3} 被忽略——
     * 数值被静默改写且无任何痕迹。方案 §4.4 规则 3 点名禁止这种写法。
     * <p>
     * 接受的形式（<b>就这几种</b>）：
     * <ul>
     *   <li>{@code 12}、{@code -12}、{@code +12} —— 整数</li>
     *   <li>{@code 1.5}、{@code -1.5} —— 带整数部分的小数</li>
     *   <li>{@code .5}、{@code -.5} —— 省略整数部分的小数</li>
     * </ul>
     * 明确<b>不接受</b>（会落到 {@link LabParseStatus#TEXT} 并原样保留）：
     * <ul>
     *   <li>{@code 1.} —— 尾随小数点，形式不完整（不是 1.0 的标准写法）</li>
     *   <li>{@code 1,234.5} —— 千分位逗号，逗号在部分区域是小数点，有歧义</li>
     *   <li>{@code 1.2E3} —— 科学计数法，LIS 结果列不属于"十进制格式"</li>
     *   <li>{@code 1.2.3} —— 多个小数点</li>
     *   <li>{@code 0.5-1.5} —— 区间，属参考范围而非结果</li>
     * </ul>
     */
    static final java.util.regex.Pattern DECIMAL =
            java.util.regex.Pattern.compile("[+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)");

    /** 前置关系符，含全角变体；{@code <=} 必须排在 {@code <} 之前，否则只会吃掉一个字符 */
    private static final java.util.regex.Pattern LEADING_COMPARATOR =
            java.util.regex.Pattern.compile("^(<=|>=|<|>|\u2264|\u2265)");

    /** 不带关系符的精确数值 */
    public static LabValue numeric(String raw, BigDecimal value) {
        return new LabValue(raw, value, null, LabParseStatus.NUMERIC);
    }

    /**
     * 解析源值。
     * <p>
     * 解析顺序固定：空 → 关系符 → 数值 → 失败。顺序本身就是语义：
     * 先剥离关系符再判数值，才能让 {@code <0.01} 既拿到 0.01 又留住方向。
     *
     * @param raw 源值，可为 null
     * @return 解析结果，永不抛异常
     */
    public static LabValue parse(String raw) {
        if (raw == null) {
            return new LabValue(null, null, null, LabParseStatus.EMPTY);
        }
        // 原值按原样保留（含空格）：审计要看的就是源里到底写了什么。
        // 但判定与解析走 trim 后的副本——"  1.23  " 与 "1.23" 语义相同，
        // 不能因为源侧多两个空格就判成文本。
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return new LabValue(raw, null, null, LabParseStatus.EMPTY);
        }

        LabComparator comparator = null;
        String body = trimmed;
        var m = LEADING_COMPARATOR.matcher(trimmed);
        if (m.find()) {
            comparator = switch (m.group(1)) {
                case "<" -> LabComparator.LT;
                case "<=", "\u2264" -> LabComparator.LTE;
                case ">" -> LabComparator.GT;
                default -> LabComparator.GTE;   // >= 或 ≥
            };
            body = trimmed.substring(m.end()).trim();
        }

        // 关系符后面必须紧跟一个合法数值；只有 "<" 而没有数字仍属文本
        if (!DECIMAL.matcher(body).matches()) {
            return new LabValue(raw, null, null, LabParseStatus.TEXT);
        }

        BigDecimal value;
        try {
            value = new BigDecimal(body);
        } catch (NumberFormatException e) {
            // 正则已挡住绝大多数畸形输入，这里兜住极长数字串等极端情况
            return new LabValue(raw, null, null, LabParseStatus.TEXT);
        }

        // 判据与观察项共用一份实现（DecimalFit）：两个 item_value 是同一个列定义，
        // 判据各写一遍的话，改列宽时只有一处会被改到，另一处会在半年后的
        // 一次补数里以 Error 1264 的形式暴露（2026-11-10 就发生过）。
        //
        // 注意判据内部先去尾随零再判小数位：LIS 常把 5 补成 "5.0000"，
        // 按字面小数位判会把大量正常值误判成 OVERFLOW_SCALE。
        // 这一步不改变数值，只改变「是否无损可存」的结论。
        DecimalFit.Verdict fit = DecimalFit.check(value,
                MAX_INTEGER_DIGITS + MAX_FRACTION_DIGITS, MAX_FRACTION_DIGITS);
        if (fit == DecimalFit.Verdict.OVERFLOW_SCALE) {
            return new LabValue(raw, value, comparator, LabParseStatus.OVERFLOW_SCALE);
        }
        if (fit == DecimalFit.Verdict.OVERFLOW_RANGE) {
            return new LabValue(raw, value, comparator, LabParseStatus.OVERFLOW_RANGE);
        }

        LabParseStatus status = comparator == null
                ? LabParseStatus.NUMERIC
                : (comparator == LabComparator.LT || comparator == LabComparator.LTE
                        ? LabParseStatus.BELOW_LIMIT
                        : LabParseStatus.ABOVE_LIMIT);
        return new LabValue(raw, value, comparator, status);
    }

    /** 数值是否可无损写入 {@code DECIMAL(12,4)} */
    public boolean storable() {
        return itemValue != null && parseStatus.storable();
    }

    /**
     * 唯一可以写入 {@code fact_lab.item_value} 的数值出口。
     * <p>
     * <b>为什么不能直接用 {@link #itemValue()}：</b>溢出时本类刻意保留原始数值
     * （追溯需要看到源里到底写了多少位），但那个值<b>装不进</b> {@code DECIMAL(12,4)}。
     * 若 ETL 图省事直接写 {@code itemValue}，数据库会静默截断——
     * {@code 0.123456} 变成 {@code 0.1235}，数值被改了且不留任何痕迹。
     * 这正是方案反复记录的那类失效。
     * <p>
     * 因此可写入路径与可追溯路径分开：本方法在不可存时返回 null，
     * {@link #itemValue()} 始终返回原始数值供诊断。
     * 入库代码应当只用本方法。
     */
    public BigDecimal storableValue() {
        return storable() ? itemValue : null;
    }

    /** 是否一次精确测量（有界值不算） */
    public boolean exact() {
        return itemValue != null && parseStatus.exact();
    }

    /**
     * 文本结果的原值，用于写入 {@code item_json_value}。
     * <p>
     * 只对 {@link LabParseStatus#TEXT} 返回内容：阳性/阴性这类结果必须原样保留，
     * 否则「文本型检验」在库里等于不存在。数值型返回 null，避免同一信息写两处。
     */
    public String textValue() {
        return parseStatus == LabParseStatus.TEXT ? rawValue : null;
    }
}

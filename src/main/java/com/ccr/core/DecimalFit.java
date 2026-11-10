package com.ccr.core;

import java.math.BigDecimal;

/**
 * {@code DECIMAL(p,s)} 列的可存性判定。
 *
 * <p><b>为什么必须有一层判定，而不是交给数据库：</b>源库的值列全是
 * {@code varchar}，长度上限 500，里面什么都可能有——实测就有
 * {@code oi_cvp=22222222222222222}（17 位）与一条 300 多位数字串。
 * 这些值写进 {@code DECIMAL(12,4)} 时 JDBC 报 Error 1264
 * {@code Out of range value for column 'item_value'}，
 * 而报错发生在 {@code executeBatch()}——<b>整批回滚、装载任务直接死掉</b>。
 * 2026-11-10 的那次补数就是这样在 2,652,361 行处失败的，跑了 64 分钟。
 *
 * <p>一个值脏掉不该让整批数据进不来。判据放在这里，坏值在入仓前就被识别，
 * 按各表的既有口径处理（见各 mapper），批次继续跑。
 *
 * <p><b>为什么判据要抽出来而不是各表各写一遍：</b>两张表的{@code item_value}
 * 是同一个列定义，同一个判据写两遍，改列宽时就只有一处被改到——
 * 而另一处会以「Error 1264」的形式在半年后的一次补数里暴露。
 * {@link LabValue} 早在检验侧实现了同一套判据（{@code OVERFLOW_RANGE} /
 * {@code OVERFLOW_SCALE}），只是当时没有复用；本类把它的算法原样提出，
 * 供两侧共用。
 *
 * <p><b>判据本身按位数算，不按数值比大小：</b>{@code 99999999.9999} 与
 * {@code 1E+8} 数值相等，但前者可存、后者整数位超一位。用
 * {@code precision() - scale()} 判整数位，用 {@code scale()} 判小数位，
 * 与 DDL 的语义一一对应。
 */
final class DecimalFit {

    /** 判定结果 */
    enum Verdict {
        /** 原样可存 */
        OK,
        /** 整数位超出列宽，无法存进该列（截断会改变数量级，任何情况下都不允许） */
        OVERFLOW_RANGE,
        /** 小数位超出列宽，存进去会被数据库四舍五入——静默改值 */
        OVERFLOW_SCALE
    }

    private DecimalFit() {
    }

    /**
     * 处置口径：数值列置空、原文落到文本列。
     *
     * <p>观测 / 血气 / 出入量 / 用药四张表是同一个做法，措辞只写在这里，
     * 免得同一句话在四个类里慢慢变成四个版本。
     */
    static final String KEEP_RAW = "数值列置空，原文保留在 item_json_value";

    /**
     * 判定一个值能否原样存进 {@code DECIMAL(precision, fraction)}。
     *
     * @param value    待判定的值，{@code null} 视为可存（空值不需要宽度）
     * @param precision 总位数（DDL 里的 p）
     * @param fraction  小数位数（DDL 里的 s）
     */
    static Verdict check(BigDecimal value, int precision, int fraction) {
        if (value == null) {
            return Verdict.OK;
        }
        // 先去掉尾随零：LIS 常把 5 补成 "5.0000"，按字面小数位判会把大量正常值
        // 误判成 OVERFLOW_SCALE。stripTrailingZeros 不改变数值，只改变"是否无损可存"。
        BigDecimal normalized = value.stripTrailingZeros();
        // scale 可能为负（如 1E+10 的 scale 是 -10），此时整数位 = precision - scale
        int fractionDigits = Math.max(0, normalized.scale());
        int integerDigits = normalized.precision() - normalized.scale();
        if (fractionDigits > fraction) {
            return Verdict.OVERFLOW_SCALE;
        }
        if (integerDigits > precision - fraction) {
            return Verdict.OVERFLOW_RANGE;
        }
        return Verdict.OK;
    }

    /**
     * 一句话说明为什么不收这个值，用于隔离/DQ 记录。
     *
     * <p>值本身要截短：脏值可以长到 300 多位，原样拼进报文会把一条日志刷满，
     * 而排查需要的信息只有"它长什么样、有多少位"。
     *
     * @param disposition 本层怎么处置的（如「数值列置空，原文保留在 item_json_value」
     *                    或「整行隔离」）。<b>必须由调用方给</b>：同一个判据在不同表上
     *                    处置不同——观测/血气/出入量/用药是置空数值列、留原文，
     *                    修订层与评分是隔离/置空。写在判据里就会出现「隔离的报文
     *                    告诉读者去文本列找原文」，而那张表根本没有这一列。
     */
    static String describe(String column, BigDecimal value, int precision, int fraction,
                           Verdict verdict, String disposition) {
        String shown = value == null ? "null" : abbreviate(value.toPlainString());
        String limit = "DECIMAL(" + precision + "," + fraction + ")：整数位最多 "
                + (precision - fraction) + " 位、小数位最多 " + fraction + " 位";
        String why = switch (verdict) {
            case OVERFLOW_RANGE -> column + "=" + shown + " 的整数位超出 " + limit
                    + "，入库会报 Error 1264 并整批回滚";
            case OVERFLOW_SCALE -> column + "=" + shown + " 的小数位超出 " + limit
                    + "，入库会被静默四舍五入";
            case OK -> "";
        };
        if (why.isEmpty()) {
            return "";
        }
        return why + "；处置：" + disposition;
    }

    /** 长数字串只留头尾，长度与规模都还能看出来 */
    static String abbreviate(String raw) {
        if (raw == null || raw.length() <= 28) {
            return raw;
        }
        return raw.substring(0, 18) + "…(" + raw.length() + " 字符)…"
                + raw.substring(raw.length() - 6);
    }
}

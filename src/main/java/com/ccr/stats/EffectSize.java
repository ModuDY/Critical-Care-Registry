package com.ccr.stats;

import java.util.List;

/**
 * 组间可比性指标：标准化差异（SMD）与均值的置信区间。
 *
 * <p><b>为什么 Table 1 要同时给 p 值和 SMD。</b>p 值随样本量增大而变小：
 * 6,000 例时，年龄差 0.5 岁也可能 p &lt; 0.05，但那不具临床意义。
 * SMD 与样本量无关，是「两组到底像不像」的直接度量。
 * 近年期刊（尤其 STROBE 相关）普遍要求基线表并列两者，
 * 只给 p 值的表会被要求补充。
 *
 * <p><b>SMD 的方向约定：始终用 |SMD|</b>。正负号取决于哪组做分子，
 * 而「对照组是谁」在不同表里可能相反；给绝对值避免读者误解方向。
 * 判断可比性用 <b>0.1</b> 阈值（Austin PC 2011 的通行建议）。
 */
public final class EffectSize {

    /** SMD 可比性阈值。超过它即视为「两组在该变量上不平衡」 */
    public static final double SMD_BALANCED = 0.1;

    private EffectSize() {
    }

    /**
     * SMD 结果。
     *
     * @param value  |SMD|，不可计算时为 null（绝不填 0——0 表示「完全平衡」，
     *               而 null 表示「算不出来」，两者临床含义相反）
     * @param note   计算说明或不可计算的原因
     */
    public record Smd(Double value, String note) {

        public static Smd none(String note) {
            return new Smd(null, note);
        }

        public boolean computed() {
            return value != null;
        }

        /** 是否在可比范围内 */
        public boolean balanced() {
            return value != null && value < SMD_BALANCED;
        }

        public String format() {
            return value == null ? "—" : String.format("%.3f", value);
        }
    }

    /**
     * 连续变量的 SMD。
     *
     * <p>公式（Austin 2011，分母用<b>合并标准差</b>）：
     * <pre>
     *   SMD = |mean1 - mean2| / sqrt((s1² + s2²) / 2)
     * </pre>
     *
     * <p><b>不用「对照组的 SD」做分母</b>。那种做法在两组 SD 差异较大时
     * 会让 SMD 剧烈波动；合并 SD 在两组样本量不等时更稳。
     * 若两组 SD 都为 0（常数序列），SMD 无定义——此时若均值相同，
     * 差异为 0，可记为 0；若均值不同，差异是「无限」，必须记为不可计算
     * 并在 note 里说明，而不是给一个巨大的数字。
     */
    public static Smd continuous(List<Double> g1, List<Double> g2,
                                 double mean1, double sd1,
                                 double mean2, double sd2) {
        if (g1 == null || g2 == null || g1.isEmpty() || g2.isEmpty()) {
            return Smd.none("有一组无有效值");
        }
        if (g1.size() < 2 || g2.size() < 2) {
            return Smd.none("每组至少 2 例才能计算合并标准差");
        }
        double pooled = Math.sqrt((sd1 * sd1 + sd2 * sd2) / 2.0);
        if (pooled == 0) {
            if (mean1 == mean2) {
                return new Smd(0.0, "两组方差均为 0 且均值相同");
            }
            return Smd.none("两组方差均为 0 但均值不同，SMD 趋于无穷，无法给出有限值");
        }
        double v = Math.abs(mean1 - mean2) / pooled;
        return new Smd(v, "合并标准差为分母（Austin 2011 口径）");
    }

    /**
     * 二分类变量的 SMD。
     *
     * <p>公式（Austin 2011，用比例而非 SD）：
     * <pre>
     *   SMD = |p1 - p2| / sqrt((p1(1-p1) + p2(1-p2)) / 2)
     * </pre>
     *
     * <p><b>p 全为 0 或全为 1 时无定义</b>：此时两组都「没有该事件」，
     * 差异为 0，可记 0；若一组 0 一组 1，则趋于无穷，记为不可计算。
     */
    public static Smd binary(int n1, int event1, int n2, int event2) {
        if (n1 <= 0 || n2 <= 0) {
            return Smd.none("有一组例数为 0");
        }
        double p1 = (double) event1 / n1;
        double p2 = (double) event2 / n2;
        double pooled = Math.sqrt((p1 * (1 - p1) + p2 * (1 - p2)) / 2.0);
        if (pooled == 0) {
            if (p1 == p2) {
                return new Smd(0.0, "两组比例均为 0 或均为 1，差异为 0");
            }
            return Smd.none("两组比例分别为 0 与 1，SMD 趋于无穷，无法给出有限值");
        }
        double v = Math.abs(p1 - p2) / pooled;
        return new Smd(v, "按比例计算（Austin 2011 口径）");
    }

    /**
     * 多分类变量（&gt;2 类）的 SMD：按「每个类别 vs 其余」逐类计算，
     * 取<b>最大值</b>报告。
     *
     * <p>多分类没有单一 SMD 定义。常见做法有两种：逐类报告，
     * 或取最大值汇总。这里取最大值是因为 Table 1 通常一行一个变量，
     * 逐类展开会让行数爆炸；而最大值能回答「这个变量上最不平衡的是哪一类」。
     * 各分类的明细仍随结果返回，需要时可展开。
     */
    public static Smd categoricalMax(int[] counts1, int[] counts2) {
        if (counts1 == null || counts2 == null || counts1.length != counts2.length) {
            return Smd.none("两组类别数不一致或为空");
        }
        int total1 = 0;
        int total2 = 0;
        for (int i = 0; i < counts1.length; i++) {
            total1 += counts1[i];
            total2 += counts2[i];
        }
        if (total1 == 0 || total2 == 0) {
            return Smd.none("有一组无有效例数");
        }
        double max = 0;
        boolean any = false;
        for (int i = 0; i < counts1.length; i++) {
            Smd one = binary(total1, counts1[i], total2, counts2[i]);
            if (one.computed()) {
                any = true;
                max = Math.max(max, one.value());
            }
        }
        if (!any) {
            return Smd.none("所有类别均无法计算 SMD（某类在一组中占比为 0 而另一组为 100%）");
        }
        return new Smd(max, "多分类取各「类别 vs 其余」二分类 SMD 的最大值");
    }

    // ---------- 置信区间 ----------

    /**
     * 一次区间估计的结果。
     *
     * @param lower 下限
     * @param upper 上限
     * @param level 置信水平（如 0.95）
     */
    public record Interval(double lower, double upper, double level) {
        public Interval {
            if (lower > upper) {
                throw new IllegalArgumentException(
                        "区间下限(" + lower + ") 不应大于上限(" + upper + ")");
            }
            if (level <= 0 || level >= 1) {
                throw new IllegalArgumentException("置信水平必须在 (0,1)，实际 " + level);
            }
        }

        public String format() {
            return String.format("[%.2f, %.2f]", lower, upper);
        }
    }

    /**
     * 均值的 95% 置信区间：mean ± t_{1-α/2, n-1} × SE。
     *
     * <p><b>必须用 t 分布而不是 1.96。</b>n 较小时（Table 1 的分组常在 20–60 例），
     * 用 1.96 会让区间系统性偏窄，而窄区间看起来更「确定」，
     * 是虚假精确。
     */
    public static Interval meanCi95(List<Double> values, double mean, double sd) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("无有效值时不存在置信区间");
        }
        int n = values.size();
        if (n < 2) {
            throw new IllegalArgumentException("n=1 时无法估计标准差，置信区间不存在");
        }
        double se = sd / Math.sqrt(n);
        double t = Distributions.tInverseTwoTail(0.05, n - 1);
        return new Interval(mean - t * se, mean + t * se, 0.95);
    }

    /**
     * 比例（二项）的 95% 置信区间，Wilson 得分区间。
     *
     * <p><b>不用 Wald 区间（p̂ ± 1.96×sqrt(p̂(1-p̂)/n)）。</b>
     * Wald 在 p̂ 接近 0 或 1 时退化：事件数 0 时区间宽度为 0，
     * 意味着「我确信发生率就是 0」，这是明显错误的结论。
     * 而 ICU 数据里「某并发症 0 例」非常常见。
     * Wilson 区间在极端比例下仍给出合理宽度，是当前推荐口径。
     */
    public static Interval proportionCi95(int events, int n) {
        if (n <= 0) {
            throw new IllegalArgumentException("n 必须 > 0，实际 " + n);
        }
        if (events < 0 || events > n) {
            throw new IllegalArgumentException("事件数必须在 [0,n]，实际 " + events + "/" + n);
        }
        double z = 1.959963984540054;   // Φ⁻¹(0.975)
        double p = (double) events / n;
        double denom = 1.0 + z * z / n;
        double center = (p + z * z / (2.0 * n)) / denom;
        double margin = z * Math.sqrt(p * (1 - p) / n + z * z / (4.0 * n * n)) / denom;
        double lo = Math.max(0.0, center - margin);
        double hi = Math.min(1.0, center + margin);
        return new Interval(lo, hi, 0.95);
    }
}

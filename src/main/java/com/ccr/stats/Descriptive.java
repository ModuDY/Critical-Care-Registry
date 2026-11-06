package com.ccr.stats;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 描述统计：均值/标准差/中位数/四分位数/最值，以及正态性判断。
 *
 * <p><b>为什么「正态性判断」必须在这里，而不是让调用方自己决定。</b>
 * Table 1 的核心惯例是：连续变量按分布选描述方式与检验方法
 * （正态给 mean±SD + t 检验，偏态给 median[IQR] + 秩和检验）。
 * 如果调用方（前端、页面配置）各自决定，同一次队列会出现
 * 「年龄用均值、LOS 用中位数、SOFA 又用均值」的混乱，
 * 而审稿人只看到一张表，无从判断这些选择是否一致。
 *
 * <p>因此本类把「描述方式 + 检验方法」绑定在一起输出，
 * 让口径只有一处决定。
 *
 * <p><b>舍入只在最后一刻做</b>。中间全程用 double，导出时才按精度格式化。
 * 提前舍入会让 mean±SD 与 median[IQR] 在同一列里出现不同的有效位，
 * 而且 IQR 用舍入后的分位数计算会累积误差。
 */
public final class Descriptive {

    private Descriptive() {
    }

    /**
     * 连续变量的描述结果。
     *
     * @param n       非缺失值个数
     * @param missing 缺失值个数（不是 0 时必须在报表里显式写出）
     * @param mean    均值
     * @param sd      标准差（样本，n-1 分母）
     * @param median  中位数
     * @param q1      第一四分位数（线性插值）
     * @param q3      第三四分位数
     * @param min     最小值
     * @param max     最大值
     * @param normal  是否满足正态性判据（见 {@link #looksNormal}）
     */
    public record Continuous(
            int n,
            int missing,
            double mean,
            double sd,
            double median,
            double q1,
            double q3,
            double min,
            double max,
            boolean normal
    ) {
        public Continuous {
            if (n < 0 || missing < 0) {
                throw new IllegalArgumentException("计数不能为负: n=" + n + ", missing=" + missing);
            }
            if (n > 0) {
                if (Double.isNaN(mean) || Double.isInfinite(mean)) {
                    throw new IllegalArgumentException("均值非法: " + mean);
                }
                if (sd < 0) {
                    throw new IllegalArgumentException("标准差不能为负: " + sd);
                }
                if (q1 > q3) {
                    throw new IllegalArgumentException("Q1(" + q1 + ") 不应大于 Q3(" + q3 + ")");
                }
            }
        }

        /** 是否完全不可计算（全缺失） */
        public boolean allMissing() {
            return n == 0;
        }

        /** 论文格式：正态用 mean±SD，偏态用 median [Q1, Q3] */
        public String format() {
            if (n == 0) {
                return "—";
            }
            if (normal) {
                return round(mean) + " ± " + round(sd);
            }
            return round(median) + " [" + round(q1) + ", " + round(q3) + "]";
        }

        private static String round(double v) {
            return String.format("%.1f", v);
        }
    }

    /**
     * 分类变量的一个类别计数。
     *
     * <p>{@code n} 是该类别的例数，{@code pct} 是该类别占非缺失总数的百分比。
     * <b>百分比的分母是「非缺失」而不是「全体」</b>：把缺失当一类计入分母
     * 会让每一类的百分比都偏小，而表里看不出原因。
     */
    public record Category(String label, int n, double pct) {
        public Category {
            if (n < 0) {
                throw new IllegalArgumentException("类别计数不能为负: " + n);
            }
            if (pct < 0 || pct > 100) {
                throw new IllegalArgumentException("百分比越界: " + pct);
            }
        }

        public String format() {
            return n + " (" + String.format("%.1f", pct) + "%)";
        }
    }

    /**
     * 分类变量的描述结果。
     *
     * @param categories 按标签排序的类别（排序而非按频次，避免两组的顺序不一致）
     * @param missing    缺失个数
     */
    public record Categorical(List<Category> categories, int missing) {
        public Categorical {
            categories = categories == null ? List.of() : List.copyOf(categories);
        }

        public int total() {
            return categories.stream().mapToInt(Category::n).sum();
        }
    }

    // ---------- 连续变量 ----------

    /**
     * 计算连续变量的描述统计。
     *
     * <p>入参允许 {@code null}（代表缺失），不要求调用方预先剔除：
     * 剔除逻辑与缺失计数必须放在同一处，否则容易出现
     * 「界面显示 n=100 而实际用了 98 个值」这类对不上的情况。
     *
     * @param values 原始值，可含 null
     * @param isInteger 该变量是否只能取整数（决定正态判据是否放宽，见下）
     */
    public static Continuous describeContinuous(List<Double> values, boolean isInteger) {
        if (values == null) {
            throw new IllegalArgumentException("values 不能为 null，空列表表示无数据");
        }
        List<Double> clean = new ArrayList<>();
        int missing = 0;
        for (Double v : values) {
            if (v == null || Double.isNaN(v)) {
                missing++;
            } else if (Double.isInfinite(v)) {
                // 无穷值不可能来自合法测量，视为缺失而不是丢弃静默
                missing++;
            } else {
                clean.add(v);
            }
        }
        int n = clean.size();
        if (n == 0) {
            return new Continuous(0, missing, 0, 0, 0, 0, 0, 0, 0, false);
        }
        Collections.sort(clean);

        double sum = 0;
        for (double v : clean) {
            sum += v;
        }
        double mean = sum / n;

        // 样本标准差（n-1）。n=1 时无定义，记 0 并在报表里显示为「—」（见 format）
        double sd = 0;
        if (n > 1) {
            double ss = 0;
            for (double v : clean) {
                double d = v - mean;
                ss += d * d;
            }
            sd = Math.sqrt(ss / (n - 1));
        }

        double median = quantile(clean, 0.5);
        double q1 = quantile(clean, 0.25);
        double q3 = quantile(clean, 0.75);

        boolean normal = looksNormal(clean, isInteger);

        return new Continuous(n, missing, mean, sd, median, q1, q3,
                clean.get(0), clean.get(n - 1), normal);
    }

    /**
     * 分位数，线性插值（等同 R 的 type=7，即默认的 {@code quantile()}）。
     *
     * <p><b>不用「取最近秩」</b>：秩方法在 n 较小时 Q1/Q3 会明显跳变，
     * 而 R、SPSS、Python(numpy 默认) 都是插值，对不上就无法与
     * 使用者的既有分析脚本核对数字。
     *
     * @param sorted 已升序排列的非缺失值，长度 ≥ 1
     */
    public static double quantile(List<Double> sorted, double p) {
        if (sorted == null || sorted.isEmpty()) {
            throw new IllegalArgumentException("quantile 要求非空列表");
        }
        if (p < 0 || p > 1) {
            throw new IllegalArgumentException("分位点必须在 [0,1]，实际 " + p);
        }
        int n = sorted.size();
        if (n == 1) {
            return sorted.get(0);
        }
        double h = (n - 1) * p;
        int lo = (int) Math.floor(h);
        int hi = (int) Math.ceil(h);
        if (lo == hi) {
            return sorted.get(lo);
        }
        double frac = h - lo;
        return sorted.get(lo) * (1 - frac) + sorted.get(hi) * frac;
    }

    /**
     * 正态性判据：偏度 + 峰度的组合判据（而非 Shapiro-Wilk）。
     *
     * <p><b>为什么不用 Shapiro-Wilk。</b>它的实现需要专门的近似系数表，
     * 自写容易出错；而且它在 n &gt; 50 时对微小偏离过度敏感——
     * 真实临床数据几乎总是「不通过」，于是所有变量都被迫用中位数，
     * 反而失去了选择的意义。
     *
     * <p><b>采用的判据</b>（符合常见统计教材与 SPSS Explore 的默认口径）：
     * <ul>
     *   <li>|偏度| ≤ 1 且 |峰度| ≤ 3，视为近似正态</li>
     *   <li>n &lt; 8 时一律判为非正态（样本太小，任何形状判据都不可靠）</li>
     *   <li>整数变量（如评分 0–24）放宽到 |偏度| ≤ 1.5：
     *       离散取值天生有阶梯状分布，用连续判据会误杀</li>
     * </ul>
     *
     * <p>这条判据的产物会**显示在报表里**（{@code normal} 字段随结果返回），
     * 让使用者知道「这张表为什么用中位数」，而不是只能接受。
     */
    static boolean looksNormal(List<Double> sorted, boolean isInteger) {
        int n = sorted.size();
        if (n < 8) {
            return false;
        }
        double mean = 0;
        for (double v : sorted) {
            mean += v;
        }
        mean /= n;
        double m2 = 0;
        double m3 = 0;
        double m4 = 0;
        for (double v : sorted) {
            double d = v - mean;
            m2 += d * d;
            m3 += d * d * d;
            m4 += d * d * d * d;
        }
        m2 /= n;
        m3 /= n;
        m4 /= n;
        if (m2 == 0) {
            // 全部同值：常数序列，视为正态（不产生无意义的偏度爆炸）
            return true;
        }
        double sd = Math.sqrt(m2);
        double skew = m3 / (sd * sd * sd);
        double kurt = m4 / (m2 * m2) - 3.0;

        double skewLimit = isInteger ? 1.5 : 1.0;
        return Math.abs(skew) <= skewLimit && Math.abs(kurt) <= 3.0;
    }

    // ---------- 分类变量 ----------

    /**
     * 计算分类变量的描述统计。
     *
     * <p><b>类别顺序按标签自然序排列，不按频次。</b>若按频次排序，
     * 两组各自的「最常见类别」会跑到第一行，同一个变量的两列顺序可能相反，
     * 读者会误以为第一行对应同一个类别。
     *
     * <p>空字符串与 {@code null} 一律计为缺失：源系统常把「未填」写成空串，
     * 把它当成一个独立类别会在表里出现一个没有名字的行。
     */
    public static Categorical describeCategorical(List<String> values) {
        if (values == null) {
            throw new IllegalArgumentException("values 不能为 null，空列表表示无数据");
        }
        List<String> labels = new ArrayList<>();
        int missing = 0;
        for (String v : values) {
            if (v == null || v.isBlank()) {
                missing++;
            } else {
                labels.add(v.trim());
            }
        }
        Collections.sort(labels);
        int total = labels.size();
        if (total == 0) {
            return new Categorical(List.of(), missing);
        }
        List<Category> out = new ArrayList<>();
        int i = 0;
        while (i < total) {
            String label = labels.get(i);
            int j = i;
            while (j < total && labels.get(j).equals(label)) {
                j++;
            }
            int cnt = j - i;
            out.add(new Category(label, cnt, cnt * 100.0 / total));
            i = j;
        }
        return new Categorical(out, missing);
    }
}

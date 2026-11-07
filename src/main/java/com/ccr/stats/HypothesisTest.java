package com.ccr.stats;

import java.util.ArrayList;
import java.util.List;

/**
 * 组间比较的假设检验：Welch t、Mann-Whitney U、卡方、Fisher 精确检验。
 *
 * <p><b>本类的核心不是「会算 p 值」，而是「选对检验并说清为什么选它」。</b>
 * Table 1 最常见的退稿意见不是算错，而是「连续变量一律用 t 检验，
 * 而数据明显偏态」「卡方期望频数 &lt; 5 仍用卡方」。
 * 因此每个结果都带上 {@link TestResult#method()}，
 * 由代码决定方法并在表里注明，而不是让使用者事后猜。
 *
 * <p><b>方法选择规则（写死在 {@link #choose} 里，不交给调用方）</b>：
 * <ol>
 *   <li>连续变量：两组都判为正态 → Welch t（不假设等方差）；
 *       否则 → Mann-Whitney U</li>
 *   <li>分类变量：任一单元格期望频数 &lt; 5 → Fisher 精确（仅 2×2）；
 *       否则 → 卡方（2×2 时带 Yates 连续性校正）</li>
 *   <li>三组及以上：暂不实现 Kruskal-Wallis / 方差分析，显式返回「不支持」
 *       而不是退回 t 检验两两比较——后者会放大第一类错误且不报错</li>
 * </ol>
 *
 * <p><b>为什么用 Welch 而不是等方差 t。</b>真实临床数据的组间方差常常不等
 * （如死亡组 LOS 方差远大于存活组）。等方差 t 在方差不齐时 p 值偏大或偏小，
 * 而 Welch 在方差相等时与等方差 t 几乎一致，代价只是自由度变成小数。
 */
public final class HypothesisTest {

    /** 期望频数阈值。低于它卡方近似失效，必须改用 Fisher */
    public static final double EXPECTED_MIN = 5.0;

    /** p 值显著性水平（仅用于报表高亮，不参与计算） */
    public static final double ALPHA = 0.05;

    private HypothesisTest() {
    }

    /**
     * 一次检验的结果。
     *
     * <p>{@code statistic} 与 {@code pValue} 在 {@code method=NONE} 时为 null，
     * <b>绝不填 0</b>——p=0 会被读成「极端显著」，而实际含义是「没做检验」。
     *
     * @param method    使用的方法名（面向报表的文字，如 "Welch t"）
     * @param statistic 检验统计量（t / U / χ²）
     * @param df        自由度（U 检验与 Fisher 为 null）
     * @param pValue    双侧 p 值
     * @param note      选择该方法的理由或无法检验的原因
     */
    public record TestResult(
            String method,
            Double statistic,
            Double df,
            Double pValue,
            String note
    ) {
        public static final String NONE = "不适用";

        public static TestResult none(String note) {
            return new TestResult(NONE, null, null, null, note);
        }

        public boolean computed() {
            return !NONE.equals(method);
        }

        public boolean significant() {
            return pValue != null && pValue < ALPHA;
        }

        /** 报表格式：显著的 p 值显示为 &lt;0.001 而不是 0.000 */
        public String formatP() {
            if (pValue == null) {
                return "—";
            }
            if (pValue < 0.001) {
                return "<0.001";
            }
            return String.format("%.3f", pValue);
        }
    }

    // ---------- 连续变量 ----------

    /**
     * 两组连续变量比较，自动选择 Welch t 或 Mann-Whitney U。
     *
     * @param g1      组 1 的非缺失值
     * @param g2      组 2 的非缺失值
     * @param normal1 组 1 是否判为正态（由 {@link Descriptive#describeContinuous} 给出）
     * @param normal2 组 2 是否判为正态
     */
    public static TestResult compareContinuous(
            List<Double> g1, List<Double> g2, boolean normal1, boolean normal2) {
        return compareContinuous(g1, g2, normal1, normal2, 2);
    }

    /**
     * 同上，但可指定每组的最小样本量。
     *
     * <p><b>为什么把阈值做成参数，而不是写成常量。</b>
     * 我最初把「每组至少 {@value #MIN_GROUP_N} 例」直接写死在上面那个重载里，
     * 结果是<b>这一层的通用语义被报表守则污染了</b>：方法选择本身有定义域
     * （n≥2 即可算 Welch），而「小样本的 p 值是否值得写进报表」是<b>报表的决定</b>，
     * 两者不该由同一个函数拍板。改死的代价立刻显现——原有方法选择用例
     * （用 1..7 与 10..70 这类小样本来区分 t 与 U）全部被判「不适用」而变红，
     * 而它们检验的是选择逻辑，与报表无关。
     *
     * <p>因此：本层只保证数学上可算（{@code minN=2}），
     * 报表层显式传 {@link #MIN_GROUP_N} 表达「我不发布不稳定的 p 值」。
     *
     * @param minN 允许计算 p 值的最小每组例数；小于等于 2 表示不设报表级限制
     */
    public static TestResult compareContinuous(
            List<Double> g1, List<Double> g2, boolean normal1, boolean normal2, int minN) {
        if (g1 == null || g2 == null) {
            throw new IllegalArgumentException("两组数据均不能为 null");
        }
        // 【入口统一剔 null，而不是要求调用方先剔】
        // 曾发生过：调用方把带 null 的原始值直接传进来，welchT 内 `for (double x : v)`
        // 对 null 拆箱，抛 NullPointerException，接口 500，报错栈指向 Iterator.next()
        // 而完全指不到调用点，排查代价很高。
        // 缺失值不参与检验是本类天然语义，在这里剔最合理——放在调用方意味着
        // 每个调用点都要重复一遍，漏一处就复发。
        g1 = stripNull(g1);
        g2 = stripNull(g2);
        if (g1.isEmpty() || g2.isEmpty()) {
            return TestResult.none("有一组无有效值，无法比较");
        }
        // 【小样本拒算，不是小样本硬算】
        // 5 例对 145 例时，p 值对单个观测的去留极不稳定（去掉 1 例可让 p 翻倍），
        // 而报表上它和 n=3000 的 p 长得一模一样。给这种 p 值等于给一个
        // 「看起来有依据」的结论。SMD 不受样本量影响，仍照常给出。
        if (minN > 2 && Math.min(g1.size(), g2.size()) < minN) {
            return TestResult.none("较小一组仅 " + Math.min(g1.size(), g2.size())
                    + " 例（阈值 " + minN + "），p 值不稳定故不计算；"
                    + "效应量 SMD 仍给出");
        }
        if (normal1 && normal2) {
            if (g1.size() < 2 || g2.size() < 2) {
                return TestResult.none("正态判据要求每组至少 2 例，实际 "
                        + g1.size() + " / " + g2.size());
            }
            return welchT(g1, g2);
        }
        return mannWhitneyU(g1, g2);
    }

    /**
     * 写进报表的 p 值所需的最小每组例数（报表守则，非统计定理）。
     *
     * <p><b>为什么是 10 而不是 2。</b>数学上 Welch t 在 n≥2 就有定义，
     * 但 n=2 时 t 分布的尾部几乎完全由两个观测决定，p 值没有诊断价值。
     * 取 10 的依据是临床预测模型的常用经验下界，也与本项目要防的具体情形匹配：
     * 评分按完整度过滤后，死亡组常常只剩个位数。
     * 调用方（{@link com.ccr.web.stats.Table1Service}）显式使用此值。
     */
    public static final int MIN_GROUP_N = 10;

    /** 剔除 null 与 NaN。NaN 同样不应参与检验——它有传播性，一个就污染全部结果 */
    static List<Double> stripNull(List<Double> v) {
        List<Double> out = new ArrayList<>(v.size());
        for (Double x : v) {
            if (x != null && !x.isNaN()) {
                out.add(x);
            }
        }
        return out;
    }

    /**
     * Welch 不等方差 t 检验（双侧）。
     *
     * <p>自由度用 Welch–Satterthwaite 公式，结果通常不是整数：
     * <pre>
     *   df = (v1/n1 + v2/n2)² / [ (v1/n1)²/(n1-1) + (v2/n2)²/(n2-1) ]
     * </pre>
     * <b>不能用 n1+n2-2</b>：那正是等方差假设下的自由度，
     * 与「不假设等方差」自相矛盾，且会让 p 值系统性偏小。
     */
    public static TestResult welchT(List<Double> g1, List<Double> g2) {
        int n1 = g1.size();
        int n2 = g2.size();
        double m1 = mean(g1);
        double m2 = mean(g2);
        double v1 = sampleVar(g1, m1);
        double v2 = sampleVar(g2, m2);

        double se2 = v1 / n1 + v2 / n2;
        if (se2 == 0) {
            // 两组都方差为 0：均值完全相同则无差异，不同则差异无限显著
            if (m1 == m2) {
                return new TestResult("Welch t", 0.0, (double) (n1 + n2 - 2), 1.0,
                        "两组方差均为 0 且均值相同");
            }
            return new TestResult("Welch t", null, null, 0.0,
                    "两组方差均为 0，均值不同（数学上 p→0，实际无法给出有限统计量）");
        }
        double t = (m1 - m2) / Math.sqrt(se2);

        double dfNum = se2 * se2;
        double dfDen = 0.0;
        if (n1 > 1) {
            dfDen += (v1 / n1) * (v1 / n1) / (n1 - 1);
        }
        if (n2 > 1) {
            dfDen += (v2 / n2) * (v2 / n2) / (n2 - 1);
        }
        double df = dfDen == 0 ? (double) (n1 + n2 - 2) : dfNum / dfDen;

        double p = Distributions.tTwoTailP(t, df);
        return new TestResult("Welch t", t, df, p,
                "两组均判为正态，故用不等方差 t 检验（自由度按 Welch–Satterthwaite）");
    }

    /**
     * Mann-Whitney U 检验（双侧，正态近似带连续性校正）。
     *
     * <p><b>用正态近似而不是精确枚举</b>：精确算法在样本量 &gt; 20 时
     * 组合数爆炸，需要动态规划或查表；而 Table 1 的分组通常上百例。
     * 正态近似在 n ≥ 8 时已足够准确，且实现可被审查。
     *
     * <p><b>必须做结（tie）校正</b>：临床数据大量重复（如 LOS 取整、评分 0–24），
     * 不做校正会让方差偏小、p 值偏小。校正公式见下方 {@code tieCorrection}。
     *
     * <p><b>连续性校正</b>：μ 与观测值差 0.5，即 |U - μ| - 0.5。这与
     * SPSS 的 "corrected for ties" 输出一致。
     */
    public static TestResult mannWhitneyU(List<Double> g1, List<Double> g2) {
        int n1 = g1.size();
        int n2 = g2.size();
        List<Double> all = new ArrayList<>(n1 + n2);
        all.addAll(g1);
        all.addAll(g2);
        // 排名：升序，结取平均秩
        double[] ranks = new double[all.size()];
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            idx.add(i);
        }
        idx.sort((a, b) -> Double.compare(all.get(a), all.get(b)));
        int i = 0;
        while (i < all.size()) {
            int j = i;
            while (j < all.size()
                    && all.get(idx.get(j)).equals(all.get(idx.get(i)))) {
                j++;
            }
            double avgRank = (i + 1 + j) / 2.0;
            for (int k = i; k < j; k++) {
                ranks[idx.get(k)] = avgRank;
            }
            i = j;
        }
        double r1 = 0;
        for (int k = 0; k < n1; k++) {
            r1 += ranks[k];
        }
        double u1 = r1 - n1 * (n1 + 1) / 2.0;
        double u2 = n1 * n2 - u1;
        double u = Math.min(u1, u2);

        double mu = n1 * n2 / 2.0;

        // 结校正：Σ(t^3 - t) / [N(N-1)]
        double tieSum = 0;
        int n = all.size();
        int p = 0;
        while (p < all.size()) {
            int q = p;
            while (q < all.size()
                    && all.get(idx.get(q)).equals(all.get(idx.get(p)))) {
                q++;
            }
            int t = q - p;
            if (t > 1) {
                tieSum += (double) t * t * t - t;
            }
            p = q;
        }
        double sigma = Math.sqrt(n1 * (double) n2 / 12.0
                * ((n + 1.0) - tieSum / ((double) n * (n - 1.0))));

        if (sigma == 0) {
            return TestResult.none("两组取值完全相同（全部为结），U 检验不可计算");
        }
        double z = (u - mu + 0.5) / sigma;   // 连续性校正：向均值移 0.5
        double pv = 2.0 * Distributions.normalCdf(-Math.abs(z));
        pv = Math.min(1.0, pv);
        return new TestResult("Mann-Whitney U", u, null, pv,
                "至少一组判为非正态，故用秩和检验（带结校正与连续性校正）");
    }

    // ---------- 分类变量 ----------

    /**
     * 两组分类变量比较（2×k 表），自动选择卡方或 Fisher。
     *
     * <p>入参是两个「类别 → 计数」映射，两组的类别集合必须一致
     * （由调用方先用 {@link Descriptive#describeCategorical} 对齐类别）。
     *
     * @param counts1 组 1 各类别计数（按固定类别顺序）
     * @param counts2 组 2 各类别计数
     */
    public static TestResult compareCategorical(int[] counts1, int[] counts2) {
        if (counts1 == null || counts2 == null) {
            throw new IllegalArgumentException("计数数组不能为 null");
        }
        if (counts1.length != counts2.length) {
            throw new IllegalArgumentException(
                    "两组类别数必须一致才能做检验，实际 " + counts1.length + " vs " + counts2.length);
        }
        int k = counts1.length;
        if (k < 2) {
            return TestResult.none("只有 1 个类别，无组间差异可比较");
        }
        int total1 = 0;
        int total2 = 0;
        for (int i = 0; i < k; i++) {
            total1 += counts1[i];
            total2 += counts2[i];
            if (counts1[i] < 0 || counts2[i] < 0) {
                throw new IllegalArgumentException("计数不能为负");
            }
        }
        if (total1 == 0 || total2 == 0) {
            return TestResult.none("有一组无有效例数（合计为 0），无法比较");
        }

        // 期望频数检查：任一单元格期望 < 5 即视为卡方近似失效
        double minExpected = Double.MAX_VALUE;
        for (int i = 0; i < k; i++) {
            double e1 = (double) (counts1[i] + counts2[i]) * total1 / (total1 + total2);
            double e2 = (double) (counts1[i] + counts2[i]) * total2 / (total1 + total2);
            minExpected = Math.min(minExpected, Math.min(e1, e2));
        }

        if (k == 2 && minExpected < EXPECTED_MIN) {
            return fisherExact(counts1[0], counts1[1], counts2[0], counts2[1]);
        }
        if (k > 2 && minExpected < EXPECTED_MIN) {
            // 2×k 表的精确检验需要枚举所有可能表，实现复杂且易错。
            // 显式说明而不是硬套卡方——硬套会让 p 值失真且报表上看不出来。
            return TestResult.none("2×" + k + " 表存在期望频数 " + String.format("%.2f", minExpected)
                    + " < 5，卡方近似不可靠；本版未实现 2×k 精确检验，请合并类别或导出后用 R 计算");
        }
        return chiSquare(counts1, counts2);
    }

    /**
     * 卡方检验，2×2 时带 Yates 连续性校正。
     *
     * <p><b>为什么 2×2 要校正。</b>Yates 校正把每个 |O-E| 减 0.5，
     * 对 2×2 表能降低第一类错误；这与 SPSS 的 "Continuity Correction"
     * 行一致。2×k（k&gt;2）不做校正，因为校正量在多单元格情形没有统一定义，
     * 各种软件口径不一。
     */
    public static TestResult chiSquare(int[] counts1, int[] counts2) {
        int k = counts1.length;
        int total1 = 0;
        int total2 = 0;
        for (int i = 0; i < k; i++) {
            total1 += counts1[i];
            total2 += counts2[i];
        }
        double total = total1 + total2;
        boolean yates = (k == 2);
        double chi2 = 0;
        for (int i = 0; i < k; i++) {
            double r = counts1[i] + counts2[i];
            double e1 = r * total1 / total;
            double e2 = r * total2 / total;
            chi2 += cellChi(counts1[i], e1, yates);
            chi2 += cellChi(counts2[i], e2, yates);
        }
        double df = k - 1;
        double pv = Distributions.chiSquareUpperP(chi2, df);
        String note = yates
                ? "2×2 表，卡方检验带 Yates 连续性校正"
                : "2×" + k + " 表，卡方检验（不校正）";
        return new TestResult("卡方", chi2, df, pv, note);
    }

    private static double cellChi(int observed, double expected, boolean yates) {
        if (expected <= 0) {
            return 0;
        }
        double diff = Math.abs(observed - expected);
        if (yates) {
            diff = Math.max(0, diff - 0.5);
        }
        return diff * diff / expected;
    }

    /**
     * Fisher 精确检验（仅 2×2，双侧）。
     *
     * <p>算法：固定边缘和后，枚举比当前表更极端的所有表，累加概率。
     * 「更极端」的判据用 <b>概率本身</b>（P 值求和方法），
     * 这是 R {@code fisher.test} 与 SPSS 的共同口径。
     *
     * <p>概率用对数伽马计算，避免 200! 上溢。
     */
    public static TestResult fisherExact(int a, int b, int c, int d) {
        if (a < 0 || b < 0 || c < 0 || d < 0) {
            throw new IllegalArgumentException("列联表计数不能为负");
        }
        int n = a + b + c + d;
        if (n == 0) {
            return TestResult.none("2×2 表全为 0，无法检验");
        }
        int r1 = a + b;
        int r2 = c + d;
        int c1 = a + c;
        int c2 = b + d;

        double observed = hyperGeomLogProb(a, r1, c1, n);
        double pTwoSided = 0;
        int lo = Math.max(0, c1 - r2);
        int hi = Math.min(r1, c1);
        double eps = 1e-7;
        for (int x = lo; x <= hi; x++) {
            double lp = hyperGeomLogProb(x, r1, c1, n);
            if (lp <= observed + eps) {
                pTwoSided += Math.exp(lp);
            }
        }
        pTwoSided = Math.min(1.0, pTwoSided);
        return new TestResult("Fisher 精确", null, null, pTwoSided,
                "2×2 表期望频数 < 5，卡方近似不可靠，改用精确检验（概率求和法）");
    }

    /** 超几何分布的对数概率：P(X=x)，边缘和固定 */
    static double hyperGeomLogProb(int x, int row1, int col1, int n) {
        return Distributions.logGamma(row1 + 1)
                - Distributions.logGamma(x + 1)
                - Distributions.logGamma(row1 - x + 1)
                + Distributions.logGamma(n - row1 + 1)
                - Distributions.logGamma(col1 - x + 1)
                - Distributions.logGamma(n - row1 - col1 + x + 1)
                - (Distributions.logGamma(n + 1)
                - Distributions.logGamma(col1 + 1)
                - Distributions.logGamma(n - col1 + 1));
    }

    // ---------- 小工具 ----------

    static double mean(List<Double> v) {
        double s = 0;
        for (double x : v) {
            s += x;
        }
        return s / v.size();
    }

    /** 样本方差（n-1 分母）。n=1 时返回 0 而非 NaN，由调用方按需处理 */
    static double sampleVar(List<Double> v, double mean) {
        if (v.size() < 2) {
            return 0;
        }
        double ss = 0;
        for (double x : v) {
            double d = x - mean;
            ss += d * d;
        }
        return ss / (v.size() - 1);
    }
}

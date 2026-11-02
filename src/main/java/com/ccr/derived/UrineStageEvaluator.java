package com.ccr.derived;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 尿量标准的窗口评估（纯函数，不碰数据库）。
 *
 * <h2>为什么要有这个类</h2>
 *
 * <p>原实现把 {@code URINE_STEP_HOURS=6} 同时当作<b>步长</b>和<b>窗口长度</b>，
 * 于是每个窗口恒为 6 小时。而 {@link KdigoStage#urineStage} 的门槛是：
 * <pre>
 *   1 期：&lt;0.5 ml/kg/h 且 6 ≤ h &lt; 12
 *   2 期：&lt;0.5 ml/kg/h 且 h ≥ 12
 *   3 期：&lt;0.3 ml/kg/h 且 h ≥ 24
 * </pre>
 * 窗口永远 ≤6h，<b>2 期与 3 期在数学上不可达</b>。尿量这一路只能输出 0 期或 1 期，
 * 而它恰恰是 KDIGO 里「少尿型 AKI」的唯一来源。
 *
 * <p><b>为什么一直没被发现：</b>B 院实跑的分期分布是
 * 0 期 2,468 / 1 期 102 / 2 期 21 / 3 期 174，看起来各档齐全。
 * 但那 21 与 174 全部来自<b>肌酐</b>标准，尿量的输出混在其中。
 * 这类「一路静默失效、另一路兜住」的缺陷，只能靠单独测该路才算得出来。
 *
 * <h2>尿量的语义：区间累计量，不是瞬时值</h2>
 *
 * <p>护理记录里每条尿量表示「<b>自上次记录以来</b>尿了多少」，不是「此刻膀胱里有多少」。
 * 这一点决定了所有算法细节：
 * <ul>
 *   <li>一条记录归属的区间是 {@code (上一条时间, 本条时间]}；</li>
 *   <li>速率 = 该条尿量 / 该区间小时数 / 体重；</li>
 *   <li>要证明「持续 ≮W 小时」，必须<b>把连续若干区间累加到</b>总时长 ≥W，
 *       再用累计尿量 / 累计时长求平均速率——而不是用单条记录外推。</li>
 * </ul>
 *
 * <p><b>把累计量当瞬时值会直接算出假性 3 期。</b>例如 6 小时记录一次、每次 180ml，
 * 若当成瞬时值按 24h 窗口求和再除以 24，速率会被稀释成 1/4，
 * 0.5 ml/kg/h 的正常尿量会被算成 0.125 —— 判 3 期。
 * 临床上一个假性 3 期会直接触发 RRT 评估，而这个错误的方向始终是「病情更重」。
 */
public final class UrineStageEvaluator {

    /**
     * 滑动步长：1 小时。
     *
     * <p>步长必须显著小于最短窗口（6h），否则会「跳过」短暂的少尿段。
     * 取 1 小时是因为护理记录本身按小时登记，更细的步长没有数据支撑。
     */
    public static final int STEP_HOURS = 1;

    /**
     * 三个窗口长度，对应 KDIGO 三档时长门槛。
     *
     * <p>6 / 12 / 24 不是随意取值，而是 {@link KdigoStage} 三道门槛的
     * <b>最小可证明长度</b>：用满 6h 的累计证明「持续 6h」，12h 证明 2 期，
     * 24h 证明 3 期。
     */
    public static final int[] WINDOW_HOURS = {6, 12, 24};

    /**
     * 单条记录允许覆盖的最长区间（小时）。超过则整条记录不参与评估。
     *
     * <p><b>这一条防的是「用一条模糊记录撑起长时间跨度」：</b>
     * 若某条记录距离上一条超过 6 小时，那它到底是「这段时间的累计尿量」
     * 还是「某一小时的量、中间漏记了」——<b>数据本身无法区分</b>。
     * 前者可以正常参与计算，后者会把一个小时的量摊到十几个小时上，
     * 速率被稀释成假性少尿。
     *
     * <p>取 6 小时的依据：两院护理记录以 1 小时为主流，也存在 2–6 小时的
     * 集中登记（如夜班补录）。6 小时以上的空白已无法判断是生理性无尿
     * 还是漏记，此时<b>宁可不判</b>——缺失只让分期空着，
     * 误判会让健康人被标成重度 AKI。
     */
    public static final int MAX_INTERVAL_HOURS = 6;

    /**
     * 判定「无尿」的最短时长（小时）。
     *
     * <p>KDIGO 原文的 3 期无尿标准是「无尿 ≥12 小时」。
     * 这里单独识别，因为只靠速率门槛要到 24h 才够 3 期，
     * 会把「12 小时一滴没有」的极重病人误判为 1–2 期。
     */
    public static final int ANURIA_HOURS = 12;

    private static final long HOUR_MS = 3600_000L;

    private UrineStageEvaluator() {
    }

    /** 一次尿量记录：{@code ml} 表示自上次记录以来的累计尿量 */
    public record Point(Instant at, double ml) {
    }

    /**
     * 评估结果。
     *
     * @param stage 最高分期；{@code null} 表示无法判定（没有任何可用区间）
     * @param rate  取得该分期时的 ml/kg/h
     * @param hours 取得该分期时实际覆盖的小时数
     */
    public record Result(Integer stage, Double rate, Double hours) {

        static Result none() {
            return new Result(null, null, null);
        }
    }

    /**
     * 在 {@code [from, to]} 内按三档时长评估，取最重的一档。
     *
     * <p><b>没有任何可用区间时返回 null，不判 0 期。</b>
     * 「没有记录」既可能是真的没尿，也可能是根本没采——后者在监护稀疏的
     * 病人身上非常常见。把两者都当 0 期（正常）会让「没记录」悄悄变成
     * 「尿量正常」，而这个 0 期会直接参与 {@link KdigoStage#combine}
     * 与肌酐标准比较，结论方向偏向「病情更轻」。
     *
     * @param points   该停留的全部尿量记录（顺序无所谓）
     * @param weightKg 体重，必须 > 0
     * @param from     窗口左端（入科，含）
     * @param to       窗口右端（含）
     */
    public static Result worst(List<Point> points, double weightKg, Instant from, Instant to) {
        if (weightKg <= 0) {
            throw new IllegalArgumentException(
                    "体重必须 > 0 才能折算 ml/kg/h，实际: " + weightKg
                    + "。不能用固定体重代入——那会让肥胖患者的少尿被系统性低估。");
        }
        if (from == null || to == null || !from.isBefore(to)) {
            throw new IllegalArgumentException(
                    "评估窗口必须非空且 from < to，实际: " + from + " → " + to);
        }
        if (points == null || points.isEmpty()) {
            return Result.none();
        }

        List<Point> sorted = points.stream()
                .filter(p -> p != null && p.at() != null)
                .sorted((a, b) -> a.at().compareTo(b.at()))
                .toList();
        if (sorted.isEmpty()) {
            return Result.none();
        }

        // 切分为「区间」：每条记录归属于 (上一条时间, 本条时间]。
        // 首条的上一条取入科时间——否则第一条尿量没有归属区间，会被整段丢掉。
        List<Interval> intervals = new ArrayList<>();
        Instant prev = from;
        for (Point p : sorted) {
            Instant at = p.at();
            if (!at.isAfter(prev)) {
                // 同一时点重复记录：无法确定顺序，后者覆盖前者的假设不可靠，跳过
                continue;
            }
            if (at.isAfter(to)) {
                break;
            }
            double hours = Duration.between(prev, at).toMillis() / (double) HOUR_MS;
            intervals.add(new Interval(hours, p.ml()));
            prev = at;
        }

        // 把可用区间切成若干「连续段」。区间过长会打断连续段——
        // 因为无法判断那段空白里究竟发生了什么（见 MAX_INTERVAL_HOURS）。
        // 各段独立评估后取最高分期：段的边界代表数据可信范围的边界，
        // 跨段累加等于默认空白期内也在匀速排尿，那是无支撑的外推。
        List<List<Interval>> runs = new ArrayList<>();
        List<Interval> run = new ArrayList<>();
        for (Interval iv : intervals) {
            if (iv.hours() > MAX_INTERVAL_HOURS) {
                if (!run.isEmpty()) {
                    runs.add(run);
                    run = new ArrayList<>();
                }
                continue;
            }
            run.add(iv);
        }
        if (!run.isEmpty()) {
            runs.add(run);
        }

        Result best = Result.none();
        for (List<Interval> r : runs) {
            Result cur = evaluateRun(r, weightKg);
            if (cur.stage() != null && (best.stage() == null || cur.stage() > best.stage())) {
                best = cur;
            }
        }
        return best;
    }

    /**
     * 在一个连续段内按三档时长评估。
     *
     * <p>用累计时长与累计尿量的前缀和 + 二分定位终点，
     * 使每档评估降到 O(n log n)：6,623 个停留 × 168 个区间 × 3 档，
     * 逐段线性累加会到亿级比较，在这类实例上跑不动。
     */
    private static Result evaluateRun(List<Interval> run, double weightKg) {
        if (run.isEmpty()) {
            return Result.none();
        }
        int n = run.size();
        double[] cumHours = new double[n + 1];
        double[] cumMl = new double[n + 1];
        for (int i = 0; i < n; i++) {
            cumHours[i + 1] = cumHours[i] + run.get(i).hours();
            cumMl[i + 1] = cumMl[i] + run.get(i).ml();
        }

        Integer bestStage = null;
        Double bestRate = null;
        Double bestHours = null;

        for (int need : WINDOW_HOURS) {
            for (int start = 0; start < n; start++) {
                // 找最小的 end，使 [start, end) 的累计时长 ≥ need
                int end = firstIndexWithSpan(cumHours, start, need);
                if (end > n) {
                    break;   // 从 start 起剩余总时长都不够，后面的更不够
                }
                double span = cumHours[end] - cumHours[start];
                double ml = cumMl[end] - cumMl[start];
                double rate = ml / weightKg / span;

                // 无尿识别：区间内累计尿量为 0 且跨度 ≥ ANURIA_HOURS → 3 期
                Double anuria = (ml <= 0 && span >= ANURIA_HOURS) ? span : null;

                Integer s = KdigoStage.urineStage(
                        new KdigoStage.UrineWindow(rate, span, anuria));
                if (s != null && (bestStage == null || s > bestStage)) {
                    bestStage = s;
                    bestRate = rate;
                    bestHours = span;
                }
            }
        }
        return bestStage == null ? Result.none() : new Result(bestStage, bestRate, bestHours);
    }

    /** 返回最小的 {@code end} 使 {@code cum[end]-cum[start] >= need}，不存在则返回 {@code n+1} */
    private static int firstIndexWithSpan(double[] cum, int start, double need) {
        int n = cum.length - 1;
        int lo = start + 1;
        int hi = n;
        int found = n + 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cum[mid] - cum[start] >= need) {
                found = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return found;
    }

    /** 一条尿量记录及其归属区间 */
    private record Interval(double hours, double ml) {
    }
}

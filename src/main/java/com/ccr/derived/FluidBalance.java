package com.ccr.derived;

import java.util.List;

/**
 * 液体平衡（任务 T4.4，课题 2）。
 * <p>
 * <b>口径必须写进 {@code window_rule} 留痕。</b>课题 2 的限制里明确写了：
 * 「研究口径为 ICU 内液体平衡，不代表包括院前和入 ICU 前复苏液体在内的全程液体暴露」。
 * 同一个「72 小时累积平衡」，从入 ICU 起算与从入手术室起算能得出不同结论。
 *
 * <p>本类只做算术，不判断临床意义。所有方法在输入缺失时返回 {@code null}，
 * <b>不返回 0</b>——0 表示「进出恰好相等」，是一个有意义的临床状态，
 * 与「没有记录」完全不是一回事。
 */
public final class FluidBalance {

    private FluidBalance() {
    }

    /**
     * 一个统计窗口内的出入量。
     *
     * @param intakeMl     入量 mL
     * @param outputMl     出量 mL
     * @param hoursCovered 该窗口<b>实际覆盖</b>的小时数
     */
    public record Day(double intakeMl, double outputMl, double hoursCovered) {

        public Day {
            if (hoursCovered <= 0) {
                throw new IllegalArgumentException(
                        "统计窗口必须覆盖正的小时数，实际: " + hoursCovered
                        + "。覆盖 0 小时的窗口无正平衡可言，不能参与累加。");
            }
        }

        /**
         * 一个完整自然日（24 小时）。
         *
         * <p><b>只在窗口确实是整日时才可用。</b>入 ICU 当天通常是半天甚至几小时
         * （例如 20:00 入科只有 4 小时），按 24 小时记会让该窗口的出入量
         * 被当成一整天的量，累积平衡随之出现系统性偏差。
         */
        public Day(double intakeMl, double outputMl) {
            this(intakeMl, outputMl, 24.0);
        }

        /** 当窗净平衡 = 入 − 出；正值表示正平衡（液体潴留） */
        public double net() {
            return intakeMl - outputMl;
        }
    }

    /**
     * 累积液体平衡。
     *
     * @param days 按时间升序的每日出入量
     * @return 累积净平衡 mL；列表为空时返回 null
     */
    public static Double cumulative(List<Day> days) {
        if (days == null || days.isEmpty()) {
            return null;
        }
        return days.stream().mapToDouble(Day::net).sum();
    }

    /**
     * 液体过负荷百分比 = 累积平衡（<b>升</b>）÷ 入 ICU 时体重（kg）× 100。
     * <p>
     * 课题 2 的核心指标之一。超过 10% 通常被视为液体过负荷。
     * <p>
     * <b>单位必须换算。</b>输入是 mL，公式用的是 L：
     * 3,000 mL / 60 kg 应为 5%，若直接 {@code 3000 / 60 * 100} 会得到 5000，
     * 把「轻度过负荷」判成「重度」，是这类指标最常见的实现错误。
     * <p>
     * <b>体重缺失时返回 null，不代入默认体重。</b>这个指标的分母就是体重，
     * 用 70kg 兜底会让一个 45kg 患者的过负荷百分比被低估 35%，
     * 正好落在「<10% 不算过负荷」的错误一侧。
     *
     * @param cumulativeMl 累积平衡 mL
     * @param admissionWeightKg 入 ICU 时体重 kg
     * @return 百分比（5.0 表示 5%）；任一输入缺失或体重非正时返回 null
     */
    public static Double overloadPercent(Double cumulativeMl, Double admissionWeightKg) {
        if (cumulativeMl == null || admissionWeightKg == null || admissionWeightKg <= 0) {
            return null;
        }
        return cumulativeMl / 1000.0 / admissionWeightKg * 100.0;
    }

    /**
     * 最大日液体平衡。
     * <p>
     * 取<b>绝对值最大</b>的那一天，而不是数值最大：-3000ml 的负平衡
     * 同样是重要事件（可能提示过度脱水或液体丢失），只取最大值会漏掉它。
     *
     * @param days 每日出入量
     * @return 绝对值最大的那天的净平衡；列表为空时返回 null
     */
    public static Double maxDailyMagnitude(List<Day> days) {
        if (days == null || days.isEmpty()) {
            return null;
        }
        return days.stream()
                .mapToDouble(Day::net)
                .reduce((a, b) -> Math.abs(a) >= Math.abs(b) ? a : b)
                .orElseThrow();
    }

    /**
     * 首次达到负平衡的时间点（第几天，从 1 计）。
     * <p>
     * 课题 2 列出的核心指标之一。注意是<b>当日净平衡为负</b>，
     * 不是累积平衡转负——两者临床含义不同，课题里用的是前者。
     *
     * @param days 按时间升序的每日出入量
     * @return 首次出现日净平衡 &lt; 0 的天序号；从未出现时返回 null
     */
    public static Integer firstNegativeDay(List<Day> days) {
        if (days == null || days.isEmpty()) {
            return null;
        }
        for (int i = 0; i < days.size(); i++) {
            if (days.get(i).net() < 0) {
                return i + 1;
            }
        }
        return null;
    }

    /**
     * 累积平衡轨迹（第 24/48/72 小时及全程）。
     * <p>
     * 课题 2 要的四个时点。若天数不足，对应时点返回 null 而非提前的值——
     * 「第 72 小时累积平衡」在只有 2 天数据时是不存在的，
     * 用第 2 天的值顶替会让不同停留之间不可比。
     *
     * @param days 按时间升序的每日出入量
     */
    public record Trajectory(Double at24h, Double at48h, Double at72h, Double overall) {
    }

    /**
     * 计算累积平衡轨迹。
     *
     * <p><b>按累计小时数求，不按「第几个列表元素」求。</b>
     * 原实现把 {"第 1 个元素"} 当作 24h、{"第 2 个"} 当作 48h，隐含假设
     * 每个元素都恰好覆盖 24 小时。但入 ICU 当天几乎总是不完整的一天
     * （例如 20:00 入科，当窗只有 4 小时），于是：
     * <pre>
     *   入科当天 4h  +2000，次日 24h +1000
     *   原实现 → at24h = 2000 + 1000 = 3000  （实际 28 小时内）
     *   实际 24h 累积 ≈ 2000 + 1000×(20/24) ≈ 2833
     * </pre>
     * 偏差方向不固定、量级随入科时间变化，而这种偏差在跨患者汇总时
     * <b>不会互相抵消</b>——入科时间分布并不对称。课题 2 的核心指标
     * 「第 24 小时累积平衡」因此不可比，而这个数字看起来完全正常。
     *
     * <p>做法：按累计小时数走到时点，若某个窗口跨越时点则按小时数<b>线性摊分</b>。
     * 摊分的前提是「窗口内匀速」，这是液体治疗的常规近似，也必须写进
     * {@code window_rule} 留痕。
     *
     * <p>累计时长不足该时点时返回 null，<b>不外推</b>——用更短的窗口顶替
     * 会让不同停留之间不可比，与原实现保持一致。
     *
     * @param days 按时间升序的统计窗口
     * @return 轨迹；某时点数据不足时该字段为 null
     */
    public static Trajectory trajectory(List<Day> days) {
        if (days == null || days.isEmpty()) {
            return new Trajectory(null, null, null, null);
        }
        return new Trajectory(
                cumulativeAtHours(days, 24),
                cumulativeAtHours(days, 48),
                cumulativeAtHours(days, 72),
                cumulative(days));
    }

    /**
     * 累计到第 {@code targetHours} 小时的净平衡。
     *
     * <p>窗口跨越目标时点按小时数线性摊分；累计时长不足时返回 null。
     */
    public static Double cumulativeAtHours(List<Day> days, double targetHours) {
        if (days == null || days.isEmpty() || targetHours <= 0) {
            return null;
        }
        double elapsed = 0;
        double sum = 0;
        for (Day d : days) {
            if (elapsed + d.hoursCovered() <= targetHours) {
                elapsed += d.hoursCovered();
                sum += d.net();
                continue;
            }
            // 本窗口跨越目标时点：按覆盖小时数线性摊分
            double take = targetHours - elapsed;
            if (take <= 0) {
                return sum;
            }
            sum += d.net() * (take / d.hoursCovered());
            return sum;
        }
        // 所有窗口用尽仍未达到目标时点：数据不足
        return elapsed >= targetHours ? sum : null;
    }
}

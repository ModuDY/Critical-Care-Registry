package com.ccr.derived;

import java.util.ArrayList;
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
     * 单日（或单窗口）的出入量。
     *
     * @param intakeMl 入量 mL
     * @param outputMl 出量 mL
     */
    public record Day(double intakeMl, double outputMl) {

        /** 当日净平衡 = 入 − 出；正值表示正平衡（液体潴留） */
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
     * @param days 按时间升序的每日出入量
     * @return 轨迹；某时点数据不足时该字段为 null
     */
    public static Trajectory trajectory(List<Day> days) {
        if (days == null || days.isEmpty()) {
            return new Trajectory(null, null, null, null);
        }
        return new Trajectory(
                cumulativeUpTo(days, 1),
                cumulativeUpTo(days, 2),
                cumulativeUpTo(days, 3),
                cumulative(days));
    }

    private static Double cumulativeUpTo(List<Day> days, int n) {
        if (days.size() < n) {
            return null;
        }
        List<Day> sub = new ArrayList<>(days.subList(0, n));
        return cumulative(sub);
    }
}

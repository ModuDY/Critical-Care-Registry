package com.ccr.derived;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * SOFA 神经项的取数装配：从 {@code fact_score} 的 GCS 记录里选出窗口内最差值，并转成 0–4 分。
 *
 * <p><b>本类补的是哪一段缺口：</b>截至提交 {@code bf4fe0c}，
 * {@link ScoreValueParser} 与 {@link SofaCalculator#cns(Integer)} 都只被测试引用，
 * 生产代码里没有任何一处把它们连起来。结果是：
 * <ul>
 *   <li>{@code fact_score.score_value} 存的是解析出来的 8（来自 {@code E4VTM3}）</li>
 *   <li>{@link SofaCalculator#cns(Integer)} 想要的是直接可用的 3–15 总分</li>
 *   <li>从 8 到 {@code derived_sofa.cns_score} 之间的转换没有人做</li>
 * </ul>
 * 本类就是那个转换环节。
 *
 * <p><b>为什么要选"窗口内最差"而不是"最晚一次"：</b>
 * SOFA 的定义是 24 小时内各器官的<b>最差值</b>（worst）。若取最后一次，
 * 一个凌晨 GCS 8 分、傍晚回升到 14 分的患者会被记成 1 分，
 * 而他在当日确实经历了深昏迷——这会让 Sepsis-3 判定漏掉真实的器官功能障碍。
 *
 * <p><b>为什么越界值不参与选最差：</b>实测源库有 3 条 GCS=16
 * （json {@code {"item1":"4","item2":"6","item3":"6"}}，语言项被录成 6，上限是 5）。
 * 16 若参与比较，它比任何合法值都"更差"，会稳定地把这个窗口的最差值钉成 16，
 * 再经 {@link SofaCalculator#cns(Integer)} 打成 4 分——把一个录入错误
 * 变成"最重"的神经评分。这类值必须剔除并单独计入 DQ。
 */
public final class CnsItemExtractor {

    /**
     * 一条候选 GCS 记录。
     *
     * @param at        评分时点
     * @param total     GCS 总分 3–15；越界值不允许进来
     * @param intubated 语言项是否为 T（插管）
     * @param sedated   语言项是否为 D（镇静昏迷）
     */
    public record GcsPoint(Instant at, int total, boolean intubated, boolean sedated) {
        public GcsPoint {
            if (at == null) {
                throw new IllegalArgumentException("评分时点不能为 null");
            }
            if (!ScoreValueParser.isGcsTotalInRange(total)) {
                throw new IllegalArgumentException(
                        "GCS 总分越界: " + total + "。越界值须由调用方剔除后计入 DQ，"
                                + "不能让 16 参与最差比较——它会稳定胜出并被打成 4 分");
            }
        }
    }

    /**
     * 取数结果。
     *
     * @param score     SOFA 神经项 0–4 分；窗口内无可用记录时为 {@code null}
     * @param gcsTotal  被选中的 GCS 总分，供溯源与人工复核；无可用记录时为 {@code null}
     * @param at        被选中记录的时刻
     * @param usablePoints 参与比较的合法记录数
     * @param excludedOutOfRange 因总分越界被剔除的记录数，须计入 DQ
     * @param excludedNoTotal    因缺项（如 {@code E4V5}）算不出总分被剔除的记录数
     * @param intubated 被选中记录是否插管
     * @param sedated   被选中记录是否镇静
     */
    public record Result(Integer score, Integer gcsTotal, Instant at,
                         int usablePoints, int excludedOutOfRange, int excludedNoTotal,
                         boolean intubated, boolean sedated) {

        /** 是否有可用结果 */
        public boolean present() {
            return score != null;
        }

        /** 是否剔除了任何记录，需在 DQ 报告里体现 */
        public boolean hasExclusions() {
            return excludedOutOfRange > 0 || excludedNoTotal > 0;
        }
    }

    private CnsItemExtractor() {
    }

    /**
     * 从一批 GCS 源值中选出窗口内最差值并打分。
     *
     * <p>入参是最原始的一行一个字符串，本方法内部依次做：
     * 解析 → 剔除缺项 → 剔除越界 → 取最小总分 → 打分。
     *
     * @param raws 窗口内所有 {@code fact_score.score_value} 的 {@code score_text} 原值
     *             （即 {@code E4VTM3} 这类编码串，不是解析后的分数）
     * @return 结果；{@code raws} 为空或全部无法解析时 {@code score} 为 {@code null}
     */
    public static Result worstInWindow(List<TimedRaw> raws) {
        Objects.requireNonNull(raws, "raws 不能为 null，无数据请传空列表");

        int excludedOutOfRange = 0;
        int excludedNoTotal = 0;
        List<GcsPoint> usable = new ArrayList<>();

        for (TimedRaw r : raws) {
            GcsCode code = ScoreValueParser.parseGcs(r.raw());

            // 源库里 GCS 有两种形态：编码串（E4V5M6，99.8%）与纯数值（16、15，0.012%）。
            // 纯数值形态 parseGcs 会返回 null，但它的总分是现成的，不能当成"没有总分"。
            // 实测那 3 条 16 正是纯数值形态——若漏掉这条分支，
            // 16 会被归进"缺项剔除"，DQ 报告里就看不到"源库有越界数据"这个信号。
            Integer total;
            boolean intubated = false;
            boolean sedated = false;
            if (code != null) {
                total = code.total();
                intubated = code.intubated();
                sedated = code.sedated();
            } else {
                total = ScoreValueParser.parsePlainInt(r.raw());
                if (total == null) {
                    // 语法完全无法解析（EundefinedMundefined、镇静 等）
                    excludedNoTotal++;
                    continue;
                }
            }

            if (total == null) {
                // 缺项：能解析但算不出总分（E4V5、VTM3 之类）
                excludedNoTotal++;
                continue;
            }
            if (!ScoreValueParser.isGcsTotalInRange(total)) {
                // 越界：必须剔除，不能让它参与最差比较
                excludedOutOfRange++;
                continue;
            }
            usable.add(new GcsPoint(r.at(), total, intubated, sedated));
        }

        if (usable.isEmpty()) {
            return new Result(null, null, null, 0, excludedOutOfRange, excludedNoTotal, false, false);
        }

        // 最差值 = 总分最小。并列时取较早的一条：
        // 同一窗口内两次同为最差，首次出现更能代表器官功能障碍的起点。
        GcsPoint worst = usable.get(0);
        for (GcsPoint p : usable) {
            if (p.total() < worst.total()
                    || (p.total() == worst.total() && p.at().isBefore(worst.at()))) {
                worst = p;
            }
        }

        return new Result(SofaCalculator.cns(worst.total()), worst.total(), worst.at(),
                usable.size(), excludedOutOfRange, excludedNoTotal,
                worst.intubated(), worst.sedated());
    }

    /**
     * 带时点的原始值。
     *
     * @param at  评分时点（{@code fact_score.score_time}）
     * @param raw {@code fact_score.score_text} 的编码串原值
     */
    public record TimedRaw(Instant at, String raw) {
        public TimedRaw {
            Objects.requireNonNull(at, "评分时点不能为 null");
        }
    }
}

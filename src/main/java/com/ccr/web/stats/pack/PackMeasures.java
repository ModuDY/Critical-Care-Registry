package com.ccr.web.stats.pack;

import com.ccr.web.stats.export.ChartExportService;

import java.util.List;
import java.util.Map;

/**
 * 判定所需的全部数字，从两条取数入口分别抽取出来后的统一形态。
 *
 * <p><b>为什么要有这一层：</b>判定逻辑（{@link PackConsistencyChecker#evaluate}）
 * 必须能脱离库单测——构造一个本对象即可断言 PASS / FAIL / UNKNOWN。
 * 若让判定直接读 {@code PackSnapshot}，测试就必须造三个 {@code Built}
 * （每个都要 {@code Figure} 与 CSV），于是「测一条规则」变成「造一张图」，
 * 而难写的测试只会测 happy path——本特性的价值恰在其余几条。
 *
 * <p><b>为什么 {@link #table1Total} 在两个工厂里来源不同却必须同名：</b>
 * 预检走 {@code Table1Service.total()}（一次 {@code COUNT}，68–153 ms），
 * 任务内走 {@code build().get("total")}（{@code raw.size()}）。
 * 两者在语义上必须是同一个量，否则会出现「预检说可出包、生成时拒绝」。
 * 这个「同名但不同来源」正是 {@code PackTotalSourceGuardTest} 要守的东西：
 * 它断言的是<b>行为等价</b>（同 filter 下两值相等），不是字符串相等。
 *
 * <p>本类是<b>包内可见</b>（{@code final class} 不带 {@code public}）：
 * 它是判定的内部形态，不是对外契约。测试同包，可直接构造。
 */
final class PackMeasures {

    /** manifest 全量（{@code ManifestService.load()} 的结果） */
    final Map<String, Object> manifest;

    /** 漏斗原始 Map（{@code consistent} 键与 {@code steps[]} 都从这里读） */
    final Map<String, Object> funnel;

    /** 漏斗基数：构建时「未加任何条件」的可用停留数 */
    final long baseAvailable;

    /** 漏斗最终纳入 */
    final long funnelFinal;

    /** Table 1 的 total（预检走 COUNT，任务内走 build 的 raw.size()） */
    final long table1Total;

    /** {@code research_dataset.row_count}（构建时写入的真实值） */
    final long datasetRowCount;

    /** {@code research_dataset.column_count}（仅用于「字典条目 ≠ 宽表列数」那条说明） */
    final long datasetColumnCount;

    final long losCohortTotal;
    final long losTotal;
    final long losCounted;

    final long outcomeCohortTotal;
    final long outcomeTotal;
    final long outcomeSettled;

    final long scoreCohortTotal;
    final long scoreScored;
    final long scoreN;

    /** 出包时重算的宽表内容哈希；{@code null} 表示未重算 */
    final String contentHashNow;

    /** 未重算的原因（写进 {@code consistency-check.csv} 说明列） */
    final String contentHashWhy;

    /**
     * 变量字典全量行数（摊平后的条数，来自 {@code listRowsUncapped()}）。
     *
     * <p><b>为什么这里只留条数、不留行本身：</b>{@code evaluate} 里用到它只有一个
     * 地方——「字典条目数与宽表列数不等属预期」那条的 A 侧值。判定不需要逐条读行，
     * 逐条读行的是 {@link PackConsistencyChecker#requireDictionaryFull}，它的入参
     * 就是原始行列表。<b>不把两个形态都塞进本类</b>，是因为「同一批数据存两处」
     * 必然在某人只更新一处时分叉，而分叉的表现是「报告说 10,672 项、实际写了 8,745 项」。
     */
    final long dictRowCount;

    /**
     * 逐模块条目数（{@code moduleCountsUncapped()} 的结果）。
     *
     * <p>判定不需要它（逐模块比对要用原始行），但对外要作为分母回显
     * （{@code dictTotal}）。放在本类是为了让「同一个数字只有一处来源」。
     */
    final Map<String, Long> dictCounts;

    PackMeasures(Map<String, Object> manifest, Map<String, Object> funnel,
                 long baseAvailable, long funnelFinal, long table1Total,
                 long datasetRowCount, long datasetColumnCount,
                 long losCohortTotal, long losTotal, long losCounted,
                 long outcomeCohortTotal, long outcomeTotal, long outcomeSettled,
                 long scoreCohortTotal, long scoreScored, long scoreN,
                 String contentHashNow, String contentHashWhy,
                 long dictRowCount, Map<String, Long> dictCounts) {
        this.manifest = manifest;
        this.funnel = funnel;
        this.baseAvailable = baseAvailable;
        this.funnelFinal = funnelFinal;
        this.table1Total = table1Total;
        this.datasetRowCount = datasetRowCount;
        this.datasetColumnCount = datasetColumnCount;
        this.losCohortTotal = losCohortTotal;
        this.losTotal = losTotal;
        this.losCounted = losCounted;
        this.outcomeCohortTotal = outcomeCohortTotal;
        this.outcomeTotal = outcomeTotal;
        this.outcomeSettled = outcomeSettled;
        this.scoreCohortTotal = scoreCohortTotal;
        this.scoreScored = scoreScored;
        this.scoreN = scoreN;
        this.contentHashNow = contentHashNow;
        this.contentHashWhy = contentHashWhy;
        this.dictRowCount = dictRowCount;
        this.dictCounts = dictCounts == null ? Map.of() : dictCounts;
    }

    /**
     * 预检（精简取数）：Table 1 只有分母。
     *
     * @param dictRows {@code listRowsUncapped()} 的全量行。**只取条数**：
     *                 逐模块比对要用原始行，由调用方直接传给
     *                 {@code requireDictionaryFull}，不经过本类
     */
    static PackMeasures fromLite(PackConsistencyChecker.DatasetMeta meta,
                                 Map<String, Object> manifest, long table1Total,
                                 Map<String, Object> funnel,
                                 ChartExportService.Built los,
                                 ChartExportService.Built outcome,
                                 ChartExportService.Built score,
                                 List<Map<String, Object>> dictRows,
                                 Map<String, Long> dictCounts) {
        return new PackMeasures(manifest, funnel,
                num(funnel.get("baseAvailable")),
                num(funnel.get("finalCount")),
                table1Total,
                meta.rowCount(), meta.columnCount(),
                num(src(los, "cohortTotal")), num(src(los, "total")), num(src(los, "counted")),
                num(src(outcome, "cohortTotal")), num(src(outcome, "total")),
                num(src(outcome, "settled")),
                num(src(score, "cohortTotal")), num(src(score, "cohortScored")),
                num(src(score, "n")),
                // 【预检不重算内容哈希】它是整张宽表的一次全扫（6,623 行 × 全部列），
                // 塞进 5 秒预算里会把预检变成一次重活。判 UNKNOWN 不是偷懒：
                // 预检的职责是「现在能不能出包」，而重算在任务内 checking 阶段做，
                // 那里本来就要读宽表。**允许 UNKNOWN，不允许假 PASS**
                null, "预检阶段不重算内容哈希（避免占用 5 秒预算），重算在生成任务的 checking 阶段执行",
                dictRows == null ? 0L : dictRows.size(), dictCounts);
    }

    /**
     * 任务内（全量取数）：Table 1 的 total 来自 build() 的真实结果。
     *
     * <p>内容哈希<b>已在快照上</b>（{@code withContentHash} 写入）：
     * 哈希必须先算、再判定，而算哈希要读库，不属于判定的职责。
     * 故这里只读，不重算——<b>就地第二次重算</b>会让「判定读到的哈希」
     * 与「写进报告的哈希」变成两次不同查询的结果。
     */
    static PackMeasures fromSnapshot(PackSnapshot s) {
        Map<String, Object> t1 = s.table1();
        Map<String, Object> funnel = s.funnel();
        return new PackMeasures(s.manifest(), funnel,
                num(funnel.get("baseAvailable")),
                num(funnel.get("finalCount")),
                num(t1 == null ? null : t1.get("total")),
                s.datasetRowCount(), s.datasetColumnCount(),
                num(src(s.los(), "cohortTotal")), num(src(s.los(), "total")),
                num(src(s.los(), "counted")),
                num(src(s.outcome(), "cohortTotal")), num(src(s.outcome(), "total")),
                num(src(s.outcome(), "settled")),
                num(src(s.score(), "cohortTotal")), num(src(s.score(), "cohortScored")),
                num(src(s.score(), "n")),
                s.contentHashNow(), s.contentHashWhy(),
                s.dictionaryRows().size(), s.dictionaryCounts());
    }

    /**
     * 取 {@code Built.source()} 里的一个数值。
     *
     * <p><b>为什么不读 {@code Built.csv()} 或 {@code Figure}：</b>那些是投影，
     * 从 CSV 文本反解数字等于把「已格式化过的显示值」当成事实（{@code round2}
     * 之后 6,515.49 与 6,515.51 都会被读成 6,515）。聚合值只有一个来源。
     */
    private static Object src(ChartExportService.Built built, String key) {
        if (built == null || built.source() == null) {
            return null;
        }
        return built.source().get(key);
    }

    /**
     * 数值转换。{@code null} → 0。
     *
     * <p><b>调用方必须已经用 {@code requireClean()} / {@code origin()} 排除了
     * {@code error} 与 {@code placeholder}</b>：那时这些键必然存在。
     * 若某键仍缺失（说明 {@code ChartService} 的响应契约变了），
     * 判定会看到一个 0 并很可能判 FAIL——这比抛异常好：
     * FAIL 会拦住出包，而异常会让用户看到「出包失败」而不知原因。
     */
    static long num(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }

    /** 供测试与诊断读取某个分母 */
    long denominator(String key) {
        return switch (key == null ? "" : key) {
            case "base" -> baseAvailable;
            case "cohort" -> funnelFinal;
            case "table1" -> table1Total;
            case "los" -> losCohortTotal;
            case "outcome" -> outcomeCohortTotal;
            case "score" -> scoreCohortTotal;
            case "scoreN" -> scoreN;
            case "dict" -> dictRowCount;
            default -> 0L;
        };
    }

    /** 判定只读的字段清单（供守卫测试断言「判定没偷偷读别的」） */
    static List<String> fields() {
        return List.of("manifest", "funnel", "baseAvailable", "funnelFinal", "table1Total",
                "datasetRowCount", "datasetColumnCount", "losCohortTotal", "losTotal",
                "losCounted", "outcomeCohortTotal", "outcomeTotal", "outcomeSettled",
                "scoreCohortTotal", "scoreScored", "scoreN", "contentHashNow", "contentHashWhy",
                "dictRowCount", "dictCounts");
    }
}

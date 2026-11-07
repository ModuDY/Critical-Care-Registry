package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.stats.export.ChartExportService;

import java.util.List;
import java.util.Map;

/**
 * 一次取数快照：checking 与 building 传的是<b>同一个对象引用</b>，不是「两次取数结果相等」。
 *
 * <p><b>为什么不允许「校验时查一遍、构建时再查一遍」：</b>两次取数之间隔着几十秒
 * （构建 22 件文件的时间），期间可能有人在重建数据集、补数据、重跑派生层。
 * 于是「校验确认的分母 6,623」与「写进包里图表的分母 6,624」不是同一批人，
 * 而这个包<b>形式上完全合格</b>：校验记录全 PASS、{@code SHA256SUMS.txt} 也有。
 * 这是本特性唯一不能接受的事。
 *
 * <p>换成「两次取数结果相等」也不行：<b>相等只是碰巧</b>，它靠运气而非结构。
 * 故编排层的形态是 {@code s = checker.fetch(spec)} → {@code s = s.withX(...)} →
 * {@code checker.check(s)} → {@code builder.build(s, stamp)}，全程同一个引用；
 * 而 {@code PackBuilder} 的构造参数里没有取数服务，于是「不得中途重取」
 * 是<b>编译期保证</b>，不是注释约定。
 *
 * <p><b>为什么 {@code with*} 返回新实例而不是可变 setter：</b>指纹与内容哈希都必须在
 * 取数<b>之后</b>才算得出来（它们的输入是取数结果），而 record 生来不可变。
 * 这里只替换一个字段、其余字段<b>引用不变</b>——若复制一份新的 {@code table1} Map，
 * 就又变成「两个对象装同一批数」，而两个副本必然在某人只改一处时分叉。
 *
 * @param datasetCode        数据集编码（裸编码，不带 {@code pack:} 前缀）
 * @param tableName          物化宽表名（{@code research_dataset.table_name}）
 * @param manifest           {@code ManifestService.load()} 的结果。**必须 {@code available=true}**
 * @param filter             本次条件对象。**判空必须用它，不能从 manifest 的字符串反推**：
 *                           manifest 里「编译失败」与「真的没条件」落成同一个字面量
 *                           {@code "(无附加条件)"}，字符串层面不可区分
 * @param table1             {@code Table1Service.build()} 的结果（含 {@code error}/{@code errorCode}）
 * @param funnel             {@code ResearchQueryService.funnel()} 的结果
 * @param los                {@code ChartExportService.build("los", filter)}
 * @param outcome            {@code ChartExportService.build("outcome", filter)}
 * @param score              {@code ChartExportService.build("score", filter)}
 * @param dictionaryRows     {@code VariableService.listRowsUncapped()} 全量行（摊平，带 {@code module}）
 * @param dictionaryCounts   {@code VariableService.moduleCountsUncapped()} 逐模块条目数
 * @param datasetRowCount    {@code research_dataset.row_count}（构建时写入的真实值）
 * @param datasetColumnCount {@code research_dataset.column_count}（仅用于「字典条目 ≠ 宽表列数」那条说明）
 * @param whereClause        本次编译出的 WHERE 文本（只含列名与 {@code ?}）
 * @param params             本次的绑定参数
 * @param contentHashNow     出包时重算的宽表内容哈希；{@code null} = 未重算
 * @param contentHashWhy     未重算的原因（写进 {@code consistency-check.csv} 说明列）
 * @param computeFingerprint 计算指纹；{@code null} = 尚未计算
 * @param dbEngine           科研库的族与大版本（{@code compiled.db_engine} 的来源）。
 *                           <b>必须在这里而不是在构建器里读：</b>构建器的构造参数里
 *                           没有任何取数能力，「不得中途取数」是编译期保证；
 *                           给它一个 {@code DataSource}（哪怕只读元数据）
 *                           就把那条保证降级成注释约定，随后在那里补第一条
 *                           {@code SELECT} 不会有任何东西拦住
 */
public record PackSnapshot(String datasetCode, String tableName,
                           Map<String, Object> manifest,
                           CohortFilter filter,
                           Map<String, Object> table1,
                           Map<String, Object> funnel,
                           ChartExportService.Built los,
                           ChartExportService.Built outcome,
                           ChartExportService.Built score,
                           List<Map<String, Object>> dictionaryRows,
                           Map<String, Long> dictionaryCounts,
                           long datasetRowCount,
                           long datasetColumnCount,
                           String whereClause, List<Object> params,
                           String contentHashNow, String contentHashWhy,
                           String computeFingerprint,
                           DbEngine dbEngine) {

    /** 表 1 行数上限（与 {@code Table1Service.MAX_ROWS} 同源，供诊断文案与校验使用） */
    public static final int TABLE1_MAX_ROWS = 50000;

    public PackSnapshot {
        filter = filter == null ? CohortFilter.empty() : filter;
        dictionaryRows = dictionaryRows == null ? List.of() : List.copyOf(dictionaryRows);
        dictionaryCounts = dictionaryCounts == null ? Map.of() : Map.copyOf(dictionaryCounts);
        params = params == null ? List.of() : List.copyOf(params);
        whereClause = whereClause == null ? "" : whereClause;
        // dbEngine **不在这里兜默认值**：写一个 null 或「未知」会让包声称
        // 「本案与方言无关」，而复现者会把两族库上的数字差异当成数据问题。
        // 缺它时应在构建阶段抛（PackTextWriter.engineJson），不在这里静默放行
    }

    /** 只替换计算指纹，其余字段引用保持不变。这是「同一对象引用」纪律的唯一合法复制点 */
    public PackSnapshot withFingerprint(String fp) {
        return new PackSnapshot(datasetCode, tableName, manifest, filter, table1, funnel,
                los, outcome, score, dictionaryRows, dictionaryCounts,
                datasetRowCount, datasetColumnCount, whereClause, params,
                contentHashNow, contentHashWhy, fp, dbEngine);
    }

    /** 只替换内容哈希（在 checking 阶段重算之后写入），其余字段引用保持不变 */
    public PackSnapshot withContentHash(String hash, String why) {
        return new PackSnapshot(datasetCode, tableName, manifest, filter, table1, funnel,
                los, outcome, score, dictionaryRows, dictionaryCounts,
                datasetRowCount, datasetColumnCount, whereClause, params,
                hash, why, computeFingerprint, dbEngine);
    }

    /** 是否为空条件（不筛选）。**包侧唯一的空条件判据** */
    public boolean filterEmpty() {
        return filter.isEmpty();
    }

    /**
     * 取数结果是否「干净」——{@code error} 非空或 {@code placeholder=true} 时一律抛
     * {@link PackRefused}，<b>不进渲染</b>。
     *
     * <p><b>为什么必须在渲染前阻断：</b>{@code Table1Service} 的 {@code MAX_ROWS}
     * 触发时返回 {@code error}、{@code rows} 为空、<b>不抛异常</b>。
     * 若先进渲染，{@code table1.csv} 会被写成一个 0 行的<b>合法 CSV</b>，
     * 看起来像「这批人没有任何变量」——比报错危险得多。
     * {@code placeholder} 同理：论文材料不能来自占位数据。
     *
     * <p><b>为什么 Table 1 的三种 error 按 {@code errorCode} 分派而不是比对文案：</b>
     * 文案改一个字判定就静默失效，且失效方式是「把 0 例队列报成超上限」——
     * 用户收到「请缩小队列」，而他本来就没有病例。
     * {@code errorCode} 缺失时保守按 {@code sqlError} 处理，绝不按 {@code maxRows}。
     */
    public void requireClean() {
        if (manifest == null || !Boolean.TRUE.equals(manifest.get("available"))) {
            Object note = manifest == null ? null : manifest.get("note");
            throw new PackRefused("该数据集没有快照 manifest，无法证明用的是哪批数据、哪版算法。"
                    + "不应声称可复现，故不出包。",
                    List.of(note == null ? "manifest 缺失" : String.valueOf(note)));
        }
        requireCleanChart("停留时长分布", los);
        requireCleanChart("结局构成", outcome);
        requireCleanChart("评分分项", score);

        Object t1err = table1 == null ? "Table 1 未取数" : table1.get("error");
        if (t1err != null && !String.valueOf(t1err).isBlank()) {
            String code = table1.get("errorCode") == null
                    ? Table1ErrorCodes.SQL
                    : String.valueOf(table1.get("errorCode"));
            List<String> diag = List.of("Table 1 取数失败（" + code + "）：" + t1err);
            throw switch (code) {
                case Table1ErrorCodes.MAX_ROWS -> new PackRefused(
                        "Table 1 取数超过 " + TABLE1_MAX_ROWS + " 行上限，已中断。"
                                + "请缩小队列或减少分组维度后重试。", diag);
                case Table1ErrorCodes.EMPTY_COHORT -> new PackRefused(
                        "队列为空，无法生成 Table 1——空队列的包没有任何可交付的基线表。", diag);
                // SQL 失败属技术问题：诊断页给的是「请稍后重试/联系管理员」，
                // 而不是「请缩小队列」这类他做了也没用的动作
                default -> new PackRefused(
                        "Table 1 取数异常，未能生成本次基线表。请稍后重试；"
                                + "若持续失败请联系管理员。", diag);
            };
        }
        if (table1 == null || table1.get("rows") == null) {
            throw new PackRefused("Table 1 未取到任何表体，无法出包。",
                    List.of("table1.rows 缺失"));
        }
        Object freq = funnel == null ? "纳排漏斗未取数" : funnel.get("error");
        if (freq != null && !String.valueOf(freq).isBlank()) {
            throw new PackRefused("纳排漏斗取数失败，无法证明「基数 − 各步排除之和 = 最终纳入」。",
                    List.of("funnel.error=" + freq));
        }
        if (dictionaryRows.isEmpty()) {
            // 空字典与「库坏了」在出包侧无法区分，而前者若被当成后者会产出一个
            // 「字典 0 项」的包并一路绿灯。故一律拒绝
            throw new PackRefused("变量字典为空，包内字典不完整。",
                    List.of("VariableService.listRowsUncapped() 返回 0 行"));
        }
    }

    private static void requireCleanChart(String what, ChartExportService.Built built) {
        if (built == null) {
            throw new PackRefused(what + "未取数，无法出包。", List.of(what + " 的 Built 为 null"));
        }
        Object err = built.source() == null ? null : built.source().get("error");
        if (err != null && !String.valueOf(err).isBlank()) {
            throw new PackRefused(what + "取数失败，图件将不完整。", List.of(what + "：" + err));
        }
        Object ph = built.source() == null ? null : built.source().get("placeholder");
        if (ph instanceof Boolean b && b) {
            throw new PackRefused(what + "当前返回占位数据，论文图必须来自真实数据。",
                    List.of(what + " placeholder=true"));
        }
    }

    /**
     * {@code Table1Service} 的 {@code errorCode} 取值，同源复制。
     *
     * <p>不直接引用 {@code Table1Service.ERROR_*}：{@code PackSnapshot} 是纯模型，
     * 不该为三个字符串常量把 {@code Table1Service}（要注入数据源的 {@code @Service}）
     * 拖进依赖图。两者取值必须一致，由 {@code PackTotalSourceGuardTest} 断言。
     */
    public static final class Table1ErrorCodes {
        public static final String MAX_ROWS = "maxRows";
        public static final String EMPTY_COHORT = "emptyCohort";
        public static final String SQL = "sqlError";

        private Table1ErrorCodes() {
        }
    }
}

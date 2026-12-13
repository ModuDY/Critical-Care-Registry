package com.ccr.web.stats;

import com.ccr.db.DataSourceRegistry;
import com.ccr.stats.Descriptive;
import com.ccr.stats.EffectSize;
import com.ccr.stats.HypothesisTest;
import com.ccr.web.QueryDialect;
import com.ccr.web.ManifestService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.cohort.DerivedSnapshot;
import com.ccr.config.DataSourceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Table 1（基线特征表）的取数与统计。
 *
 * <p><b>本服务只做一件事：把同一个队列的人，按一个分组变量切开，逐变量比较。</b>
 * 不做回归、不做倾向性评分、不做亚组交互——那些需要模型与收敛诊断，
 * 塞进这里会让「这张表的每个数字怎么来的」变得不可解释。
 *
 * <p><b>核心不变量：整体列与各分组列的样本必须来自同一次查询。</b>
 * 若整体列单独查一次、分组列再查一次，期间有人重跑了派生层，
 * 两次查到的 SOFA 可能是不同版本。本服务用<b>一条 SQL 取全部行</b>，
 * 在内存里分组，因此「整体 n = 各组 n 之和」恒成立，
 * 且所有数字对应同一个数据快照。
 *
 * <p><b>分组变量的缺失必须单独成组。</b>把分组变量缺失的行悄悄丢掉，
 * 会让总样本量与队列 total 对不上；把它们并入某一组则是伪造归类。
 * 本服务把缺失单独作为一组，标签显式写「缺失」。
 */
@Service
public class Table1Service {

    private static final Logger log = LoggerFactory.getLogger(Table1Service.class);
    private static final ObjectWriter EVIDENCE_JSON = new ObjectMapper()
            .writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /** 只对统计结果和口径取摘要，不保存患者明细或原始查询参数。 */
    static String resultFingerprint(Map<String, Object> table) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        for (String key : List.of("snapshotBatch", "unitLabel", "filter", "groupKey",
                "groupValues", "groupSizes", "total", "rows")) {
            evidence.put(key, table.get(key));
        }
        try {
            return ManifestService.sha256("table1-v1\n" + EVIDENCE_JSON.writeValueAsString(evidence));
        } catch (JsonProcessingException e) {
            log.warn("基线表结果摘要生成失败", e);
            return null;
        }
    }

    private final DataSourceRegistry registry;
    private final String db;
    private final String researchDb;
    private final String stg;

    /** 一次取数的上限。超过则拒绝——Table 1 求的是"准确"，不是"能跑"。 */
    public static final int MAX_ROWS = 50000;

    public Table1Service(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.researchDb = props.getResearch().getSchemas().getResearch();
        this.stg = props.getResearch().getSchemas().getStg();
    }

    /**
     * 生成 Table 1。
     *
     * <p><b>为什么要显式传入派生批次 {@code batch}：</b>派生表按批次累积
     * （{@code DerivedLoadTemplate} 重装只删本批），同一个 stay 在历次装载里
     * 都有行。不钉批次时，{@link #cohortFromFull} 里的 {@code MAX(...)}
     * 名义上是防扇出的去重手段，实际上却在跨批次替我们挑最大值——
     * 那是把「取哪一份数据」这个口径问题藏在了一个去重函数里。
     * <b>判据：去重手段不能兼任取值口径。</b>故批次由调用方给（预检/出包
     * 与筛选条件读到的是同一批），缺省时才由 {@link DerivedSnapshot#resolve}
     * 兜底解析「四张派生表共有的最晚批次」。
     *
     * @param filter     队列筛选条件（与队列页、漏斗共用同一份编译结果）
     * @param groupKey   分组变量 key（如 "deceased"），null 表示只出整体列
     * @param batch      派生快照批号；null 表示由本方法自行解析
     */
    public Map<String, Object> build(CohortFilter filter, String groupKey, String batch) {
        return build(filter, groupKey, batch, Table1Variables.all().stream()
                .map(Table1Variables.Variable::key).toList());
    }

    public Map<String, Object> build(CohortFilter filter, String groupKey, String batch, List<String> keys) {
        return build(filter, groupKey, batch, keys, null);
    }

    private static boolean usesProjectVariables(List<?> keys) {
        return keys != null && keys.stream().anyMatch(key -> key instanceof String s && s.startsWith("rv_"));
    }

    public Table1Plan plan(Connection c, List<?> keys, String groupKey, String project) {
        if (!usesProjectVariables(keys)) return Table1Plan.select(keys, groupKey);
        try {
            return Table1Plan.select(keys, groupKey, ProjectVariables.load(c, db, project));
        } catch (SQLException e) {
            log.warn("解析课题变量失败", e);
            throw new IllegalArgumentException("无法读取课题变量，请核对课题步骤和变量字典", e);
        }
    }

    public Table1Plan outputPlan(Connection c, List<?> keys, String group, String project, List<?> rules, WideScope scope) throws SQLException {
        if (rules.isEmpty()) return plan(c, keys, group, project).withScope(scope);
        List<ProjectVariables.Column> available = new ArrayList<>();
        if (usesProjectVariables(keys)) available.addAll(ProjectVariables.load(c, db, project));
        List<Object> selected = new ArrayList<>(keys);
        for (var column : ProjectVariables.outputColumns(c, db, stg, rules, scope)) {
            String key = column.variable().key();
            if (available.stream().noneMatch(a -> a.variable().key().equals(key))) available.add(column);
            if (selected.contains(key)) throw new IllegalArgumentException("已选择相同的课题变量，请移除重复项");
            selected.add(key);
        }
        return Table1Plan.select(selected, group, available).withScope(scope);
    }

    public Map<String, Object> previewWide(Connection c, CohortFilter filter, String batch, Table1Plan plan, int page, int size) throws SQLException {
        return previewWide(c, filter, batch, plan, page, size, "");
    }

    public Map<String, Object> previewWide(Connection c, CohortFilter filter, String batch, Table1Plan plan,
                                           int page, int size, String diagnosis) throws SQLException {
        boolean mysql = QueryDialect.isMysql(c);
        var where = CohortFilterSql.compile(filter, db, mysql, batch);
        if (page < 1 || page > 5000 || !List.of(10, 20, 50, 100).contains(size) || (page - 1) * size >= MAX_ROWS) {
            throw new IllegalArgumentException("无效的预览页码或每页行数");
        }
        String sql = selectSql(mysql, where, batch, plan, true);
        var params = plan.bindParams(where.params());
        var headers = plan.headers();
        if (!diagnosis.isEmpty()) {
            if (diagnosis.length() < 2 || diagnosis.length() > 64) throw new IllegalArgumentException("诊断词限 2 至 64 个字符");
            // 在已选出的代表停留上匹配，避免同一患者换成另一住院。
            sql = "SELECT w.stay_id_key, w.subject_id, ds.in_depart_time, MIN(dx.diag_name) AS matched_diagnosis"
                    + " FROM (" + sql + ") w JOIN " + db + ".dim_stay ds ON ds.id=w.stay_id_key"
                    + " JOIN " + db + ".fact_diagnosis dx ON dx.encounter_id=ds.encounter_id AND dx.patient_id=ds.patient_id"
                    + " WHERE dx.del_flag='0' AND dx.diag_name LIKE ? ESCAPE '!'"
                    + " GROUP BY w.stay_id_key,w.subject_id,ds.in_depart_time";
            params.add("%" + diagnosis.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
            headers = List.of("停留键", "患者研究编号", "入科时间", "匹配诊断");
        }
        sql += " ORDER BY stay_id_key";
        int offset = (page - 1) * size;
        int end = offset + size + 1;
        String limited = mysql ? sql + " LIMIT " + (size + 1) + " OFFSET " + offset
                : "SELECT * FROM (SELECT page_rows.*, ROWNUM AS page_no FROM (" + sql
                    + ") page_rows WHERE ROWNUM <= " + end + ") numbered WHERE page_no > " + offset + " ORDER BY page_no";
        List<List<Object>> rows = new ArrayList<>();
        try (var ps = c.prepareStatement(limited)) {
            bindAll(ps, params);
            ps.setQueryTimeout(20);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<Object> row = new ArrayList<>();
                    row.add(rs.getString(1));
                    for (int i = 2; i <= headers.size(); i++) {
                        Object value = rs.getObject(i);
                        row.add(value instanceof java.sql.Timestamp ts ? ts.toLocalDateTime().toString() : value);
                    }
                    rows.add(row);
                }
            }
        }
        boolean more = rows.size() > size;
        if (more) rows.removeLast();
        return Map.of("headers", headers, "rows", rows, "batch", batch, "page", page, "size", size,
                "fields", WideChart.fields(plan),
                "hasNext", more && offset + size < MAX_ROWS, "overLimit", more && offset + size >= MAX_ROWS);
    }

    public Map<String, Object> chartWide(Connection c, CohortFilter filter, String batch, Table1Plan plan,
                                          Map<?, ?> chart) throws SQLException {
        boolean mysql = QueryDialect.isMysql(c);
        var where = CohortFilterSql.compile(filter, db, mysql, batch);
        var summary = new WideChart(plan, chart);
        try (var ps = c.prepareStatement(wideSelect(mysql, where, batch, plan))) {
            bindAll(ps, plan.bindParams(where.params()));
            ps.setQueryTimeout(30);
            ps.setFetchSize(256);
            try (var rs = ps.executeQuery()) {
                return summary.aggregate(rs);
            }
        }
    }

    boolean freezeAvailable() {
        try (Connection c = registry.getResearch().getConnection()) {
            com.ccr.web.BaselineSnapshots.checkSchema(c, researchDb);
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    List<Table1Variables.Variable> projectVariables(String project) {
        if (project == null || project.isBlank()) return List.of();
        try (Connection c = registry.getResearch().getConnection()) {
            return ProjectVariables.load(c, db, project).stream().map(ProjectVariables.Column::variable).toList();
        } catch (SQLException e) {
            log.warn("读取课题变量清单失败", e);
            throw new IllegalArgumentException("课题变量清单不可读，请核对课题步骤和字典表");
        }
    }

    public Map<String, Object> build(CohortFilter filter, String groupKey, String batch,
                                     List<String> keys, String project) {
        try (Connection c = registry.getResearch().getConnection()) {
            Table1Plan plan = plan(c, keys, groupKey, project);
            boolean mysql = QueryDialect.isMysql(c);
            // 【先钉批次，再编译条件、再取数】
            // 顺序不能反：CohortFilterSql 里凡是按派生列筛选的条件（如 sofaMaxMin）
            // 都会带 load_batch 谓词，若这里不先定下 b，筛选用一个批次、
            // 取值用另一个批次，就会出现「按 SOFA≥8 筛出 200 人」而
            // Table 1 里 SOFA 中位数来自另一份数据——两边各自都算得通。
            // 无公共批次时 resolve 返回 null，filter(null) 返回空串（不过滤），
            // 此时行为退回旧口径，但不会编造一个默认批号。
            String b = batch != null ? batch : DerivedSnapshot.resolve(c, db);
            CohortFilterSql.Compiled where = CohortFilterSql.compile(filter, db, mysql, b);

            String sql = selectSql(mysql, where, b, plan, false);
            var raw = loadRows(c, sql, plan.bindParams(where.params()), plan);
            return summarize(raw, plan, filter, b, batch == null || batch.isBlank() ? "current" : "specified");
        } catch (IllegalArgumentException e) {
            return Map.of("placeholder", false, "error", e.getMessage());
        } catch (SQLException e) {
            log.error("Table 1 取数失败", e);
            return Map.of("placeholder", false, "error", "数据库查询失败，请联系管理员", "errorCode", ERROR_SQL);
        }
    }

    public String wideSelect(boolean mysql, CohortFilterSql.Compiled where, String batch, Table1Plan plan) {
        String sql = selectSql(mysql, where, batch, plan, true);
        // 只多取一行判断越界，超限版本在写入清单前拒绝。
        return QueryDialect.limit(sql, MAX_ROWS + 1, mysql);
    }

    /** 从刚生成的物化表计算，避免在两次查询之间引入新的源数据。 */
    public Map<String, Object> fromWide(Connection c, String schema, String tableName, Table1Plan plan,
                                        CohortFilter filter, String batch) throws SQLException {
        if (!schema.matches("[A-Za-z0-9_]+") || !tableName.matches("research_ds_t1_[a-z0-9_]{1,48}")) {
            throw new IllegalArgumentException("无效的基线宽表");
        }
        String columns = String.join(", ", plan.columns().stream().map(v -> alias(v.key())).toList());
        String sql = "SELECT " + columns + " FROM " + schema + "." + tableName + " ORDER BY stay_id_key";
        return summarize(loadRows(c, sql, List.of(), plan), plan, filter, batch, "frozen");
    }

    // 已按变量字典转换的记录共用统计计算，示例数据无需连接业务库。
    Map<String, Object> summarize(List<Map<String, Object>> raw, Table1Plan plan,
                                           CohortFilter filter, String b, String source) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("placeholder", false);
        var groupVar = plan.group();
        if (raw == null) {
            out.put("error", "取数行数超过上限 " + MAX_ROWS
                    + "，请缩小队列范围后再生成 Table 1");
            out.put("errorCode", ERROR_MAX_ROWS);
            return out;
        }
        if (raw.isEmpty()) {
            out.put("error", "队列为空，无法生成 Table 1");
            out.put("errorCode", ERROR_EMPTY_COHORT);
            out.put("total", 0);
            return out;
        }

        List<String> groupLabels = groupVar == null
                ? List.of()
                : collectGroupLabels(raw, groupVar.key(), groupVar.orderedDisplayLabels());

        // 分组变量自己不作为一行出现。
        // 【为什么必须排除】把 deceased 分组后，「住院死亡」这一行会变成
        // 「存活 6455 (100.0%) | 死亡 168 (100.0%)」——每一格都是该组的
        // 100%，因为它就是分组的定义本身。这种恒值行不提供任何信息，
        // 却会让读者以为「两组里死亡比例都是 100%」。
        // 分组变量的信息已经在列标题里（groupValues + groupSizes），
        // 不需要再占一行。
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Table1Variables.Variable v : plan.columns()) {
            if (groupVar != null && v.key().equals(groupVar.key())) {
                continue;
            }
            rows.add(buildVariableRow(v, raw, groupVar == null ? null : groupVar.key(), groupLabels));
        }

        // 【两处「随批次变化」的例数在此实时统计，不写进静态文案】
        // 派生层按批次累积：同一份 SOFA 口径在三个批次上的可用例数是
        // 145 / 38 / 38。文案是静态字符串，写死哪一个都会在下次重装后
        // 与上面的表格自相矛盾——而且是同一次响应里矛盾。
        appendSofaMissingDistribution(rows, raw);
        long sofaUsable = overallCount(rows, "sofa");

        out.put("groupKey", groupVar == null ? null : groupVar.key());
        out.put("groupLabel", groupVar == null ? null : groupVar.label());
        out.put("groupValues", groupLabels);
        // 各组 n 必须与整体 n 对得上，这里显式给出以便前端校验
        out.put("groupSizes", groupSizes(raw, groupVar == null ? null : groupVar.key(), groupLabels));
        out.put("total", raw.size());
        out.put("rows", rows);
        out.put("filter", filter.describe());
        out.put("filterEmpty", filter.isEmpty());
        boolean hasSofa = plan.columns().stream().anyMatch(v -> v.key().equals("sofa"));
        out.put("note", note(raw.size(), groupVar, sofaUsable, hasSofa));
        // 结构化表注：页面按编号注逐条排，`note` 仍给一整段（导出与旧调用方在用）
        out.put("notes", notes(raw.size(), groupVar, sofaUsable, hasSofa));
        // columnCount 必须与真实行数一致：前端与导出按它校验表体行数，
        // 若仍报「注册表全量」而实际少了一行（排除分组变量自身），
        // 前端会以为少了数据而报错，或按错的列数分配宽度。
        out.put("columnCount", rows.size());
        out.put("snapshotBatch", b);
        out.put("batchSource", source);
        out.put("unitLabel", filter.analysisUnit().label());
        out.put("resultFingerprint", resultFingerprint(out));
        return out;
    }

    /**
     * 取数失败的三种原因，供出包侧判定「能不能出包」时<b>按码判、不按文案判</b>。
     *
     * <p><b>为什么必须加这一位：</b>{@code error} 一个键承载三种完全不同的情形
     * （超上限 / 队列为空 / SQL 失败），而出包侧要区分它们：
     * 「超上限」按 PRD §7.1 第 9 条拒绝（请用户缩小队列），
     * 「队列本身为空」根本不该走到出包（数据集不会为空），
     * 「SQL 失败」是技术问题（应当记 UNKNOWN 而不是让用户去改条件）。
     *
     * <p>若靠文案匹配判，文案改一个字判定就静默失效，且失效方式是
     * 「把 0 例队列报成超上限」——用户收到「请缩小队列」，
     * 而他本来就没有病例。文案是给人读的，判据必须另有一位。
     */
    public static final String ERROR_MAX_ROWS = "maxRows";
    public static final String ERROR_EMPTY_COHORT = "emptyCohort";
    public static final String ERROR_SQL = "sqlError";

    // ---------- 取数 ----------

    /**
     * 一条 SQL 取出全部需要的列，在内存里分组。
     *
     * <p><b>为什么不在 SQL 里做统计（SUM/AVG/GROUP BY）。</b>
     * 那些能在数据库里算，但算不出 p 值、CI、SMD 与检验方法选择，
     * 而且各数据库的分位数实现不一致（MySQL 8 有 PERCENTILE_CONT，
     * MariaDB 10.5 没有）。把原始值取回来统一用 {@link Descriptive} 计算，
     * 口径只有一处，且与导出文件里的数字必然一致。
     *
     * <p><b>为什么设上限。</b>Table 1 的语义是「这批人的基线特征」。
     * 5 万行的队列本身说明筛选条件没起作用，此时算 p 值已无意义
     * （任何微小差异都会显著）。拒绝比静默给出一个爆炸的表更负责。
     *
     */
    private List<Map<String, Object>> loadRows(Connection c, String sql, List<Object> params,
                                               Table1Plan plan) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindAll(ps, params);
            ps.setMaxRows(MAX_ROWS + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    for (Table1Variables.Variable v : plan.columns()) {
                        r.put(v.key(), readValue(rs, v));
                    }
                    rows.add(r);
                    if (rows.size() > MAX_ROWS) {
                        return null;
                    }
                }
            }
        }
        return rows;
    }

    /**
     * 拼 SELECT。派生指标用 LEFT JOIN 子查询取「该停留在该批次内最重的一次」。
     *
     * <p><b>用子查询而非直接 JOIN 派生表。</b>派生表一个停留可能有多行
     * （不同 {@code algorithm_version} / 评分时点，以及——多批共存时最常见的那一种——
     * <b>不同 {@code load_batch}</b>），直接 JOIN 会让该停留扇出成多行，
     * Table 1 的 n 凭空变大且不报错。子查询取 MAX 保证一行一停留。
     *
     * <p><b>但 MAX 只管去重，不管取哪一份数据。</b>批次由 {@code batch} 参数
     * 下推到子查询里（{@link #cohortFromFull}），先钉批次、再聚合：
     * 同一批次内仍可能多行，此时 MAX 才退回它本来的职责——
     * 「同一份数据内取最重的一次」，而不是跨批次替我们挑一个值。
     *
     * <p>这与 {@code DatasetBuilderService.scoreSub} 是同一形态，
     * 但刻意不复用那个私有方法：两处的失败代价不同（那里影响导出文件的列，
     * 这里影响分母），各自持有一份更容易在改动时被看见。
     *
     * <p><b>本方法由 {@link #cohortFromFull(String)} / {@link #cohortWhere} 组合而成，
     * 不再自己拼 FROM/WHERE。</b>理由见 {@link #total}：{@code total} 要复用
     * 同一段 WHERE，两处各拼一遍就会出现「Table 1 说 6,623、预检说 6,624」，
     * 而两边单独看都正常。
     *
     * @param batch 派生快照批号；null/空白表示不钉批次（退回混合批次口径）
     */
    private String selectSql(boolean mysql, CohortFilterSql.Compiled where, String batch,
                             Table1Plan plan, boolean wide) {
        var variables = plan.columns();
        var scope = plan.scope();
        List<String> cols = new ArrayList<>();
        if (wide) {
            cols.add("s.id AS stay_id_key");
            cols.add("p.patient_hash AS subject_id");
            if (scope.includeTime()) cols.add(scope.anchor() + " AS enrollment_time");
            if (scope.diagnosis()) cols.add("(SELECT MAX(dx.diag_name) FROM " + db + ".fact_diagnosis dx"
                    + " WHERE dx.patient_id=s.patient_id AND dx.encounter_id=s.encounter_id"
                    + " AND dx.del_flag='0' AND dx.is_primary_final='1') AS main_diagnosis");
        }
        for (var variable : variables) {
            cols.add(expandSql(variable.sql(), mysql) + " AS " + alias(variable.key()));
        }
        boolean needsScores = variables.stream().anyMatch(v -> Table1Variables.DERIVED_ALIASES.stream()
                .anyMatch(a -> v.sql().contains(a + ".")));
        String sql = "SELECT " + String.join(", ", cols)
                + (needsScores ? cohortFromFull(batch) : cohortFromLite())
                + plan.joins().replace("{db}", db) + cohortWhere(where);
        if (scope.enrollment() != null) {
            sql += " AND s.in_depart_time <= " + scope.anchor() + " AND (s.out_depart_time IS NULL OR s.out_depart_time >= " + scope.anchor() + ")";
        }
        if (!scope.selected().isEmpty()) sql += " AND s.id IN ("
                + String.join(",", java.util.Collections.nCopies(scope.selected().size(), "?")) + ")";
        return wide ? plan.restrict(sql) : sql + " ORDER BY s.id";
    }

    String selectSql(boolean mysql, CohortFilterSql.Compiled where, String batch) {
        return selectSql(mysql, where, batch, Table1Plan.select(Table1Variables.all().stream().map(v -> v.key()).toList(), null), false);
    }

    /**
     * 展开变量 SQL 里的服务端模板占位符。
     *
     * <p><b>只允许两个占位符，且都不接受外部输入：</b>{@code {db}} 来自配置的
     * 科研库逻辑名，{@code {in24h}} 是按方言选定的固定表达式。变量注册表里
     * 的 SQL 由代码写死，用户输入只经 {@code CohortFilterSql} 以 {@code ?}
     * 绑定，故这里做字符串替换不引入注入面。
     *
     * <p><b>为什么 24h 边界要按方言展开：</b>MySQL 用
     * {@code DATE_ADD(..., INTERVAL 24 HOUR)}，DM8 用 {@code DATEADD(HOUR, 24, ...)}；
     * 写成「小时差 ≤ 24」会把 24h59m 的记录也算进来，边界比口径宽。
     */
    private String expandSql(String sql, boolean mysql) {
        String in24h = mysql
                ? "DATE_ADD(s.in_depart_time, INTERVAL 24 HOUR)"
                : "DATEADD(HOUR, 24, s.in_depart_time)";
        return sql.replace("{db}", db).replace("{in24h}", in24h)
                .replace("TIMESTAMPDIFF(", mysql ? "TIMESTAMPDIFF(" : "DATEDIFF(");
    }

    /**
     * 队列 FROM —— <b>精简版</b>：只 {@code dim_stay + dim_patient}。
     *
     * <p><b>为什么可以省掉 4 个派生 LEFT JOIN：</b>{@code CohortFilterSql.scoreSub()}
     * （第 296–299 行）是相关子查询
     * {@code (SELECT MAX(d.col) FROM <db>.<tbl> d WHERE d.stay_id = s.id AND d.del_flag='0')}，
     * <b>只引用 {@code s.}，不引用任何 join 别名</b>。故计数时挂不挂那 4 个 JOIN
     * 结果完全相同——实测（空条件 6,623 vs 6,623、{@code losDaysMin=3} 3,849 vs 3,849，
     * 差异均为 0），而字符串必然不同。
     *
     * <p>这条省的是<b>时间</b>：{@code build()} 会把最多 5 万行读进内存再算
     * SMD 与 p 值，为一个分母付整张 Table 1 的代价是预检 5 秒预算的主要来源。
     * 计数只要的是「这批人有多少」，与派生列无关。
     */
    private String cohortFromLite() {
        return " FROM " + db + ".dim_stay s"
                + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id";
    }

    /**
     * 队列 FROM —— <b>完整版</b>：在精简版之上挂 4 个派生表。
     *
     * <p>派生层每张表一个子查询、按 {@code stay_id} 取 {@code MAX}：
     * 一个停留可能有多行，直接 JOIN 会扇出成多行，{@code n} 凭空变大且不报错。
     * 多行的三种来源：
     * <ol>
     *   <li>不同 {@code algorithm_version}（算法升级后新旧结果并存）；</li>
     *   <li>不同评分时点（同一停留多次评分）；</li>
     *   <li><b>不同 {@code load_batch}</b> —— 实测中最常见的一种。
     *       {@code DerivedLoadTemplate} 重装时只删本批
     *       （{@code DELETE FROM <表> WHERE load_batch = ?}），
     *       历次装载的行会同时留在表里。实测某院四张派生表各有 3 个批次、
     *       每批 6,623 行，且<b>每个 stay 在 3 个批次里都有行</b>。</li>
     * </ol>
     *
     * <p><b>第三种的危害在于它会让 MAX 改变含义。</b>若子查询不限定批次，
     * {@code MAX(sofa_total)} 就不是「同一份数据内取最重的一次」，而是
     * <b>跨三次装载取最大值</b>——实测 {@code derived_apache2.total_score}
     * 有 1,663/6,623 例（25%）在三次装载间取值不一致，{@code derived_sofa} 231 例、
     * {@code derived_kdigo} 133 例。于是 Table 1 里那一列是三次装载的包络，
     * 不对应任何一次真实的数据快照，而单看数字完全正常。
     *
     * <p><b>故本轮把批次谓词下推到这里，先钉批次再聚合。</b>
     * 判据：<b>去重手段不能兼任取值口径</b>——顺序反了，聚合就在替你做选择。
     * 钉住批次之后，同一批次内仍可能多行（上面前两种），
     * {@code MAX} 与 {@code GROUP BY stay_id} 一个字都不用改，
     * 它这才退回它本来的职责：在同一份数据内防扇出。
     *
     * <p>子查询没有别名，故把<b>限定名</b>（{@code <db>.<table>}）当 alias 传给
     * {@link DerivedSnapshot#filter}；{@code <db>.<table>.load_batch} 这样的
     * 三级限定在 MySQL 与 DM8 上都合法。
     *
     * @param batch 派生快照批号；null/空白表示不钉批次（返回空谓词，
     *              即退回"混合批次"口径）。<b>调用方必须知道自己在读混合批次</b>，
     *              不能以为过滤生效了
     */
    private String cohortFromFull(String batch) {
        StringBuilder sb = new StringBuilder(cohortFromLite());
        // 派生层：每张表一个子查询，先按批次裁剪、再取 MAX 保证一停留一行
        sb.append(" LEFT JOIN (SELECT stay_id, MAX(sofa_total) AS sofa_total,"
                + " MAX(missing_item_count) AS missing_item_count"
                + " FROM ").append(db).append(".derived_sofa WHERE del_flag='0'")
                .append(DerivedSnapshot.filter(db + ".derived_sofa", batch))
                .append(" GROUP BY stay_id) sofa ON sofa.stay_id = s.id");
        sb.append(" LEFT JOIN (SELECT stay_id, MAX(total_score) AS total_score"
                + " FROM ").append(db).append(".derived_apache2 WHERE del_flag='0'")
                .append(DerivedSnapshot.filter(db + ".derived_apache2", batch))
                .append(" GROUP BY stay_id) apache2 ON apache2.stay_id = s.id");
        sb.append(" LEFT JOIN (SELECT stay_id, MAX(stage) AS stage"
                + " FROM ").append(db).append(".derived_kdigo WHERE del_flag='0'")
                .append(DerivedSnapshot.filter(db + ".derived_kdigo", batch))
                .append(" GROUP BY stay_id) kdigo ON kdigo.stay_id = s.id");
        sb.append(" LEFT JOIN (SELECT stay_id, MAX(net_72h_ml) AS net_72h_ml"
                + " FROM ").append(db).append(".derived_fluid WHERE del_flag='0'")
                .append(DerivedSnapshot.filter(db + ".derived_fluid", batch))
                .append(" GROUP BY stay_id) fluid ON fluid.stay_id = s.id");
        return sb.toString();
    }

    /**
     * 队列 WHERE —— <b>全类唯一允许直接拼接编译结果的地方</b>。
     *
     * <p>{@code build()}（经 {@link #selectSql}）与 {@link #total} 都只调它。
     * 这不是风格问题：两处各拼一遍，就会出现「页面上的 Table 1 是 6,623 例、
     * 预检里的分母是 6,624 例」，而两个接口单独看都正常，只能靠人工对数字才发现。
     *
     * <p><b>{@code whereClause()} 只含列名与 {@code ?} 占位符</b>（值全在
     * {@code params} 里，见 {@code CohortFilterSql} 的类注释），
     * 故这段文本可以安全地进包（{@code analysis-config.json} 会带它）。
     */
    private String cohortWhere(CohortFilterSql.Compiled where) {
        StringBuilder sb = new StringBuilder(" WHERE s.del_flag = '0'");
        if (where.hasWhere()) {
            sb.append(" AND (").append(where.whereClause()).append(")");
        }
        return sb.toString();
    }

    /**
     * 队列总人数（与 {@link #build} 的 {@code total} 严格同源）。
     *
     * <p><b>为什么必须有这个方法：</b>一致性校验要的是<b>一个分母</b>，
     * 而 {@code build()} 按 {@code Table1Variables.all()} 逐列取数、
     * {@code setMaxRows(50001)}、把最多 5 万行读进内存再算 SMD 与 p 值。
     * 预检里为了一个分母付整张 Table 1 的代价，是 5 秒预算破的直接原因。
     * 而这里只 {@code COUNT(*)}：实测 68–153 ms（6,623 例）。
     *
     * <p><b>为什么省掉 4 个派生 JOIN 是安全的：</b>见 {@link #cohortFromLite()}。
     * 派生子查询只引用 {@code s.}，不引用任何 join 别名，故计数与
     * {@code build()} 的 {@code raw.size()} 必然相等。
     *
     * <p><b>为什么它不带 {@code groupKey}：</b>{@code build()} 的
     * {@code total} 就是 {@code raw.size()}，与怎么分组无关。
     * 带上分组键会让「分组变量有缺失」时多出一个「（缺失）」组，
     * 于是 total 变成一个不该存在的量。
     *
     * <p><b>守卫不比对字符串：</b>「{@code total} 与 {@code build} 的 FROM/WHERE
     * 完全相同」这条断言<b>必然红</b>（FROM 本来就要一繁一简），
     * 而红了之后工程师第一反应是去改测试——<b>测试比实现更容易被改对，
     * 这是最坏的失败模式</b>。故守卫是两条：① 结构守卫（本类里
     * {@code whereClause()} 的直接拼接只出现在 {@link #cohortWhere} 一处）；
     * ② 真库等价守卫（{@code total(f, b) == build(f, null, b).get("total")}，
     * 空条件与 {@code losDaysMin=3} 两组都测）。行为断言能抓「改了 WHERE
     * 忘改另一处」，字符串相等恰恰抓不住「两处文本相同但语义错」。
     *
     * <p><b>为什么必须收同一个 {@code batch}：</b>{@code CohortFilterSql} 里
     * 按派生列筛选的条件（如 SOFA 阈值）会带 {@code load_batch} 谓词。
     * 若 {@code build} 用最新批次、{@code total} 用另一批（或不钉批次），
     * 两者的分母就会不相等——而那正是本条等价守卫要抓的错。
     * 注意本方法的 FROM 仍然只有 {@link #cohortFromLite()}：
     * 派生子查询只被筛选条件的相关子查询引用，不挂在 FROM 上，
     * 故批次只经 {@code compile} 的第 4 参进入，不需要 {@link #cohortFromFull}。
     *
     * @param filter 队列筛选条件；{@code null} 视为不筛选
     * @param batch  派生快照批号；{@code null} 表示由本方法自行解析，
     *               与 {@link #build} 的解析规则完全一致（同一份实现）
     * @throws SQLException 读库失败。<b>不吞异常</b>：把失败折成 0 会让
     *         预检得出「队列为空 → 分母 0 = 图表分母 0 → PASS」，
     *         那是最坏的一种绿灯
     */
    public long total(CohortFilter filter, String batch) throws SQLException {
        CohortFilter f = filter == null ? CohortFilter.empty() : filter;
        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            // 【与 build 同一套解析】两处若各解析一次，理论上可能因入参不同而分叉；
            // 这里刻意保持逐字相同的表达式，使「不传批次的调用方」在两边拿到同一批。
            String b = batch != null ? batch : DerivedSnapshot.resolve(c, db);
            CohortFilterSql.Compiled where = CohortFilterSql.compile(f, db, mysql, b);
            String sql = "SELECT COUNT(*)" + cohortFromLite() + cohortWhere(where);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bindAll(ps, where.params());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        }
    }

    /** 列别名：加前缀避免与 SQL 关键字或派生表列名冲突 */
    static String alias(String key) {
        return "c_" + key;
    }

    /**
     * 读一列的值，并把库里的原值翻译成报表标签。
     *
     * <p><b>翻译必须在「读入内存」这一步做，不能留到序列化时做。</b>
     * 分类变量的计算链路是「原始标签 → 分组成列 → 类别对齐 → 计数矩阵 → 卡方」，
     * 其中类别对齐依赖<b>字符串相等</b>。若一部分值在内存里是 "0"、
     * 另一部分被序列化成「存活」，对齐就会失败，两组矩阵出现错位，
     * 卡方值算出来是错的却不会报错。所以在唯一的入口
     * （本方法）翻译一次，下游全部看到同一套标签。
     *
     * <p>连续变量不受影响（{@code valueLabels} 只对分类有意义）。
     */
    private Object readValue(ResultSet rs, Table1Variables.Variable v) throws SQLException {
        String a = alias(v.key());
        switch (v.kind()) {
            case CONTINUOUS:
                double d = rs.getDouble(a);
                // getDouble 对 NULL 返回 0，必须配 wasNull 才区分得开
                return rs.wasNull() ? null : (Object) d;
            case BINARY:
                // 二分类在库里可能是 tinyint(1)、'0'/'1' 或布尔；统一转成字符串标签
                String b = rs.getString(a);
                if (b == null || b.isBlank()) {
                    return null;
                }
                return v.displayLabel(b.trim());
            case CATEGORICAL:
            default:
                String s = rs.getString(a);
                return s == null || s.isBlank() ? null : v.displayLabel(s.trim());
        }
    }

    private static void bindAll(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    // ---------- 分组 ----------

    /**
     * 分组标签，按「自然序」排列但把缺失放最后。
     *
     * <p><b>缺失组永远在最后</b>，不能按字典序插在中间：读者需要先看到
     * 真实分组之间的比较，缺失组是补充信息。放在中间会让人误以为
     * 它是一个正常的分组。
     *
     * <p><b>有取值映射时改用声明顺序</b>（见 {@link Table1Variables.Variable#orderedDisplayLabels()}）。
     * 映射后按标签自然序排虽然恰好也可能得到「存活 → 死亡」，
     * 但那依赖 Unicode 码点（存 U+5B58 &lt; 死 U+6B7B），
     * 换个字段（如「非计划」U+975E vs「计划」U+8BA1）顺序就反了。
     * 声明顺序才是可预期的：与库值 0→1 一一对应。
     */
    static List<String> collectGroupLabels(List<Map<String, Object>> rows, String groupKey) {
        return collectGroupLabels(rows, groupKey, List.of());
    }

    static List<String> collectGroupLabels(List<Map<String, Object>> rows, String groupKey,
                                           List<String> declaredOrder) {
        java.util.Set<String> present = new java.util.LinkedHashSet<>();
        boolean hasMissing = false;
        for (Map<String, Object> r : rows) {
            Object v = r.get(groupKey);
            if (v == null) {
                hasMissing = true;
            } else {
                present.add(String.valueOf(v));
            }
        }
        List<String> out = new ArrayList<>();
        // 先按声明顺序放已出现的类别，再补声明里没有但实际出现的（防映射漏登记）
        for (String d : declaredOrder) {
            if (present.contains(d)) {
                out.add(d);
            }
        }
        java.util.TreeSet<String> rest = new java.util.TreeSet<>(present);
        rest.removeAll(declaredOrder);
        out.addAll(rest);
        if (hasMissing) {
            out.add(MISSING_GROUP);
        }
        return out;
    }

    /** 缺失组的标签。用全角括号避免与真实类别名冲突 */
    public static final String MISSING_GROUP = "（缺失）";

    static Map<String, Integer> groupSizes(List<Map<String, Object>> rows,
                                           String groupKey, List<String> labels) {
        Map<String, Integer> m = new LinkedHashMap<>();
        if (groupKey == null) {
            return m;
        }
        for (String lb : labels) {
            int n = 0;
            for (Map<String, Object> r : rows) {
                Object v = r.get(groupKey);
                String actual = v == null ? MISSING_GROUP : String.valueOf(v);
                if (actual.equals(lb)) {
                    n++;
                }
            }
            m.put(lb, n);
        }
        return m;
    }

    private static List<Double> valuesOf(List<Map<String, Object>> rows, String key,
                                         String groupKey, String groupLabel) {
        List<Double> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (groupKey != null) {
                Object g = r.get(groupKey);
                String actual = g == null ? MISSING_GROUP : String.valueOf(g);
                if (!actual.equals(groupLabel)) {
                    continue;
                }
            }
            Object v = r.get(key);
            // 【不能写成 out.add(v == null ? null : (Double) v)】
            // 三元表达式在这里会触发拆箱：`null` 字面量与 `(Double) v` 混合时，
            // 编译器把整个表达式推断为 double 类型，于是 null 分支被强制 doubleValue()，
            // 运行时抛 NullPointerException，而报错信息是
            // 「Cannot invoke Double.doubleValue() because Iterator.next() is null」——
            // 完全指不到这三元表达式上，排查花了不少时间。
            // 显式 if 赋值给 Object 类型变量，绕过类型推断。
            Double d = null;
            if (v != null) {
                d = (Double) v;
            }
            out.add(d);
        }
        return out;
    }

    private static List<String> labelsOf(List<Map<String, Object>> rows, String key,
                                         String groupKey, String groupLabel) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (groupKey != null) {
                Object g = r.get(groupKey);
                String actual = g == null ? MISSING_GROUP : String.valueOf(g);
                if (!actual.equals(groupLabel)) {
                    continue;
                }
            }
            Object v = r.get(key);
            out.add(v == null ? null : String.valueOf(v));
        }
        return out;
    }

    // ---------- 单行装配 ----------

    /**
     * 装配一个变量的 Table 1 行。
     *
     * <p>结构：
     * <pre>
     * { key, label, group, kind, unit, note,
     *   overall: {...},               // 整体列
     *   byGroup: { "死亡": {...}, ... },  // 各分组列
     *   test: { method, statistic, df, p, note },   // 组间检验（仅两组时算）
     *   smd: { value, note }          // 标准化差异
     * }
     * </pre>
     *
     * <p><b>三组及以上只算 SMD、不算 p 值。</b>多组比较需要方差分析或
     * Kruskal-Wallis，本版未实现（见 {@link HypothesisTest} 的类注释）；
     * 而 SMD 对多组仍可逐组算「该组 vs 其余」，于是照给。
     * 给一个错误的 p 值比不给更糟。
     */
    private Map<String, Object> buildVariableRow(Table1Variables.Variable v,
                                                 List<Map<String, Object>> rows,
                                                 String groupKey,
                                                 List<String> groupLabels) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", v.key());
        row.put("label", v.label());
        row.put("group", v.group());
        row.put("kind", v.kind().name().toLowerCase());
        row.put("unit", v.unit());
        row.put("note", v.note());

        if (v.kind() == Table1Variables.Kind.CONTINUOUS) {
            buildContinuousRow(row, v, rows, groupKey, groupLabels);
        } else {
            buildCategoricalRow(row, v, rows, groupKey, groupLabels);
        }
        return row;
    }

    private void buildContinuousRow(Map<String, Object> row, Table1Variables.Variable v,
                                    List<Map<String, Object>> rows,
                                    String groupKey, List<String> groupLabels) {
        List<Double> all = valuesOf(rows, v.key(), null, null);
        Descriptive.Continuous overall =
                Descriptive.describeContinuous(all, v.integer());
        row.put("overall", continuousMap(overall));

        Map<String, Object> byGroup = new LinkedHashMap<>();
        List<Descriptive.Continuous> descs = new ArrayList<>();
        List<List<Double>> rawByGroup = new ArrayList<>();
        for (String lb : groupLabels) {
            List<Double> vals = valuesOf(rows, v.key(), groupKey, lb);
            Descriptive.Continuous d = Descriptive.describeContinuous(vals, v.integer());
            byGroup.put(lb, continuousMap(d));
            descs.add(d);
            rawByGroup.add(vals);
        }
        row.put("byGroup", byGroup);

        if (groupLabels.size() == 2 && v.descriptiveOnly()) {
            // 【数据质量指标不做组间检验，但仍给 SMD 作参考】
            // 这类变量（目前只有 sofaMissing）衡量的是「测了多少」而非「病人怎样」。
            // 对两组做 t 检验必然得到小 p（因为测量强度确实随病情变化），
            // 但那个 p 不能解释为「组间临床差异」。此处显式拒算并说明，
            // 而不是让它悄悄混在一堆 p 值里——审稿人只会看到 p<0.001。
            List<Double> e1 = withoutNull(rawByGroup.get(0));
            List<Double> e2 = withoutNull(rawByGroup.get(1));
            row.put("test", testResultMap(HypothesisTest.TestResult.none(
                    "该行为数据质量指标（衡量测量完整度），非临床特征，"
                            + "故不做组间假设检验；其数值差异反映两组测量强度不同")));
            row.put("smd", smdMap(EffectSize.continuous(
                    e1, e2,
                    descs.get(0).mean(), descs.get(0).sd(),
                    descs.get(1).mean(), descs.get(1).sd())));
        } else if (groupLabels.size() == 2) {
            // 【必须剔除 null 再交给检验】valuesOf 保留了 null（供 describeContinuous
            // 统计缺失数），但 HypothesisTest 内部用 `for (double x : v)` 遍历，
            // null 元素会在此处拆箱抛 NPE，报错信息是
            //「Cannot invoke Double.doubleValue() because Iterator.next() is null」——
            // 指向 Iterator 而不指向这里，极难定位。
            // 语义上也应剔除：缺失不参与检验，只影响该组的 describe 结果。
            List<Double> e1 = withoutNull(rawByGroup.get(0));
            List<Double> e2 = withoutNull(rawByGroup.get(1));
            // 【显式传报表级最小样本量】不传即退回「数学可算就算」（minN=2）。
            // 这里明确表达本表不发布不稳定的 p 值：完整度过滤后死亡组常常只剩几例，
            // 那种 p 值与 n=3000 的 p 在版面上无法区分。SMD 不受样本量影响，照给。
            row.put("test", testResultMap(HypothesisTest.compareContinuous(
                    e1, e2, descs.get(0).normal(), descs.get(1).normal(),
                    HypothesisTest.MIN_GROUP_N)));
            row.put("smd", smdMap(EffectSize.continuous(
                    e1, e2,
                    descs.get(0).mean(), descs.get(0).sd(),
                    descs.get(1).mean(), descs.get(1).sd())));
        } else if (groupLabels.size() > 2) {
            row.put("test", testResultMap(HypothesisTest.TestResult.none(
                    "共 " + groupLabels.size() + " 组，多组比较需方差分析或 Kruskal-Wallis，"
                            + "本版未实现；SMD 按「该组 vs 其余」给出")));
            row.put("smd", smdMap(multiGroupSmd(rawByGroup)));
        }
    }

    /**
     * 多组时取「各组 vs 其余」的最大 SMD。
     *
     * <p>与 {@link EffectSize#categoricalMax} 同一思路：Table 1 一行一行看，
     * 逐组展开会让行数爆炸，而最大值回答「最不平衡的是哪一组」。
     */
    private EffectSize.Smd multiGroupSmd(List<List<Double>> groups) {
        double max = 0;
        boolean any = false;
        for (int i = 0; i < groups.size(); i++) {
            // 同 2 组路径：null 必须剔除，否则 running mean 会拆箱抛 NPE
            List<Double> self = withoutNull(groups.get(i));
            List<Double> rest = new ArrayList<>();
            for (int j = 0; j < groups.size(); j++) {
                if (j != i) {
                    rest.addAll(withoutNull(groups.get(j)));
                }
            }
            Descriptive.Continuous ds = Descriptive.describeContinuous(self, false);
            Descriptive.Continuous dr = Descriptive.describeContinuous(rest, false);
            EffectSize.Smd s = EffectSize.continuous(
                    self, rest, ds.mean(), ds.sd(), dr.mean(), dr.sd());
            if (s.computed()) {
                any = true;
                max = Math.max(max, s.value());
            }
        }
        if (!any) {
            return EffectSize.Smd.none("所有组间均无法计算 SMD");
        }
        return new EffectSize.Smd(max, "多组时取「该组 vs 其余」的最大 SMD");
    }

    /**
     * 剔除 null，返回只含有效值的列表。
     *
     * <p><b>这是一个反复踩到的坑的显式封装。</b>{@link #valuesOf} 保留 null
     * 是为了让 {@code describeContinuous} 能统计缺失数；但下游的
     * {@code HypothesisTest.mean/sampleVar} 用 {@code for (double x : v)}
     * 遍历，遇到 null 立刻拆箱抛 NPE，报错栈指向 {@code Iterator.next()}
     * 而不是这里。封成一个具名方法后，调用点一眼能看出「这里在剔缺失」，
     * 而不是散落在各处的临时 filter。
     */
    private static List<Double> withoutNull(List<Double> v) {
        List<Double> out = new ArrayList<>(v.size());
        for (Double x : v) {
            if (x != null) {
                out.add(x);
            }
        }
        return out;
    }

    /**
     * 分类变量行。
     *
     * <p><b>类别集合取「整体」的类别，不做跨组对齐的并集。</b>
     * 若某类别只在整体里出现（两组都没有），它是空行；
     * 若用并集，会出现两组都是 0 的行，读者无从判断「是不是都没发生」。
     * 以整体为准的好处是每一行都至少有一例，且 n(%) 的分母清晰。
     */
    private void buildCategoricalRow(Map<String, Object> row, Table1Variables.Variable v,
                                     List<Map<String, Object>> rows,
                                     String groupKey, List<String> groupLabels) {
        List<String> all = labelsOf(rows, v.key(), null, null);
        Descriptive.Categorical overall = Descriptive.describeCategorical(all);
        row.put("overall", categoricalMap(overall));

        List<String> categoryLabels = overall.categories().stream()
                .map(Descriptive.Category::label).toList();
        row.put("categories", categoryLabels);

        Map<String, Object> byGroup = new LinkedHashMap<>();
        List<int[]> countsByGroup = new ArrayList<>();
        List<Integer> totalsByGroup = new ArrayList<>();
        for (String lb : groupLabels) {
            // 关键：按「整体」的类别顺序统计，保证各行对齐同一类别
            List<String> vals = labelsOf(rows, v.key(), groupKey, lb);
            Descriptive.Categorical d = Descriptive.describeCategorical(vals);
            Map<String, Object> m = categoricalMap(d);
            byGroup.put(lb, m);
            int[] counts = new int[categoryLabels.size()];
            for (int i = 0; i < categoryLabels.size(); i++) {
                final String cat = categoryLabels.get(i);
                counts[i] = d.categories().stream()
                        .filter(x -> x.label().equals(cat))
                        .mapToInt(Descriptive.Category::n).sum();
            }
            countsByGroup.add(counts);
            totalsByGroup.add(d.total());
        }
        row.put("byGroup", byGroup);

        if (groupLabels.size() == 2 && v.descriptiveOnly()) {
            // 见连续变量路径的长注释：同义/质量类变量不做组间检验。
            // 分类版尤其危险——按 deceased 分组时 outcome 会给 SMD 1.750，
            // 那实际是「两个结局字段的一致程度」，不是组间临床差异。
            row.put("test", testResultMap(HypothesisTest.TestResult.none(
                    "该行与分组变量同义或属数据质量指标，不做组间假设检验；"
                            + "SMD 仅反映两字段的一致程度，不可作为组间差异解读")));
            row.put("smd", smdMap(EffectSize.categoricalMax(
                    countsByGroup.get(0), countsByGroup.get(1))));
        } else if (groupLabels.size() == 2) {
            row.put("test", testResultMap(
                    HypothesisTest.compareCategorical(countsByGroup.get(0), countsByGroup.get(1))));
            row.put("smd", smdMap(EffectSize.categoricalMax(
                    countsByGroup.get(0), countsByGroup.get(1))));
        } else if (groupLabels.size() > 2) {
            row.put("test", testResultMap(HypothesisTest.TestResult.none(
                    "共 " + groupLabels.size() + " 组，多组分类比较需 R×C 卡方，本版未实现")));
            row.put("smd", smdMap(categoricalMultiSmd(countsByGroup, totalsByGroup)));
        }
    }

    private EffectSize.Smd categoricalMultiSmd(List<int[]> counts, List<Integer> totals) {
        double max = 0;
        boolean any = false;
        for (int i = 0; i < counts.size(); i++) {
            int[] rest = new int[counts.get(i).length];
            int restTotal = 0;
            for (int j = 0; j < counts.size(); j++) {
                if (j == i) {
                    continue;
                }
                for (int k = 0; k < rest.length; k++) {
                    rest[k] += counts.get(j)[k];
                }
                restTotal += totals.get(j);
            }
            EffectSize.Smd s = EffectSize.categoricalMax(counts.get(i), rest);
            if (s.computed()) {
                any = true;
                max = Math.max(max, s.value());
            }
        }
        if (!any) {
            return EffectSize.Smd.none("所有组间均无法计算 SMD");
        }
        return new EffectSize.Smd(max, "多组时取「该组 vs 其余」的最大 SMD");
    }

    // ---------- 序列化 ----------

    private static Map<String, Object> continuousMap(Descriptive.Continuous d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", d.n());
        m.put("missing", d.missing());
        m.put("mean", round(d.mean(), 2));
        m.put("sd", round(d.sd(), 2));
        m.put("median", round(d.median(), 2));
        m.put("q1", round(d.q1(), 2));
        m.put("q3", round(d.q3(), 2));
        m.put("min", round(d.min(), 2));
        m.put("max", round(d.max(), 2));
        m.put("normal", d.normal());
        m.put("display", d.format());
        // 缺失率显式给出：读者需要知道这行的分母是不是完整的
        m.put("missingRate", d.n() + d.missing() == 0
                ? null
                : round(d.missing() * 100.0 / (d.n() + d.missing()), 1));
        return m;
    }

    private static Map<String, Object> categoricalMap(Descriptive.Categorical d) {
        Map<String, Object> m = new LinkedHashMap<>();
        // n 与 total 在这里是同一个数（非缺失例数 = 百分比的分母）。
        // 两个键都给，是因为连续行只有 n、分类行原本只有 total：
        // 下游若按「n 就是这一行实际参与计算的例数」去读，遇到分类行会读到 null；
        // 而按「total 减 missing」去还原，会得到负数——total 本来就不含缺失。
        // 一处口径两个名字，代价是冗余；一处口径没有名字，代价是一列负 n 进了交付包。
        m.put("n", d.total());
        m.put("total", d.total());
        m.put("missing", d.missing());
        List<Map<String, Object>> cats = new ArrayList<>();
        for (Descriptive.Category cat : d.categories()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("label", cat.label());
            cm.put("n", cat.n());
            cm.put("pct", round(cat.pct(), 1));
            cm.put("display", cat.format());
            cats.add(cm);
        }
        m.put("categories", cats);
        m.put("missingRate", d.total() + d.missing() == 0
                ? null
                : round(d.missing() * 100.0 / (d.total() + d.missing()), 1));
        return m;
    }

    private static Map<String, Object> testResultMap(HypothesisTest.TestResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("method", r.method());
        m.put("computed", r.computed());
        m.put("statistic", r.statistic() == null ? null : round(r.statistic(), 3));
        m.put("df", r.df() == null ? null : round(r.df(), 2));
        m.put("p", r.pValue() == null ? null : round(r.pValue(), 4));
        m.put("pDisplay", r.formatP());
        m.put("significant", r.significant());
        m.put("note", r.note());
        return m;
    }

    private static Map<String, Object> smdMap(EffectSize.Smd s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", s.value() == null ? null : round(s.value(), 3));
        m.put("computed", s.computed());
        m.put("balanced", s.balanced());
        m.put("display", s.format());
        m.put("note", s.note());
        return m;
    }

    private static double round(double v, int digits) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return v;
        }
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    // ---------- 说明 ----------

    private static String note(int total, Table1Variables.Variable groupVar, long sofaUsable, boolean hasSofa) {
        return noteBasis(total, groupVar) + noteMethods() + (hasSofa ? scoreCaliberNote(total, sofaUsable) : "");
    }

    /**
     * 表注的结构化版本：三条编号注。
     *
     * <p><b>为什么不是一整段。</b>原来 {@link #note} 拼出的是约 300 字的连续散文，
     * 在页面上占掉九行，读者无从知道哪一句在讲分母、哪一句在讲检验选择。
     * 三条注各管一件事，标题就是索引，扫一眼就知道要不要读下去。
     *
     * <p>内容与 {@link #note} 同源（复用下面三个方法），因此页面与导出包不会漂移；
     * 篇幅不减，只是被编号分开了。
     */
    private static List<Map<String, String>> notes(int total, Table1Variables.Variable groupVar,
                                                    long sofaUsable, boolean hasSofa) {
        List<Map<String, String>> list = new ArrayList<>();
        list.add(noteItem("分母与取样", noteBasis(total, groupVar)));
        list.add(noteItem("描述与检验", noteMethods()));
        if (hasSofa) {
            list.add(noteItem("评分行的完整度过滤", scoreCaliberNote(total, sofaUsable)));
        }
        list.add(noteItem("新增临床变量的识别口径", clinicalVariableNote()));
        return list;
    }

    /**
     * 合并症/感染部位/乳酸/治疗支持的口径，页面表注与出包脚注共用。
     *
     * <p>这段必须随包外发：诊断文本归类和「有无记录」标志若只写进代码，
     * 包里的「否」会被读成「临床排除」，而它实际只表示「有记录但未命中」。
     */
    public static String clinicalVariableNote() {
        return "合并症与感染部位由本次住院诊断名称关键词归类：「否」或「未见感染诊断」"
                + "仅表示存在诊断记录但未命中，无诊断记录计为缺失；"
                + "它们不是既往史确认、微生物学或临床感染判定。"
                + "乳酸取入 ICU 后 24h 内且不晚于出科的血气最大值。"
                + "血管活性药与机械通气仅判有无相应记录，不折算剂量、时长或通气参数。";
    }

    private static Map<String, String> noteItem(String title, String text) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("text", text);
        return m;
    }

    /** 第一段：这些数字来自哪次查询、分母之间怎么对得上。 */
    private static String noteBasis(int total, Table1Variables.Variable groupVar) {
        StringBuilder sb = new StringBuilder();
        sb.append("整体列与各分组列均来自同一次查询（共 ").append(total).append(" 次停留），")
                .append("因此「整体 n = 各组 n 之和」恒成立。");
        if (groupVar != null) {
            sb.append("分组变量「").append(groupVar.label()).append("」的缺失单独成组，不并入任何一组；")
                    .append("该变量自身不重复成行，其分布见列标题的分组例数。");
        }
        return sb.toString();
    }

    /** 第二段：描述方式与检验方法是怎么选的。 */
    private static String noteMethods() {
        StringBuilder sb = new StringBuilder();
        sb.append("连续变量按分布自动选择描述方式：正态用 mean ± SD，偏态用 median [Q1, Q3]；")
                .append("检验方法随之选择（Welch t / Mann-Whitney U）。")
                .append("分类变量用 n(%)，期望频数 < 5 时自动切 Fisher 精确检验。")
                .append("SMD（标准化差异）与样本量无关，< 0.1 视为两组可比，")
                .append("建议与 p 值并列解读——大样本下 p 会因微小差异而显著。")
                .append("较小一组例数 < ").append(HypothesisTest.MIN_GROUP_N)
                .append(" 时不计算 p 值（此时 p 对单个观测的去留过于敏感），SMD 仍给出。");
        return sb.toString();
    }

    /**
     * 评分口径脚注：SOFA 完整度过滤 + APACHE II 不列的原因。
     *
     * <p><b>单独抽成公开方法，因为页面与出包是两个出口。</b>
     * {@code PackTextWriter} 生成 {@code table1.md / table1.csv} 时需要同一段话；
     * 若在那边照抄一份，两处必然漂移——而漂移的后果是「页面说缺项 ≤1 才计入、
     * 包里的表却列了全部」这种同编号两答案，且接收方无法判断该信哪一个。
     *
     * <p><b>例数必须由调用方传入，不许写在这里。</b>这是本方法存在的第二个理由：
     * 实测同一口径在三个装载批次上的可用例数为 145 / 38 / 38，
     * 任何写死的数字都会在下一次装载后与表格自相矛盾。
     * {@code total <= 0} 时只输出口径、不输出去例数（如空队列）。
     *
     * @param total      本批队列例数（{@code Table 1} 的 total）
     * @param sofaUsable 本批中缺项 ≤{@link ChartService#SOFA_USABLE_MISSING} 的例数
     */
    public static String scoreCaliberNote(long total, long sofaUsable) {
        StringBuilder sb = new StringBuilder();
        sb.append("SOFA 与 APACHE II 的总分均为「已知项之和」，")
                .append("不同完整度之间不可比，故按完整度过滤后计入：")
                .append("SOFA 依方案 §5.1 要求「完整度 ≥5/6」取缺项 ≤")
                .append(ChartService.SOFA_USABLE_MISSING)
                // 【必须写明「缺 1 项 = 五项之和」】
                // 缺项 ≤1 是「可入组」，不是「六项齐全」。实际执行中缺项高度集中：
                // 某一项的事实层未装载时，几乎所有入组样本都在同一项上缺失，
                // 于是这一列读起来像「完整 SOFA」，实际是「少一项的保守下界」。
                // 这属于口径，不是实测值，写死在文案里不会随批次失效。
                .append("，缺 1 项者为其余五项之和，属保守下界，"
                        + "不可与完整六项评分直接比较");
        if (total > 0) {
            sb.append("，本批 ").append(total).append(" 例中 ").append(sofaUsable)
                    .append(" 例达标（缺失率 ")
                    .append(percent(total - sofaUsable, total)).append("%）");
        }
        sb.append("；APACHE II 因 14 项中多数无事实层来源、无一例构成完整评分，")
                .append("且各档缺失组合亦不同质，任一子集都不构成可解释的 APACHE II，")
                .append("故本表不列该行——这是事实层待补的缺口，不是本表取舍。");
        return sb.toString();
    }

    /** 百分比，保留 1 位小数（与前端 {@code missingRate} 的精度一致） */
    private static String percent(long part, long whole) {
        if (whole <= 0) {
            return "—";
        }
        double p = part * 100.0 / whole;
        return String.valueOf(Math.round(p * 10) / 10.0);
    }

    /**
     * 取某变量「整体列」的非缺失例数。
     *
     * <p>从**已装好的行**里读，而不是再查一次库：Table 1 的核心不变量是
     * 「表里的数字与脚注讲的是同一批人」，再查一次就可能在两次之间遇到重装。
     */
    private static long overallCount(List<Map<String, Object>> rows, String key) {
        for (Map<String, Object> r : rows) {
            if (!key.equals(r.get("key"))) {
                continue;
            }
            Object o = r.get("overall");
            if (o instanceof Map<?, ?> m && m.get("n") instanceof Number n) {
                return n.longValue();
            }
        }
        return 0;
    }

    /**
     * 把「本批缺项分布」实时追加到 {@code sofaMissing} 行的说明里。
     *
     * <p>这一行的价值就在于分布形态：读者看到「缺 6 项 3,325 例」才明白
     * 上面那行 SOFA 为什么只剩少数例。原先这段分布是写死在 {@code note} 文案里的，
     * 换一个装载批次就与表格不符，故改为从本次取到的原始行统计。
     *
     * <p>分母是「有评分记录的停留数」，不含完全没有评分行的停留——
     * 后者在 {@code overall.missing} 里，两者含义不同，不能混成一个百分比。
     */
    private static void appendSofaMissingDistribution(List<Map<String, Object>> rows,
                                                      List<Map<String, Object>> raw) {
        if (rows.isEmpty() || raw.isEmpty()) {
            return;
        }
        int[] cnt = new int[7];
        long scored = 0;
        for (Double v : valuesOf(raw, "sofaMissing", null, null)) {
            if (v == null) {
                continue;
            }
            int k = (int) Math.round(v);
            if (k >= 0 && k < cnt.length) {
                cnt[k]++;
                scored++;
            }
        }
        if (scored == 0) {
            return;
        }
        StringBuilder dist = new StringBuilder();
        for (int k = 0; k < cnt.length; k++) {
            if (k > 0) {
                dist.append('、');
            }
            dist.append(k == 0 ? "齐全" : "缺 " + k + " 项").append(' ').append(cnt[k]).append(" 例");
        }
        dist.append("（合计 ").append(scored).append(" 例有评分记录）");
        for (Map<String, Object> r : rows) {
            if ("sofaMissing".equals(r.get("key"))) {
                r.put("note", r.get("note") + "。本批分布：" + dist);
                return;
            }
        }
    }
}

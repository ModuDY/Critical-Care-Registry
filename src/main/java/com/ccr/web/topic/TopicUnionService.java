package com.ccr.web.topic;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.CsvFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 主题下的跨课题队列合并（联合分析）。
 *
 * <p><b>这个类只做三件事</b>：取每个课题最新一份 ready 数据集 → 对齐列集 →
 * 输出合并结果与口径对照。它<b>不做</b>统计分析与建模，页面必须常驻一句
 * 「本结果只做队列合并与口径对照，不替代统计分析与建模」——
 * 这句话不是免责声明，而是防止有人把合并表的行数当成研究样本量。
 *
 * <p><b>为什么不用 {@code ROW_NUMBER()}</b>：仓库把 MySQL 5.7 兼容当硬约束，
 * 而窗口函数在 5.7 里不存在。合并用 {@code MAX()} 聚合 ——
 * 它在 MySQL 5.7 / MariaDB / DM8 三端语义一致。同一 {@code stay_id} 在多个课题里
 * 取值理论相同（同源同事实，只是队列条件不同），{@code MAX()} 只是去重时的
 * 确定性取值，<b>不做跨课题取值冲突检测</b>；这一点必须写进返回体的 note，
 * 否则「两课题同一 stay 的乳酸值不同」时，用户会以为系统取了错的那个。
 *
 * <p><b>为什么覆盖率要 {@code COUNT(DISTINCT CASE WHEN c IS NOT NULL THEN stay_id END)}</b>：
 * {@code COUNT(col)} 数的是非空<b>行</b>数。同一患者测 10 次乳酸，{@code COUNT(col)}
 * 会算成 10，而覆盖率的分母是「人」不是「行」——这是 {@code VariableCatalog}
 * 反复强调的同一条纪律。用 {@code CASE WHEN ... THEN stay_id} 再 {@code DISTINCT}，
 * 分母才是人。
 *
 * <p><b>为什么分页不用 {@code LIMIT}</b>：{@code LIMIT/OFFSET} 在 MySQL 与 DM8 上
 * 语法不同（{@code NotifyService} 已记录）。改为 Java 侧截断前
 * {@link #MAX_ROWS} 行 + {@code total} 由 {@code COUNT} 给出，页面注明
 * 「仅显示前 500 行，导出看全量」。
 *
 * <p><b>关于 {@link #alignColumns} 的 partial 分支（仅在部分数据集存在的列）</b>：
 * 当前宽表列集是固定的 —— {@code wideSelect()} 恒为 13 个基础列 + MetricRegistry
 * 逐项 + {@code sofa_missing}，任何一次构建都是同一组列，因此正常构建路径下
 * {@code partial} <b>恒为空</b>，该分支在产线上不可达（QA 是靠 {@code ALTER TABLE
 * DROP COLUMN} 造旧版快照才走到的）。实现与单测都保留：等 T10 的变量定义真的
 * 支持按变量子集裁剪宽表列，数据集之间才可能天然出现列集差异，届时这条分支
 * 自动生效。在那之前不要为它造现场用例，也不要把「partial 为空」当成缺陷。
 */
@Service
public class TopicUnionService {

    private static final Logger log = LoggerFactory.getLogger(TopicUnionService.class);

    /**
     * 页面/接口一次最多回多少行。
     *
     * <p>500 是「够看一眼分布、又不至于把浏览器拖死」的折中。合并结果可能有几十万行，
     * 而 JSON 序列化的成本与行数成正比；真正要全量的人应该走导出。
     */
    static final int MAX_ROWS = 500;

    /**
     * 覆盖率 SQL 一次最多带多少列。
     *
     * <p>宽表可能有两三百列；一条 SQL 里塞两百个 {@code COUNT(DISTINCT CASE ...)}
     * 会撞上两端的语句长度限制，也会让优化器放弃索引。40 列一块是实测可接受的上限，
     * 分块后仍是「每课题一条 SQL」的量级（只是分成几次）。
     */
    static final int COVERAGE_CHUNK = 40;

    /** 合并键的候选名，按优先级。宽表实际列名历史上用过两种 */
    static final List<String> KEY_CANDIDATES = List.of("stay_id", "stay_id_key");

    /** 输出里统一使用的合并键列名 */
    static final String KEY_ALIAS = "stay_id";

    /**
     * 不进合并结果的保留列。
     *
     * <p>{@code stay_id}/{@code stay_id_key} 单独处理（它们是键，不是变量）；
     * 其余是审计与批次列 —— 它们描述「这一行是哪次装载写的」，
     * 合并两批之后这个信息只对其中一批成立，留着会误导。
     */
    static final List<String> RESERVED = List.of("stay_id", "stay_id_key", "del_flag",
            "del_by", "del_time", "create_by", "create_time", "update_by", "update_time",
            "load_batch", "tenant_id", "sort_no", "status", "id");

    private static final Pattern SAFE_IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final DataSourceRegistry registry;
    private final String db;
    private final com.ccr.web.auth.UserService users;

    public TopicUnionService(DataSourceRegistry registry, DataSourceProperties props,
                            com.ccr.web.auth.UserService users) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
        this.users = users;
    }

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(registry.getResearch());
    }

    // ================================================================
    // 列集对齐（纯函数，可单测）
    // ================================================================

    /**
     * 列集对齐结果。
     *
     * @param common 所有数据集都有的列（交集），顺序 = 首次出现的顺序
     * @param all    全部列（并集），顺序 = 首次出现的顺序
     * @param partial 只有部分数据集有的列，带「哪几个数据集有」
     */
    public record Alignment(List<String> common, List<String> all, List<Partial> partial) {
    }

    /** 部分列：列名 + 拥有它的数据集下标（0 起，对应传入顺序） */
    public record Partial(String name, List<Integer> owners) {
    }

    /**
     * 重叠行数 = 各课题行数之和 − 合并去重后的行数。
     *
     * <p>同一患者被 N 个课题各计一次，多出来的就是重叠。数学上它一定
     * ≥ 0（去重只会减少），故这里显式夹到 0 —— 真出现负值说明
     * {@code research_dataset.row_count} 与表内实际行数不一致
     * （数据集构建后源表被改过），那是数据侧的问题，不该让页面显示
     * 「重叠 -1234 行」这种一看就不像人话的数字。
     *
     * <p>抽成 {@code static} 纯函数是为了能单测：这个减法的方向写反了
     * （{@code mergedRows - sumRows}）不会报错，只会让「重叠」变成一个负数，
     * 而负数的绝对值看起来同样像个合理的统计量。
     */
    public static long overlapRows(long sumRows, long mergedRows) {
        long diff = sumRows - mergedRows;
        return diff < 0 ? 0L : diff;
    }

    /**
     * 求交集 / 并集，并标出每个部分列的来源。
     *
     * <p>抽成 {@code static} 纯函数是为了能单测：这个函数错了，症状是
     * 「合并结果里某列全是 NULL」——而 NULL 在宽表里本来就合法，
     * 不会报错，只会让人拿到一份看起来正常的错数据。
     *
     * <p>列顺序取「首次出现」而不是字典序：字典序会把 {@code subject_id}
     * 排到 {@code age} 前面，而人读表时习惯先看到标识列与人口学列。
     *
     * @param columnsByDataset 每个数据集的列名集合，顺序即数据集顺序
     */
    public static Alignment alignColumns(List<Set<String>> columnsByDataset) {
        List<String> allOrder = new ArrayList<>();
        Map<String, List<Integer>> owners = new LinkedHashMap<>();
        int n = columnsByDataset == null ? 0 : columnsByDataset.size();
        for (int i = 0; i < n; i++) {
            Set<String> cols = columnsByDataset.get(i);
            if (cols == null) {
                continue;
            }
            for (String c : cols) {
                if (c == null || c.isBlank()) {
                    continue;
                }
                if (!owners.containsKey(c)) {
                    allOrder.add(c);
                    owners.put(c, new ArrayList<>());
                }
                owners.get(c).add(i);
            }
        }
        List<String> common = new ArrayList<>();
        List<Partial> partial = new ArrayList<>();
        for (String c : allOrder) {
            List<Integer> who = owners.get(c);
            if (who.size() == n) {
                common.add(c);
            } else {
                partial.add(new Partial(c, List.copyOf(who)));
            }
        }
        return new Alignment(List.copyOf(common), List.copyOf(allOrder), List.copyOf(partial));
    }

    // ================================================================
    // 主流程
    // ================================================================

    /**
     * 合并主题下若干课题的队列。
     *
     * @param topicCode   主题编码
     * @param requested   只合并这些课题（空 = 主题下全部关联课题）
     * @param username    当前登录名（ACL 判定）
     * @param role        当前角色（ACL 判定）
     * @param commonOnly  只输出公共列（页面「仅看公共列」开关）
     * @return 见类注释；失败时 {@code ok:false} 且带 {@code excluded}
     */
    public Map<String, Object> union(String topicCode, List<String> requested,
                                     String username, String role, boolean commonOnly) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("topicCode", topicCode);
        List<Map<String, Object>> excluded = new ArrayList<>();
        out.put("excluded", excluded);

        if (topicCode == null || topicCode.isBlank()) {
            out.put("ok", false);
            out.put("message", "缺少主题编码");
            return out;
        }

        // ---- 1. 主题下的课题（按关系类型排：主课题优先） ----
        List<Map<String, Object>> links;
        try {
            links = jdbc().queryForList("SELECT tp.project_code, tp.relation_type, p.project_name"
                    + " FROM " + db + ".research_topic_project tp"
                    + " LEFT JOIN " + db + ".research_project p"
                    + "   ON p.project_code = tp.project_code AND p.del_flag = '0'"
                    + " WHERE tp.del_flag = '0' AND tp.topic_code = ?"
                    + " ORDER BY CASE tp.relation_type WHEN 'CORE' THEN 0 WHEN 'RELATED' THEN 1 ELSE 2 END,"
                    + " tp.project_code", topicCode);
        } catch (Exception e) {
            log.warn("联合分析读取主题课题失败：{}", e.getMessage());
            out.put("ok", false);
            out.put("degraded", true);
            out.put("message", "主题课题关联表不可读（请确认 028_topics.sql 已执行）");
            out.put("note", "主题课题关联表不可读：" + e.getMessage());
            return out;
        }

        Map<String, String> nameByCode = new LinkedHashMap<>();
        List<String> orderedCodes = new ArrayList<>();
        for (Map<String, Object> r : links) {
            String code = str(r.get("project_code"));
            nameByCode.put(code, str(r.get("project_name")));
            orderedCodes.add(code);
        }

        if (requested != null && !requested.isEmpty()) {
            List<String> filtered = new ArrayList<>();
            for (String code : requested) {
                if (code == null || code.isBlank()) {
                    continue;
                }
                if (!nameByCode.containsKey(code)) {
                    excluded.add(excluded(code, null, "未关联到此主题"));
                    continue;
                }
                if (!filtered.contains(code)) {
                    filtered.add(code);
                }
            }
            orderedCodes = filtered;
        }

        // ---- 2. 每课题取最新一份 ready 数据集，并做 ACL ----
        List<Src> srcs = new ArrayList<>();
        for (String code : orderedCodes) {
            Src src = resolveSource(code, nameByCode.get(code));
            if (src.reason != null) {
                excluded.add(excluded(code, nameByCode.get(code), src.reason));
                continue;
            }
            if (src.columns.isEmpty()) {
                excluded.add(excluded(code, nameByCode.get(code), "宽表没有可合并的列"));
                continue;
            }
            if (src.keyColumn == null) {
                excluded.add(excluded(code, nameByCode.get(code),
                        "宽表缺少合并键（stay_id / stay_id_key 均不存在）"));
                continue;
            }
            if (src.table == null) {
                excluded.add(excluded(code, nameByCode.get(code), "数据集没有落地表名"));
                continue;
            }
            String level = users.datasetAccess(src.datasetCode, username, role);
            if (level == null) {
                // 不静默跳过：用户勾了 3 个课题却只看到 2 个，
                // 必须能指着 excluded 说清「第 3 个为什么不在」
                excluded.add(excluded(code, nameByCode.get(code),
                        "无该数据集（" + src.datasetCode + "）的读取权限"));
                continue;
            }
            srcs.add(src);
        }

        if (srcs.size() < 2) {
            out.put("ok", false);
            out.put("message", "至少需要 2 个可读且有数据集的课题，当前可用 " + srcs.size() + " 个");
            out.put("projects", List.of());
            out.put("columns", Map.of("common", List.of(), "partial", List.of(), "all", List.of()));
            out.put("rows", List.of());
            out.put("note", "本结果只做队列合并与口径对照，不替代统计分析与建模");
            return out;
        }

        // ---- 3. 列集对齐 ----
        List<Set<String>> colSets = new ArrayList<>();
        for (Src s : srcs) {
            colSets.add(new LinkedHashSet<>(s.columns));
        }
        Alignment align = alignColumns(colSets);
        List<String> outCols = commonOnly ? align.common() : align.all();

        // ---- 4. 投影 SQL（每条 UPDATE 用 UNION ALL，列缺失补 NULL） ----
        List<String> projects = new ArrayList<>();
        List<Map<String, Object>> projectRows = new ArrayList<>();
        List<Map<String, Object>> coverage = new ArrayList<>();
        String quote = identifierQuote();
        long sumRows = 0L;
        long counted = 0L;

        try {
            StringBuilder inner = new StringBuilder();
            List<String> keyExprs = new ArrayList<>();
            for (int i = 0; i < srcs.size(); i++) {
                Src s = srcs.get(i);
                if (i > 0) {
                    inner.append(" UNION ALL ");
                }
                inner.append("SELECT ").append(q(quote, s.keyColumn)).append(" AS ")
                        .append(q(quote, KEY_ALIAS));
                for (String c : outCols) {
                    inner.append(", ");
                    inner.append(s.columns.contains(c) ? q(quote, c) : "NULL AS " + q(quote, c));
                }
                inner.append(" FROM ").append(q(quote, s.table));
                if (s.hasDelFlag) {
                    inner.append(" WHERE ").append(q(quote, "del_flag")).append(" = '0'");
                }
                projects.add(s.projectCode);
                sumRows += s.rowCount;
                counted += s.rowCount;
                keyExprs.add("SELECT " + q(quote, s.keyColumn) + " AS " + q(quote, KEY_ALIAS)
                        + " FROM " + q(quote, s.table)
                        + (s.hasDelFlag ? " WHERE " + q(quote, "del_flag") + " = '0'" : ""));

                Map<String, Object> pr = new LinkedHashMap<>();
                pr.put("projectCode", s.projectCode);
                pr.put("projectName", s.projectName);
                pr.put("datasetCode", s.datasetCode);
                pr.put("datasetName", s.datasetName);
                pr.put("rowCount", s.rowCount);
                pr.put("keyColumn", s.keyColumn);
                projectRows.add(pr);
            }

            // ---- 5. 三个口径数字：mergedRows 用 UNION（去重）一次算 ----
            long mergedRows = countUnion(keyExprs);
            long overlapRows = overlapRows(sumRows, mergedRows);
            if (sumRows - mergedRows < 0) {
                // 理论上不会发生；真发生了说明 row_count 与实际行数不一致
                // （数据集构建后源表被改过），此时报 0 并把怀疑写进 note，
                // 不要往下抛一个负数让页面显示「重叠 -1234 行」
                out.put("rowCountSuspect", true);
            }

            // ---- 6. 结果行（Java 截断） ----
            String mergeSql = "SELECT " + q(quote, KEY_ALIAS)
                    + (outCols.isEmpty() ? "" : ", " + maxExprs(quote, outCols))
                    + " FROM (" + inner + ") u GROUP BY " + q(quote, KEY_ALIAS);
            List<Map<String, Object>> rows = queryRows(mergeSql, outCols);

            // ---- 7. 覆盖率：每课题一条 SQL（分块 40 列） ----
            for (Src s : srcs) {
                coverage.add(coverageOf(s, outCols, quote));
            }

            out.put("projects", projectRows);
            Map<String, Object> columns = new LinkedHashMap<>();
            columns.put("common", align.common());
            List<Map<String, Object>> partial = new ArrayList<>();
            for (Partial p : align.partial()) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("name", p.name());
                List<String> who = new ArrayList<>();
                for (Integer idx : p.owners()) {
                    who.add(srcs.get(idx).projectCode);
                }
                pm.put("projects", who);
                partial.add(pm);
            }
            columns.put("partial", partial);
            columns.put("all", align.all());
            out.put("columns", columns);

            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("sumRows", sumRows);
            counts.put("mergedRows", mergedRows);
            counts.put("overlapRows", overlapRows);
            out.put("counts", counts);

            out.put("coverage", coverage);
            out.put("rows", rows);
            out.put("total", mergedRows);
            out.put("truncated", mergedRows > rows.size());
            out.put("keyColumn", KEY_ALIAS);
            out.put("commonOnly", commonOnly);

            StringBuilder note = new StringBuilder();
            note.append("本结果只做队列合并与口径对照，不替代统计分析与建模。");
            note.append("合并键为 ").append(KEY_ALIAS);
            boolean aliased = srcs.stream().anyMatch(s -> !KEY_ALIAS.equals(s.keyColumn));
            if (aliased) {
                note.append("（源宽表键列名为 stay_id_key，此处统一取别名为 ").append(KEY_ALIAS).append("）");
            }
            note.append("；同一患者在多课题取值不同时取 MAX，本视图不做跨课题取值冲突检测。");
            note.append("覆盖率的分母是人（COUNT DISTINCT 患者），不是行数。");
            if (mergedRows > rows.size()) {
                note.append("仅显示前 ").append(rows.size()).append(" 行，完整 ").append(mergedRows)
                        .append(" 行请走导出。");
            }
            if (Boolean.TRUE.equals(out.get("rowCountSuspect"))) {
                note.append("注意：数据集登记的行数之和小于合并去重行数，说明某份数据集的 row_count "
                        + "与表内实际行数不一致（构建后源表被改过），口径对照仅供参考。");
            }
            out.put("note", note.toString());
            out.put("degraded", false);
            return out;
        } catch (Exception e) {
            log.error("联合分析失败 topicCode={}", topicCode, e);
            out.put("ok", false);
            out.put("message", "联合分析失败：" + e.getMessage());
            out.put("note", "本结果只做队列合并与口径对照，不替代统计分析与建模");
            out.put("projects", projectRows);
            out.put("counts", Map.of("sumRows", sumRows, "mergedRows", 0, "overlapRows", 0));
            out.put("rows", List.of());
            out.put("excluded", excluded);
            return out;
        }
    }

    // ================================================================
    // 单个课题 → 数据源
    // ================================================================

    /** 一个可参与合并的数据集 */
    private static final class Src {
        String projectCode;
        String projectName;
        String datasetCode;
        String datasetName;
        String table;
        long rowCount;
        boolean hasDelFlag;
        String keyColumn;
        List<String> columns = List.of();
        String reason;
    }

    /**
     * 取某课题最新一份 ready 数据集，读它的列集。
     *
     * <p>不用 {@code LIMIT 1}：方言差异（MySQL/DM8）。改为全取后在 Java 取首个 ——
     * 一个课题的数据集数量是个位数，全取的成本可以忽略。
     *
     * <p>列集用 {@code SELECT * FROM t WHERE 1 = 0} + {@code ResultSetMetaData}：
     * 这是唯一能同时拿到「列名」与「真实表名」的方式；查 {@code information_schema}
     * 在 DM8 上要走另一套视图，两端写法会分叉。
     */
    private Src resolveSource(String projectCode, String projectName) {
        Src s = new Src();
        s.projectCode = projectCode;
        s.projectName = projectName;
        List<Map<String, Object>> ds;
        try {
            ds = jdbc().queryForList("SELECT dataset_code, dataset_name, table_name, row_count"
                    + " FROM " + db + ".research_dataset"
                    + " WHERE del_flag = '0' AND project_code = ? AND build_status = 'ready'"
                    + " AND table_name IS NOT NULL"
                    + " ORDER BY last_build_time DESC, id DESC", projectCode);
        } catch (Exception e) {
            s.reason = "数据集登记表不可读：" + e.getMessage();
            return s;
        }
        if (ds.isEmpty()) {
            s.reason = "没有可用的已构建数据集（build_status='ready'）";
            return s;
        }
        Map<String, Object> first = ds.get(0);
        s.datasetCode = str(first.get("dataset_code"));
        s.datasetName = str(first.get("dataset_name"));
        s.table = str(first.get("table_name"));
        s.rowCount = longOf(first.get("row_count"));
        if (s.table == null || s.table.isBlank()) {
            s.reason = "数据集没有落地表名";
            return s;
        }
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + s.table + " WHERE 1 = 0")) {
            ResultSetMetaData md = rs.getMetaData();
            List<String> cols = new ArrayList<>();
            boolean hasDel = false;
            String key = null;
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String name = md.getColumnLabel(i);
                if (name == null) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if ("del_flag".equals(lower)) {
                    hasDel = true;
                }
                if (key == null && KEY_CANDIDATES.contains(lower)) {
                    key = name;
                }
                if (RESERVED.contains(lower)) {
                    continue;
                }
                if (!SAFE_IDENT.matcher(name).matches()) {
                    // 含空格或非 ASCII 的列名不参与合并：拼进 SQL 需要按方言加引号，
                    // 而这类列在宽表里本就不该出现（命名规范 §3.3）
                    log.warn("跳过非常规列名 dataset={} column={}", s.datasetCode, name);
                    continue;
                }
                cols.add(name);
            }
            s.columns = List.copyOf(cols);
            s.hasDelFlag = hasDel;
            s.keyColumn = key;
        } catch (SQLException e) {
            s.reason = "宽表不可读（" + s.table + "）：" + e.getMessage();
            return s;
        }
        return s;
    }

    // ================================================================
    // SQL 片段
    // ================================================================

    /** {@code MAX(c) AS c, MAX(d) AS d ...} */
    private static String maxExprs(String quote, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            String c = cols.get(i);
            sb.append("MAX(").append(q(quote, c)).append(") AS ").append(q(quote, c));
        }
        return sb.toString();
    }

    /** {@code SELECT COUNT(*) FROM ( t1 UNION t2 ... ) x} —— 去重后的合并行数 */
    private long countUnion(List<String> keyExprs) {
        if (keyExprs.isEmpty()) {
            return 0L;
        }
        String sql = "SELECT COUNT(*) FROM (" + String.join(" UNION ", keyExprs) + ") x";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new IllegalStateException("合并行数统计失败：" + e.getMessage(), e);
        }
    }

    /**
     * 读合并结果，最多 {@link #MAX_ROWS} 行。
     *
     * <p>按<b>列位置</b>取值而不是按列名：别名大小写在 MySQL 与 DM8 上返回不同
     * （DM8 未加引号的标识符会大写），按名取会在迁移到 DM 后全部变成 null。
     */
    private List<Map<String, Object>> queryRows(String sql, List<String> outCols) {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement()) {
            // 不设 fetchSize=Integer.MIN_VALUE（MySQL 流式读）——DM8 不支持，
            // 而 500 行的结果集本来就不需要流式
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next() && rows.size() < MAX_ROWS) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put(KEY_ALIAS, plain(rs.getObject(1)));
                    for (int i = 0; i < outCols.size(); i++) {
                        row.put(outCols.get(i), plain(rs.getObject(i + 2)));
                    }
                    rows.add(row);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("合并查询失败：" + e.getMessage(), e);
        }
        return rows;
    }

    /**
     * 单个课题的覆盖率。
     *
     * <p>一条 SQL 带全部列，超过 {@link #COVERAGE_CHUNK} 列时分块。
     * 分母 {@code n} 用 {@code COUNT(*)}（宽表是一人一行，行数即人数）；
     * 分子用 {@code COUNT(DISTINCT CASE WHEN c IS NOT NULL THEN stay_id END)}。
     */
    private Map<String, Object> coverageOf(Src s, List<String> outCols, String quote) {
        List<String> mine = new ArrayList<>();
        for (String c : outCols) {
            if (s.columns.contains(c)) {
                mine.add(c);
            }
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("projectCode", s.projectCode);
        row.put("projectName", s.projectName);
        row.put("datasetCode", s.datasetCode);
        Map<String, Object> vars = new LinkedHashMap<>();
        long n = 0L;
        String where = s.hasDelFlag ? " WHERE " + q(quote, "del_flag") + " = '0'" : "";
        for (int from = 0; from < mine.size(); from += COVERAGE_CHUNK) {
            List<String> chunk = mine.subList(from, Math.min(mine.size(), from + COVERAGE_CHUNK));
            StringBuilder sql = new StringBuilder("SELECT COUNT(*)");
            for (String c : chunk) {
                sql.append(", COUNT(DISTINCT CASE WHEN ").append(q(quote, c))
                        .append(" IS NOT NULL THEN ").append(q(quote, s.keyColumn)).append(" END)");
            }
            sql.append(" FROM ").append(q(quote, s.table)).append(where);
            try (Connection c = registry.getResearch().getConnection();
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql.toString())) {
                if (rs.next()) {
                    n = rs.getLong(1);
                    for (int i = 0; i < chunk.size(); i++) {
                        vars.put(chunk.get(i), rs.getLong(i + 2));
                    }
                }
            } catch (SQLException e) {
                // 覆盖率是辅助信息：某一列算不出来不该让整个合并失败。
                // 记日志 + 该列留空，页面显示「—」
                log.warn("覆盖率统计失败 dataset={} chunk={}-{}：{}", s.datasetCode, from,
                        from + chunk.size(), e.getMessage());
            }
        }
        if (mine.isEmpty()) {
            // 该数据集与其它课题没有公共列时，仍要给出总行数，
            // 否则口径对照表里这一行看起来「没有数据」
            String sql = "SELECT COUNT(*) FROM " + q(quote, s.table) + where;
            try (Connection c = registry.getResearch().getConnection();
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    n = rs.getLong(1);
                }
            } catch (SQLException e) {
                log.warn("行数统计失败 dataset={}：{}", s.datasetCode, e.getMessage());
            }
        }
        row.put("n", n);
        row.put("vars", vars);
        return row;
    }

    // ================================================================
    // 导出
    // ================================================================

    /**
     * 把合并结果转成 CSV 文本（不含 BOM，BOM 由调用方按字节写）。
     *
     * <p>复用 {@link CsvFormatter}：它处理了结构转义与公式注入防护
     * （{@code =SUM(...)} 在接收方机器上打开即执行）。自己拼 CSV 会漏掉后者。
     */
    @SuppressWarnings("unchecked")
    public String toCsv(Map<String, Object> result) {
        List<String> cols = new ArrayList<>();
        Object columnsRaw = result.get("columns");
        if (columnsRaw instanceof Map<?, ?> cm) {
            Object allRaw = cm.get("all");
            if (allRaw instanceof List<?> list) {
                for (Object o : list) {
                    cols.add(String.valueOf(o));
                }
            }
        }
        List<String> header = new ArrayList<>();
        header.add(KEY_ALIAS);
        header.addAll(cols);

        StringBuilder sb = new StringBuilder();
        sb.append(CsvFormatter.header(header));
        Object rowsRaw = result.get("rows");
        if (rowsRaw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> row) {
                    Map<String, Object> m = (Map<String, Object>) row;
                    sb.append(CsvFormatter.row(header, m::get));
                }
            }
        }
        return sb.toString();
    }

    // ================================================================
    // 工具
    // ================================================================

    /**
     * 方言标识符引号。
     *
     * <p>不用固定反引号：DM8 只认双引号，反引号会直接语法错。
     * 从 JDBC 元数据取 {@code getIdentifierQuoteString()} 是唯一两端通吃的办法；
     * 取不到时退回空串（不引号）——本类的列名都过了 {@link #SAFE_IDENT}，
     * 不引号也能执行，只是失去对保留字的保护。
     */
    private String identifierQuote() {
        try (Connection c = registry.getResearch().getConnection()) {
            String q = c.getMetaData().getIdentifierQuoteString();
            if (q == null) {
                return "";
            }
            String t = q.trim();
            return t.isEmpty() ? "" : t;
        } catch (Exception e) {
            log.warn("读取标识符引号失败，退回不引号：{}", e.getMessage());
            return "";
        }
    }

    private static String q(String quote, String ident) {
        return quote.isEmpty() ? ident : quote + ident + quote;
    }

    /** JDBC 值 → 可 JSON 序列化的值（去掉驱动私有类型） */
    private static Object plain(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().toString();
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (v instanceof byte[] b) {
            return "(binary " + b.length + " bytes)";
        }
        if (v instanceof Number || v instanceof Boolean || v instanceof String) {
            return v;
        }
        return String.valueOf(v);
    }

    private static Map<String, Object> excluded(String projectCode, String projectName, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectCode", projectCode);
        m.put("projectName", projectName);
        m.put("reason", reason);
        return m;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static long longOf(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null ? 0L : Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}

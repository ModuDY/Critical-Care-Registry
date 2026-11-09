package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.cohort.DerivedSnapshot;
import com.ccr.web.cohort.MetricRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据集构建器：把队列条件固化成 {@code research_*} 宽表。
 *
 * <p><b>为什么需要它：</b>「队列检索」只能给人看，「数据集」只能登记已有产物。
 * 中间缺的那一步是「把某次筛选结果冻结成可下载、可复现的表」——
 * 没有它，研究者只能在页面上翻 200 条记录，没法拿去跑 SPSS。
 *
 * <p><b>复现性是本类的核心目标，不是附带属性。</b>
 * 同一个课题两次构建必须得到同一批人，因此：
 * <ul>
 *   <li>构建时的 {@code filter_json} 原样存进 {@code research_dataset}；</li>
 *   <li>表名带构建时间戳，多次构建互不覆盖，旧版本可对比；</li>
 *   <li>行数在构建后立刻用 {@code COUNT(*)} 记真实值，不用估算。</li>
 * </ul>
 *
 * <p><b>脱敏在构建期完成，不是导出期。</b>
 * 宽表里只出现 {@code dim_patient.patient_hash}（HMAC 值），不出现源患者号。
 * 若等到导出才脱敏，中间那张表本身就是一份带标识的副本，
 * 任何能连库的人都绕过了脱敏 —— 那是数据安全里最常见的漏洞形态。
 *
 * <p><b>字段选择刻意保守：</b>只放「六项评分齐全度已知」的变量。
 * 把 {@code fact_observation} 的全部项目展开成列会让表宽到几百列、
 * 且 95% 是 NULL（每列只在少数停留有值），那种「宽表」实际不可用。
 */
@Service
public class DatasetBuilderService {

    private static final Logger log = LoggerFactory.getLogger(DatasetBuilderService.class);

    /** 物理表名后缀格式：yyyyMMddHHmmss，保证多次构建互不覆盖 */
    private static final DateTimeFormatter TABLE_SUFFIX =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final DataSourceRegistry registry;
    private final ManifestService manifest;
    private final String db;

    public DatasetBuilderService(DataSourceRegistry registry, DataSourceProperties props,
                                 ManifestService manifest) {
        this.registry = registry;
        this.manifest = manifest;
        this.db = props.getResearch().getSchemas().getResearch();
    }

    /**
     * 从队列条件构建一张研究宽表。
     *
     * <p>流程：编译条件 → CREATE TABLE AS SELECT → 用 COUNT(*) 取真实行数 →
     * 登记到 {@code research_dataset}。
     *
     * <p><b>为什么用 CTAS 而不是「先建表再分批 INSERT」：</b>
     * 队列规模在本系统是千级（{@code dim_stay} 6,600 行），一次 CTAS 几秒完成。
     * 分批插入要处理部分失败后的清理，复杂度远高于收益。
     * 若将来队列上万，需要改成「先建空表 + 分批灌」——那时 CTAS 的长事务会锁表。
     *
     * <p><b>构建失败必须留下痕迹：</b>登记行的 {@code build_status} 置 failed
     * 并写入 {@code last_error}。只抛异常不登记，用户看到的是「点了构建但什么都没发生」。
     */
    public Map<String, Object> build(String datasetName, String projectCode,
                                     CohortFilter filter, String description) {
        Map<String, Object> m = new LinkedHashMap<>();

        String name = datasetName == null ? null : datasetName.trim();
        if (name == null || name.isEmpty()) {
            return fail("数据集名称不能为空");
        }
        if (filter == null) {
            filter = CohortFilter.empty();
        }

        // 表名：只有 ASCII 与下划线。中文数据集名不能进表名——MySQL 在
        // lower_case_table_names 不一致时会把中文名折叠得面目全非，
        // 而 DM8 的标识符规则又完全不同。用 code 而非 name 做表名是唯一稳的选择。
        String code = nextDatasetCode();
        String tableName = "research_ds_" + code.replace("-", "").toLowerCase()
                + "_" + LocalDateTime.now().format(TABLE_SUFFIX);
        // 表名要参与 DDL，必须自己先校验：它由本方法生成而非外部输入，
        // 但一旦有人把逻辑改成「让用户填表名」，这里是最后一道闸
        if (!tableName.matches("[a-z0-9_]{1,64}")) {
            return fail("生成的表名不合法：" + tableName);
        }

        String filterJson = filterJson(filter);

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            // 【批次只解析这一次，之后一律用这个值】
            // 宽表的每一列、筛选条件、以及随后写进 research_dataset / manifest 的
            // snapshot_batch，必须是同一个批号。若各环节各解析一次，中间恰好落地一批
            // 新数据，就会出现「宽表的 SOFA 取自 A 批、证据说 B 批、筛选又说 C 批」——
            // 三处各自自洽，合起来无法复现，而且没有任何一处会报错。
            String batch = DerivedSnapshot.resolve(c, db);
            CohortFilterSql.Compiled where = CohortFilterSql.compile(filter, db, mysql, batch);

            // 先登记为 building，成功后再改 ready。倒过来不行：
            // 若建表成功但登记失败，库里会多一张没人知道的表。
            register(c, code, name, projectCode, tableName, filterJson,
                    description, "building", batch);

            try {
                createWideTable(c, tableName, where, mysql, batch);
                long rows = countRows(c, tableName);
                int cols = countColumns(c, tableName);

                markReady(c, code, rows, cols);

                // 快照 manifest 必须紧跟 markReady：此时宽表已存在、行数已确定，
                // 哈希才有对象可算。提前调用等于对一张还不存在的表取指纹。
                //
                // 【证据缺失不得使构建失败】record() 内部吞掉 SQL 异常：
                // 数据集已经建好，因为「自证材料」取不到就报失败，等于让研究者
                // 无法使用数据。缺失会挂在数据集的 evidence_status 上，导出可见。
                recordManifest(c, code, tableName, filterJson, where, batch);

                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("datasetCode", code);
                ok.put("tableName", tableName);
                ok.put("rowCount", rows);
                ok.put("columnCount", cols);
                // 把证据状态一并返回前端：研究者需要在建完当下就知道
                // 「这份数据能不能直接写进论文」，而不是导出时才发现有缺口
                if (manifest != null) {
                    Map<String, Object> ev = manifest.load(code);
                    ok.put("evidenceStatus", ev.get("evidenceStatus"));
                    ok.put("missingEvidence", ev.get("missingEvidence"));
                }
                ok.put("note", rows == 0
                        ? "构建成功但结果为空：当前筛选条件下没有匹配的停留。"
                        + "条件可能过严，或对应数据尚未装载。"
                        : "已生成宽表，可在数据集列表下载或直接查询。");
                return ok;
            } catch (SQLException e) {
                markFailed(c, code, e.toString());
                log.error("构建数据集失败: code={}, table={}", code, tableName, e);
                return fail("构建失败：" + e.getMessage()
                        + "（已登记的记录标记为失败，重建会生成新表名，不会覆盖旧数据）");
            }
        } catch (SQLException e) {
            if (ProjectService.isMissingTable(e)) {
                return fail("数据集登记表尚未创建，请先执行 015_research_project.sql");
            }
            log.error("构建数据集失败（登记阶段）", e);
            return fail("构建失败：" + e.getMessage());
        }
    }

    /**
     * 宽表定义。
     *
     * <p>列全部来自 {@code dim_stay} / {@code dim_patient} / 三张派生表，
     * 用相关子查询取评分（每停留多次计算时取最重一次，与
     * {@link CohortFilterSql} 的筛选口径一致 —— 两处口径不同会让
     * 「按 SOFA≥8 筛进来的人，宽表里 SOFA 显示 6」，那是无法解释的矛盾）。
     *
     * <p><b>patient_hash 是脱敏值的来源</b>：{@code dim_patient} 里没有原始
     * 患者号，只有 HMAC 后的 {@code patient_hash}。这是本方案的天然优势 ——
     * 宽表从设计上就拿不到明文标识。
     */
    private void createWideTable(Connection c, String tableName,
                                 CohortFilterSql.Compiled where, boolean mysql, String batch)
            throws SQLException {
        String from = " FROM " + db + ".dim_stay s"
                + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                + " WHERE s.del_flag = '0'"
                + (where.hasWhere() ? " AND (" + where.whereClause() + ")" : "");

        String ddl = "CREATE TABLE " + db + "." + tableName + " AS "
                + wideSelect(where, mysql, batch);

        try (PreparedStatement ps = c.prepareStatement(ddl)) {
            bindAll(ps, where.params());
            ps.execute();
        }
    }

    /**
     * 宽表的 SELECT 主体，<b>抽成包可见的静态方法以便单测</b>。
     *
     * <p>之所以要能单测这个字符串：列拼接的逗号边界只有真库会报错。
     * 第一次把 {@code p.is_deceased,} 留在原处、又让 {@code metricColumns}
     * 自带前置逗号，生成的是「, , (SELECT ...)」——单元测试全绿，
     * 只有在真实 MariaDB 上执行时才暴露为语法错误。这类错误无法靠
     * 「逻辑正确」保证，只能把最终字符串钉在断言里。
     */
    String wideSelect(CohortFilterSql.Compiled where, boolean mysql) {
        return wideSelect(where, mysql, null);
    }

    /**
     * 带「派生快照批次」的宽表主体 —— <b>生产路径用的是这个</b>。
     *
     * @param batch 本数据集要冻在哪一批派生数据上（{@link DerivedSnapshot#resolve}）；
     *              {@code null} 只允许出现在纯字符串单测里，表示"不钉批次"。
     *              <b>生产路径传 null 等于把跨批次取 MAX 又放了回来</b>，
     *              故 {@link #build} 必定先解析再传，绝不透传外部值。
     */
    String wideSelect(CohortFilterSql.Compiled where, boolean mysql, String batch) {
        return "SELECT s.id AS stay_id_key,"
                + " p.patient_hash AS subject_id,"
                + " p.gender,"
                + " (YEAR(s.in_depart_time) - p.birth_year) AS age_est,"
                + " s.ward_name,"
                + " s.in_depart_time,"
                + " s.out_depart_time,"
                + " (COALESCE(s.los_hours, " + losHoursExpr(mysql) + ") / 24.0) AS los_days,"
                + " s.admission_source,"
                + " s.is_planned,"
                + " s.is_readmit_48h,"
                + " s.outcome,"
                + " s.is_finalized,"
                + " p.is_deceased"
                // 按注册表逐列拼接：新增指标自动进入宽表。
                // 此前这里硬编码三张表的四列，导致新指标「能筛不能导」——
                // 而宽表是本平台唯一的对外产物，导不出去等于该指标不存在。
                //
                // 注意：上面最后一列不带尾逗号，由 metricColumns 自带前置逗号。
                // 两边都带会生成「, , (SELECT ...)」，MySQL 直接报语法错。
                + metricColumns(mysql, batch)
                + " FROM " + db + ".dim_stay s"
                + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                + " WHERE s.del_flag = '0'"
                + (where.hasWhere() ? " AND (" + where.whereClause() + ")" : "");
    }

    /** 停留小时数：与 CohortFilterSql 的 losDaysExpr 同一形态，保证宽表与筛选口径一致 */
    private static String losHoursExpr(boolean mysql) {
        return mysql
                ? "TIMESTAMPDIFF(HOUR, s.in_depart_time, s.out_depart_time)"
                : "DATEDIFF(HOUR, s.in_depart_time, s.out_depart_time)";
    }

    private String scoreSub(boolean mysql, String table, String column, String batch) {
        return "(SELECT MAX(d." + column + ") FROM " + db + "." + table
                + " d WHERE d.stay_id = s.id AND d.del_flag = '0'"
                + DerivedSnapshot.filter("d", batch) + ")";
    }

    /**
     * 派生指标的宽表列，按 {@link MetricRegistry} 生成。
     *
     * <p><b>列名沿用历史命名，不能顺手统一。</b>已登记的宽表与使用者的
     * 分析脚本都按 {@code sofa_total / apache2_total / kdigo_stage} 取列，
     * 改成 {@code sofa / apache2 / kdigo} 会让既有数据集静默错列。
     * 因此列名由 {@link MetricRegistry.Metric#column()} 决定——
     * 它就是派生表的真实列名，筛选与导出读同一列，口径不会分叉。
     *
     * <p><b>SOFA 额外导出一列 missing_item_count</b>：这是缺失项计数，
     * 决定该例的 SOFA 是否可判读。不给这一列，使用者无法区分
     * 「SOFA=2」与「只测了 1 项所以 SOFA=2」，两者的可信度完全不同。
     * 这类「伴随的质量列」通过 {@code companion} 概念表达，
     * 不塞进指标定义里，否则每个指标都要为它加一个特殊分支。
     */
    private String metricColumns(boolean mysql, String batch) {
        StringBuilder sb = new StringBuilder();
        for (MetricRegistry.Metric m : MetricRegistry.all()) {
            sb.append(", ").append(scoreSub(mysql, m.table(), m.column(), batch))
                    .append(" AS ").append(m.column());
        }
        // 质量伴随列：只对存在缺失项计数的表追加
        sb.append(", ").append(scoreSub(mysql, "derived_sofa", "missing_item_count", batch))
                .append(" AS sofa_missing");
        return sb.toString();
    }

    // ---------- 快照 manifest ----------

    /**
     * 取证并登记 manifest。
     *
     * <p><b>整体吞异常、只记日志。</b>这里失败的代价是「证据缺失」，
     * 而抛出去会让一个已经建好的数据集被标记为 failed——两者严重性完全不同：
     * 数据集不可用是研究者当下的损失，证据缺失是论文阶段的损失。
     * 用大的代价去防小的风险，方向是错的。
     *
     * <p>但异常不能静默：{@link ManifestService} 内部已在每个证据点上
     * 单独 log.warn，并把它转成 {@code missing_evidence} 的显式条目。
     */
    private void recordManifest(Connection c, String code, String tableName,
                                String filterJson, CohortFilterSql.Compiled where, String batch) {
        if (manifest == null) {
            // 构造上允许 null（纯字符串单测不走取证路径）。
            // 生产路径由 Spring 注入，这里只是让「没接 manifest」的情形不抛空指针
            return;
        }
        try {
            List<String> columns = manifest.wideColumns(c, tableName);
            manifest.record(c, code, tableName, filterJson, where, columns, "web", batch);
        } catch (SQLException | RuntimeException e) {
            log.error("数据集 {} 的快照 manifest 取证失败，该数据集将没有证据链", code, e);
        }
    }

    // ---------- 登记 ----------

    private void register(Connection c, String code, String name, String projectCode,
                          String tableName, String filterJson, String description,
                          String status, String batch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO " + db + ".research_dataset "
                + "(dataset_code, dataset_name, project_code, table_name, row_count, "
                + " column_count, build_status, data_layer, cohort_filter, description, "
                + " del_flag, create_by, create_time, snapshot_batch) "
                + "VALUES (?,?,?,?,0,0,?,'research',?,?,'0',?,?,?)")) {
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, nullIfBlank(projectCode));
            ps.setString(4, tableName);
            ps.setString(5, status);
            ps.setString(6, filterJson);
            ps.setString(7, description);
            ps.setString(8, "web");
            ps.setTimestamp(9, Timestamp.valueOf(LocalDateTime.now()));
            // 登记时就写批次，而不是等 markReady 再补：
            // 若中途失败停在 building，这条记录仍要说明「它本来要基于哪一批」——
            // 否则失败记录变成一条无法解释的孤儿，而失败恰恰是最需要说明口径的时候
            ps.setString(10, batch);
            ps.executeUpdate();
        }
    }

    private void markReady(Connection c, String code, long rows, int cols) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE " + db + ".research_dataset "
                + "SET build_status = 'ready', row_count = ?, column_count = ?, "
                + "    last_build_time = ?, last_error = NULL, update_time = ? "
                + "WHERE dataset_code = ?")) {
            Timestamp now = Timestamp.from(Instant.now());
            ps.setLong(1, rows);
            ps.setInt(2, cols);
            ps.setTimestamp(3, now);
            ps.setTimestamp(4, now);
            ps.setString(5, code);
            ps.executeUpdate();
        }
    }

    private void markFailed(Connection c, String code, String error) {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE " + db + ".research_dataset "
                + "SET build_status = 'failed', last_error = ?, update_time = ? "
                + "WHERE dataset_code = ?")) {
            ps.setString(1, error != null && error.length() > 2000
                    ? error.substring(0, 2000) : error);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.setString(3, code);
            ps.executeUpdate();
        } catch (SQLException e) {
            // 标记失败本身失败时只能记日志：再抛异常会盖掉真正的构建错误
            log.error("标记数据集 {} 为失败时出错", code, e);
        }
    }

    /** 真实行数。构建后立刻统计，不用 information_schema 的估算 */
    private long countRows(Connection c, String tableName) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM " + db + "." + tableName);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** 列数：从元数据取。CTAS 产生的列数是确定的，但仍读实际值以免与表不符 */
    private int countColumns(Connection c, String tableName) {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setString(1, db);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            // DM8 无 information_schema。降级为 -1（未知），不填 0：
            // 0 会被读成「没有列」，而宽表至少有 18 列
            if (!ProjectService.isMissingTable(e)) {
                log.debug("读取列数失败（{}），按未知处理", tableName, e);
            }
        }
        // 走到这里说明查询没有返回行（元数据缺失）。
        // 同样给 -1 而不是 0：0 会被界面读成「这张表没有列」
        return -1;
    }

    /**
     * 数据集编码：DS-yyyyMMdd-NNN。
     *
     * <p>与课题编码同一形态。用 COUNT(*)+1 而非序列：并发构建撞号时
     * UNIQUE 约束会挡下第二个请求，单机单用户场景下可接受。
     */
    private String nextDatasetCode() {
        String day = LocalDateTime.now().format(
                DateTimeFormatter.ofPattern("yyyyMMdd"));
        String prefix = "DS-" + day + "-";
        int n = 1;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM " + db + ".research_dataset "
                     + "WHERE dataset_code LIKE ?")) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    n = rs.getInt(1) + 1;
                }
            }
        } catch (SQLException e) {
            return "DS-" + day + "-" + (System.currentTimeMillis() % 1000);
        }
        return String.format("%s%03d", prefix, n);
    }

    /**
     * 条件 JSON。手写而非引入 Jackson：
     * 这里只有 17 个已知字段，序列化逻辑固定，引一个库只为这件事不值得。
     * <b>但必须转义</b>——关键词里可能有双引号，直接拼会让存下来的
     * filter_json 无法再解析，「复现」就落空了。
     */
    static String filterJson(CohortFilter f) {
        List<String> kv = new ArrayList<>();
        put(kv, "keyword", f.keyword());
        put(kv, "ageMin", f.ageMin());
        put(kv, "ageMax", f.ageMax());
        if (!f.genders().isEmpty()) {
            kv.add("\"genders\":[" + f.genders().stream()
                    .map(g -> "\"" + esc(g) + "\"")
                    .reduce((a, b) -> a + "," + b).orElse("") + "]");
        }
        put(kv, "sofaMin", f.sofaMin());
        put(kv, "sofaMax", f.sofaMax());
        put(kv, "apache2Min", f.apache2Min());
        put(kv, "apache2Max", f.apache2Max());
        put(kv, "kdigoMin", f.kdigoMin());
        put(kv, "kdigoMax", f.kdigoMax());
        put(kv, "inDepartFrom", f.inDepartFrom());
        put(kv, "inDepartTo", f.inDepartTo());
        put(kv, "losDaysMin", f.losDaysMin());
        put(kv, "losDaysMax", f.losDaysMax());
        if (f.onlyDeceased()) {
            kv.add("\"onlyDeceased\":true");
        }
        put(kv, "sortBy", f.sortBy());
        kv.add("\"sortDesc\":" + f.sortDesc());
        return "{" + String.join(",", kv) + "}";
    }

    private static void put(List<String> kv, String key, Object v) {
        if (v == null) {
            return;
        }
        if (v instanceof Number) {
            kv.add("\"" + key + "\":" + v);
        } else {
            kv.add("\"" + key + "\":\"" + esc(String.valueOf(v)) + "\"");
        }
    }

    /** JSON 字符串转义。只处理必须处理的四类，与 app.js 的 CCR.escape 覆盖面一致 */
    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static void bindAll(PreparedStatement ps, List<Object> params)
            throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    private static String nullIfBlank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        return m;
    }

    /** 删除数据集：DROP 表 + 标记登记行。物理 DROP 是因为宽表可由 filter 重建 */
    public Map<String, Object> drop(String code) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (code == null || code.isBlank()) {
            return fail("缺少数据集编码");
        }
        String tableName;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT table_name FROM " + db + ".research_dataset "
                     + "WHERE dataset_code = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return fail("未找到数据集：" + code);
                }
                tableName = rs.getString(1);
            }
        } catch (SQLException e) {
            return fail("查询失败：" + e.getMessage());
        }

        try (Connection c = registry.getResearch().getConnection()) {
            if (tableName != null && tableName.matches("[a-z0-9_]{1,64}")) {
                try (Statement st = c.createStatement()) {
                    st.execute("DROP TABLE IF EXISTS " + db + "." + tableName);
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + db + ".research_dataset "
                    + "SET del_flag = '1', del_by = ?, del_time = ? "
                    + "WHERE dataset_code = ?")) {
                ps.setString(1, "web");
                ps.setTimestamp(2, Timestamp.from(Instant.now()));
                ps.setString(3, code);
                ps.executeUpdate();
            }
            m.put("datasetCode", code);
            m.put("droppedTable", tableName);
        } catch (SQLException e) {
            log.error("删除数据集失败", e);
            return fail("删除失败：" + e.getMessage());
        }
        return m;
    }

    /**
     * 数据集前若干行预览。用于「构建完看一眼对不对」，
     * 不必先下载再发现列错了。
     */
    public Map<String, Object> preview(String code, int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = Math.max(1, Math.min(limit, 200));

        String tableName;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT table_name FROM " + db + ".research_dataset "
                     + "WHERE dataset_code = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return fail("未找到数据集：" + code);
                }
                tableName = rs.getString(1);
            }
        } catch (SQLException e) {
            return fail("查询失败：" + e.getMessage());
        }

        if (tableName == null || !tableName.matches("[a-z0-9_]{1,64}")) {
            return fail("该数据集尚未生成物理表（可能构建失败或仍在构建中）");
        }

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            String sql = QueryDialect.limit(
                    "SELECT * FROM " + db + "." + tableName + " ORDER BY stay_id_key", n, mysql);

            List<String> columns = new ArrayList<>();
            List<Map<String, Object>> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                java.sql.ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    columns.add(md.getColumnLabel(i));
                }
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (String col : columns) {
                        Object v = rs.getObject(col);
                        // 时间戳一律转字符串：直接给 Timestamp 会被 Jackson
                        // 序列化成毫秒数字，前端显示成一串看不懂的数
                        row.put(col, v instanceof java.sql.Timestamp ts
                                ? ts.toString() : v);
                    }
                    rows.add(row);
                }
            }
            m.put("tableName", tableName);
            m.put("columns", columns);
            m.put("rows", rows);
            m.put("returned", rows.size());
        } catch (SQLException e) {
            log.error("预览数据集失败", e);
            return fail("预览失败：" + e.getMessage());
        }
        return m;
    }
}

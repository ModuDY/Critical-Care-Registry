package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.cohort.DerivedSnapshot;
import com.ccr.web.cohort.ItemFilter;
import com.ccr.web.cohort.MetricRegistry;
import com.ccr.web.stats.Table1Plan;
import com.ccr.web.stats.WideScope;
import com.ccr.web.stats.Table1Service;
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
    private final Table1Service tables;
    private final BaselineSnapshots snapshots;

    /**
     * 通知引擎。可空（setter 注入）：数据集构建与通知是两件事，
     * 没有通知引擎时构建必须照常可用。
     */
    private com.ccr.web.notify.NotifyEngine notifyEngine;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotifyEngine(com.ccr.web.notify.NotifyEngine notifyEngine) {
        this.notifyEngine = notifyEngine;
    }

    public DatasetBuilderService(DataSourceRegistry registry, DataSourceProperties props,
                                 ManifestService manifest) {
        this(registry, props, manifest, new Table1Service(registry, props));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DatasetBuilderService(DataSourceRegistry registry, DataSourceProperties props,
                                 ManifestService manifest, Table1Service tables) {
        this.registry = registry;
        this.manifest = manifest;
        this.db = props.getResearch().getSchemas().getResearch();
        this.tables = tables;
        this.snapshots = new BaselineSnapshots(db, manifest, tables);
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
        return build(datasetName, projectCode, filter, description, null);
    }

    /**
     * 建库主流程，带「课题所钉的派生批次」。
     *
     * <p><b>为什么批次必须能由调用方传进来：</b>课题的快照（条件 + 人数 + 批次）
     * 是一个整体。此前本方法总是自己 {@link DerivedSnapshot#resolve} 一次，
     * 于是「课题按 A 批数出 1,807 人」与「宽表冻在 B 批」可以同时成立——
     * 两者各自都自洽，合起来是两批人。出包侧的 {@code project.scope} 会把这种情形
     * 判为 {@code FAIL}，但那只是事后拦截；<b>从源头让宽表就用课题那一批，
     * 比事后拦住不让出包更彻底</b>。
     *
     * @param projectBatch 课题绑定时记录的派生批次（{@code research_project.snapshot_batch}）。
     *                     {@code null} 表示没有可钉的批次（未关联课题、或 032 之前绑的老课题），
     *                     此时退回「解析当前批次」，<b>并在返回值里说明这是一次退让</b>。
     *                     <b>绝不接受页面手填</b>：手填的批号能造出一份分母、宽表、
     *                     图表全都自洽却查无此据的数据集。
     */
    public Map<String, Object> build(String datasetName, String projectCode,
                                     CohortFilter filter, String description,
                                     String projectBatch) {
        return build(datasetName, projectCode, filter, description, projectBatch, null);
    }

    record FreezeRequest(List<?> keys, String group, String expected, String actor,
                         List<?> rules, String previewKey, WideScope scope) {
        FreezeRequest(List<?> keys, String group, String expected, String actor, List<?> rules, String previewKey) {
            this(keys, group, expected, actor, rules, previewKey, WideScope.DEFAULT);
        }
        FreezeRequest(List<?> keys, String group, String expected, String actor) {
            this(keys, group, expected, actor, List.of(), null);
        }
    }

    private String previewKey(CohortFilter filter, Table1Plan plan, String batch, String project, WideScope scope) {
        return ManifestService.sha256("wide-v1\n" + project + "\n" + batch + "\n" + filterJson(filter)
                + "\n" + scope.definition() + "\n" + plan.columns().stream().map(v -> v.key()).toList());
    }

    Map<String, Object> previewWide(CohortFilter filter, String project, String projectBatch, List<?> keys, List<?> rules) {
        return previewWide(filter, project, projectBatch, keys, rules, WideScope.DEFAULT, 1, 20);
    }

    Map<String, Object> previewWide(CohortFilter filter, String project, String projectBatch, List<?> keys, List<?> rules,
                                    WideScope scope, int page, int size) {
        return queryWide(filter, project, projectBatch, keys, rules, scope, page, size, "", null, null);
    }

    Map<String, Object> queryWide(CohortFilter filter, String project, String projectBatch, List<?> keys, List<?> rules,
                                  WideScope scope, int page, int size, String diagnosis, Map<?, ?> chart, String expectedKey) {
        if (batchFormatError(projectBatch) != null) return fail("课题批次无效，请核对队列");
        try (Connection c = registry.getResearch().getConnection()) {
            String batch = projectBatch;
            if (batch != null && !batch.isBlank()) {
                if (!DerivedSnapshot.missingFor(c, db, batch).isEmpty()) return fail("课题批次不完整，请核对队列");
            } else {
                batch = DerivedSnapshot.resolve(c, db);
                if (batch == null || batch.isBlank()) return fail("缺少完整的派生批次，请核对队列");
            }
            Table1Plan plan = tables.outputPlan(c, keys, "", project, rules, scope);
            String key = previewKey(filter, plan, batch, project, scope);
            if ((chart != null || !diagnosis.isEmpty()) && !key.equals(expectedKey)) return fail("查询条件或批次已变化，请重新预览");
            if (chart != null) return tables.chartWide(c, filter, batch, plan, chart);
            var data = new LinkedHashMap<>(tables.previewWide(c, filter, batch, plan, page, size, diagnosis));
            data.put("previewKey", key);
            return data;
        } catch (SQLException e) {
            log.warn("宽表预览失败", e);
            return fail("宽表预览失败，请缩小范围并核对数据来源");
        }
    }

    Map<String, Object> build(String datasetName, String projectCode, CohortFilter filter,
                              String description, String projectBatch, FreezeRequest freeze) {

        String name = datasetName == null ? null : datasetName.trim();
        if (name == null || name.isEmpty()) {
            return fail("数据集名称不能为空");
        }
        if (filter == null) {
            filter = CohortFilter.empty();
        }

        // 格式先判：批号会被拼进 SQL 字面量，而它来自课题行（一个可被 PUT 改写的列）。
        // 等 DerivedSnapshot.filter 在 CTAS 里抛异常，用户看到的是「建库失败：非法批号」，
        // 而真正该修的是课题行——那句话得由这里说出来。
        String badFormat = batchFormatError(projectBatch);
        if (badFormat != null) {
            return fail(badFormat);
        }

        // 表名：只有 ASCII 与下划线。中文数据集名不能进表名——MySQL 在
        // lower_case_table_names 不一致时会把中文名折叠得面目全非，
        // 而 DM8 的标识符规则又完全不同。用 code 而非 name 做表名是唯一稳的选择。
        String code = nextDatasetCode();
        String tableName = (freeze == null ? "research_ds_" : "research_ds_t1_") + code.replace("-", "").toLowerCase()
                + "_" + LocalDateTime.now().format(TABLE_SUFFIX);
        // 表名要参与 DDL，必须自己先校验：它由本方法生成而非外部输入，
        // 但一旦有人把逻辑改成「让用户填表名」，这里是最后一道闸
        if (!tableName.matches("[a-z0-9_]{1,64}")) {
            return fail("生成的表名不合法：" + tableName);
        }

        String filterJson = filterJson(filter);

        try (Connection c = registry.getResearch().getConnection()) {
            Table1Plan plan = freeze == null ? null : tables.outputPlan(c, freeze.keys(), freeze.group(), projectCode, freeze.rules(), freeze.scope());
            boolean mysql = QueryDialect.isMysql(c);
            // 【批次只解析这一次，之后一律用这个值】
            // 宽表的每一列、筛选条件、以及随后写进 research_dataset / manifest 的
            // snapshot_batch，必须是同一个批号。若各环节各解析一次，中间恰好落地一批
            // 新数据，就会出现「宽表的 SOFA 取自 A 批、证据说 B 批、筛选又说 C 批」——
            // 三处各自自洽，合起来无法复现，而且没有任何一处会报错。
            String batch;
            String batchSource;
            if (projectBatch != null && !projectBatch.isBlank()) {
                // 课题钉了批次：只问「这一批还在不在」，<b>不问「现在最新是哪批」</b>。
                // 问最新会得到与课题不同的答案，而那个答案对这个数据集毫无意义——
                // 它会让「课题的宽表」变成别人的宽表。
                List<String> missing = DerivedSnapshot.missingFor(c, db, projectBatch);
                String absent = batchAbsentError(projectBatch, missing);
                if (absent != null) {
                    return fail(absent);
                }
                batch = projectBatch;
                batchSource = "project";
            } else {
                batch = DerivedSnapshot.resolve(c, db);
                batchSource = batch == null ? "none" : "derived";
            }
            if (plan != null) {
                if (freeze.previewKey() != null && !freeze.previewKey().equals(previewKey(filter, plan, batch, projectCode, freeze.scope()))) {
                    return fail("列、条件或批次已变化，请重新预览后再生成宽表");
                }
                if (batch == null || batch.isBlank()) {
                    return fail("缺少公共派生批次，无法冻结基线表");
                }
                try {
                    BaselineSnapshots.checkSchema(c, db);
                } catch (SQLException e) {
                    return fail("快照表不可用，请核对 053_baseline_snapshot.sql 和数据库权限");
                }
            }
            CohortFilterSql.Compiled where = CohortFilterSql.compile(filter, db, mysql, batch);

            // 条件与课题快照是否同一组：现在说，比出包那一刻再拦便宜一个数量级
            String scopeWarning = projectScopeWarning(c, projectCode, filter);

            if (freeze != null && freeze.expected() != null && scopeWarning != null) {
                return fail("课题队列条件已变化，请刷新后复核再冻结");
            }

            // 先登记为 building，成功后再改 ready。倒过来不行：
            // 若建表成功但登记失败，库里会多一张没人知道的表。
            register(c, code, name, projectCode, tableName, filterJson,
                    description, "building", batch);

            try {
                String select = plan == null ? wideSelect(where, mysql, batch)
                        : tables.wideSelect(mysql, where, batch, plan);
                List<Object> params = plan == null ? where.params() : plan.bindParams(where.params());
                createWideTable(c, tableName, params, select);
                long rows = countRows(c, tableName);
                int cols;
                if (plan == null) {
                    cols = countColumns(c, tableName);
                    markReady(c, code, rows, cols);
                    recordManifest(c, code, tableName, filterJson, where, batch);
                } else {
                    // 只在宽表、清单与汇总结果全部落盘后开放预览、导出与回放。
                    if (rows < 1 || rows > Table1Service.MAX_ROWS) {
                        throw new IllegalStateException("冻结版本须包含 1 至 " + Table1Service.MAX_ROWS + " 行，请调整队列");
                    }
                    if (!freeze.scope().selected().isEmpty() && rows != freeze.scope().selected().size()) {
                        throw new IllegalStateException("勾选的记录已变化，请重新查询");
                    }
                    var columns = snapshots.columns(c, tableName);
                    cols = columns.size();
                    manifest.record(c, code, tableName, filterJson, where, columns, "web", batch);
                    snapshots.save(c, code, tableName, plan, freeze, filter, batch, rows);
                    markReady(c, code, rows, cols);
                }

                // 数据集就绪 → 通知课题成员。
                // 【为什么在这里】此刻宽表已存在、行数已确定，通知里说的"共 N 行"
                // 与用户点进去看到的完全一致；放在 createWideTable 之后、countRows
                // 之前就会报一个还没数出来的行数。
                // 整块 try/catch：通知失败不许让一次成功的构建变成失败。
                try {
                    if (notifyEngine != null) {
                        java.util.Map<String, Object> ctx = new java.util.LinkedHashMap<>();
                        ctx.put("bizType", "DATASET");
                        ctx.put("bizCode", code);
                        ctx.put("datasetCode", code);
                        ctx.put("projectCode", projectCode);
                        java.util.Map<String, Object> vars = new java.util.LinkedHashMap<>();
                        vars.put("datasetCode", code);
                        vars.put("datasetName", name);
                        if (projectCode != null && !projectCode.isBlank()) {
                            vars.put("projectCode", projectCode);
                        }
                        vars.put("rowCount", rows);
                        ctx.put("vars", vars);
                        notifyEngine.emit("DATASET_READY", ctx);
                    }
                } catch (Exception ignored) {
                    log.warn("数据集就绪通知未发出（不影响构建结果）: datasetCode={}", code);
                }

                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("datasetCode", code);
                ok.put("frozenBaseline", plan != null);
                ok.put("tableName", tableName);
                ok.put("rowCount", rows);
                ok.put("columnCount", cols);
                // 批次与来源一并回给前端：这份宽表冻在哪一批派生数据上，
                // 是它能不能被复现的全部依据，不该只留在库里等人去翻
                ok.put("snapshotBatch", batch);
                ok.put("batchSource", batchSource);
                ok.put("batchNote", batchNote(batchSource, batch, projectCode));
                // 只在真有分歧时出现，key 恒定存在（值为 null）便于前端无脑判空
                ok.put("scopeWarning", scopeWarning);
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
            } catch (IllegalStateException e) {
                markFailed(c, code, e.getMessage());
                return fail("版本 " + code + " 构建失败：" + e.getMessage());
            } catch (RuntimeException | SQLException e) {
                markFailed(c, code, e.toString());
                log.error("构建数据集失败: code={}, table={}", code, tableName, e);
                if (plan != null) return fail("版本 " + code + " 冻结失败，请核对建表权限和快照清单");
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

    // ---------- 批次决策 ----------
    //
    // 下面三个方法都是纯函数（不碰库），故可单测。这不是为了测试方便——
    // 是因为这三句话是「这份宽表能不能被复现」的全部说明，说错了没人看得出来。

    /**
     * 课题所钉批次的格式问题。
     *
     * @return 问题描述；{@code null} 表示可接受（含「本来就没钉批次」）
     */
    static String batchFormatError(String projectBatch) {
        if (projectBatch == null || projectBatch.isBlank()) {
            return null;
        }
        if (!DerivedSnapshot.isSafeBatch(projectBatch)) {
            return "课题记录的派生批次不合法（只允许字母、数字与 ._-，长度 1–96）："
                    + projectBatch + "。这个值来自课题行而不是本页输入，"
                    + "说明队列绑定那条路写进了脏值——请回队列页重新绑定后再建库。";
        }
        return null;
    }

    /**
     * 课题所钉批次在派生层是否还在。
     *
     * <p><b>为什么缺失时宁可失败也不退回当前批次：</b>退回会得到一张
     * 「构建成功、指标列整列 NULL」的宽表——它看起来和正常宽表一样，
     * 只有用它算出来的结果才会错，而那通常是几个月后的事。
     * 失败至少指向一个能修的动作（重新绑定 / 不关联课题另建）。
     *
     * @param missingTables {@link DerivedSnapshot#missingFor} 的结果
     * @return 问题描述；{@code null} 表示四张表都有这一批
     */
    static String batchAbsentError(String projectBatch, List<String> missingTables) {
        if (missingTables == null || missingTables.isEmpty()) {
            return null;
        }
        return "课题钉住的派生批次 " + projectBatch + " 在派生层里已经没有了"
                + "（缺少：" + String.join("、", missingTables) + "）。"
                + "按它建库会得到一张指标列整列 NULL 的宽表，而它仍显示「构建成功」。"
                + "两条路：回队列页重新绑定一次（会钉住当前批次），"
                + "或者不关联课题、另建一份数据集。";
    }

    /**
     * 给用户看的一句话：这份宽表冻在哪一批上、凭什么。
     *
     * <p>「未关联课题」与「课题没记批次」必须分开说：前者是用户的选择，
     * 后者是一次<b>退让</b>，而退让要能被看见才能被处理。
     */
    static String batchNote(String batchSource, String batch, String projectCode) {
        boolean linked = projectCode != null && !projectCode.isBlank();
        if ("project".equals(batchSource)) {
            return "宽表已固定在课题绑定时所用的派生批次 " + batch + " 上，与课题快照同源。";
        }
        if ("derived".equals(batchSource)) {
            return linked
                    ? "该课题未记录绑定批次（032 之前绑定的队列），本次按当前解析到的批次 "
                    + batch + " 构建。出包校验会把它标为「批次未记录」（放行但标注）；"
                    + "要彻底对齐，请回队列页重新绑定后再建库。"
                    : "未关联课题，按当前解析到的派生批次 " + batch + " 构建。";
        }
        return "未解析出派生批次（各派生表没有公共批次或尚未装载），"
                + "指标列将跨批次取最大值——这不是可复现的口径，出包会标为「批次缺失」。";
    }

    /**
     * 建库时提醒：这份宽表的条件与所属课题的队列快照不是同一组。
     *
     * <p><b>为什么现在说、而不是等出包时拦：</b>数据集一旦建好，它就成了
     * 「课题的正式数据」——{@code research_dataset.project_code} 是这么写的。
     * 若条件与课题快照不同，{@code project.scope} 会在出包那一刻判 FAIL，
     * 而那时宽表已经建完、可能已经下载、甚至已经跑过统计。
     * 在按下「构建」的当口说一句，代价只是重填一次表单。
     *
     * <p><b>为什么不直接拒绝：</b>亚组数据集是合理的用法。这里只负责把后果说清，
     * 让人自己决定——真要留一个亚组，把课题编码去掉即可（它表示「这是课题的数据」，
     * 不是「这跟课题有关」）。
     */
    private String projectScopeWarning(Connection c, String projectCode, CohortFilter filter) {
        if (projectCode == null || projectCode.isBlank()) {
            return null;
        }
        String text;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT cohort_filter FROM " + db + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'")) {
            ps.setString(1, projectCode.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    // 课题不存在：归属是否成立由出包侧处理，这里多说一句只会误导
                    return null;
                }
                text = rs.getString(1);
            }
        } catch (SQLException e) {
            log.warn("校验建库条件与课题快照是否一致失败 code={}：{}", projectCode, e.getMessage());
            return null;
        }
        CohortFilter pf = null;
        if (text != null && !text.isBlank()) {
            try {
                pf = com.ccr.web.cohort.CohortFilterParser.parse(text);
            } catch (RuntimeException e) {
                // 课题侧条件文本坏了：只能标注「无法判断」，与出包侧判 UNKNOWN 同一语义
                pf = null;
            }
        }
        return scopeWarningText(projectCode.trim(), text, pf, filter);
    }

    /**
     * 「条件不一致」提示的判据本体 —— <b>不连库的纯函数</b>。
     *
     * @param rawProjectFilter 课题快照的原文；空白表示这个课题还没绑过队列
     * @param pf               课题侧解析结果；{@code null} = 原文无法解析
     * @param df               本次建库的条件
     * @return 提示；{@code null} = 一致或无从比较
     */
    static String scopeWarningText(String projectCode, String rawProjectFilter,
                                   CohortFilter pf, CohortFilter df) {
        CohortFilter dataset = df == null ? CohortFilter.empty() : df;
        boolean projectEmpty = rawProjectFilter == null || rawProjectFilter.isBlank();
        if (projectEmpty) {
            if (dataset.equals(CohortFilter.empty())) {
                return null;
            }
            return "课题「" + projectCode + "」还没有绑定队列快照，而这份宽表带了筛选条件。"
                    + "出包时 project.scope 会判「条件不一致」并阻断——"
                    + "先去队列页把这一批人存成课题队列，再回来建库，两份就是同一批人了。";
        }
        if (pf == null) {
            return "课题「" + projectCode + "」的队列条件原文无法解析，没法与本次条件比对。"
                    + "出包时这一项会被标为「无法判断」（放行但包内标注），"
                    + "要消掉它得先修好课题快照里的条件文本。";
        }
        if (pf.equals(dataset)) {
            return null;
        }
        return "本次条件与课题「" + projectCode + "」的队列快照<b>不是同一组</b>，"
                + "而这份宽表会记成该课题的数据。出包时 project.scope 会判口径分叉并阻断"
                + "（包里的分母会是这一批人，而读者以为在看课题队列）。"
                + "如果这就是你要的亚组：去掉课题编码再建，它就不代表课题。";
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
    public Map<String, Object> frozenBaseline(String code) {
        try (Connection c = registry.getResearch().getConnection()) {
            return snapshots.read(c, code);
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        } catch (SQLException | RuntimeException e) {
            log.warn("读取冻结基线表失败：{}", code, e);
            return fail("无法读取或校验冻结版本，请核对快照表和宽表");
        }
    }

    private void createWideTable(Connection c, String tableName,
                                 List<Object> params, String select) throws SQLException {
        String ddl = "CREATE TABLE " + db + "." + tableName + " AS " + select;
        try (PreparedStatement ps = c.prepareStatement(ddl)) {
            bindAll(ps, params);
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
     * 条件 JSON —— <b>登记文本，与 {@link CohortFilter} 的 28 个组件一一对应</b>。
     *
     * <p><b>为什么手写而不改用 Jackson 序列化整个 record：</b>这份文本已经写进
     * {@code research_dataset.cohort_filter} 与 {@code research_dataset_manifest.cohort_filter}，
     * 被当作证据引用，且 {@code PackConsistencyChecker.scopeItem} 靠
     * 「两侧解析后 {@code equals}」判断课题与数据集是否同一批人。
     * 换序列化器会改变存量文本的键序与数字格式，让历史包的条件文本与新代码
     * 产生不可比对的差异——而比对正是那个判据的工作方式。手写可控且形态稳定。
     *
     * <p><b>它必须覆盖全部 28 个组件，漏一个的后果不是「少记一个字段」而是：</b>
     * 宽表本身是按内存里的 filter 对象构建的（{@code compile(filter, …)}），
     * 数字全对；错的是<b>登记文本</b>。于是出包侧解析不出用药/诊断/观察项/检验/
     * 分析单位/索引病例，判 {@code FAIL} 却报「两侧条件不是同一组」——
     * 用户会以为是自己改了条件。而无课题的亚组数据集根本不比对，
     * 读者按这份残缺文本<b>复现不出宽表</b>，且没有任何迹象。
     *
     * <p><b>因此本方法有一条硬约束，由 {@code CohortFilterJsonCoverageTest} 用反射钉住：</b>
     * 每一个 record component 都必须出现在输出里，且 {@code parse} 回来的结果
     * 与原 filter {@code equals}。任何人往 record 尾部加字段而忘了回来改这里，
     * 测试立刻变红——本注释此前写的是「这里只有 17 个已知字段，序列化逻辑固定」，
     * 这句话过期了三次，而每一次都没有任何东西拦住。
     *
     * <p><b>空值一律不写键</b>（{@code put} 遇 null 直接返回）：缺键与「值为 null」
     * 在 {@link CohortFilterParser} 看来是同一件事，而显式写 {@code "x":null}
     * 会让文本更啰嗦、还会撞上「未知字段」的判据分支。
     *
     * <p><b>三个枚举必须写 {@code wire()} 而不是 {@code name()}：</b>
     * {@code analysisUnit} 认的是 {@code stay/admission/patient}，
     * {@code indexCase} 认的是 {@code none/first_stay/first_eligible}，
     * 而 {@code MatchMode} 是唯一用 {@code name()} 的（{@code ALL/ANY}，
     * parser 侧按 name 反查）。写错的表现是「自己序列化的文本自己解析不回来」。
     *
     * <p><b>必须转义</b>——关键词里可能有双引号或控制字符，直接拼会让存下来的
     * filter_json 无法再解析，「复现」就落空了。
     */
    static String filterJson(CohortFilter f) {
        return filterJson(f, false);
    }

    private static String filterJson(CohortFilter f, boolean nested) {
        List<String> kv = new ArrayList<>();
        put(kv, "keyword", f.keyword());
        put(kv, "ageMin", f.ageMin());
        put(kv, "ageMax", f.ageMax());
        if (!f.genders().isEmpty()) {
            // 排序后写出：genders 在构造器里被 Set.copyOf 收成不可变集合，
            // 其迭代顺序<b>跨 JVM 不稳定</b>（实测同一份 [男, 女] 在两次运行里
            // 给出相反顺序）。而这份文本要作为证据被逐字比对，
            // 「同一组条件算出两份字节不同的文本」会让比对失去意义。
            kv.add("\"genders\":[" + f.genders().stream().sorted()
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
        put(kv, "hospitalDaysMin", f.hospitalDaysMin());
        put(kv, "hospitalDaysMax", f.hospitalDaysMax());
        if (f.onlyDeceased()) {
            kv.add("\"onlyDeceased\":true");
        }
        if (!nested) {
            put(kv, "sortBy", f.sortBy());
            kv.add("\"sortDesc\":" + f.sortDesc());
        }
        put(kv, "drugKeyword", f.drugKeyword());
        putStrings(kv, "diagnosisKeywords", f.diagnosisKeywords());
        putStrings(kv, "excludedDiagnosisKeywords", f.excludedDiagnosisKeywords());
        // MatchMode 是唯一写 name() 的枚举：parser 侧按 name 反查，见方法注释
        if (!nested) put(kv, "diagnosisMode", f.diagnosisMode().name());
        putItems(kv, "observations", f.observations());
        if (!nested) put(kv, "observationMatch", f.observationMatch().name());
        putItems(kv, "labs", f.labs());
        if (!nested) put(kv, "labMatch", f.labMatch().name());
        // 分析单位与索引病例：必须 wire()，见方法注释。
        // 缺省值（stay / none）也照写 —— 它是一个已作出的口径声明，
        // 而「没写」与「写了默认」在证据文本里应当是同一个字节序列。
        if (!nested) {
            kv.add("\"analysisUnit\":\"" + esc(f.analysisUnit().wire()) + "\"");
            kv.add("\"indexCase\":\"" + esc(f.indexCase().wire()) + "\"");
        }
        if (f.logicGroup() != null) {
            var group = f.logicGroup();
            var rules = group.rules().stream().map(rule -> filterJson(rule, true)).toList();
            kv.add("\"logicGroup\":{\"mode\":\"" + group.mode().name()
                    + "\",\"rules\":[" + String.join(",", rules) + "]}");
        }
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

    /**
     * 字符串列表（诊断关键词）。空列表不写键。
     *
     * <p>顺序<b>不排序</b>：诊断关键词的顺序本身是语义的一部分，
     * {@code describe()} 按用户输入顺序拼进研究包回显（见 record 组件注释）。
     * 性别那边排序是因为它的集合顺序本身不稳定，这里是 List，不存在那个问题。
     */
    private static void putStrings(List<String> kv, String key, List<String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("\"");
        sb.append(key).append("\":[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(esc(values.get(i))).append('"');
        }
        sb.append(']');
        kv.add(sb.toString());
    }

    /**
     * 项目条件列表（观察项 / 检验）。空列表不写键。
     *
     * <p>只写 parser 认识的五个键（{@code itemCode} / {@code itemName} /
     * {@code min} / {@code max} / {@code withinHours}），与
     * {@code CohortFilterParser.ITEM_FIELDS} 一致 —— 多写一个键，
     * {@code itemFilter} 会按「未知键一律报错」拒掉整份条件，
     * 表现是数据集建成了却再也无法按原条件重建。
     *
     * <p>{@code itemName} 只用于回显、永不进 SQL，但<b>必须写</b>：
     * 它是离线重建回显时唯一的名字来源（那时没有数据库连接可查字典）。
     */
    private static void putItems(List<String> kv, String key, List<ItemFilter> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("\"");
        sb.append(key).append("\":[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ItemFilter it = items.get(i);
            sb.append('{');
            appendField(sb, "itemCode", it.itemCode(), true);
            appendField(sb, "itemName", it.itemName(), true);
            appendField(sb, "min", it.min(), false);
            appendField(sb, "max", it.max(), false);
            appendField(sb, "withinHours", it.withinHours(), false);
            sb.append('}');
        }
        sb.append(']');
        kv.add(sb.toString());
    }

    /** 写一个对象字段；值非 null 才写，且按类型决定加不加引号 */
    private static void appendField(StringBuilder sb, String key, Object v, boolean quoted) {
        if (v == null) {
            return;
        }
        if (sb.charAt(sb.length() - 1) != '{') {
            sb.append(',');
        }
        sb.append('"').append(key).append("\":");
        if (quoted) {
            sb.append('"').append(esc(String.valueOf(v))).append('"');
        } else {
            sb.append(v);
        }
    }

    /**
     * JSON 字符串转义。
     *
     * <p><b>控制字符必须全部转义，不只是换行与回车。</b>此前只处理四类
     * （{@code \\ \" \n \r}），而 {@link com.fasterxml.jackson.databind.ObjectMapper}
     * 对字符串里的<b>任何</b>裸控制字符都报 {@code Illegal unquoted character (CTRL-CHAR)}——
     * 实测 TAB（9）、退格（8）、换页（12）、垂直制表（11）、响铃（7）、NUL（0）全部被拒。
     * 于是关键词里一个从 Excel 粘来的 TAB，就会让这份登记文本<b>再也解析不回来</b>，
     * 而它看上去是一份完全正常的 JSON。自由文本字段（药名、诊断名、项目名）都会中招。
     *
     * <p>写法：{@code < 0x20} 的一律写成 {@code \\uXXXX}，这是 JSON 规范要求的形式，
     * 也是唯一不依赖解析器宽容度的写法；{@code 0x7F} 不需要转义（JSON 允许裸 DEL）。
     * 反斜杠与双引号先行替换，避免后面生成的转义序列被二次转义。
     */
    private static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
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
                     + "WHERE dataset_code = ? AND del_flag = '0' AND build_status <> 'building'")) {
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
            // 标签绑定一起软删：research_topic_dataset 与 research_tag_bind 的
            // 引用计数都按 dataset_code 统计，数据集删了而绑定还在，
            // 标签/主题就会一直显示「正被 N 个对象使用」并拒绝清理。
            // 两条都单独 try：035 未执行时报 1146，不能因此让删除失败。
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + db + ".research_tag_bind SET del_flag = '1', del_by = ?, del_time = ?"
                            + " WHERE obj_type = 'DATASET' AND obj_code = ? AND del_flag = '0'")) {
                ps.setString(1, "web");
                ps.setTimestamp(2, Timestamp.from(Instant.now()));
                ps.setString(3, code);
                ps.executeUpdate();
            } catch (SQLException ignore) {
                log.debug("数据集标签绑定清理跳过（research_tag_bind 不可用）：{}", ignore.getMessage());
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + db + ".research_topic_dataset SET del_flag = '1', del_by = ?, del_time = ?"
                            + " WHERE dataset_code = ? AND del_flag = '0'")) {
                ps.setString(1, "web");
                ps.setTimestamp(2, Timestamp.from(Instant.now()));
                ps.setString(3, code);
                ps.executeUpdate();
            } catch (SQLException ignore) {
                log.debug("主题数据集关联清理跳过（research_topic_dataset 不可用）：{}", ignore.getMessage());
            }
            // 授权记录同样软删。research_dataset_acl 不参与当前任何查询的
            // 结果正确性（datasetAccess 只对现存数据集调用），但「资产删了、
            // 谁还能看的记录还在」会让将来的授权清单审计出现幽灵条目 ——
            // 一份指向不存在数据集的授权，既不会被回收也不会被发现。
            // 单独 try：027 未执行时这里报 1146，不能因此让整次删除失败。
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + db + ".research_dataset_acl SET del_flag = '1', del_by = ?, del_time = ?"
                            + " WHERE dataset_code = ? AND del_flag = '0'")) {
                ps.setString(1, "web");
                ps.setTimestamp(2, Timestamp.from(Instant.now()));
                ps.setString(3, code);
                ps.executeUpdate();
            } catch (SQLException ignore) {
                log.debug("数据集授权清理跳过（research_dataset_acl 不可用）：{}", ignore.getMessage());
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
                     + "WHERE dataset_code = ? AND del_flag = '0' AND build_status = 'ready'")) {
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

package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 科研课题管理。
 *
 * <p><b>本类替换掉的是 {@code PlaceholderData.projects()} 里 4 条写死的课题</b>
 * （「脓毒症早期乳酸清除率与预后／张医生／60%」等）。那 4 条的危害在于：
 * 它们看起来像真实在研课题，评审的人会以为平台已经在被使用，
 * 而实际上一个课题都不能创建、不能修改、不能结题。
 *
 * <p><b>为什么课题要存队列快照（{@code cohort_filter} + {@code cohort_size}）：</b>
 * 同样的筛选条件在不同时间跑出的队列不同（新病人入科、结局变化）。
 * 论文发表后若有人想复现，必须能回到「当时那一批患者」，而不是「现在符合条件的患者」。
 * 不存快照的课题管理只是任务清单，不是科研资产管理。
 *
 * <p><b>所有写操作都落 {@code research_project}，不碰任何临床源表。</b>
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    /** 合法阶段。与前端下拉一致；不在集合内的值拒绝写入。 */
    static final List<String> STAGES = List.of("draft", "data_prep", "analysis", "writing", "closed");

    /**
     * 五步工作流的步骤键。与 {@code workspace.html} 的 {@code STEPS[].key} 字面一致。
     * <p>刻意放在服务端也留一份：前端传来的键必须在这里校验过才能落库，
     * 否则一个拼错的键（{@code var} 少个 s）会安静地存进去，
     * 而页面上那一步永远显示未完成——查起来要翻浏览器存储。
     */
    static final List<String> STEP_KEYS = List.of("pico", "cohort", "vars", "table", "pack");

    /** 合法状态。 */
    static final List<String> STATUSES = List.of("active", "paused", "closed");

    private final DataSourceRegistry registry;
    private final String db;

    public ProjectService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /**
     * 课题列表。
     *
     * <p>返回 {@code degraded} + {@code note} 的时机：表不存在时给出可执行提示，
     * 而不是返回一个前端无法区分的空数组。空数组会让人以为「还没建课题」，
     * 而真实情况是「表没建、功能不可用」—— 这两种状态必须区分。
     */
    public Map<String, Object> list() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();

        try (Connection c = registry.getResearch().getConnection()) {
            String sql = "SELECT project_code, project_name, owner_name, stage, progress, "
                    + "project_status, cohort_size, ethic_no, description, create_time "
                    + "FROM " + db + ".research_project WHERE del_flag = '0' "
                    + "ORDER BY project_status, create_time DESC";
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("projectCode", rs.getString("project_code"));
                    r.put("projectName", rs.getString("project_name"));
                    r.put("ownerName", rs.getString("owner_name"));
                    r.put("stage", rs.getString("stage"));
                    r.put("progress", rs.getInt("progress"));
                    r.put("projectStatus", rs.getString("project_status"));
                    r.put("cohortSize", rs.getObject("cohort_size"));
                    r.put("ethicNo", rs.getString("ethic_no"));
                    r.put("description", rs.getString("description"));
                    Timestamp t = rs.getTimestamp("create_time");
                    r.put("createTime", t == null ? null : t.toLocalDateTime().toString());
                    rows.add(r);
                }
            }

            // 步骤键：列表页要显示「已确认几步」，但它只拿原始信号，数几步由前端算。
            // 若这里直接给一个「已完成 3/5」的字段，判据就会在服务端和前端各有一份：
            // pico 靠三项内容、cohort 靠队列快照，SQL 的 COUNT(*) 数不出来，
            // 两边迟早对不上（列表说 2/5、工作台说 3/5）。
            Map<String, List<String>> stepKeys = loadStepKeys(c);
            for (Map<String, Object> r : rows) {
                r.put("stepKeys", stepKeys.getOrDefault(
                        String.valueOf(r.get("projectCode")), List.of()));
            }
            m.put("rows", rows);
            m.put("total", rows.size());

            // 摘要：按状态分组计数。前端顶部三个小卡片用它，不必自己遍历
            Map<String, Integer> byStatus = new LinkedHashMap<>();
            for (String s : STATUSES) {
                byStatus.put(s, 0);
            }
            for (Map<String, Object> r : rows) {
                String s = String.valueOf(r.get("projectStatus"));
                byStatus.merge(s, 1, Integer::sum);
            }
            m.put("byStatus", byStatus);
        } catch (SQLException e) {
            // 表不存在（015 脚本未执行）是首次升级最常见的情形，单独给可执行提示
            if (isMissingTable(e)) {
                m.put("degraded", true);
                m.put("note", "课题表尚未创建：请执行 sql 目录下的 015_research_project.sql"
                        + "（install.sh 重跑会自动补上）。在此之前课题功能不可用。");
                m.put("rows", List.of());
            } else {
                log.error("课题列表查询失败", e);
                m.put("error", "数据库查询失败：" + e.getMessage());
                m.put("rows", List.of());
            }
        }
        return m;
    }

    /**
     * 全部课题的步骤键，按课题编码分组。
     *
     * <p><b>为什么可以全量取而不按课题逐个查：</b>这张表一行代表「某课题的某一步
     * 被确认过」，受唯一键 {@code uq_research_project_step} 约束，一个课题最多 5 行，
     * 全站行数上限就是课题数 × 5——与课题表同一个量级。反过来说，按行查是
     * N+1：课题列表一页几十行，就会多出几十次往返，而每次只取回几条短字符串。
     * 全量取回后在内存里分组，既少往返，读的也只是一张自己维护的小表。
     *
     * <p><b>失败一律退化成空：</b>步骤表是 029 才建的，升级后先看列表页是很自然的
     * 顺序。这里抛出去会让 {@code /api/projects} 整个 500，列表打不开——
     * 而这只是「哪几步确认过」这一条附属信息，与 {@link #steps(String)} 的降级口径一致。
     */
    private Map<String, List<String>> loadStepKeys(Connection c) {
        String sql = "SELECT project_code, step_key FROM " + db + ".research_project_step "
                + "WHERE del_flag = '0'";
        List<String[]> pairs = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                pairs.add(new String[]{rs.getString("project_code"), rs.getString("step_key")});
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.debug("步骤证据表尚未创建，列表页的步骤进度一律按未确认显示");
            } else {
                log.warn("读取课题步骤键失败，列表页的步骤进度将按未确认显示", e);
            }
            return Map.of();
        }
        return groupStepKeys(pairs);
    }

    /**
     * 把 (课题编码, 步骤键) 二元组按课题分组，组内按五步流程排序。
     *
     * <p>抽成 {@code static} 是为了能单测：这里出错的后果很隐蔽——某个课题的
     * {@code stepKeys} 少了或多了一项，列表页就显示 3/5 而工作台显示 4/5，
     * 两个页面各自看都「有依据」，只有并排比对才发现矛盾。
     *
     * <p>只收 {@link #STEP_KEYS} 里的键：五步是唯一的分母，一个历史遗留或拼错的
     * step_key（例如 {@code var}）若混进数组，前端会把它当成一步「未定义的完成」。
     * 组内去重并按流程排序，让同一个课题无论行序如何都得到同一个数组——
     * 否则列表页的「已确认 n/5」会随数据库返回顺序抖动。
     */
    static Map<String, List<String>> groupStepKeys(List<String[]> pairs) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (pairs == null) {
            return out;
        }
        for (String[] p : pairs) {
            if (p == null || p.length < 2) {
                continue;
            }
            String code = p[0] == null ? null : p[0].trim();
            String key = p[1] == null ? null : p[1].trim();
            if (code == null || code.isEmpty() || key == null
                    || !STEP_KEYS.contains(key)) {
                continue;
            }
            List<String> keys = out.computeIfAbsent(code, k -> new ArrayList<>());
            if (!keys.contains(key)) {
                keys.add(key);
            }
        }
        for (List<String> keys : out.values()) {
            keys.sort(Comparator.comparingInt(STEP_KEYS::indexOf));
        }
        return out;
    }

    /** 新建课题。返回新课题的编码，供前端跳转或提示。 */
    public Map<String, Object> create(Map<String, String> body) {
        String name = trim(body.get("projectName"));
        if (name == null || name.isEmpty()) {
            return fail("课题名称不能为空");
        }
        String owner = trim(body.get("ownerName"));
        String stage = normalizeStage(body.get("stage"));
        if (stage == null) {
            return fail("阶段取值不合法，允许：" + String.join(" / ", STAGES));
        }
        int progress = clampProgress(body.get("progress"));
        String ethic = trim(body.get("ethicNo"));
        String desc = trim(body.get("description"));
        String filter = trim(body.get("cohortFilter"));
        // 与 update 同一条规矩：条件与人数成对出现。新建时若只传了条件，
        // 会留下一条「有筛选条件、但没有当时人数」的课题，而它看起来是完整的。
        Integer cohortSize = null;
        if (filter != null) {
            cohortSize = intOrNull(body.get("cohortSize"));
            if (cohortSize == null || cohortSize < 0) {
                return fail("提供 cohortFilter 时必须同时给出非负整数的 cohortSize");
            }
        }

        // 课题编码由名称生成：中文名不适合直接做编码，改用时间戳序号，
        // 保证唯一且可读（PRJ-20261104-001）
        String code = nextProjectCode();

        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + db + ".research_project "
                     + "(project_code, project_name, owner_name, stage, progress, project_status, "
                     + " ethic_no, description, cohort_filter, cohort_size, del_flag, create_by, create_time) "
                     + "VALUES (?,?,?,?,?,?,?,?,?,?,'0',?,?)")) {
            LocalDateTime now = LocalDateTime.now();
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, owner);
            ps.setString(4, stage);
            ps.setInt(5, progress);
            ps.setString(6, "active");
            ps.setString(7, ethic);
            ps.setString(8, desc);
            ps.setString(9, filter);
            // 未给队列时写 NULL 而不是 0：0 会被读成「队列为空」，
            // 与「还没框队列」是两件不同的事。
            if (cohortSize == null) {
                ps.setNull(10, java.sql.Types.INTEGER);
            } else {
                ps.setInt(10, cohortSize);
            }
            ps.setString(11, "web");
            ps.setTimestamp(12, Timestamp.valueOf(now));
            ps.executeUpdate();

            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("projectName", name);
            return ok;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("课题表尚未创建，请先执行 015_research_project.sql");
            }
            log.error("新建课题失败", e);
            return fail("新建失败：" + e.getMessage());
        }
    }

    /**
     * 更新课题。语义是「传什么改什么」：未出现的字段保持原值，不会被清空。
     * <p>这条语义是前端敢只传一个字段的前提——课题工作台保存第 1 步时只传
     * {@code description}，若这里改成「缺省即清空」，用户自评的进度会被顺手抹成 0。
     * <p>允许改：stage / progress / description / cohortFilter+cohortSize / projectStatus。
     * 不允许改：projectCode（主键，改了等于换一个课题）、create_by / create_time。
     */
    public Map<String, Object> update(String code, Map<String, String> body) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        String stage = body.get("stage") == null ? null : normalizeStage(body.get("stage"));
        String status = body.get("projectStatus");
        if (status != null && !STATUSES.contains(status)) {
            return fail("状态取值不合法，允许：" + String.join(" / ", STATUSES));
        }

        StringBuilder sql = new StringBuilder("UPDATE " + db + ".research_project SET ");
        List<Object> args = new ArrayList<>();
        boolean any = false;
        if (stage != null) {
            sql.append("stage = ?");
            args.add(stage);
            any = true;
        }
        if (body.get("progress") != null) {
            if (any) sql.append(", ");
            sql.append("progress = ?");
            args.add(clampProgress(body.get("progress")));
            any = true;
        }
        // description：课题工作台第 1 步（主终点 / 证据层级 / 不做）写在这里。
        // 此前 update 只认 stage / progress / projectStatus，故这条路走不通，
        // 研究问题只能存在浏览器里——换台机器就丢，而它是整个课题的前提。
        // description 不参与主键与任何查询条件，误改不会影响编码。
        if (body.get("description") != null) {
            if (any) sql.append(", ");
            sql.append("description = ?");
            args.add(trim(body.get("description")));
            any = true;
        }
        // 队列快照：cohort_filter 与 cohort_size 必须成对写入。
        //
        // 为什么不成对就拒：类注释里那条理由——「论文发表后若有人想复现，
        // 必须能回到当时那一批患者」——成立的前提是<b>人数背后有筛选条件</b>。
        // 只写人数不写条件，得到的是一个无法复现的数字，而它看起来跟
        // 真的快照一模一样。宁可在这里返回一条说明，也不要留下一个
        // 「有队列规模但追不回去」的课题。
        boolean hasFilter = body.get("cohortFilter") != null;
        boolean hasSize = body.get("cohortSize") != null;
        if (hasFilter != hasSize) {
            return fail("cohortFilter 与 cohortSize 必须同时提供："
                    + "只记人数无法复现队列，只记条件无法确认当时框住了多少人");
        }
        if (hasFilter) {
            // 队列规模必须是一个明确的人数。解析失败不吞成 0——
            // 0 会被读成「队列为空」，那是一个有意义的结论，与「参数写错了」不同。
            Integer size = intOrNull(body.get("cohortSize"));
            if (size == null || size < 0) {
                return fail("cohortSize 必须是非负整数，收到：" + body.get("cohortSize"));
            }
            if (any) sql.append(", ");
            sql.append("cohort_filter = ?");
            args.add(trim(body.get("cohortFilter")));

            sql.append(", cohort_size = ?");
            // 不能用 clampProgress：它把值夹在 0–100（那是进度百分比的定义域），
            // 而队列规模是几千的量级，夹一下会把 1807 悄悄写成 100。
            args.add(size);
            any = true;
        }
        if (status != null) {
            if (any) sql.append(", ");
            sql.append("project_status = ?");
            args.add(status);
            any = true;
        }
        if (!any) {
            return fail("没有可更新的字段（stage / progress / description /"
                    + " cohortFilter+cohortSize / projectStatus）");
        }
        sql.append(", update_by = ?, update_time = ? WHERE project_code = ? AND del_flag = '0'");
        args.add("web");
        args.add(Timestamp.valueOf(LocalDateTime.now()));
        args.add(code);

        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            int n = ps.executeUpdate();
            if (n == 0) {
                return fail("未找到课题：" + code);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("updated", n);
            return ok;
        } catch (SQLException e) {
            log.error("更新课题失败", e);
            return fail("更新失败：" + e.getMessage());
        }
    }

    /**
     * 课题的步骤证据。
     *
     * <p>只返回已确认的步骤；没有记录的那一步不返回行——前端据此判定「未完成」。
     * 不返回「未完成的行」是刻意的：一行 done_time 为空、note 为空的记录，
     * 与「这一步压根没开始」在界面上没区别，但会让「已确认几步」的计数
     * 依赖「怎么过滤空行」这种实现细节，换个写法数就变了。
     */
    public Map<String, Object> steps(String code) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectCode", code);
        List<Map<String, Object>> rows = new ArrayList<>();
        m.put("rows", rows);

        String sql = "SELECT step_key, evidence_json, note, done_by, done_time "
                + "FROM " + db + ".research_project_step "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("stepKey", rs.getString("step_key"));
                    r.put("evidence", rs.getString("evidence_json"));
                    r.put("note", rs.getString("note"));
                    r.put("doneBy", rs.getString("done_by"));
                    Timestamp t = rs.getTimestamp("done_time");
                    r.put("doneAt", t == null ? null : t.toLocalDateTime().toString());
                    rows.add(r);
                }
            }
        } catch (SQLException e) {
            // 表没建时降级而不是报 500：工作台的主体（课题名、队列、研究问题）都还能用，
            // 只丢「哪几步已确认」。抛 500 会让整页白掉，代价与收益不成比例。
            if (isMissingTable(e)) {
                m.put("degraded", true);
                m.put("note", "步骤证据表尚未创建，请先执行 029_project_step.sql");
                return m;
            }
            log.error("读取课题步骤失败", e);
            return fail("读取步骤失败：" + e.getMessage());
        }
        return m;
    }

    /**
     * 确认某一步完成，并把「凭什么算完成」一并记下。
     *
     * <p><b>为什么不直接把 done 置 true</b>：只存一个布尔值，三个月后没人能回答
     * 「当时覆盖率是多少、分母是哪批人」。evidence 记的是页面当时的实测事实
     * （覆盖率分母、Table 1 行数、pack_id），它是「这一步在什么状态下被确认」的
     * 快照，<b>不是权威数据源</b>，任何报表都不得把它当质量指标。
     */
    public Map<String, Object> markStep(String code, String key, Map<String, String> body) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        if (key == null || !STEP_KEYS.contains(key)) {
            return fail("步骤键不合法，允许：" + String.join(" / ", STEP_KEYS));
        }
        String evidence = trim(body == null ? null : body.get("evidence"));
        String note = trim(body == null ? null : body.get("note"));
        // 立题这一步的「完成」就是三项齐（主终点 / 证据层级 / 不做）。
        // 若只信前端传来的一个 pico 键，任何调用方（含手工 curl）都能提交一行
        // 空 evidence 把它记成已完成，而页面上三个输入框仍是空的——
        // 判据必须能在服务端复核，否则它只是客户端的一个布尔标志。
        if ("pico".equals(key)) {
            String invalid = picoEvidenceError(evidence);
            if (invalid != null) {
                return fail(invalid);
            }
        }
        // 截到秒：列是 TIMESTAMP，库里本来就只存到秒。若不截，首次确认返回
        // "...T18:23:55.072966700"（内存值），而再次确认走「内容未变」分支时
        // 返回的是从库里读回的 "...T18:23:55"。同一个字段两种精度，客户端一比较
        // 就会误判成「时间变了」——e2e 断言正是这样抓到的。
        // 返回值的精度不该超过存储精度。
        Timestamp now = Timestamp.valueOf(LocalDateTime.now().withNano(0));
        String table = db + ".research_project_step";

        try (Connection c = registry.getResearch().getConnection()) {
            // 先探存在性并读出旧值，再决定 跳过 / UPDATE / INSERT。
            // 不用「UPDATE 影响 0 行就 INSERT」：MySQL 的 executeUpdate 返回的是
            // **实际改变的行数**，内容完全相同的重复提交会返回 0，被误判成
            // 「不存在」而走 INSERT，直接撞 uq_research_project_step。
            // 这个坑只在重复点击时复现，而那恰恰是最常见的用法（用户点两次确认）。
            boolean exists = false;
            boolean active = false;   // 已确认且未撤销
            boolean same = false;     // 提交内容与库里逐字一致
            Timestamp doneAt = now;
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT del_flag, evidence_json, note, done_time FROM " + table
                            + " WHERE project_code = ? AND step_key = ?")) {
                q.setString(1, code);
                q.setString(2, key);
                try (ResultSet rs = q.executeQuery()) {
                    if (rs.next()) {
                        exists = true;
                        active = !"1".equals(rs.getString(1));
                        same = eqNullSafe(evidence, rs.getString(2)) && eqNullSafe(note, rs.getString(3));
                        Timestamp stored = rs.getTimestamp(4);
                        if (stored != null) {
                            doneAt = stored;
                        }
                    }
                }
            }

            // 内容一字未变、且没有被撤销过 → 什么都不做，直接回读到的原时间。
            // 若无条件 UPDATE，done_time 会跟着每次点击往后走，
            // 「这一步是哪天确认的」就退化成了「最后一次点它的时间」。
            // 审计上这两句话差别很大：前者是事实，后者能被一次误点改写，
            // 而「重新确认时刷新时间」本来是撤销后才该发生的事。
            if (exists && active && same) {
                Map<String, Object> keep = new LinkedHashMap<>();
                keep.put("projectCode", code);
                keep.put("stepKey", key);
                keep.put("done", true);
                keep.put("doneAt", doneAt.toLocalDateTime().toString());
                keep.put("unchanged", true);
                return keep;
            }

            if (exists) {
                try (PreparedStatement u = c.prepareStatement(
                        "UPDATE " + table + " SET del_flag = '0', evidence_json = ?, note = ?, "
                        + "done_by = ?, done_time = ?, update_by = ?, update_time = ? "
                        + "WHERE project_code = ? AND step_key = ?")) {
                    u.setString(1, evidence);
                    u.setString(2, note);
                    u.setString(3, "web");
                    u.setTimestamp(4, now);
                    u.setString(5, "web");
                    u.setTimestamp(6, now);
                    u.setString(7, code);
                    u.setString(8, key);
                    u.executeUpdate();
                }
            } else {
                try (PreparedStatement i = c.prepareStatement(
                        "INSERT INTO " + table + " (project_code, step_key, evidence_json, note, "
                        + "done_by, done_time, del_flag, create_by, create_time) "
                        + "VALUES (?,?,?,?,?,?,'0',?,?)")) {
                    i.setString(1, code);
                    i.setString(2, key);
                    i.setString(3, evidence);
                    i.setString(4, note);
                    i.setString(5, "web");
                    i.setTimestamp(6, now);
                    i.setString(7, "web");
                    i.setTimestamp(8, now);
                    i.executeUpdate();
                }
            }

            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("stepKey", key);
            ok.put("done", true);
            ok.put("doneAt", now.toLocalDateTime().toString());
            return ok;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("步骤证据表尚未创建，请先执行 029_project_step.sql");
            }
            log.error("确认课题步骤失败", e);
            return fail("确认失败：" + e.getMessage());
        }
    }

    /**
     * 撤销某一步的确认。
     *
     * <p>软删而非删行：如果直接 DELETE，之后再确认就是一次全新的插入，
     * done_time 会被刷新、原来的 note 消失——而「撤销后重新确认」
     * 恰恰是用户发现自己判据用错时的正常路径，不该顺带抹掉上一次的说明。
     */
    public Map<String, Object> clearStep(String code, String key) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        if (key == null || !STEP_KEYS.contains(key)) {
            return fail("步骤键不合法，允许：" + String.join(" / ", STEP_KEYS));
        }
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE " + db + ".research_project_step SET del_flag = '1', "
                     + "del_by = ?, del_time = ? WHERE project_code = ? AND step_key = ? "
                     + "AND del_flag = '0'")) {
            ps.setString(1, "web");
            ps.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
            ps.setString(3, code);
            ps.setString(4, key);
            int n = ps.executeUpdate();
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("stepKey", key);
            ok.put("cleared", n);
            return ok;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("步骤证据表尚未创建，请先执行 029_project_step.sql");
            }
            log.error("撤销课题步骤失败", e);
            return fail("撤销失败：" + e.getMessage());
        }
    }

    /**
     * 立题三项的完整性校验。合法返回 {@code null}，不合法返回给用户看的原因。
     *
     * <p><b>为什么校验必须在这里而不是只在前端：</b>「立题完成」的唯一内容就是
     * 这三项。若服务端只认「pico 这个键存在」，一行空 evidence 也能把这一步
     * 记成已完成，而页面上三个输入框仍是空的——判据退化成「有人调用过这个接口」。
     * 放在服务端，页面、脚本、手工 curl 走的是同一套判据。
     *
     * <p>抽成 {@code static} 是为了能单测：本类其余方法都要连库，
     * 连库才能测的判据通常就没人测。
     *
     * <p>evidence 的约定形态：
     * {@code {"outcome":"…","level":"E1","avoid":"…"}}，三项都必须是
     * 非空白<b>字符串</b>。数字或对象不算——它们填不回三个输入框。
     */
    static String picoEvidenceError(String evidence) {
        if (evidence == null || evidence.isBlank()) {
            return "立题三项不完整，还差：主终点、证据层级、不做";
        }
        JsonNode node;
        try {
            node = new ObjectMapper().readTree(evidence);
        } catch (Exception e) {
            return "立题证据不是合法 JSON，应形如 "
                    + "{\"outcome\":\"…\",\"level\":\"E1\",\"avoid\":\"…\"}";
        }
        if (node == null || !node.isObject()) {
            return "立题证据必须是 JSON 对象，应形如 "
                    + "{\"outcome\":\"…\",\"level\":\"E1\",\"avoid\":\"…\"}";
        }
        List<String> miss = new ArrayList<>();
        if (!hasNonBlankText(node, "outcome")) {
            miss.add("主终点");
        }
        if (!hasNonBlankText(node, "level")) {
            miss.add("证据层级");
        }
        if (!hasNonBlankText(node, "avoid")) {
            miss.add("不做");
        }
        if (miss.isEmpty()) {
            return null;
        }
        return "立题三项不完整，还差：" + String.join("、", miss);
    }

    /** 字段存在、是字符串、且去掉首尾空白后非空。数字/布尔/对象一律不算填了。 */
    private static boolean hasNonBlankText(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isTextual() && !v.asText().trim().isEmpty();
    }

    /** 软删课题。不物理删除：历史课题可能已被论文引用，行必须留痕。 */
    public Map<String, Object> delete(String code) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE " + db + ".research_project SET del_flag = '1', "
                     + "del_by = ?, del_time = ? WHERE project_code = ? AND del_flag = '0'")) {
            ps.setString(1, "web");
            ps.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
            ps.setString(3, code);
            int n = ps.executeUpdate();
            if (n == 0) {
                return fail("未找到课题：" + code);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("deleted", n);
            return ok;
        } catch (SQLException e) {
            log.error("删除课题失败", e);
            return fail("删除失败：" + e.getMessage());
        }
    }

    // ---------- 内部 ----------

    /**
     * 生成下一个课题编码：PRJ-yyyyMMdd-NNN，NNN 是当天序号。
     *
     * <p>不用「查最大 id +1」：并发创建时会撞号，而 UNIQUE 约束会让
     * 第二个请求直接失败。这里在 INSERT 失败时由调用方报错即可 ——
     * 单机单用户场景并发建课题极少，为它加分布式锁不值得。
     */
    private String nextProjectCode() {
        String day = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        String prefix = "PRJ-" + day + "-";
        int n = 1;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM " + db + ".research_project WHERE project_code LIKE ?")) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    n = rs.getInt(1) + 1;
                }
            }
        } catch (SQLException e) {
            // 取不到序号就退回时间戳，宁可编码难看也不要建不了课题
            return "PRJ-" + day + "-" + System.currentTimeMillis() % 10000;
        }
        return String.format("%s%03d", prefix, n);
    }

    private String normalizeStage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "draft";
        }
        String s = raw.trim().toLowerCase();
        return STAGES.contains(s) ? s : null;
    }

    /**
     * 把 JSON 里的数字解析成 int，解析不出来返回 null。
     * <p>与 {@link #clampProgress} 的分工：那个用于百分比，静默夹到 0–100 是合理兜底；
     * 这个用于「人数」这类不能猜的量，猜错比报错更糟，所以失败就返回 null 让调用方拒绝。
     */
    private Integer intOrNull(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int clampProgress(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(0, Math.min(100, v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String trim(String s) {
        return s == null ? null : s.trim();
    }

    /**
     * 逐字比较两个可空字符串，null 与空串视为相同。
     * <p>不能直接用 {@code Objects.equals}：前端提交空输入框是 {@code ""}，
     * 而库里存的是 {@code NULL}（插入时 trim 后的 null）。若按不相等处理，
     * 用户每次刷新页面再点一次「确认」都会被判为「内容变了」而刷新 done_time，
     * 恰好抹掉本条判据要守的那个性质。
     */
    private boolean eqNullSafe(String a, String b) {
        String x = a == null ? "" : a;
        String y = b == null ? "" : b;
        return x.equals(y);
    }

    private Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        return m;
    }

    /** 表不存在（MySQL 1146 / DM8 -2101）判定。取 SQLState 与错误码双判。 */
    static boolean isMissingTable(SQLException e) {
        String state = e.getSQLState();
        int code = e.getErrorCode();
        // MySQL: 42S02 / 1146；DM8: 42000 且 -2101
        return "42S02".equals(state) || code == 1146 || code == -2101
                || (e.getMessage() != null && e.getMessage().toLowerCase().contains("doesn't exist"));
    }
}

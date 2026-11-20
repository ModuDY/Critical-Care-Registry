package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.DerivedSnapshot;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
        return list(null);
    }

    /**
     * 课题列表，可按里程碑状态筛选（批次 2）。
     *
     * @param due {@code null} 全部；{@code due7} 七天内到期；{@code overdue} 已逾期
     *
     * <p><b>为什么筛选在 Java 做而不是拼 SQL</b>：判据是「该项目<b>最靠前的一个
     * 未完成步骤</b>的计划日期」，需要按 project 分组聚合，再和课题表比对。
     * 写成子查询要 GROUP BY + MIN + 再 JOIN，两端方言的差别（尤其是日期减法的写法）
     * 会把一条本来很清楚的逻辑变成两份脚本。课题总数是两位数，
     * 在内存里筛完全够用。
     */
    public Map<String, Object> list(String due) {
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

            // ---- 里程碑筛选（批次 2） ----
            // 只看「未完成且已排期」的步骤：plan_date IS NULL 表示还没排期，
            // 不能算成逾期。漏掉这一步，列表筛选会把没排期的课题全塞进「已逾期」。
            if (due != null && !due.isBlank()) {
                String mode = due.trim().toLowerCase(Locale.ROOT);
                if (!"due7".equals(mode) && !"overdue".equals(mode)) {
                    m.put("error", "due 只支持 due7 或 overdue，收到：" + due);
                } else {
                    Map<String, StepPlan> pending = loadPendingPlans(c, m);
                    LocalDate today = LocalDate.now();
                    List<Map<String, Object>> filtered = new ArrayList<>();
                    for (Map<String, Object> r : rows) {
                        String code = String.valueOf(r.get("projectCode"));
                        StepPlan p = pending.get(code);
                        if (p == null) {
                            continue;
                        }
                        long days = java.time.temporal.ChronoUnit.DAYS.between(today, p.planDate());
                        if ("due7".equals(mode)) {
                            // days ∈ [0,7]：今天到期算「即将到期」，昨天到期算逾期
                            if (days < 0 || days > 7) {
                                continue;
                            }
                            r.put("dueDays", days);
                        } else {
                            if (days >= 0) {
                                continue;
                            }
                            r.put("overdueDays", -days);
                        }
                        r.put("nextDueDate", p.planDate().toString());
                        r.put("nextDueStep", p.stepKey());
                        filtered.add(r);
                    }
                    rows = filtered;
                    m.put("due", mode);
                }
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
     * 一个课题的下一个里程碑：最靠前的「未完成且已排期」步骤。
     *
     * <p>只保留最早的那一个：列表页要回答的是「这个课题下一件要到期的事是什么」，
     * 而不是把五个步骤全部展开——展开会让同一课题在筛选结果里出现多行，
     * 而用户以为那是多个课题。
     */
    private record StepPlan(String stepKey, LocalDate planDate) {
    }

    /**
     * 一次取出所有课题的「下一个里程碑」。
     *
     * <p>一条 SQL 全取再在内存取最早，不做「每课题一条 MIN 查询」：
     * 课题数是两位数，N+1 次往返在院内网络上是可感知的。
     *
     * <p>表或列缺失时降级为空表并往 {@code out} 里写 {@code degraded}：
     * 筛选条件本身失效，但列表仍要能打开——「多了个筛选器打不开课题列表」
     * 比「筛选结果为空」糟糕得多。
     */
    private Map<String, StepPlan> loadPendingPlans(Connection c, Map<String, Object> out) {
        Map<String, StepPlan> map = new LinkedHashMap<>();
        String sql = "SELECT project_code, step_key, plan_date FROM " + db + ".research_project_step"
                + " WHERE del_flag = '0' AND done_time IS NULL AND plan_date IS NOT NULL"
                + " ORDER BY plan_date, step_key";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                String code = rs.getString("project_code");
                if (code == null || map.containsKey(code)) {
                    continue;
                }
                java.sql.Date d = rs.getDate("plan_date");
                if (d == null) {
                    continue;
                }
                map.put(code, new StepPlan(rs.getString("step_key"), d.toLocalDate()));
            }
        } catch (SQLException e) {
            if (isMissingTable(e) || e.getErrorCode() == 1054) {
                out.put("degraded", true);
                out.put("note", "步骤计划日期不可用（请确认 029_project_step.sql 与 036_etl_ctrl.sql "
                        + "已执行），到期筛选暂不可用");
            } else {
                log.warn("读取步骤计划日期失败，到期筛选暂不可用", e);
                out.put("degraded", true);
                out.put("note", "读取步骤计划日期失败：" + e.getMessage());
            }
        }
        return map;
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

    /**
     * 兼容旧调用：无会话上下文时（单测、内部任务）沿用历史默认值。
     *
     * <p>保留这个重载是为了不改动既有调用方与测试；写入口径一律走
     * {@link #create(Map, String)}。
     */
    public Map<String, Object> create(Map<String, String> body) {
        return create(body, "web");
    }

    /**
     * 新建课题。返回新课题的编码，供前端跳转或提示。
     *
     * @param actor 会话登录名，写进 {@code research_project.create_by}。
     *              <b>这一列不只是审计留痕</b>：{@code NotifyEngine.resolveOwner}
     *              的第四级回退是 {@code JOIN job_sys_user ON username = create_by}，
     *              用于「owner 填了没开账号的人名、又没配 PI 成员」的课题组把临期
     *              提醒投给建题人。若这里恒写 {@code "web"}（该值不是账号），
     *              第四级永远落空，DUE 级提醒会静默丢失。
     */
    public Map<String, Object> create(Map<String, String> body, String actor) {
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
        // 批次校验在开连接之前做完：下面那个 try 的单个资源里同时拿着连接和游标，
        // 在它内部再开一次连接去查派生表，遇上连接池只有 1 条就会自己等自己
        String batch = filter == null ? null : blankToNull(body.get("snapshotBatch"));
        String badBatch = batchProblem(batch);
        if (badBatch != null) {
            return fail(badBatch);
        }

        // 课题编码由名称生成：中文名不适合直接做编码，改用时间戳序号，
        // 保证唯一且可读（PRJ-20261104-001）
        String code = nextProjectCode();

        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + db + ".research_project "
                     + "(project_code, project_name, owner_name, stage, progress, project_status, "
                     + " ethic_no, description, cohort_filter, cohort_size, snapshot_batch, "
                     + " cohort_bind_time, del_flag, create_by, create_time) "
                     + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'0',?,?)")) {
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
            // 批次与时刻与条件同一条 INSERT：条件为空时两者都留 NULL，
            // 不能让「没绑队列」变成「绑过但批次未知」。
            // （`batch` 在上面的校验里已经和 filter 绑定了——只传批次不传条件时它必为 null）
            ps.setString(11, batch);
            if (filter == null) {
                ps.setNull(12, java.sql.Types.TIMESTAMP);
            } else {
                ps.setTimestamp(12, Timestamp.valueOf(now));
            }
            ps.setString(13, actor == null || actor.isBlank() ? "web" : actor);
            ps.setTimestamp(14, Timestamp.valueOf(now));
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

            // 【批次与时刻必须与条件同一条 UPDATE 落库】
            // 批号由前端从 /api/cohort 的响应里原样带回（那个响应只可能来自
            // 「真的数出这批人的那一次查询」）。不在这里自己 resolve：
            // 绑定与筛选之间可能正好有一次派生装载提交完，本服务此刻解析到的
            // 「最新批次」未必是数出这个人数的那个批次——那会让记录下来的
            // 批次与人数对不上，而两者各自都「有值」，谁都看不出来。
            //
            // 允许为空：老前端、以及不依赖派生层的条件（纯年龄/性别）都不会带。
            // 空就是「当时没有记录批次」，读取侧遇到它会按当前批次取数并明说，
            // 而不是冒充成「不分批次」。
            //
            // 非空则先验：格式 + 这一批是否仍在派生层（见 batchProblem）。
            // 存一个不存在的批号，等于让出表/出图/建库/出包四处各自读到一整列
            // NULL 却都不报错——这是本轮补的坑里最难被发现的一种。
            String batch = blankToNull(body.get("snapshotBatch"));
            String badBatch = batchProblem(batch);
            if (badBatch != null) {
                return fail(badBatch);
            }
            sql.append(", snapshot_batch = ?");
            args.add(batch);

            // 绑定时刻一律取服务端时间。它是会被写进论文方法学的凭据，
            // 而客户端时钟、时区、缓存里的旧值都不可信；凭据一旦不可信，
            // 记它就没有意义。
            sql.append(", cohort_bind_time = ?");
            args.add(Timestamp.valueOf(LocalDateTime.now()));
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
    /**
     * 单个课题的完整上下文。
     *
     * <p><b>这个方法是「联动」的接头</b>：课题存在的意义是「框住一批人」，
     * 而那批人的定义就存在 {@code cohort_filter} 里。此前只有写入、没有读出，
     * 于是出表 / 图表 / 出包三个页面都成了「知道在为哪个课题干活、不知道干哪批人」
     * 的工具：它们的接口全都支持 {@code filter}，可没人给它们。
     *
     * <p><b>{@code cohortFilter} 原样返回字符串，不解析成对象：</b>
     * 它是 {@code /api/cohort} 的 filter_json 同构体，前端要原样回填/转发；
     * 服务端解析成对象再让前端序列化一遍，任何字段顺序或数字格式的差异
     * 都会让「同一个条件」在两次构建里算出不同的哈希，而排查时看不出差别。
     *
     * <p><b>没有快照时返回 {@code null}，不返回 {@code "{}"}：</b>空对象会被下游当成
     * 「一个空的筛选条件」即全库，与「用户还没定义队列」混成一件事。
     */
    public Map<String, Object> get(String code) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        String sql = "SELECT project_code, project_name, owner_name, stage, progress, "
                + "project_status, cohort_filter, cohort_size, snapshot_batch, cohort_bind_time, "
                + "ethic_no, description, create_time, update_time "
                + "FROM " + db + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return fail("课题不存在：" + code);
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("projectCode", rs.getString("project_code"));
                m.put("projectName", rs.getString("project_name"));
                m.put("ownerName", rs.getString("owner_name"));
                m.put("stage", rs.getString("stage"));
                m.put("progress", rs.getInt("progress"));
                m.put("projectStatus", rs.getString("project_status"));
                m.put("cohortFilter", rs.getString("cohort_filter"));
                m.put("cohortSize", rs.getObject("cohort_size"));
                /**
                 * 绑定队列时所用的派生层公共批次。
                 *
                 * <p><b>为什么课题也要记批次：</b>产品定的是「出表/出图用课题快照、
                 * 出包强制数据集」两者并存，而数据集那一侧早就记了
                 * {@code snapshot_batch}（023）。课题这一侧只记条件与人数，
                 * 于是同一个 SOFA≥8 的条件，今天重跑可能多出几个人——
                 * 条件是文字、人数是结果，唯独没记这个结果是在哪一批上数出来的。
                 *
                 * <p>{@code null} 表示<b>当时没有记录</b>，不是「不分批次」。
                 * 下游遇到它仍按当前批次取数，但必须在口径里写「该课题未记录批次」。
                 */
                m.put("snapshotBatch", rs.getString("snapshot_batch"));
                Timestamp bindAt = rs.getTimestamp("cohort_bind_time");
                m.put("cohortBindTime",
                        bindAt == null ? null : bindAt.toLocalDateTime().toString());
                m.put("ethicNo", rs.getString("ethic_no"));
                m.put("description", rs.getString("description"));
                Timestamp t = rs.getTimestamp("create_time");
                m.put("createTime", t == null ? null : t.toLocalDateTime().toString());
                /**
                 * 课题最后一次被修改的时刻。
                 *
                 * <p><b>刻意不叫 {@code cohortUpdatedAt}：</b>表里<b>没有</b>
                 * 「队列条件存档时刻」这一列，只有通用的 {@code update_time}，
                 * 而它在改课题名、改阶段时也会刷新。用一个听起来更准的名字
                 * 包装它，会让页面写出「队列条件存于 11-09」这种没有依据的话——
                 * 那个时间完全可能来自前一天改了标题。
                 *
                 * <p>但这一列仍然值得返回：把它与数据集的 {@code create_time}
                 * 并排看，正好能解释最常见的分叉成因——「课题条件是昨天改的、
                 * 数据集是上月建的」。这是真实可用的时间线索，只是不能
                 * 冒充成「条件的确切存档时刻」。
                 */
                Timestamp ut = rs.getTimestamp("update_time");
                m.put("updateTime", ut == null ? null : ut.toLocalDateTime().toString());
                m.putAll(contextOf(c, code));
                return m;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("degraded", true);
                m.put("note", "课题表尚未创建，请先执行 015_research_project.sql");
                return m;
            }
            log.error("读取课题失败 code={}", code, e);
            return fail("读取课题失败：" + e.getMessage());
        }
    }

    /**
     * 课题的队列快照原文（{@code research_project.cohort_filter}）。
     *
     * <p><b>为什么单独开一个只读这一列的入口：</b>下游（变量覆盖率、图表、Table 1）
     * 只需要这一列就能按课题口径取数，而 {@link #get(String)} 还要多读主题、
     * 步骤、进度。为一个筛选条件付一次「读三张表」的代价没必要，
     * 更重要的是：下游要的是<b>条件本身</b>，不是课题的其他属性——
     * 接口越小，越不容易被顺手改坏。
     *
     * <p>返回 {@code null} 有三种情况，<b>三者对下游都意味着「没有快照」</b>，
     * 因此不区分：课题不存在、课题未绑队列、课题表未建。区分它们只会
     * 让调用方写三套分支然后在第四种情况下漏判。
     *
     * @return 条件 JSON 原文；无快照时 {@code null}（<b>不是</b>{@code "{}"}——
     *         空对象会被下游当成「空条件=全库」，从而把一个未绑定队列的课题
     *         静默地按全库算，而页面上仍写着课题名）
     */
    public String cohortFilterOf(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String sql = "SELECT cohort_filter FROM " + db + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String raw = rs.getString(1);
                return raw == null || raw.isBlank() ? null : raw;
            }
        } catch (SQLException e) {
            log.warn("读取课题队列快照失败 code={}，按无快照处理", code, e);
            return null;
        }
    }

    /**
     * 课题绑定时所用的派生批次（{@code research_project.snapshot_batch}，032）。
     *
     * <p><b>为什么下游只能从这里拿批次、不接受页面手填：</b>批次决定「同一条件筛出谁」，
     * 一个手填的批号可以造出一份查无此据的结果——而它的分母、Table 1、图表全都
     * 自洽，事后没人能发现这个批号是编的。课题行上的批次有登记、有绑定时刻，
     * 才配当复现的依据（同一条理由见 {@code Table1Controller} 对「页面不接受批次参数」的说明）。
     *
     * <p>返回 {@code null} 表示<b>没有记录</b>（032 之前绑的课题、该列不存在、
     * 或四张派生表没有公共批次）。调用方遇到 null 应退回「按当前解析的批次」，
     * 并在界面上写明这一退让——不能把「未记录」当成「不分批次」。
     *
     * <p><b>格式不合法的值一律当「没有记录」返回</b>，不原样交出去。
     * 这一列是可被 {@code PUT /api/projects/{code}} 改写的，历史上可能已经存进了
     * 脏值（写入侧现在会拒，但旧行不会自己变干净）。若原样返回，
     * {@code DerivedSnapshot.filter} 会在拼 SQL 时抛 {@code IllegalArgumentException}，
     * 表现成「点开表 1 报 500」——一个数据问题变成一个页面崩溃，
     * 排查会从完全错误的一端开始。
     */
    public String cohortBatchOf(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String sql = "SELECT snapshot_batch FROM " + db + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String b = rs.getString(1);
                if (b == null || b.isBlank()) {
                    return null;
                }
                if (!DerivedSnapshot.isSafeBatch(b)) {
                    log.warn("课题 {} 记录的派生批次不合法，按「未记录」处理：{}", code, b);
                    return null;
                }
                return b;
            }
        } catch (SQLException e) {
            // 032 未执行时这一列不存在。降级成「不钉批次」而不是让整个页面 500：
            // 表还能出，只是按当前批次——但页面必须收到 null 并据此说明
            log.warn("读取课题派生批次失败 code={}（032 是否已执行？）：{}", code, e.getMessage());
            return null;
        }
    }

    /**
     * 批次写库前的校验：格式 + 这一批是否还在派生层。
     *
     * <p><b>为什么在写入侧校验，而不是让读取侧兜底：</b>批次一旦落库，
     * 出表、出图、建库、出包四处都会照它取数。存一个不存在的批号进去，
     * 这四处会各自得到「指标列整列 NULL」而都不报错——一个坏值在写入时拦下，
     * 代价是一次报错；放过去，代价是四份看起来正常的结果。
     *
     * <p>单独开一次连接是刻意的：绑定队列是用户点一下才发生的事，
     * 多一次连接远好过把建表语句块重新缩进一遍。
     *
     * @return 问题描述；{@code null} 表示可以写
     */
    private String batchProblem(String batch) {
        if (batch == null) {
            return null;
        }
        if (!DerivedSnapshot.isSafeBatch(batch)) {
            return "派生批次格式不合法（只允许字母、数字与 ._-，长度 1–96）：" + batch;
        }
        try (Connection c = registry.getResearch().getConnection()) {
            List<String> missing = DerivedSnapshot.missingFor(c, db, batch);
            if (missing.isEmpty()) {
                return null;
            }
            return "派生批次 " + batch + " 在派生层里不存在（缺少："
                    + String.join("、", missing) + "）。"
                    + "它可能已被清理，或页面是在一次装载之前打开的——请刷新队列页重新绑定。";
        } catch (SQLException e) {
            log.warn("校验派生批次失败 batch={}，拒绝写入", batch, e);
            return "无法确认派生批次 " + batch + " 是否可用（读派生表失败）：" + e.getMessage();
        }
    }


    /**
     * 下游页面直接要用的两样东西：队列快照与所属主题。
     *
     * <p>抽出来是因为 {@link #get} 与 {@link #steps} 都要返回它们。
     * 工作台进页面只调 {@code /steps}，若这里不带上，它就要再发一次
     * {@code /api/projects/{code}}——一个页面两次往返，且两次之间的数据
     * 可能已经变了（有人同时在绑队列），页头与五步会显示两个不同的例数。
     */
    private Map<String, Object> contextOf(Connection c, String code) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stepKeys", List.of());
        m.put("topics", List.of());
        String sql = "SELECT cohort_filter, cohort_size FROM " + db + ".research_project "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    m.put("cohortFilter", rs.getString("cohort_filter"));
                    m.put("cohortSize", rs.getObject("cohort_size"));
                }
            }
        } catch (SQLException e) {
            if (!isMissingTable(e)) {
                log.warn("读取队列快照失败 code={}：{}", code, e.getMessage());
            }
        }
        m.put("stepKeys", stepKeysOf(c, code));
        m.put("topics", topicsOf(c, code));
        return m;
    }

    /** 该课题已确认的步骤键。表没建时返回空表（页面显示 0/5，而不是报错） */
    private List<String> stepKeysOf(Connection c, String code) {
        List<String> keys = new ArrayList<>();
        String sql = "SELECT step_key FROM " + db + ".research_project_step "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    keys.add(rs.getString("step_key"));
                }
            }
        } catch (SQLException e) {
            if (!isMissingTable(e)) {
                log.warn("读取步骤键失败 code={}：{}", code, e.getMessage());
            }
        }
        return keys;
    }

    /**
     * 该课题所属的主题（可多个，一个课题可被两个主题支撑）。
     *
     * <p><b>为什么从课题侧也能看到：</b>主题页可以把课题挂进来，但课题页与工作台
     * 此前一处都不提主题——从课题看不回自己在哪个主题下，等于主题树只能单向浏览。
     * 关联关系存在 {@code research_topic_project}（含 {@code relation_type}：
     * CORE 主课题 / RELATED 相关 / DERIVED 派生），必须一并返回：
     * 同一个课题在两个主题里的角色不同，只给名字会让人以为关系一样。
     */
    private List<Map<String, Object>> topicsOf(Connection c, String code) {
        List<Map<String, Object>> out = new ArrayList<>();
        String sql = "SELECT t.topic_code, t.topic_name, r.relation_type "
                + "FROM " + db + ".research_topic_project r "
                + "INNER JOIN " + db + ".research_topic t ON t.topic_code = r.topic_code "
                + "WHERE r.project_code = ? AND r.del_flag = '0' AND t.del_flag = '0' "
                + "ORDER BY r.relation_type, t.topic_name";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("topicCode", rs.getString("topic_code"));
                    t.put("topicName", rs.getString("topic_name"));
                    t.put("relationType", rs.getString("relation_type"));
                    out.add(t);
                }
            }
        } catch (SQLException e) {
            // 028 未执行时主题功能整体不可用；这里降级成「没有主题」，
            // 不能因此让课题本身读不出来
            if (!isMissingTable(e)) {
                log.warn("读取课题所属主题失败 code={}：{}", code, e.getMessage());
            }
        }
        return out;
    }

    public Map<String, Object> steps(String code) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectCode", code);
        List<Map<String, Object>> rows = new ArrayList<>();
        m.put("rows", rows);

        String sql = "SELECT step_key, evidence_json, note, done_by, done_time, plan_date "
                + "FROM " + db + ".research_project_step "
                + "WHERE project_code = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            // 队列快照与所属主题一并带上：工作台只用这一个接口就能画出页头，
            // 不必再发一次 GET /projects/{code}——两次往返之间若有人绑了队列，
            // 页头的例数与五步的判据会来自两个时刻，看起来像"数据不一致"。
            m.putAll(contextOf(c, code));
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
                    // plan_date 是批次 2 新增列（036 的 ALTER 段）。它可空，
                    // NULL 的含义是「还没排期」而不是「已逾期」——
                    // 里程碑扫描里必须显式排除 NULL（见 MilestoneScanner 类注释）
                    java.sql.Date plan = rs.getDate("plan_date");
                    r.put("planDate", plan == null ? null : plan.toLocalDate().toString());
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
     * 设置某一步的计划完成日期（里程碑的输入）。
     *
     * <p><b>为什么单独一个方法，而不是塞进 {@link #markStep}</b>：那个方法里
     * 有一段很细的逻辑（「内容一字未变且未撤销 → 什么都不做」），
     * 目的是不让 {@code done_time} 跟着每次点击往后走。把「改计划日期」
     * 混进去，就会让「只改日期」也走那条分支 —— 而改日期恰恰是应该写库的。
     * 两件事分开，各自只有一条路径。
     *
     * <p>{@code planDate} 传空串或 null 表示<b>取消排期</b>（置 NULL），
     * 而不是「不改」：否则页面上把日期清空后保存，日期会原地复活。
     *
     * <p>先 UPDATE、0 行才 INSERT（软删可能触发过，且唯一键不含 {@code del_flag}）。
     */
    public Map<String, Object> setStepPlan(String code, String key, String planDate) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        if (key == null || !STEP_KEYS.contains(key)) {
            return fail("步骤键不合法，允许：" + String.join(" / ", STEP_KEYS));
        }
        java.sql.Date target = null;
        String raw = trim(planDate);
        if (raw != null && !raw.isEmpty()) {
            try {
                target = java.sql.Date.valueOf(raw.substring(0, 10));
            } catch (IllegalArgumentException e) {
                return fail("计划日期格式应为 yyyy-MM-dd：" + planDate);
            }
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now().withNano(0));
        String table = db + ".research_project_step";
        try (Connection c = registry.getResearch().getConnection()) {
            int n = 0;
            try (PreparedStatement u = c.prepareStatement(
                    "UPDATE " + table + " SET plan_date = ?, del_flag = '0',"
                            + " update_by = ?, update_time = ?"
                            + " WHERE project_code = ? AND step_key = ?")) {
                u.setDate(1, target);
                u.setString(2, "web");
                u.setTimestamp(3, now);
                u.setString(4, code);
                u.setString(5, key);
                n = u.executeUpdate();
            }
            if (n == 0) {
                // 该步骤还没有任何行：插一行只有计划日期的记录。
                // done_time 保持 NULL —— 排期不等于完成。
                try (PreparedStatement i = c.prepareStatement(
                        "INSERT INTO " + table + " (project_code, step_key, plan_date,"
                                + " del_flag, create_by, create_time) VALUES (?,?,?,'0',?,?)")) {
                    i.setString(1, code);
                    i.setString(2, key);
                    i.setDate(3, target);
                    i.setString(4, "web");
                    i.setTimestamp(5, now);
                    i.executeUpdate();
                }
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("stepKey", key);
            ok.put("planDate", target == null ? null : target.toLocalDate().toString());
            ok.put("planDateCleared", target == null);
            return ok;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("步骤表尚未创建，请先执行 029_project_step.sql");
            }
            // 1054 = Unknown column plan_date：036 的 ALTER 段没执行
            if (e.getErrorCode() == 1054 || String.valueOf(e.getMessage()).toLowerCase()
                    .contains("plan_date")) {
                Map<String, Object> m = fail("步骤表缺少 plan_date 列，请先执行 036_etl_ctrl.sql");
                m.put("degraded", true);
                return m;
            }
            log.error("设置步骤计划日期失败", e);
            return fail("设置计划日期失败：" + e.getMessage());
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
            // 标签绑定必须一起软删：research_tag_bind 的引用计数按
            // obj_type/obj_code 统计，课题删了而绑定还在，标签就永远显示
            // 「正被 N 个对象使用」并拒绝删除 —— 而那 N 个对象已经不存在了。
            // TopicService.delete 对 TOPIC 做同样的处理。
            // 单独 try：035 未执行时这里报 1146（表不存在），不能因此让整次删除失败。
            try (PreparedStatement ps2 = c.prepareStatement(
                    "UPDATE " + db + ".research_tag_bind SET del_flag = '1', del_by = ?, del_time = ?"
                            + " WHERE obj_type = 'PROJECT' AND obj_code = ? AND del_flag = '0'")) {
                ps2.setString(1, "web");
                ps2.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
                ps2.setString(3, code);
                ps2.executeUpdate();
            } catch (SQLException ignore) {
                log.debug("课题标签绑定清理跳过（research_tag_bind 不可用）：{}", ignore.getMessage());
            }
            // 步骤行一起软删（保留行与内容，只置删除标志：它仍是结题证据）。
            // 不清理的后果不只是「孤儿行难看」：MilestoneScanner.scan() 只按
            // del_flag / done_time / plan_date 三列筛选，课题删了它照样按旧
            // 排期发逾期提醒 —— 一条指向不存在课题的催办。扫描器侧另有
            // EXISTS 兜底（防直连改库造成的孤儿），这里负责正常删除路径。
            // 单独 try：029 未执行时这里报 1146，不能因此让整次删除失败。
            try (PreparedStatement ps3 = c.prepareStatement(
                    "UPDATE " + db + ".research_project_step SET del_flag = '1', del_by = ?, del_time = ?"
                            + " WHERE project_code = ? AND del_flag = '0'")) {
                ps3.setString(1, "web");
                ps3.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
                ps3.setString(3, code);
                ps3.executeUpdate();
            } catch (SQLException ignore) {
                log.debug("课题步骤清理跳过（research_project_step 不可用）：{}", ignore.getMessage());
            }
            // 成员行一起软删。**这一条不是清理卫生，是收权**：
            // UserService.datasetAccess 的第 3 条走
            // 「dataset_code → project_code → member_role」，成员行还在，
            // 已删课题的成员就继续拿 PI→EDIT / RA→EXPORT 去读写那份数据集。
            // 课题删了而数据集还在（数据集不随课题删除），授权链就成了
            // 「从一个不存在的课题继承权限」——比步骤孤儿行危险得多：
            // 孤儿行只会多一条催办，孤儿授权能让已经退出课题的人继续导数据。
            // 单独 try：027 未执行时这里报 1146，不能因此让整次删除失败。
            try (PreparedStatement ps4 = c.prepareStatement(
                    "UPDATE " + db + ".research_project_member SET del_flag = '1', del_by = ?, del_time = ?"
                            + " WHERE project_code = ? AND del_flag = '0'")) {
                ps4.setString(1, "web");
                ps4.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
                ps4.setString(3, code);
                ps4.executeUpdate();
            } catch (SQLException ignore) {
                log.debug("课题成员清理跳过（research_project_member 不可用）：{}", ignore.getMessage());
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
     * <p><b>取当天「最大序号 + 1」，不是「当天行数 + 1」</b>：编码的 UNIQUE
     * 约束只建在 {@code project_code} 上（{@code del_flag} 不进唯一键），
     * 所以软删的课题仍然占着它那个号。用 COUNT+1 时，只要当天有过软删或
     * 物理清理，算出来的号就可能指向一个已存在的编码 —— 现场表现是
     * 「新建课题报 Duplicate entry 'PRJ-20261120-016'」，而且因为
     * 每次算出来都是同一个号，<b>再点也没有用</b>（本批实测踩到过）。
     * 空号不复用是可接受的：编码只用于对外引用，不要求连续。
     *
     * <p>仍然不做分布式锁：并发创建时后到的那个会撞唯一键并报错，
     * 单机单用户场景为此加锁不值得。
     */
    private String nextProjectCode() {
        String day = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        String prefix = "PRJ-" + day + "-";
        int n = 1;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT project_code FROM " + db + ".research_project WHERE project_code LIKE ?")) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    n = Math.max(n, seqOf(rs.getString(1), prefix) + 1);
                }
            }
        } catch (SQLException e) {
            // 取不到序号就退回时间戳，宁可编码难看也不要建不了课题
            return "PRJ-" + day + "-" + System.currentTimeMillis() % 10000;
        }
        return String.format("%s%03d", prefix, n);
    }

    /**
     * 从 {@code PRJ-yyyyMMdd-NNN} 里取出 NNN。
     *
     * <p>解析不出来返回 0（当作「这个号没被占用」）：历史数据里若有人手工
     * 改过编码，宁可少算一个号也不要让整个新建流程抛异常。
     */
    private static int seqOf(String code, String prefix) {
        if (code == null || !code.startsWith(prefix)) {
            return 0;
        }
        try {
            return Integer.parseInt(code.substring(prefix.length()).trim());
        } catch (RuntimeException e) {
            return 0;
        }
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
     * 空白字符串转 {@code null}。
     *
     * <p>{@code cohort_batch} 的 NULL 与 {@code ""} 必须同义（都是「没有记录批次」），
     * 但库里的 NULL 与空串是两个不同的值。前端提交一个没填的输入是 {@code ""}，
     * 若原样写进去，下游判 {@code batch != null} 就会拿到一个空批号，
     * 拼出 {@code AND load_batch = ''} —— 一行都筛不出来，而且不报错。
     */
    static String blankToNull(Object v) {        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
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

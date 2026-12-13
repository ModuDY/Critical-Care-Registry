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
import java.util.Collections;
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
     * 研究流程的步骤键（七步）。与 {@code workspace.html} 的 {@code STEPS[].key}
     * 及 {@code app.js} 的 {@code CCR.STEP_ORDER} 字面一致。
     *
     * <p><b>为什么从五步扩到七步：</b>五步（立题/定队列/定变量/出表/出包）是
     * 「数据流水线」，不是「一次研究」。它把看文献、出图两件必做的事挡在流程之外——
     * 用户走完 5/5，手上仍然没有一张能放进论文的图、也说不清自己的问题新在哪。
     * 现在把 {@code literature} 放在最前、{@code fig} 放在出包之前：
     * 前者回答「别人做到哪了」，后者是「这个结论怎么用一张图说清」。
     *
     * <p><b>为什么顺序是 literature 打头：</b>真实的研究动作是先看文献再立题，
     * 而原五步以立题开头——那是把「已经想好了题目」当成默认起点，
     * 恰恰跳过了最该被检查的一步。
     *
     * <p><b>为什么不加「统计分析」和「写作」：</b>这两件事在系统里没有可核的落点
     * （回归/生存分析要导出去 SPSS/R，写作不在平台内）。给一步「做了」却没有
     * 证据可查，就是造一个假进度格。它们在 {@code guide.html} 里明确标为系统外。
     *
     * <p>刻意放在服务端也留一份：前端传来的键必须在这里校验过才能落库，
     * 否则一个拼错的键（{@code var} 少个 s）会安静地存进去，
     * 而页面上那一步永远显示未完成——查起来要翻浏览器存储。
     */
    static final List<String> STEP_KEYS = List.of(
            "literature", "pico", "cohort", "vars", "table", "fig", "pack");

    /**
     * 步骤键 → 在一句话里用的中文名。
     *
     * <p>放在这里而不是让调用方各写一份：工作台、课题列表、降级提示、
     * 里程碑通知四处都要说「第 3 步「定队列」」，各写一份必然有一处写成「建队列」。
     */
    static final Map<String, String> STEP_LABELS = stepLabels();

    private static Map<String, String> stepLabels() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("literature", "看文献");
        m.put("pico", "立题");
        m.put("cohort", "定队列");
        m.put("vars", "定变量");
        m.put("table", "出表");
        m.put("fig", "出图");
        m.put("pack", "出包");
        return Collections.unmodifiableMap(m);
    }

    /** 步骤键的序号（从 1 开始）；未知键返回 0，调用方据此退回「某步」而不是编个号。 */
    static int stepNo(String key) {
        int i = STEP_KEYS.indexOf(key);
        return i < 0 ? 0 : i + 1;
    }

    /** 合法状态。 */
    static final List<String> STATUSES = List.of("active", "paused", "closed");

    /**
     * 伦理状态取值（{@code research_project.ethic_status}）。
     *
     * <p><b>为什么用 List 而不是枚举：</b>本类既有的 {@link #STAGES} /
     * {@link #STATUSES} 都是 List，报错文案也统一走
     * {@code String.join(" / ", …)}。用一个独立的枚举会多出一层转换，
     * 而这里唯一的诉求是「白名单校验 + 报错时列出合法值」。
     *
     * <p><b>为什么列在这里而不是靠 DDL 约束：</b>042 脚本刻意不落 CHECK 约束
     * （见该脚本的列注释）——两院已经装了库，加 CHECK 要重建表；
     * 而 Java 侧校验能给出「允许：not_submitted / …」这样的中文报文，
     * CHECK 只会报一句方言相关的约束冲突。
     */
    static final List<String> ETHIC_STATUSES = List.of(
            "not_submitted", "pre_analysis", "pending", "approved",
            "rejected", "withdrawn", "exempt", "waived");

    /** 知情同意状态取值（{@code research_project.consent_waiver}）。 */
    static final List<String> CONSENT_WAIVERS = List.of(
            "unknown", "required", "waived", "exempt");

    /** 修订类型取值（{@code research_project_ethic_revision.revision_type}）。 */
    static final List<String> REVISION_TYPES = List.of("protocol", "ethic", "both");

    /**
     * 「已批准」这一状态的字面量。
     *
     * <p><b>为什么单独提成常量：</b>它出现在三处判据里（create 校验、
     * update 校验、list 的警示标记），散写成字符串字面量时拼错一处
     * （{@code "Approved"} vs {@code "approved"}）不会报错，只会让
     * 「已批准必须有批件号」这条规则对某些路径失效 —— 而失效的表现是
     * 一个缺批件号的课题被标成已批准并对外发数据。
     */
    private static final String ETHIC_APPROVED = "approved";

    /**
     * 请求体里属于<b>伦理凭据</b>的键。
     *
     * <p><b>为什么必须是一份显式清单：</b>Controller 要判断「这次请求有没有动伦理」
     * 才能决定要不要额外校验 {@code ETHICS_MANAGE}；Service 要判断同一个问题
     * 才能决定要不要走伦理校验与写 {@code ETHICS_UPDATE} 审计。
     * 两处各写一份键名，漏一个键的后果是「某个伦理字段改了，既没有鉴权也没有审计」
     * —— 而那恰好是本轮要防的那件事。故本清单是唯一来源：
     * {@link #touchesEthics(Map)}（鉴权与审计的判据）与
     * {@link #readEthics(Map)}（逐字段解析）都从这里出发，
     * 并由 {@code ProjectEthicsFieldsTest} 钉住两者一致。
     */
    static final List<String> ETHIC_BODY_KEYS = List.of(
            "ethicStatus", "ethicNo", "ethicApproveDate", "ethicExpireDate",
            "consentWaiver", "protocolVersion", "ethicPi", "dataUseScope");

    private final DataSourceRegistry registry;
    private final String db;

    /**
     * 操作审计。
     *
     * <p><b>按字段注入而非进构造器：</b>构造器已有两个位置参数，而
     * {@code AuditService.write} 写失败不抛（审计是旁路证据，见该类注释），
     * 意味着它<b>不可能</b>让业务失败 —— 故注入与否不影响任何既有行为，
     * 单测不注入时为 null，审计调用被跳过，业务路径照常。
     *
     * <p><b>为什么审计必须写在 Service 内而不是 Controller：</b>
     * {@code write} 是独立 INSERT，与课题 UPDATE 不在同一事务；
     * 在 Controller 写则拿不到变更前后的值（审计 detail 需要它们），
     * 而那正是「改了什么」这条证据的全部内容。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ccr.web.auth.AuditService audit;

    public ProjectService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /** 审计写一条；未注入 AuditService（单测）时跳过。写失败由 AuditService 自己吞掉 */
    private void audit(String actor, String action, String code, String detail) {
        if (audit == null) {
            return;
        }
        audit.write(actor, null, action, "PROJECT", code, detail, null,
                com.ccr.web.auth.AuditService.SUCCESS);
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
     * 课题列表，可按里程碑状态与伦理状态筛选。
     *
     * @param due {@code null} 全部；{@code due7} 七天内到期；{@code overdue} 已逾期
     *
     * <p><b>为什么筛选在 Java 做而不是拼 SQL</b>：判据是「该项目<b>最靠前的一个
     * 未完成步骤</b>的计划日期」，需要按 project 分组聚合，再和课题表比对。
     * 写成子查询要 GROUP BY + MIN + 再 JOIN，两端方言的差别（尤其是日期减法的写法）
     * 会把一条本来很清楚的逻辑变成两份脚本。课题总数是两位数，
     * 在内存里筛完全够用。
     *
     * <p><b>但 {@code ethicStatus} 不同，它必须下推到 SQL</b>：它是一列等值筛选，
     * 没有聚合、没有方言差别，042 专门为它建了 {@code idx_research_project_ethic}。
     * 而在内存里筛要先把这批课题全部读出来——本轮之前课题组只有两位数，
     * 这个理由不成立；但按伦理状态盘点是合规场景（「列出所有未提交伦理的课题」），
     * 它的调用方是管理员与伦理办，不是某一个课题的成员，
     * 迟早会碰到「读全表再筛」成为问题的规模。同一件事能便宜做对就不要留到以后。
     */
    public Map<String, Object> list(String due) {
        return list(due, null);
    }

    /**
     * 课题列表（带伦理状态筛选）。
     *
     * @param ethicStatus {@code null} 或空白 = 全部；否则只返回该伦理状态的课题。
     *                    非法取值<b>报错而不是当「全部」处理</b>：静默忽略一个拼错的
     *                    筛选值，会让「筛出未提交的课题」返回全部课题，
     *                    而盘点的人以为「本院没有未提交伦理的课题」——这是最危险的一种错法。
     */
    public Map<String, Object> list(String due, String ethicStatus) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        String eth = blankToNull(ethicStatus);
        if (eth != null && !ETHIC_STATUSES.contains(eth)) {
            m.put("error", "ethicStatus 取值不合法，允许："
                    + String.join(" / ", ETHIC_STATUSES));
            m.put("rows", List.of());
            m.put("total", 0);
            return m;
        }

        List<Map<String, Object>> rows;
        try (Connection c = registry.getResearch().getConnection()) {
            try {
                rows = readProjects(c, eth);
            } catch (SQLException e) {
                // 表不存在（015 未执行）：课题功能整体不可用，给可执行提示
                if (isMissingTable(e)) {
                    m.put("degraded", true);
                    m.put("note", "课题表尚未创建：请执行 sql 目录下的 015_research_project.sql"
                            + "（install.sh 重跑会自动补上）。在此之前课题功能不可用。");
                    m.put("rows", List.of());
                    m.put("total", 0);
                    return m;
                }
                if (!isMissingColumn(e)) {
                    throw e;
                }
                // 042 未执行。列清单里已经写了伦理 7 列，整条 SELECT 会直接失败——
                // 课题列表是最基础的页面，不能因为「伦理功能没装」而整体打不开。
                // 故降级成不含伦理列的旧查询。
                rows = readProjectsWithoutEthics(c);
                m.put("degraded", true);
                m.put("note", "课题表缺少伦理列（042_project_ethics.sql 未执行），"
                        + "列表页暂不显示伦理状态；课题功能其余部分照常可用");
                // 【请求了伦理筛选但该列不存在：必须报错，不能静默返回全部】
                // 静默返回全部 = 盘点的人看到「本院所有课题都在这个状态里」，
                // 而真相是「根本没筛」。这与「筛不出结果」会导致完全相反的行动。
                if (eth != null) {
                    m.put("error", "无法按伦理状态筛选：042_project_ethics.sql 尚未执行");
                    m.put("rows", List.of());
                    m.put("total", 0);
                    return m;
                }
            }
            decorateProjects(c, rows, due, m);
        } catch (SQLException e) {
            log.error("课题列表查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("rows", List.of());
            m.put("total", 0);
            return m;
        }

        m.put("rows", rows);
        m.put("total", rows.size());
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : STATUSES) {
            byStatus.put(s, 0);
        }
        for (Map<String, Object> r : rows) {
            byStatus.merge(String.valueOf(r.get("projectStatus")), 1, Integer::sum);
        }
        m.put("byStatus", byStatus);
        if (eth != null) {
            m.put("ethicStatus", eth);
        }
        return m;
    }

    /** 读课题行（含 042 的伦理 7 列）。042 未执行时整条 SELECT 报缺列，由调用方降级 */
    private List<Map<String, Object>> readProjects(Connection c, String ethicStatus)
            throws SQLException {
        // 列清单与 042 的 ADD COLUMN 逐列对应，少读一列的表现是「列表页那一格永远空白」，
        // 而前端无法区分「没值」与「后端没给」——故逐列写全，不靠 SELECT *。
        String sql = "SELECT project_code, project_name, owner_name, stage, progress, "
                + "project_status, cohort_size, ethic_no, description, create_time, "
                + "ethic_status, ethic_approve_date, ethic_expire_date, consent_waiver, "
                + "protocol_version, ethic_pi, data_use_scope "
                + "FROM " + db + ".research_project WHERE del_flag = '0' "
                + (ethicStatus == null ? "" : "AND ethic_status = ? ")
                + "ORDER BY project_status, create_time DESC";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            if (ethicStatus != null) {
                ps.setString(1, ethicStatus);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(readProjectRow(rs));
                }
            }
        }
        return rows;
    }

    /** 042 未执行时的课题行（不含伦理 7 列）。见 {@link #list} 里降级分支的注释 */
    private List<Map<String, Object>> readProjectsWithoutEthics(Connection c)
            throws SQLException {
        String sql = "SELECT project_code, project_name, owner_name, stage, progress, "
                + "project_status, cohort_size, ethic_no, description, create_time "
                + "FROM " + db + ".research_project WHERE del_flag = '0' "
                + "ORDER BY project_status, create_time DESC";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(readProjectRow(rs));
            }
        }
        return rows;
    }

    /**
     * 给课题行补步骤键与里程碑筛选（正常路径与降级路径共用）。
     *
     * <p><b>为什么必须共用而不是各写一遍：</b>降级路径是「042 没装时」的路径，
     * 它少掉的只有伦理那 7 列。若把 {@code due} 筛选漏在降级路径里，
     * 表现是「没装 042 的站点上，逾期筛选返回全部课题」——
     * 而用户看到的页面与装了 042 的站点一模一样，没有任何提示。
     * 两条路径的唯一差别应该就是那 7 列。
     */
    private void decorateProjects(Connection c, List<Map<String, Object>> rows,
                                  String due, Map<String, Object> out) {
        // 步骤键：列表页要显示「已确认几步」，但它只拿原始信号，数几步由前端算。
        // 若这里直接给一个「已完成 3/5」的字段，判据就会在服务端和前端各有一份：
        // pico 靠三项内容、cohort 靠队列快照，SQL 的 COUNT(*) 数不出来，
        // 两边迟早对不上（列表说 2/5、工作台说 3/5）。
        Map<String, List<String>> stepKeys = loadStepKeys(c);
        for (Map<String, Object> r : rows) {
            if (stepKeys == null) {
                r.put("stepsUnavailable", true);
                r.put("stepKeys", List.of());
            } else {
                r.put("stepKeys", stepKeys.getOrDefault(String.valueOf(r.get("projectCode")), List.of()));
            }
        }

        // ---- 里程碑筛选（批次 2） ----
        // 只看「未完成且已排期」的步骤：plan_date IS NULL 表示还没排期，
        // 不能算成逾期。漏掉这一步，列表筛选会把没排期的课题全塞进「已逾期」。
        if (due == null || due.isBlank()) {
            return;
        }
        String mode = due.trim().toLowerCase(Locale.ROOT);
        if (!"due7".equals(mode) && !"overdue".equals(mode)) {
            out.put("error", "due 只支持 due7 或 overdue，收到：" + due);
            return;
        }
        Map<String, StepPlan> pending = loadPendingPlans(c, out);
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
        rows.clear();
        rows.addAll(filtered);
        out.put("due", mode);
    }

    /**
     * 把一行课题读成响应 Map。
     *
     * <p><b>为什么抽出来：</b>正常路径与降级路径读的是同一批列，
     * 各写一遍必然漂——而漂的表现是「升级 042 前后同一个字段的键名不一样」，
     * 前端取不到值却没有任何报错。
     *
     * <p>伦理 7 列用 {@code rs.getObject} 判存在性：降级路径的 SELECT 里没有这些列，
     * 直接 {@code getString("ethic_status")} 会抛「column not found」。
     * 故先探 {@code metaData} 里有没有这一列，有才读 ——
     * 这样两条路径共用同一段代码，且都不会因缺列而崩。
     */
    private static Map<String, Object> readProjectRow(ResultSet rs) throws SQLException {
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

        java.util.Set<String> cols = columnNames(rs);
        if (cols.contains("ethic_status")) {
            r.put("ethicStatus", rs.getString("ethic_status"));
            r.put("ethicApproveDate", dateStr(rs.getDate("ethic_approve_date")));
            r.put("ethicExpireDate", dateStr(rs.getDate("ethic_expire_date")));
            r.put("consentWaiver", rs.getString("consent_waiver"));
            r.put("protocolVersion", rs.getString("protocol_version"));
            r.put("ethicPi", rs.getString("ethic_pi"));
            r.put("dataUseScope", rs.getString("data_use_scope"));
            // 042 的迁移是「推断」：有批件号就置 approved（见该脚本注释）。
            // 这一行标记让列表页能显示「已批准·缺批件日期」，而不是把一个
            // 未经人工核对的推断当成事实展示出来。
            r.put("ethicApprovedWithoutDate",
                    ETHIC_APPROVED.equals(rs.getString("ethic_status"))
                            && rs.getDate("ethic_approve_date") == null);
        }
        return r;
    }

    /** 当前结果集里实际有哪些列（小写）。用于按需读增量列，避免缺列时抛异常 */
    private static java.util.Set<String> columnNames(ResultSet rs) throws SQLException {
        java.util.Set<String> names = new java.util.HashSet<>();
        int n = rs.getMetaData().getColumnCount();
        for (int i = 1; i <= n; i++) {
            names.add(rs.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT));
        }
        return names;
    }

    private static String dateStr(java.sql.Date d) {
        return d == null ? null : d.toLocalDate().toString();
    }

    /**
     * 全部课题的步骤键，按课题编码分组。
     *
     * 每个课题最多七行。一次读取避免逐课题查询，失败返回 null 以区分尚未完成和无法读取。
     */
    private Map<String, List<String>> loadStepKeys(Connection c) {
        // 仅排期也会插入步骤行，只有确认后才有完成时间。
        String sql = "SELECT project_code, step_key FROM " + db + ".research_project_step "
                + "WHERE del_flag = '0' AND done_time IS NOT NULL";
        List<String[]> pairs = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                pairs.add(new String[]{rs.getString("project_code"), rs.getString("step_key")});
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.debug("步骤证据表尚未创建，列表页暂不显示步骤进度");
            } else {
                log.warn("读取课题步骤键失败，列表页暂不显示步骤进度", e);
            }
            return null;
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
     * 伦理与方案字段的解析结果。
     *
     * <p><b>为什么单独成一个 record 而不是散成 8 个局部变量：</b>
     * create / update / addRevision 三条路径都要解析并校验同一组字段。
     * 各写一遍必然在「哪几个字段算伦理字段」「空串算不算清空」这类细节上分叉，
     * 而分叉的表现是「同一个值在 A 接口被接受、在 B 接口被拒」。
     *
     * @param present 该字段是否在请求里出现。<b>「未出现」与「传了空串」必须分开</b>：
     *                update 的语义是「传什么改什么」，未出现即保持原值；
     *                而批件号填错要能清空，故空串是一条真实的修改意图。
     *                落库时「未出现」用 {@code null} 表示。
     * @param value   生效值。日期已解析成 {@link java.sql.Date}，不再留字符串
     *                ——留字符串就得在每条 INSERT/UPDATE 前再 parse 一次，
     *                而那一次 parse 失败时会写进一个格式错误的值。
     */
    record EthicsFields(
            boolean statusPresent, String status,
            boolean noPresent, String no,
            boolean approveDatePresent, java.sql.Date approveDate,
            boolean expireDatePresent, java.sql.Date expireDate,
            boolean consentPresent, String consent,
            boolean protocolPresent, String protocol,
            boolean piPresent, String pi,
            boolean scopePresent, String scope) {

        /** 是否有任何一个伦理字段出现在请求里（决定要不要走伦理校验与审计） */
        boolean anyPresent() {
            return statusPresent || noPresent || approveDatePresent || expireDatePresent
                    || consentPresent || protocolPresent || piPresent || scopePresent;
        }
    }

    /**
     * 解析结果：要么拿到字段，要么拿到一句给用户看的原因。
     *
     * <p><b>为什么不用「返回 null 表示成功、返回 Map 表示失败」：</b>那样调用方
     * 必须在心里记住「null 是成功」，而这里恰好是反直觉的；
     * 也不必为它造一个异常 —— 伦理字段不合法是<b>用户输入问题</b>（400），
     * 不是程序错误，抛异常会让它混进 500 那条路径。
     *
     * <p>包可见且是 record，是为了让 {@code ProjectEthicsFieldsTest} 能直接断言
     * 「哪些值被拒绝」。这条判据若只能经由连库的入口验证，就等于没人验证它。
     */
    record EthicsRead(EthicsFields fields, String problem) {
    }
    /**
     * 请求体里是否出现了任何一个伦理字段。
     *
     * <p>Controller 用它决定要不要额外校验 {@code ETHICS_MANAGE}，
     * Service 用它决定要不要走伦理校验与写审计。
     * <b>判据只看「键在不在」，不看值</b>：传 {@code ethicStatus=approved} 是改伦理，
     * 传 {@code ethicStatus=}（清空）同样是改伦理，两者都必须被同一套权限管住。
     */
    static boolean touchesEthics(Map<String, String> body) {
        if (body == null) {
            return false;
        }
        for (String k : ETHIC_BODY_KEYS) {
            if (body.containsKey(k)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析伦理字段。<b>逐个字段先做格式校验，全部通过才组装结果</b> ——
     * 故返回的 {@link EthicsFields} 一定是可以直接落库的形态。
     *
     * <p><b>为什么是 {@code static}：</b>它只用到静态常量与静态辅助方法，
     * 不碰连接、不碰任何实例状态。做成 static 让它能被单测直接调用 ——
     * 「哪些值被拒绝」是本轮最要紧的判据，而它若只能通过连库的
     * {@code create}/{@code update} 才走得到，就等于没人能测它。
     */
    static EthicsRead readEthics(Map<String, String> body) {
        Map<String, String> b = body == null ? Map.of() : body;

        // 伦理状态：白名单校验。未知值一律拒绝而不是静默落 not_submitted——
        // 后者会让「我明明选了已批准」与「实际存的是未提交」混为一谈，
        // 而那正是伦理凭据，错了没有任何页面现象能提醒。
        boolean statusPresent = b.containsKey("ethicStatus");
        String status = statusPresent ? blankToNull(b.get("ethicStatus")) : null;
        if (statusPresent && status != null && !ETHIC_STATUSES.contains(status)) {
            return new EthicsRead(null, "伦理状态取值不合法，允许："
                    + String.join(" / ", ETHIC_STATUSES));
        }
        // 状态传空串 = 显式清空，而它有 NOT NULL DEFAULT 'not_submitted'，
        // 故空串落回默认值而不是写 NULL（写 NULL 会让列表页筛不出这一行）。
        if (statusPresent && status == null) {
            status = "not_submitted";
        }

        // 知情同意状态同理：NOT NULL DEFAULT 'unknown'
        boolean consentPresent = b.containsKey("consentWaiver");
        String consent = consentPresent ? blankToNull(b.get("consentWaiver")) : null;
        if (consentPresent && consent != null && !CONSENT_WAIVERS.contains(consent)) {
            return new EthicsRead(null, "知情同意状态取值不合法，允许："
                    + String.join(" / ", CONSENT_WAIVERS));
        }
        if (consentPresent && consent == null) {
            consent = "unknown";
        }

        // 两个日期：格式校验后落库。不做「有效期必须晚于批件日期」的校验 ——
        // 真实项目里「批件日期」与「有效期至」可以是同一天（一年期当天到期），
        // 也可以因延期而填得比原批件日期更晚，横加约束会挡住合法录入。
        String dateProblem = dateProblem(b, "ethicApproveDate");
        if (dateProblem == null) {
            dateProblem = dateProblem(b, "ethicExpireDate");
        }
        if (dateProblem != null) {
            return new EthicsRead(null, dateProblem);
        }

        return new EthicsRead(new EthicsFields(
                statusPresent, status,
                b.containsKey("ethicNo"), blankToNull(b.get("ethicNo")),
                b.containsKey("ethicApproveDate"), dateOf(b, "ethicApproveDate"),
                b.containsKey("ethicExpireDate"), dateOf(b, "ethicExpireDate"),
                consentPresent, consent,
                b.containsKey("protocolVersion"), blankToNull(b.get("protocolVersion")),
                b.containsKey("ethicPi"), blankToNull(b.get("ethicPi")),
                b.containsKey("dataUseScope"), blankToNull(b.get("dataUseScope"))), null);
    }

    /**
     * 一个 {@code yyyy-MM-dd} 日期字段的格式校验。
     *
     * @return 该键不存在、为空串、或格式合法时返回 {@code null}；
     *         格式非法时返回给用户看的原因
     */
    private static String dateProblem(Map<String, String> b, String key) {
        String v = blankToNull(b.get(key));
        if (v == null) {
            return null;
        }
        // 允许带时间部分（前端 date 控件在某些浏览器里会带 T00:00:00）
        try {
            LocalDate.parse(v.length() > 10 ? v.substring(0, 10) : v);
            return null;
        } catch (java.time.format.DateTimeParseException e) {
            return "字段「" + key + "」应为 yyyy-MM-dd 格式，实际「" + v + "」";
        }
    }

    /**
     * 取一个已通过 {@link #dateProblem} 的日期字段。
     *
     * <p><b>必须在 {@code dateProblem} 之后调用：</b>这里不再做格式校验，
     * 因为重复校验会让「校验通过」与「能落库」变成两件事，
     * 而它们必须是同一件事 —— 校验通过却落不进去，就是缺陷 12 那一类
     * 「看起来拦住了其实没拦住」的问题。
     */
    private static java.sql.Date dateOf(Map<String, String> b, String key) {
        String v = blankToNull(b.get(key));
        return v == null ? null : java.sql.Date.valueOf(v.substring(0, 10));
    }

    /**
     * 「已批准必须有批件号」这条规则的校验（§2.3.5 第二层）。
     *
     * <p><b>为什么只拦 approved 这一个状态：</b>「已批准」是一个<b>断言</b>——
     * 「伦理委员会批准了这个课题」，而断言必须带证据，批件号是唯一可核验的证据。
     * 而 {@code exempt} / {@code waived} 不拦：豁免与免知情同意的伦理决定通常
     * 也有文件，但不一定有「批件号」这种形式；要求填一个不存在的编号会逼出假数据
     * （产品裁决 Q6）。
     *
     * <p><b>为什么 approved 必须是 {@code ETHIC_APPROVED} 常量而不是字面量：</b>
     * 拼错一处不会报错，只会让这条规则对某条路径失效，而失效的表现是
     * 一个缺批件号的课题被标成已批准并对外发数据。
     *
     * @param effectiveStatus 本次请求生效后的伦理状态（未传则取库里的旧值）
     * @param effectiveNo     本次请求生效后的批件号（未传则取库里的旧值）
     * @return 违规时的报错 Map；合法返回 {@code null}
     */
    static Map<String, Object> requireEthicNoForApproved(String effectiveStatus,
                                                         String effectiveNo) {
        if (!ETHIC_APPROVED.equals(effectiveStatus)) {
            return null;
        }
        if (effectiveNo != null && !effectiveNo.isBlank()) {
            return null;
        }
        return failOf("伦理状态为「已批准」时必须登记伦理批件号："
                + "「已批准」是一个断言，批件号是它唯一可核验的证据。"
                + "若尚未拿到批件，请把状态改为「待审」；"
                + "若是豁免或免知情同意，请改用对应状态（那两种不要求批件号）");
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
        String desc = trim(body.get("description"));
        String filter = trim(body.get("cohortFilter"));

        // 【伦理字段：新建时一并落库】
        // 建题时不选状态就是 not_submitted —— 那是一个合法的状态
        // （探索性预分析本来就没提交伦理），而不是「逼用户瞎填批件号」。
        EthicsRead read = readEthics(body);
        if (read.problem() != null) {
            return fail(read.problem());
        }
        EthicsFields ef = read.fields();
        String effNo = ef.no();
        // 【为什么「只填了批件号」要推断成 approved】
        // 存量课题就是这么存的（042 的迁移 UPDATE 用的同一条推断）。
        // 若这里不推断，用户只填批件号而不选状态，会得到一个
        // 「有批件号但状态是未提交」的课题 —— 而两者在语义上矛盾，
        // 列表页按「未提交」筛会漏掉它，用户以为筛选坏了。
        // 推断只在「状态未显式给出」时生效；显式给了 not_submitted
        // 又填了批件号，那就尊重用户的显式声明（可能正在改状态）。
        String effStatus = ef.statusPresent() ? ef.status()
                : (effNo != null ? ETHIC_APPROVED : "not_submitted");
        Map<String, Object> noErr = requireEthicNoForApproved(effStatus, effNo);
        if (noErr != null) {
            return noErr;
        }
        String effConsent = ef.consentPresent() ? ef.consent() : "unknown";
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
                     + " cohort_bind_time, del_flag, create_by, create_time,"
                     + " ethic_status, ethic_approve_date, ethic_expire_date, consent_waiver,"
                     + " protocol_version, ethic_pi, data_use_scope) "
                     + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'0',?,?,?,?,?,?,?,?,?)")) {
            LocalDateTime now = LocalDateTime.now();
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, owner);
            ps.setString(4, stage);
            ps.setInt(5, progress);
            ps.setString(6, "active");
            ps.setString(7, effNo);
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
            // 伦理 7 列。两个 NOT NULL 列（ethic_status / consent_waiver）显式给值，
            // 不能靠 DDL 的 DEFAULT：042 是增量脚本，DEFAULT 只对「以后新增的行」生效，
            // 而这里是 INSERT，DEFAULT 会生效 —— 但显式写出来能保证
            // 「Java 认为落了什么」与「库里存了什么」是同一个值。
            ps.setString(15, effStatus);
            ps.setDate(16, ef.approveDate());
            ps.setDate(17, ef.expireDate());
            ps.setString(18, effConsent);
            ps.setString(19, ef.protocol());
            ps.setString(20, ef.pi());
            ps.setString(21, ef.scope());
            // 项目和负责人同事务创建，首位成员不能被后续添加的人取代。
            c.setAutoCommit(false);
            try {
                ps.executeUpdate();
                if (actor != null && !actor.isBlank()) {
                    try (PreparedStatement member = c.prepareStatement("INSERT INTO " + db
                            + ".research_project_member (project_code, username, member_role, del_flag,"
                            + " create_by, create_time) VALUES (?,?,'PI','0',?,?)")) {
                        member.setString(1, code);
                        member.setString(2, actor);
                        member.setString(3, actor);
                        member.setTimestamp(4, Timestamp.valueOf(now));
                        member.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }

            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("projectCode", code);
            ok.put("projectName", name);
            return ok;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("课题表尚未创建，请先执行 015_research_project.sql");
            }
            // 042 未执行时伦理列不存在。报文必须点名 042 ——
            // 只说「新建失败」的话，运维会去查 015，而 015 早就在跑了。
            if (isMissingColumn(e)) {
                return fail("课题表缺少伦理列，请先执行 042_project_ethics.sql");
            }
            log.error("新建课题失败", e);
            return fail("新建失败：" + e.getMessage());
        }
    }

    /**
     * 更新课题。语义是「传什么改什么」：未出现的字段保持原值，不会被清空。
     * <p>这条语义是前端敢只传一个字段的前提——课题工作台保存第 1 步时只传
     * {@code description}，若这里改成「缺省即清空」，用户自评的进度会被顺手抹成 0。
     * <p>允许改：stage / progress / description / cohortFilter+cohortSize / projectStatus，
     * 以及伦理 8 字段（{@link #ETHIC_BODY_KEYS}）。
     * 不允许改：projectCode（主键，改了等于换一个课题）、create_by / create_time。
     *
     * <p><b>伦理字段为什么与日常字段同一条 UPDATE：</b>它们是同一行上的列，
     * 拆成两条 UPDATE 会留下一个中间状态——若第二条失败，课题的伦理状态已经改了
     * 而审计与课题其它字段没改。放在同一条语句里，数据库保证它们要么一起生效要么都不生效。
     */
    public Map<String, Object> update(String code, Map<String, String> body) {
        return update(code, body, "web");
    }

    /**
     * 更新课题（带操作人）。
     *
     * @param actor 会话登录名，写进 {@code update_by} 与审计。<b>不是可选的装饰</b>：
     *              伦理凭据的变更记录如果只写「web」，审计页就回答不了
     *              「谁把课题改成了已批准」，而那正是这份审计存在的唯一理由。
     */
    public Map<String, Object> update(String code, Map<String, String> body, String actor) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        String stage = body.get("stage") == null ? null : normalizeStage(body.get("stage"));
        String status = body.get("projectStatus");
        if (status != null && !STATUSES.contains(status)) {
            return fail("状态取值不合法，允许：" + String.join(" / ", STATUSES));
        }

        // 伦理字段先解析（纯计算，不碰库）：格式错误必须在任何数据库动作之前报出来。
        // 若先开连接再校验，一个格式错误的日期会让本次请求白拿一次连接，
        // 而连接池在院内网络上是紧张资源。
        EthicsRead read = readEthics(body);
        if (read.problem() != null) {
            return fail(read.problem());
        }
        EthicsFields ef = read.fields();

        StringBuilder sql = new StringBuilder("UPDATE " + db + ".research_project SET ");
        List<Object> args = new ArrayList<>();
        // 审计要「旧值→新值」，而旧值只能从库里来。先记下本次要改哪些字段，
        // 读完旧值再逐个比对——只记真正变了的，避免审计页被「stage=draft→draft」淹没。
        List<FieldChange> pending = new ArrayList<>();
        boolean any = false;
        if (stage != null) {
            sql.append("stage = ?");
            args.add(stage);
            pending.add(new FieldChange("stage", stage, false));
            any = true;
        }
        if (body.get("progress") != null) {
            if (any) sql.append(", ");
            sql.append("progress = ?");
            args.add(clampProgress(body.get("progress")));
            pending.add(new FieldChange("progress",
                    String.valueOf(clampProgress(body.get("progress"))), false));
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
            pending.add(new FieldChange("description", trim(body.get("description")), true));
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
            pending.add(new FieldChange("cohort_filter", trim(body.get("cohortFilter")), true));

            sql.append(", cohort_size = ?");
            // 不能用 clampProgress：它把值夹在 0–100（那是进度百分比的定义域），
            // 而队列规模是几千的量级，夹一下会把 1807 悄悄写成 100。
            args.add(size);
            pending.add(new FieldChange("cohort_size", String.valueOf(size), false));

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
            pending.add(new FieldChange("snapshot_batch", batch, false));
            any = true;
        }
        if (status != null) {
            if (any) sql.append(", ");
            sql.append("project_status = ?");
            args.add(status);
            pending.add(new FieldChange("project_status", status, false));
            any = true;
        }

        // 伦理 8 列。`ethicNo` 传空串 → 置 NULL（批件号填错要能改掉），
        // 而 `ethicStatus` / `consentWaiver` 传空串 → 落回各自 NOT NULL 默认值
        // （见 readEthics 的理由）。其余 5 列传空串 → 置 NULL（=「尚未发生」）。
        if (ef.anyPresent()) {
            any = appendEthicColumns(sql, args, pending, ef, any);
        }
        if (!any) {
            return fail("没有可更新的字段（stage / progress / description /"
                    + " cohortFilter+cohortSize / projectStatus / "
                    + String.join(" / ", ETHIC_BODY_KEYS) + "）");
        }

        // 【必须先读旧值：本轮补的最大一处缺口】
        // 读不到旧值有两个后果：① 「已批准必须有批件号」这条规则没法判
        // —— 生效值是「传了就用传的、没传就沿用库里的」，而库里的值只有读才知道；
        // ② 审计 detail 只能写「改成了什么」，写不出「从什么改成什么」，
        // 而后者才是审计要回答的问题（「批件号被清空了」与「批件号被换了一个」，
        // 只看新值完全分不出来）。
        //
        // 只在本次真的动了伦理字段时才读那 7 个新列：042 是增量脚本，
        // 未执行时无条件 SELECT 会让**所有**课题更新（含只改进度）直接报错，
        // 把一个「伦理功能未启用」放大成「课题功能整体不可用」。
        Map<String, String> old;
        try {
            old = loadOld(code, ef.anyPresent());
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return fail("课题表尚未创建，请先执行 015_research_project.sql");
            }
            if (isMissingColumn(e)) {
                return fail("课题表缺少伦理列，请先执行 042_project_ethics.sql");
            }
            log.error("读取课题旧值失败 code={}", code, e);
            return fail("读取课题失败：" + e.getMessage());
        }
        if (old == null) {
            return fail("未找到课题：" + code);
        }

        // 「已批准必须有批件号」按**生效后**的值判：
        // 传了状态就用传的状态 + 传/旧的批件号；没传状态就用旧状态 + 传/旧的批件号。
        // 只看本次传进来的字段会漏掉「把批件号清空、而状态本来就是 approved」
        // 这种最典型的违规——那时状态根本没出现在请求里。
        String effStatus = ef.statusPresent() ? ef.status() : old.get("ethic_status");
        String effNo = ef.noPresent() ? ef.no() : old.get("ethic_no");
        Map<String, Object> noErr = requireEthicNoForApproved(effStatus, effNo);
        if (noErr != null) {
            return noErr;
        }

        String who = actor == null || actor.isBlank() ? "web" : actor;
        sql.append(", update_by = ?, update_time = ? WHERE project_code = ? AND del_flag = '0'");
        args.add(who);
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
            writeUpdateAudit(who, code, old, pending, ef.anyPresent());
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
     * 往 UPDATE 语句里追加伦理 8 列，并登记审计要用的字段。
     *
     * @param any 目前是否已经拼过至少一个 SET 子句（决定要不要补逗号）
     * @return 追加后的 {@code any}（本方法至少追加一列，故恒为 true）
     */
    private boolean appendEthicColumns(StringBuilder sql, List<Object> args,
                                       List<FieldChange> pending, EthicsFields ef,
                                       boolean any) {
        if (ef.statusPresent()) {
            if (any) sql.append(", ");
            sql.append("ethic_status = ?");
            args.add(ef.status());
            pending.add(new FieldChange("ethic_status", ef.status(), false));
            any = true;
        }
        if (ef.noPresent()) {
            if (any) sql.append(", ");
            sql.append("ethic_no = ?");
            args.add(ef.no());
            pending.add(new FieldChange("ethic_no", ef.no(), false));
            any = true;
        }
        if (ef.approveDatePresent()) {
            if (any) sql.append(", ");
            sql.append("ethic_approve_date = ?");
            args.add(ef.approveDate());
            pending.add(new FieldChange("ethic_approve_date",
                    str(ef.approveDate()), false));
            any = true;
        }
        if (ef.expireDatePresent()) {
            if (any) sql.append(", ");
            sql.append("ethic_expire_date = ?");
            args.add(ef.expireDate());
            pending.add(new FieldChange("ethic_expire_date", str(ef.expireDate()), false));
            any = true;
        }
        if (ef.consentPresent()) {
            if (any) sql.append(", ");
            sql.append("consent_waiver = ?");
            args.add(ef.consent());
            pending.add(new FieldChange("consent_waiver", ef.consent(), false));
            any = true;
        }
        if (ef.protocolPresent()) {
            if (any) sql.append(", ");
            sql.append("protocol_version = ?");
            args.add(ef.protocol());
            pending.add(new FieldChange("protocol_version", ef.protocol(), false));
            any = true;
        }
        if (ef.piPresent()) {
            if (any) sql.append(", ");
            sql.append("ethic_pi = ?");
            args.add(ef.pi());
            pending.add(new FieldChange("ethic_pi", ef.pi(), false));
            any = true;
        }
        if (ef.scopePresent()) {
            if (any) sql.append(", ");
            sql.append("data_use_scope = ?");
            args.add(ef.scope());
            // 数据使用范围是长文本（列宽 500），审计只记长度变化——
            // 全文会挤掉 detail 里更关键的批件号与状态（上限 2000，见 AuditService）
            pending.add(new FieldChange("data_use_scope", ef.scope(), true));
            any = true;
        }
        return any;
    }

    /**
     * 本次请求要改的一个字段（审计用）。
     *
     * @param column   库里的列名，同时是 {@code loadOld} 返回表的键
     * @param newValue 新值；{@code null} 表示置 NULL
     * @param longText 是否长文本。长文本的 detail 只记「长度 a→b」，
     *                 不记全文——{@code AuditService.write} 会把 detail 截断到 2000，
     *                 一段 2000 字的课题描述会把批件号与伦理状态挤出这条记录。
     */
    private record FieldChange(String column, String newValue, boolean longText) {
    }

    /**
     * 读课题的旧值。
     *
     * @param withEthics 是否一并读 042 的 7 个伦理列。
     *                   <b>必须按需</b>：042 未执行时无条件读这些列，
     *                   会让「只改进度」这种与伦理无关的更新也直接失败。
     * @return 列名 → 值的字符串形式（NULL 为 {@code null}）；课题不存在时返回 {@code null}
     */
    private Map<String, String> loadOld(String code, boolean withEthics) throws SQLException {
        try (Connection c = registry.getResearch().getConnection()) {
            return loadOld(c, code, withEthics);
        }
    }

    /**
     * 读课题的旧值（复用调用方的连接）。
     *
     * <p><b>为什么要这个重载：</b>{@link #addRevision} 的两件事
     * （INSERT 修订 + UPDATE 课题）必须在<b>同一事务</b>里，
     * 而事务是靠「同一条连接 + 关掉 autoCommit」实现的。
     * 若读旧值另开一条连接，读到的就是事务外的快照 ——
     * 在「读旧值」与「UPDATE」之间若有人提交了修订，
     * 本次审计记的「旧值」就与真正被覆盖的值不是同一个，
     * 而审计 detail 写的正是这对值。
     */
    private Map<String, String> loadOld(Connection c, String code, boolean withEthics)
            throws SQLException {
        String cols = "stage, progress, project_status, description, cohort_filter,"
                + " cohort_size, ethic_no"
                + (withEthics ? ", ethic_status, ethic_approve_date, ethic_expire_date,"
                + " consent_waiver, protocol_version, ethic_pi, data_use_scope" : "");
        try (PreparedStatement ps = c.prepareStatement("SELECT " + cols + " FROM " + db
                + ".research_project WHERE project_code = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, String> m = new LinkedHashMap<>();
                for (String col : cols.split(",")) {
                    m.put(col.trim(), str(rs.getObject(col.trim())));
                }
                return m;
            }
        }
    }

    /** {@code Object} → 字符串；{@code null} 保持 {@code null}（与「置 NULL」同义） */
    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 写更新审计：伦理字段动了写 {@code ETHICS_UPDATE}，日常字段动了写 {@code PROJECT_UPDATE}。
     *
     * <p><b>为什么分成两条而不是合成一条：</b>审计页要能「只看伦理凭据的变更」。
     * 合成一条的话，筛选「批件号改过没有」就得逐条读 detail 文本，
     * 而那正是研究者说的「后续无法审计或筛选」。
     *
     * <p><b>为什么「值没变」也要写：</b>只要请求动了伦理字段就写一条，
     * detail 写明「无实际变更」。不写的话，审计里「这一分钟没人碰过伦理」
     * 与「有人碰过但提交的值与库里一致」长得一样 ——
     * 而后者是「有人在改凭据」的唯一痕迹，恰恰不该被抹掉。
     *
     * <p><b>审计写失败不影响业务成功</b>：{@code AuditService.write} 自己吞异常
     * （见该类注释），这里不再重复兜底。
     */
    private void writeUpdateAudit(String actor, String code, Map<String, String> old,
                                  List<FieldChange> pending, boolean touchedEthics) {
        List<String> ethicChanges = new ArrayList<>();
        List<String> plainChanges = new ArrayList<>();
        for (FieldChange fc : pending) {
            String before = old.get(fc.column());
            if (eqNullSafe(before, fc.newValue())) {
                continue;
            }
            String line = fc.longText()
                    ? fc.column() + "=长度" + len(before) + "→" + len(fc.newValue())
                    : fc.column() + "=" + show(before) + "→" + show(fc.newValue());
            (isEthicColumn(fc.column()) ? ethicChanges : plainChanges).add(line);
        }
        if (touchedEthics) {
            audit(actor, "ETHICS_UPDATE", code, ethicChanges.isEmpty()
                    ? "无实际变更（提交值与库内一致）"
                    : String.join("；", ethicChanges));
        }
        if (!plainChanges.isEmpty()) {
            audit(actor, "PROJECT_UPDATE", code, String.join("；", plainChanges));
        }
    }

    /** 列名是否属于伦理凭据（审计分流用） */
    static boolean isEthicColumn(String column) {
        return column.startsWith("ethic_") || "consent_waiver".equals(column)
                || "protocol_version".equals(column) || "data_use_scope".equals(column);
    }

    /** 审计 detail 里的单个值：空写「（空）」，过长截断并标出原长 */
    private static String show(String v) {
        if (v == null) {
            return "（空）";
        }
        return v.length() <= 60 ? v : v.substring(0, 60) + "…(" + v.length() + "字)";
    }

    private static int len(String v) {
        return v == null ? 0 : v.length();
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
                + "ethic_no, description, create_time, update_time, "
                + "ethic_status, ethic_approve_date, ethic_expire_date, consent_waiver, "
                + "protocol_version, ethic_pi, data_use_scope "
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
                // 伦理 7 列。课题详情是伦理信息的主展示位（列表页只有一行摘要），
                // 缺一列的表现是「详情页那个格子永远空白」，与「确实没填」无法区分。
                m.put("ethicStatus", rs.getString("ethic_status"));
                m.put("ethicApproveDate", dateStr(rs.getDate("ethic_approve_date")));
                m.put("ethicExpireDate", dateStr(rs.getDate("ethic_expire_date")));
                m.put("consentWaiver", rs.getString("consent_waiver"));
                m.put("protocolVersion", rs.getString("protocol_version"));
                m.put("ethicPi", rs.getString("ethic_pi"));
                m.put("dataUseScope", rs.getString("data_use_scope"));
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
            if (isMissingColumn(e)) {
                // 042 未执行：课题详情同样是最基础的页面，降级成不含伦理列的读取，
                // 而不是整页报错。理由与 list 完全一致。
                return getWithoutEthics(code);
            }
            log.error("读取课题失败 code={}", code, e);
            return fail("读取课题失败：" + e.getMessage());
        }
    }

    /**
     * 042 未执行时的课题详情（不含伦理 7 列）。
     *
     * <p>与 {@link #readProjectsWithoutEthics} 同一族降级：详情页是课题工作台的入口，
     * 它打不开等于课题功能整体不可用，而「042 没装」不该有这个后果。
     */
    private Map<String, Object> getWithoutEthics(String code) {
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
                m.put("snapshotBatch", rs.getString("snapshot_batch"));
                Timestamp bindAt = rs.getTimestamp("cohort_bind_time");
                m.put("cohortBindTime",
                        bindAt == null ? null : bindAt.toLocalDateTime().toString());
                m.put("ethicNo", rs.getString("ethic_no"));
                m.put("description", rs.getString("description"));
                Timestamp t = rs.getTimestamp("create_time");
                m.put("createTime", t == null ? null : t.toLocalDateTime().toString());
                Timestamp ut = rs.getTimestamp("update_time");
                m.put("updateTime", ut == null ? null : ut.toLocalDateTime().toString());
                m.put("degraded", true);
                m.put("note", "课题表缺少伦理列（042_project_ethics.sql 未执行），"
                        + "伦理状态与修订记录暂不可用");
                m.putAll(contextOf(c, code));
                return m;
            }
        } catch (SQLException e) {
            log.error("读取课题（降级）失败 code={}", code, e);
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
                + "WHERE project_code = ? AND del_flag = '0' AND done_time IS NOT NULL";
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
            if ("vars".equals(key)) {
                try {
                    com.ccr.web.stats.ProjectVariables.validate(c, db, evidence);
                } catch (IllegalArgumentException e) {
                    return fail(e.getMessage());
                } catch (SQLException e) {
                    log.warn("核对课题变量字典失败", e);
                    return fail("无法核对变量定义，请检查字典表与变量配置");
                }
            }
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
                        same = eqNullSafe(evidence, rs.getString(2)) && eqNullSafe(note, rs.getString(3));
                        Timestamp stored = rs.getTimestamp(4);
                        // 只排期的行也处于启用状态，首次确认仍需写入完成时间。
                        active = stored != null && !"1".equals(rs.getString(1));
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
                    // 撤销后重新排期时，旧的确认时间不能随记录一起恢复。
                    "UPDATE " + table + " SET plan_date = ?,"
                            + " done_time = CASE WHEN del_flag = '1' THEN NULL ELSE done_time END, del_flag = '0',"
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
        return delete(code, "web");
    }

    /**
     * 软删课题（带操作人）。
     *
     * @param actor 会话登录名，写进 {@code del_by} 与审计
     */
    public Map<String, Object> delete(String code, String actor) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        String who = actor == null || actor.isBlank() ? "web" : actor;
        // 课题名进审计 detail：三个月后只看审计页时，「删了哪个课题」只靠编码
        // 是读不出来的（编码是 PRJ-20261104-001 这种序号），而删除动作是
        // 少数「事后无法从业务数据反推」的动作之一 —— 行还在，但页面上已不显示。
        String name = null;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT project_name FROM " + db + ".research_project "
                             + "WHERE project_code = ? AND del_flag = '0'")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    name = rs.getString(1);
                }
            }
        } catch (SQLException e) {
            // 读不到课题名不影响删除本身：审计 detail 少一个字段，
            // 而因为读名失败就拒绝删除，会让「课题表结构异常」变成「删不掉课题」
            log.debug("读取待删课题名称失败 code={}：{}", code, e.getMessage());
        }
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE " + db + ".research_project SET del_flag = '1', "
                     + "del_by = ?, del_time = ? WHERE project_code = ? AND del_flag = '0'")) {
            ps.setString(1, who);
            ps.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
            ps.setString(3, code);
            int n = ps.executeUpdate();
            if (n == 0) {
                return fail("未找到课题：" + code);
            }
            // 【PROJECT_DELETE 此前在白名单里却零调用点】
            // 只加伦理动作码而不补这条，会让「改伦理状态」有记录而「删课题」没有，
            // 整体审计链仍然是断的 —— 而删除恰恰是最需要留痕的动作。
            audit(who, "PROJECT_DELETE", code,
                    "课题名称=" + (name == null ? "（未读到）" : name));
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

    // ---------- 伦理修订记录（043） ----------

    /**
     * 一个课题的伦理与方案修订记录，按 {@code revision_no} 倒序。
     *
     * <p><b>为什么按 {@code revision_no} 倒序而不是按 {@code create_time}：</b>
     * 修订序号是「第几版」，它才是业务上的先后；录入时刻可能因为补录而乱序
     * （三个月后补记一条 v1.2 的修订，create_time 就在 v3 之后）。
     * 按时间排会让「方案版本时间线」看起来是乱的，而它正是伦理申报要提交的东西。
     *
     * <p>已撤销（{@code del_flag='1'}）的记录<b>照样返回</b>并带 {@code revoked=true}：
     * 撤销不是删除，「这条修订曾经存在、后来被撤销」本身就是要审计的事实。
     * 过滤掉它就等于把撤销这件事也抹掉了。
     */
    public Map<String, Object> revisions(String code) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        String sql = "SELECT revision_no, revision_type, protocol_version, ethic_status,"
                + " ethic_no, change_note, effective_date, del_flag, del_by, del_time,"
                + " create_by, create_time FROM " + db + ".research_project_ethic_revision"
                + " WHERE project_code = ? ORDER BY revision_no DESC";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("revisionNo", rs.getInt("revision_no"));
                    r.put("revisionType", rs.getString("revision_type"));
                    r.put("protocolVersion", rs.getString("protocol_version"));
                    r.put("ethicStatus", rs.getString("ethic_status"));
                    r.put("ethicNo", rs.getString("ethic_no"));
                    r.put("changeNote", rs.getString("change_note"));
                    r.put("effectiveDate", dateStr(rs.getDate("effective_date")));
                    boolean revoked = "1".equals(rs.getString("del_flag"));
                    r.put("revoked", revoked);
                    r.put("revokedBy", rs.getString("del_by"));
                    Timestamp dt = rs.getTimestamp("del_time");
                    r.put("revokedAt", dt == null ? null : dt.toLocalDateTime().toString());
                    r.put("createBy", rs.getString("create_by"));
                    Timestamp t = rs.getTimestamp("create_time");
                    r.put("createTime", t == null ? null : t.toLocalDateTime().toString());
                    rows.add(r);
                }
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("degraded", true);
                m.put("note", "修订记录表尚未创建，请先执行 043_ethic_revision.sql");
                m.put("projectCode", code);
                m.put("rows", List.of());
                m.put("total", 0);
                return m;
            }
            log.error("读取伦理修订记录失败 code={}", code, e);
            return fail("读取修订记录失败：" + e.getMessage());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectCode", code);
        m.put("rows", rows);
        m.put("total", rows.size());
        return m;
    }

    /**
     * 新增一条伦理/方案修订，并<b>同事务</b>更新课题当前值。
     *
     * <p><b>为什么必须同事务：</b>「只记修订不更新当前值」会让列表页显示过期状态；
     * 「只更新当前值不记修订」会得到一个无法解释的版本号（§2.3.6）。
     * 两者都不完整，而分开成两次写就会留下「修订记了但当前值没改」这种中间状态
     * —— 它在页面上表现为「方案版本是 v2.0，修订记录里也有 v2.0，但课题详情
     * 还写着 v1.0」，而两个数字各自都「有据可查」，只有并排比对才发现矛盾。
     *
     * <p><b>revision_no 的取法与并发兜底：</b>应用层取 {@code MAX(revision_no)+1}，
     * 靠唯一键 {@code uq_research_project_ethic_rev (project_code, revision_no)} 兜住并发
     * （043 的注释写明了这个设计）。撞键时<b>重试</b>而不是报错：
     * 两个 PI 同时提交修订是真实场景，报错等于让其中一个人白填一遍表单。
     * 重试次数有上限，超出后给明确报错而不是死循环。
     *
     * @param actor 会话登录名，写进 {@code create_by} 与审计
     */
    public Map<String, Object> addRevision(String code, Map<String, String> body, String actor) {
        if (code == null || code.isBlank()) {
            return fail("缺少课题编码");
        }
        Map<String, String> b = body == null ? Map.of() : body;
        String type = blankToNull(b.get("revisionType"));
        if (type == null || !REVISION_TYPES.contains(type)) {
            return fail("修订类型不合法，允许：" + String.join(" / ", REVISION_TYPES));
        }
        // change_note 必填：空白的修订记录等于没有记录，三个月后无人能解释这次改动。
        // 这是 043 把该列设成 NOT NULL 的理由，这里是它在应用层的对应物
        // —— 靠数据库报错的话，用户看到的是一句方言相关的约束冲突。
        String note = blankToNull(b.get("changeNote"));
        if (note == null) {
            return fail("变更说明不能为空：修订记录的意义就在于三个月后还能解释这次改动");
        }
        if (note.length() > 1000) {
            return fail("变更说明过长（上限 1000 字），当前 " + note.length() + " 字");
        }

        // 修订带来的课题当前值变化。语义与 update 一致：出现即改、未出现即保持。
        // 这里是「修订记录里存快照 + 课题当前值同步更新」两件事，
        // 快照列可空表示「本次修订未涉及这一项」（043 的列注释）。
        EthicsRead read = readEthics(b);
        if (read.problem() != null) {
            return fail(read.problem());
        }
        EthicsFields ef = read.fields();
        String effDateProblem = dateProblem(b, "effectiveDate");
        if (effDateProblem != null) {
            return fail(effDateProblem);
        }
        java.sql.Date effectiveDate = dateOf(b, "effectiveDate");

        String who = actor == null || actor.isBlank() ? "web" : actor;
        String table = db + ".research_project_ethic_revision";

        for (int attempt = 1; attempt <= MAX_REVISION_RETRY; attempt++) {
            try (Connection c = registry.getResearch().getConnection()) {
                boolean auto = c.getAutoCommit();
                c.setAutoCommit(false);
                try {
                    // 先确认课题存在且未删。不确认的话，下面会往一个不存在的课题
                    // 名下写修订记录 —— 而它没有任何页面会显示，成了静默的孤儿行。
                    Map<String, String> old = loadOld(c, code, true);
                    if (old == null) {
                        c.rollback();
                        return fail("未找到课题：" + code);
                    }
                    int nextNo = nextRevisionNo(c, code);

                    try (PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO " + table
                                    + " (project_code, revision_no, revision_type,"
                                    + " protocol_version, ethic_status, ethic_no, change_note,"
                                    + " effective_date, del_flag, create_by, create_time)"
                                    + " VALUES (?,?,?,?,?,?,?,?,'0',?,?)")) {
                        // 快照列取「生效后」的值：传了就用传的，没传就沿用课题当前值。
                        // 存 NULL 表示「本次未涉及」—— 若课题当前值本来就有，
                        // 而本次修订没提它，那它就不该出现在这一版里：
                        // 否则「v1.1 只改了伦理状态」会看起来像「v1.1 也重新确认了批件号」。
                        ps.setString(1, code);
                        ps.setInt(2, nextNo);
                        ps.setString(3, type);
                        ps.setString(4, ef.protocolPresent() ? ef.protocol() : null);
                        ps.setString(5, ef.statusPresent() ? ef.status() : null);
                        ps.setString(6, ef.noPresent() ? ef.no() : null);
                        ps.setString(7, note);
                        ps.setDate(8, effectiveDate);
                        ps.setString(9, who);
                        ps.setTimestamp(10, Timestamp.valueOf(LocalDateTime.now()));
                        ps.executeUpdate();
                    }

                    // 同事务更新课题当前值。只有真的传了伦理字段才发 UPDATE：
                    // 「只记修订、不改当前值」是合法的（方案改了但版本号沿用），
                    // 发一条空 SET 的 UPDATE 反而会撞「没有可更新的字段」。
                    if (ef.anyPresent()) {
                        String effStatus = ef.statusPresent() ? ef.status() : old.get("ethic_status");
                        String effNo = ef.noPresent() ? ef.no() : old.get("ethic_no");
                        Map<String, Object> noErr = requireEthicNoForApproved(effStatus, effNo);
                        if (noErr != null) {
                            c.rollback();
                            return noErr;
                        }
                        StringBuilder sql =
                                new StringBuilder("UPDATE " + db + ".research_project SET ");
                        List<Object> args = new ArrayList<>();
                        List<FieldChange> pending = new ArrayList<>();
                        appendEthicColumns(sql, args, pending, ef, false);
                        sql.append(", update_by = ?, update_time = ?"
                                + " WHERE project_code = ? AND del_flag = '0'");
                        args.add(who);
                        args.add(Timestamp.valueOf(LocalDateTime.now()));
                        args.add(code);
                        try (PreparedStatement u = c.prepareStatement(sql.toString())) {
                            for (int i = 0; i < args.size(); i++) {
                                u.setObject(i + 1, args.get(i));
                            }
                            u.executeUpdate();
                        }
                    }
                    c.commit();

                    // 审计在事务之外：AuditService 自己开连接，写失败不抛（见其类注释）。
                    // 放在 commit 之后才不会让「审计写失败」把已经成功的修订回滚掉。
                    audit(who, "ETHICS_REVISION_ADD", code,
                            "revision_no=" + nextNo + "；revision_type=" + type
                                    + "；protocol_version=" + show(ef.protocol())
                                    + "；ethic_status=" + show(ef.status())
                                    + "；ethic_no=" + show(ef.no())
                                    + "；effective_date=" + str(effectiveDate));
                    if (ef.anyPresent()) {
                        writeUpdateAudit(who, code, old, ethicChangesOf(ef), true);
                    }

                    Map<String, Object> ok = new LinkedHashMap<>();
                    ok.put("projectCode", code);
                    ok.put("revisionNo", nextNo);
                    ok.put("revisionType", type);
                    return ok;
                } catch (SQLException e) {
                    c.rollback();
                    if (isDuplicateKey(e) && attempt < MAX_REVISION_RETRY) {
                        // 并发撞号：另一个请求刚占用了这个 revision_no。重试取新号。
                        // 不回滚到方法外重开连接，是为了不把已经拿到的连接白扔一次。
                        log.debug("修订序号冲突 code={} attempt={}，重试", code, attempt);
                        continue;
                    }
                    if (isMissingTable(e)) {
                        return fail("修订记录表尚未创建，请先执行 043_ethic_revision.sql");
                    }
                    if (isMissingColumn(e)) {
                        return fail("课题表缺少伦理列，请先执行 042_project_ethics.sql");
                    }
                    log.error("新增伦理修订失败 code={}", code, e);
                    return fail("新增修订失败：" + e.getMessage());
                } finally {
                    c.setAutoCommit(auto);
                }
            } catch (SQLException e) {
                log.error("新增伦理修订失败 code={}", code, e);
                return fail("新增修订失败：" + e.getMessage());
            }
        }
        return fail("修订序号连续冲突（已重试 " + MAX_REVISION_RETRY + " 次），"
                + "请稍后重试：可能有多个用户同时在提交修订");
    }

    /** 修订序号撞键的重试上限。超出说明不是偶发并发，而是有人在批量灌数据 */
    private static final int MAX_REVISION_RETRY = 3;

    /**
     * 下一个修订序号：该课题 {@code MAX(revision_no) + 1}。
     *
     * <p><b>为什么不用自增 id：</b>自增是全表序号，表达不了「这是该课题的第几次修订」，
     * 而 STROBE 流程图与伦理申报表要写的是「第 2 版方案」这种课题内的相对序号
     * （043 的注释）。<b>为什么不查 COUNT(*)：</b>撤销的记录（{@code del_flag='1'}）
     * 仍占着序号，用 COUNT 会在撤销后重算出已占用的号并直接撞唯一键
     * —— 与 {@link #nextProjectCode} 踩到的是同一个坑。
     */
    private int nextRevisionNo(Connection c, String code) throws SQLException {
        String sql = "SELECT MAX(revision_no) FROM " + db + ".research_project_ethic_revision"
                + " WHERE project_code = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                int max = rs.next() ? rs.getInt(1) : 0;
                return max + 1;
            }
        }
    }

    /**
     * 唯一键冲突判定（MySQL 1062 / DM8 -6602）。
     *
     * <p>与 {@code UserService.isDuplicate} 同一套判据：按 SQLState 判最稳，
     * 但两库的 state 不一致，故退到「消息里含 duplicate/unique」。
     * 判错的后果是少重试一次并落到通用错误分支，<b>不会误报成功</b>。
     */
    private static boolean isDuplicateKey(SQLException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return e.getErrorCode() == 1062 || e.getErrorCode() == -6602
                || msg.contains("duplicate") || msg.contains("unique");
    }

    /** 由 EthicsFields 生成审计用的变更清单（addRevision 走这条，不经过 update 的 SQL 拼接） */
    private static List<FieldChange> ethicChangesOf(EthicsFields ef) {
        List<FieldChange> out = new ArrayList<>();
        if (ef.statusPresent()) {
            out.add(new FieldChange("ethic_status", ef.status(), false));
        }
        if (ef.noPresent()) {
            out.add(new FieldChange("ethic_no", ef.no(), false));
        }
        if (ef.approveDatePresent()) {
            out.add(new FieldChange("ethic_approve_date", str(ef.approveDate()), false));
        }
        if (ef.expireDatePresent()) {
            out.add(new FieldChange("ethic_expire_date", str(ef.expireDate()), false));
        }
        if (ef.consentPresent()) {
            out.add(new FieldChange("consent_waiver", ef.consent(), false));
        }
        if (ef.protocolPresent()) {
            out.add(new FieldChange("protocol_version", ef.protocol(), false));
        }
        if (ef.piPresent()) {
            out.add(new FieldChange("ethic_pi", ef.pi(), false));
        }
        if (ef.scopePresent()) {
            out.add(new FieldChange("data_use_scope", ef.scope(), true));
        }
        return out;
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

    /**
     * 只装一个 {@code error} 的响应体。
     *
     * <p>与实例方法 {@link #fail(String)} 同形，但 static ——
     * 供不依赖实例状态的判据（如 {@link #requireEthicNoForApproved}）使用，
     * 使它们能被单测直接调用而无需构造服务。
     */
    private static Map<String, Object> failOf(String msg) {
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

    /**
     * 列不存在（MySQL 1054 / DM8 -2110）判定。
     *
     * <p><b>为什么必须与 {@link #isMissingTable} 分开：</b>两者的可执行提示完全不同
     * ——表不存在要跑 015，列不存在要跑 042。合并判据会让运维去跑一个
     * 早就在跑的脚本，而真正的缺失被那句「请执行 015」盖住。
     *
     * <p>调用方只在<b>已经能确认表存在</b>的路径上用它（读路径会先探表），
     * 故这里不需要重复判「表是不是也不存在」。
     */
    static boolean isMissingColumn(SQLException e) {
        int code = e.getErrorCode();
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return code == 1054 || code == -2110
                || msg.contains("unknown column") || msg.contains("invalid column");
    }
}

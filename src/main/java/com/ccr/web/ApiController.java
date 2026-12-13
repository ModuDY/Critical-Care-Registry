package com.ccr.web;

import com.ccr.config.DeploymentProperties;
import com.ccr.web.auth.RolePolicy;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 页面数据接口。
 *
 * <p><b>本类现已全部改为真实数据源。</b>原注释写的「除 settings/runtime 外
 * 全部返回占位数据」，那在 2026-11 之前是事实：{@code /api/projects}
 * 返回 4 条写死的课题、{@code dashboard} 的 KPI 是从 {@code PlaceholderData} 取的。
 * 现在各接口分别落 {@link ResearchQueryService}（概览/队列/质量/变量）、
 * {@link ProjectService}（课题）、{@link DatasetService}（数据集）、
 * {@link EtlService}（ETL 队列）。
 *
 * <p>仍保留 {@code placeholder} 字段，值一律为 {@code false}：前端按该字段
 * 决定是否显示「演示数据」黄条，删掉字段会让前端无从判断。
 * 真正的降级情形走 {@code degraded + note}，与占位是两件事 ——
 * 前者是「真数据但不全」，后者是「根本不是数据」。
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private final AuthService auth;
    private final DeploymentProperties deploy;
    private final ResearchQueryService query;
    private final ProjectService projects;
    private final DatasetService datasets;
    private final DatasetBuilderService builder;
    private final ExportService exporter;
    private final VariableService variables;
    private final EtlService etl;

    /**
     * 数据集访问判定。
     *
     * <p>按字段注入而不是加进构造器：构造器已 9 个位置参数，加第 10 个
     * 要改三处测试的 {@code new ApiController(...)}，且位置错位不会报错
     * （多个服务返回类型相同）。这里正是那段注释所说的「按需注入」路径。
     * 单测不注入该字段时为 null，{@link #filterVisibleDatasets} 会跳过过滤，
     * 不影响既有的接口测试。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ccr.web.auth.UserService access;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ccr.web.topic.TagBindService tagBindings;

    /**
     * <p><b>参数已到 9 个，这里记录一次取舍。</b>继续往构造器里加服务，
     * 每加一个都要改所有测试的 {@code new ApiController(...)} 调用点
     * （目前 3 处），且位置参数一旦错位就会「静默用错服务」——
     * 两个同为 {@code Map} 返回值的方法不会类型报错。
     *
     * <p>下一轮若还要加，应改为按需注入（{@code @Autowired} 字段注入
     * 或引入一个持有多个查询服务的门面类），而不是继续堆位置参数。
     * 本轮保持构造器注入不变，是因为一致性比「少改 3 处测试」更重要。
     */
    public ApiController(AuthService auth, DeploymentProperties deploy,
                         ResearchQueryService query,
                         ProjectService projects, DatasetService datasets,
                         DatasetBuilderService builder, ExportService exporter,
                         VariableService variables, EtlService etl) {
        this.auth = auth;
        this.deploy = deploy;
        this.query = query;
        this.projects = projects;
        this.datasets = datasets;
        this.builder = builder;
        this.exporter = exporter;
        this.variables = variables;
        this.etl = etl;
    }

    /**
     * 里程碑扫描器（批次 2）。
     *
     * <p><b>按字段注入，不进军构造器</b>：上面的类注释已写明「参数已到 9 个，
     * 下一轮应改为按需注入」。本轮正好是那一轮 —— 而
     * {@code CohortApiTest} 里有一处 {@code new ApiController(auth, deploy, query,
     * null, null, null, null, null, null)}，加第 10 个位置参数会让它编译失败，
     * 且位置错位不会报类型错（多个服务返回 {@code Map}）。
     *
     * <p>单测不注入时为 null，{@link #milestoneScan} 返回降级响应而不是 NPE。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ccr.schedule.MilestoneScanner milestones;

    @GetMapping("/dashboard/kpis")
    public Map<String, Object> kpis() {
        return query.kpis();
    }

    /** 首页趋势图：按月聚合真实入科数（原先硬编码 7 个点） */
    @GetMapping("/dashboard/trend")
    public Map<String, Object> trend() {
        return query.trend();
    }

    @GetMapping("/cohort/diagnoses")
    public Map<String, Object> diagnosisOptions(@RequestParam String q) {
        return Map.of("items", query.diagnosisOptions(q));
    }

    @GetMapping("/cohort/source-coverage")
    public Map<String, Object> sourceCoverage() {
        return query.sourceCoverage();
    }

    /**
     * 队列检索（T5.2）。
     *
     * <p><b>两种入参都支持：</b>
     * <ul>
     *   <li>{@code q} —— 单关键词，兼容旧页面与既有 E2E 用例；</li>
     *   <li>{@code filter} —— 结构化 {@code filter_json}，编译成参数化 SQL。</li>
     * </ul>
     * 两者同时给出时合并：关键词作为条件之一。不设「二选一」，
     * 因为「搜患者号 + 加年龄条件」是最常见的组合。
     *
     * <p><b>条件非法时返回 400 而不是忽略。</b>忽略会让用户看到
     * 「筛选了却好像没生效」的结果，而这类问题在结果页上完全看不出来。
     */
    @GetMapping("/cohort")
    public Map<String, Object> cohort(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "") String filter,
                                      @RequestParam(defaultValue = "100") int limit) {
        try {
            com.ccr.web.cohort.CohortFilter parsed =
                    com.ccr.web.cohort.CohortFilterParser.parse(filter);
            return query.cohort(parsed.withKeyword(q), limit, null);
        } catch (com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
    }

    /**
     * 纳排漏斗：每一步排除多少人。
     *
     * <p>与 {@code /cohort} 共用同一份条件解析与条件定义（{@code CohortFilterSql.compileSteps}），
     * 因此漏斗末步的剩余人数必然等于队列接口的 {@code total}。
     * 若两处各写一遍条件，这个等式会在某个条件上悄悄失效，
     * 而两个接口单独看都正常——那是最难查的一类错误。
     *
     * <p>不接收 {@code limit}：漏斗只关心人数，不返回患者明细。
     */
    @GetMapping("/cohort/funnel")
    public Map<String, Object> cohortFunnel(@RequestParam(defaultValue = "") String q,
                                            @RequestParam(defaultValue = "") String filter) {
        try {
            com.ccr.web.cohort.CohortFilter parsed =
                    com.ccr.web.cohort.CohortFilterParser.parse(filter);
            // 批次传 null = 由服务自己按当前派生层解析「最新的公共批次」。
            // 页面不暴露 batch 参数：「复现某一批」是数据集/出包的职责，
            // 让页面也能指定批次，等于允许用户手动拼出一份没有登记记录的"快照"。
            return query.funnel(parsed.withKeyword(q), null);
        } catch (com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
    }

    /**
     * 变量字典：分组 + 每个变量的类型/单位/参考区间。
     *
     * <p><b>原先只返回「模块 + 前 30 个变量名」</b>，页面上就是一串标签。
     * 研究者拿到变量名之后仍不知道这个变量是什么单位、正常范围多少、
     * 是数值还是文本 —— 这些都得回源系统查，等于字典没做完。
     * 现在改为读 {@code dim_item} 的全部元数据列。
     *
     * <p><b>不含覆盖率统计</b>：那要扫千万行事实表，见
     * {@code /variables/{module}/stats} 单独接口。
     */
    @GetMapping("/variables")
    public Map<String, Object> variables(@RequestParam(defaultValue = "false") boolean complete) {
        return variables.list(complete);
    }

    /** 按模块和名称/编码搜索完整的同步变量字典。 */
    @GetMapping("/variables/search")
    public Map<String, Object> searchVariables(@RequestParam String module,
                                               @RequestParam String q,
                                               @RequestParam(defaultValue = "false") boolean exactCode) {
        return variables.search(module, q, exactCode);
    }

    /**
     * 单模块变量覆盖率：有多少病例（不是多少行）有这个变量。
     *
     * <p>单独成接口的原因见 {@link VariableService} 类注释 ——
     * 列表要快、统计要慢，合并会让页面白屏。
     *
     * <p><b>两种入口都收，且必须收（否则本页与课题无关）：</b>
     * <ul>
     *   <li>{@code filter}：条件 JSON 原文，与 {@code /api/cohort} 同一形态；</li>
     *   <li>{@code projectCode}：课题编码。后端自己把课题的队列快照读出来用，
     *       前端<b>不必</b>先把快照翻译成 filter JSON——那等于把「什么是队列口径」
     *       这件事在前端复制一份，两处一旦不同步，页面显示的条件与它实际用的
     *       条件就不是一回事，而这种错在页面上完全看不出来。</li>
     * </ul>
     *
     * <p><b>优先级：显式 {@code filter} &gt; 课题快照 &gt; 全库。</b>
     * 两者同时给出时按显式条件算，并在 {@code scopeNote} 里说明——
     * 静默选一个会让用户不知道自己看的是哪一份口径。
     *
     * <p><b>课题未绑队列时不静默按全库算而不说话：</b>分母会退回 6,623
     * 个停留，而页头写着课题名。故此时给出 {@code scopeNote} 明说
     * 「该课题尚未绑定队列快照，以下为全库口径」——用户可能正是来发现这件事的。
     */
    @GetMapping("/variables/{module}/stats")
    public Map<String, Object> variableStats(@PathVariable String module,
                                             @RequestParam(defaultValue = "") String filter,
                                             @RequestParam(defaultValue = "") String projectCode) {
        ScopeArg arg = scopeArg(filter, projectCode);
        // 【批次必须真的传给服务，不能只在 withScope 里报出去】
        // 此前这里只传 arg.filter：含 SOFA / APACHE II / KDIGO 区间的条件在
        // CohortFilterSql 里是子查询里的谓词，不钉批次就是跨批次取 MAX。
        // 于是响应体写着「批次 20261109」（withScope 把它报给前端），
        // 而那条 SQL 根本没钉 —— 页面会把这个批号当成事实展示给用户。
        // 条件一处、批次另一处，正是本轮在消灭的那种分叉。
        Map<String, Object> m = variables.stats(module, arg.filter, arg.batch());
        return withScope(m, arg);
    }

    /** 单变量深度统计：数值范围、空值行数。用户点开某个变量才查 */
    @GetMapping("/variables/{module}/detail")
    public Map<String, Object> variableDetail(@PathVariable String module,
                                             @RequestParam String code,
                                             @RequestParam(defaultValue = "") String filter,
                                             @RequestParam(defaultValue = "") String projectCode) {
        // 与覆盖率同一套口径解析：详情与覆盖率并排显示，
        // 一个按队列、一个按全库，用户会看到「覆盖 82%，范围 0.5–38.2」这种
        // 两边都算得通、并排看才矛盾的组合
        ScopeArg arg = scopeArg(filter, projectCode);
        // 同上：覆盖率与详情必须与页面声称的批次同源，否则「覆盖 82%」与
        // 页面上的批号对不上，而这种不一致在界面上完全看不出来
        return withScope(variables.detail(module, code, arg.filter, arg.batch()), arg);
    }

    /**
     * 页面传入的两种口径入口解析成一个条件。
     *
     * <p><b>为什么收成一个对象：</b>覆盖率与详情两个接口必须用同一套解析，
     * 否则「同一个页面上下两块的数字来自不同人群」——各写一遍就是那句话
     * 「两处各写一遍是悄悄不一致的唯一成因」。
     */
    private record ScopeArg(com.ccr.web.cohort.CohortFilter filter, String source,
                            String code, String note, String batch) {
    }

    /**
     * 解析口径：显式 {@code filter} &gt; 课题快照 &gt; 全库。
     *
     * <p><b>不合法时 400 而不是静默按全库算</b>：条件写错时悄悄按全院算，
     * 用户会拿到一组数字正确但前提错误的覆盖率，而页面上毫无迹象。
     */
    private ScopeArg scopeArg(String filter, String projectCode) {
        String code = projectCode == null || projectCode.isBlank() ? null : projectCode.trim();
        if (filter != null && !filter.isBlank()) {
            try {
                com.ccr.web.cohort.CohortFilter parsed =
                        com.ccr.web.cohort.CohortFilterParser.parse(filter);
                // 课题编码也给了、显式条件也给了：说明用户在页面上改过队列
                String note = code == null ? null
                        : "本次按页面上的显式筛选条件计算，未使用课题「" + code + "」的队列快照";
                // 条件来自页面（不是课题快照）时不钉批次：那个批号属于课题，
                // 拿它去筛另一组条件会让「条件一处、批次另一处」
                return new ScopeArg(parsed, "filter", code, note, null);
            } catch (com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "筛选条件不合法：" + e.getMessage(), e);
            }
        }
        if (code != null) {
            String raw = projects.cohortFilterOf(code);
            if (raw == null) {
                return new ScopeArg(com.ccr.web.cohort.CohortFilter.empty(), "global", code,
                        "课题「" + code + "」尚未绑定队列快照，以下为全库口径。"
                                + "这不是数据缺失：请先在队列页筛出人群并绑回课题。", null);
            }
            try {
                // 按课题快照算，就钉住它绑定时所用的批次：派生表按批次累积，
                // 同一个含 SOFA 区间的条件在不同批次上筛出的人不同。
                // 不钉的话本页分母与队列页的人数会差几个，而两边各自都算得通
                return new ScopeArg(com.ccr.web.cohort.CohortFilterParser.parse(raw),
                        "project", code, null, projects.cohortBatchOf(code));
            } catch (com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
                // 快照原文坏了不能让整页 500：退回全库并说明，
                // 用户至少还能看到数字，也知道它不是课题口径
                return new ScopeArg(com.ccr.web.cohort.CohortFilter.empty(), "global", code,
                        "课题「" + code + "」的队列快照无法解析（" + e.getMessage()
                                + "），以下为全库口径。建议回到队列页重新筛选并绑回课题。", null);
            }
        }
        return new ScopeArg(com.ccr.web.cohort.CohortFilter.empty(), "global", null, null, null);
    }

    /** 把口径来源补进响应：页面要能说清「这些数字是哪一批人的」 */
    private static Map<String, Object> withScope(Map<String, Object> m, ScopeArg arg) {
        m.put("scopeSource", arg.source());
        if (arg.code() != null) {
            m.put("projectCode", arg.code());
        }
        if (arg.note() != null) {
            m.put("scopeNote", arg.note());
        }
        // 用了哪一批派生数据，必须让页面说得出来。按课题快照算却没记录批次时
        // （032 之前绑的课题），这里是 null——页面据此写「该课题未记录批次」，
        // 而不是让读者以为「不分批次」
        m.put("snapshotBatch", arg.batch());
        return m;
    }

    /**
     * 科研课题列表。
     * <p><b>原先返回 {@code PlaceholderData.projects()} 的 4 条写死数据</b>
     * （张医生 / 李医生 / 60% 等），看起来像真实在研课题，实际一个都不能创建。
     * 现改为读 {@code research_project} 表。
     */
    @GetMapping("/projects")
    public Map<String, Object> projects(jakarta.servlet.http.HttpServletRequest req,
                                        @RequestParam(required = false) String due,
                                        @RequestParam(required = false) String ethicStatus,
                                        @RequestParam(required = false) String tag) {
        Map<String, Object> m = projects.list(due, ethicStatus);
        filterVisibleProjects(m, session(req));
        attachResourceTags(m, "PROJECT", "projectCode", tag);
        return m;
    }

    /**
     * 按课题成员过滤清单。
     *
     * <p>规则与 {@code UserService.datasetAccess} 第 4 条一致：<b>没配成员的课题
     * 对全员可见</b>。不做这条，升级当天所有存量课题会对研究者消失；
     * 做过头（一律按成员过滤），则新建的课题负责人自己也看不见。
     *
     * <p>{@code hiddenCount} 同样是给管理员的解释位：有人反馈「少了两个课题」时，
     * 先看这个数，再去查成员配置，而不是从头怀疑权限。
     */
    private void filterVisibleProjects(Map<String, Object> overview, AuthService.Session s) {
        if (access == null) {
            return;
        }
        if ("ADMIN".equals(com.ccr.web.auth.RolePolicy.normalize(s.role()))) {
            return;
        }
        java.util.Set<String> memberOf = access.visibleProjects(s.user(), s.role());
        if (memberOf == null) {
            return;
        }
        java.util.Set<String> configured = access.configuredProjects();
        Object rowsObj = overview.get("rows");
        if (!(rowsObj instanceof java.util.List<?> rows)) {
            return;
        }
        java.util.List<Map<String, Object>> visible = new java.util.ArrayList<>();
        int hidden = 0;
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> raw)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> r = (Map<String, Object>) raw;
            String code = String.valueOf(r.get("projectCode"));
            if (memberOf.contains(code) || !configured.contains(code)) {
                visible.add(r);
            } else {
                hidden++;
            }
        }
        overview.put("rows", visible);
        overview.put("hiddenCount", hidden);
    }

    /**
     * 新建课题。body: projectName / ownerName / stage / progress / ethicNo / description
     *
     * <p>原先没有角色校验：任何登录用户（包括只读）都能建课题。
     * 只读角色的存在意义就是「不产生数据资产」，能建课题就名不副实了。
     *
     * <p>把会话用户一并传下去写进 {@code create_by}：它既是 A4 审计里
     * 「这个课题谁建的」的唯一依据，也是里程碑提醒 `@owner` 第四级回退
     * （{@code create_by} → {@code job_sys_user}）能解析出人的前提。
     */
    @PostMapping("/projects")
    public Map<String, Object> createProject(@RequestBody Map<String, String> body,
                                             jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        requireEthicsManageIfTouched(req, body);
        AuthService.Session s = session(req);
        return projects.create(body, s == null ? null : s.user());
    }

    /**
     * 单个课题的完整上下文：名称、阶段、<b>队列快照</b>、所属主题。
     *
     * <p><b>为什么非要有这个读接口：</b>{@code research_project.cohort_filter} 此前
     * 只被 {@code PUT /projects/{code}} 写入，<b>没有任何接口把它读出来</b>——
     * 课题在系统里因此只是个标题。队列页筛完的人存进去了，出表 / 图表 / 出包
     * 三个页面各自支持 {@code filter} 却拿不到这个条件，只能让用户手贴 JSON，
     * 于是"每个页面都各问一遍"。这个接口就是那根缺失的接头。
     *
     * <p>只读角色也能看：队列条件不含任何患者级数据，只是筛选口径。
     */
    @GetMapping("/projects/{code}")
    public Map<String, Object> project(@PathVariable String code) {
        return projects.get(code);
    }

    /**
     * 更新课题。body: stage / progress / description / projectStatus /
     * cohortFilter+cohortSize+snapshotBatch，只改给出的字段；
     * 伦理 8 字段（ethicStatus / ethicNo / ethicApproveDate / ethicExpireDate /
     * consentWaiver / protocolVersion / ethicPi / dataUseScope）另需
     * {@code ETHICS_MANAGE}。
     *
     * <p><b>为什么伦理字段要单独再校验一次能力：</b>{@code requireWriter} 给的是
     * PI / RA / ANALYST，而伦理状态是课题能否对外发数据的合规凭据。
     * 若不额外校验，{@code ProjectService.update} 一旦认了这些字段（它现在认了），
     * ANALYST 立刻就能把课题标成「已批准」。<b>这两件事必须同时存在</b>
     * —— 少任何一件，越权就发生了，而且页面上完全看不出来。
     */
    @PutMapping("/projects/{code}")
    public Map<String, Object> updateProject(@PathVariable String code,
                                             @RequestBody Map<String, String> body,
                                             jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        requireProjectMember(req, code);
        requireEthicsManageIfTouched(req, body);
        AuthService.Session s = session(req);
        return projects.update(code, body, s == null ? null : s.user());
    }

    /**
     * 请求体一旦出现伦理字段，就要求 {@code ETHICS_MANAGE}。
     *
     * <p><b>判据只看键在不在、不看值</b>：传 {@code ethicStatus=approved} 是改伦理，
     * 传 {@code ethicStatus=}（清空）同样是改伦理，两者都必须被同一套权限管住。
     * 若按「值非空」判，ANALYST 就能靠传空串把别人的伦理状态清成未提交。
     *
     * <p>校验放在 Service 之前：Service 的解析与校验都假定调用方已有权限，
     * 混在一起会让「403」与「400」的先后顺序变得依赖解析顺序。
     */
    private void requireEthicsManageIfTouched(jakarta.servlet.http.HttpServletRequest req,
                                              Map<String, String> body) {
        if (!ProjectService.touchesEthics(body)) {
            return;
        }
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.ETHICS_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "伦理与方案信息限课题负责人（PI）或管理员维护。当前角色："
                            + RolePolicy.label(s.role()));
        }
    }

    /**
     * 课题的伦理与方案修订记录（043）。
     *
     * <p>只读角色也能看：修订记录是「方案改过几次、每次改了什么」，
     * 属于课题的方法学信息，不含患者级数据。拦掉只读角色会让评审人
     * 无法核对方法学，而那正是这份记录存在的意义。
     */
    @GetMapping("/projects/{code}/ethics/revisions")
    public Map<String, Object> projectEthicsRevisions(@PathVariable String code,
                                                      jakarta.servlet.http.HttpServletRequest req) {
        requireProjectMember(req, code);
        return projects.revisions(code);
    }

    /**
     * 新增一条伦理/方案修订，同事务更新课题当前值。
     *
     * <p>body: {@code revisionType}（protocol / ethic / both，必填）、
     * {@code changeNote}（必填）、{@code effectiveDate}（可选，yyyy-MM-dd），
     * 以及可选的伦理字段（新版本号 / 新状态 / 新批件号）。
     */
    @PostMapping("/projects/{code}/ethics/revisions")
    public Map<String, Object> addProjectEthicsRevision(@PathVariable String code,
                                                        @RequestBody Map<String, String> body,
                                                        jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        requireProjectMember(req, code);
        // 新增修订必然要动伦理凭据（它就是伦理凭据的历史），故无条件要求 ETHICS_MANAGE，
        // 不走 requireEthicsManageIfTouched 的「看键在不在」判据 ——
        // 否则一个只带 revisionType + changeNote 的请求能绕过能力校验。
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.ETHICS_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "伦理与方案修订限课题负责人（PI）或管理员维护。当前角色："
                            + RolePolicy.label(s.role()));
        }
        return projects.addRevision(code, body, s == null ? null : s.user());
    }

    /**
     * 课题的五步证据：哪几步已确认、各自依据什么。
     *
     * <p>只读角色也能看——「这个课题做到哪了」属于项目概况，不是敏感数据；
     * 拦掉只读角色会让评审人无法判断进度，而他能看到的临床数据本来就更多。
     */
    @GetMapping("/projects/{code}/steps")
    public Map<String, Object> projectSteps(@PathVariable String code,
                                            jakarta.servlet.http.HttpServletRequest req) {
        requireProjectMember(req, code);
        return projects.steps(code);
    }

    /**
     * 确认某一步完成。body: {@code evidence}（页面当时的实测事实，JSON 字符串）
     * 与 {@code note}（人工说明），两者都可空。
     */
    @PostMapping("/projects/{code}/steps/{key}")
    public Map<String, Object> markProjectStep(@PathVariable String code,
                                               @PathVariable String key,
                                               @RequestBody(required = false) Map<String, String> body,
                                               jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        requireProjectMember(req, code);
        return projects.markStep(code, key, body);
    }

    /** 撤销某一步的确认（软删，保留上一次的说明与时间） */
    @DeleteMapping("/projects/{code}/steps/{key}")
    public Map<String, Object> clearProjectStep(@PathVariable String code,
                                                @PathVariable String key,
                                                jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        requireProjectMember(req, code);
        return projects.clearStep(code, key);
    }

    /**
     * 设置某一步的计划完成日期（里程碑的输入）。
     *
     * <p>body: {@code {planDate:"2026-12-01"}}；传空串表示<b>取消排期</b>。
     * 与「确认完成」分两个端点：排期不是完成，混在一个接口里会让
     * 「只改了日期」也触发 {@code done_time} 的写入。
     */
    @PostMapping("/projects/{code}/steps/{key}/plan")
    public Map<String, Object> setProjectStepPlan(@PathVariable String code,
                                                  @PathVariable String key,
                                                  @RequestBody(required = false) Map<String, Object> body,
                                                  jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        requireProjectMember(req, code);
        Object raw = body == null ? null : body.get("planDate");
        return projects.setStepPlan(code, key, raw == null ? null : String.valueOf(raw));
    }

    /**
     * 手动扫一次里程碑（ADMIN）。
     *
     * <p><b>存在的理由</b>：扫描器每天 08:00 跑一次。没有这个入口，
     * 验收「提醒能不能发出去」就必须等到第二天早上——而部署验收通常只有半小时。
     * 它直接调 {@code runOnce(LocalDate.now())}，与定时路径<b>同一段代码</b>，
     * 不是另一套逻辑。
     */
    @PostMapping("/projects/steps/milestone-scan")
    public Map<String, Object> milestoneScan(jakarta.servlet.http.HttpServletRequest req) {
        requireAdmin(req);
        if (milestones == null) {
            // 单测手工构造本类时不会注入该依赖。返回降级而不是 NPE：
            // 500 会让人以为是扫描逻辑坏了，而真实原因只是「测试里没装它」
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("degraded", true);
            m.put("note", "里程碑扫描器未注入（单测环境），未执行扫描");
            m.put("due", 0);
            m.put("overdue", 0);
            m.put("emitted", 0);
            // 与正常分支返回同一组键：页面按 unroutable > 0 提示，
            // 缺这个键会让「降级」表现成「一切正常」，而两者要处置的方向完全不同
            m.put("unroutable", 0);
            return m;
        }
        return milestones.runOnce(java.time.LocalDate.now());
    }

    /** 软删课题（del_flag=1），不物理删除以免破坏论文可复现性 */
    @DeleteMapping("/projects/{code}")
    public Map<String, Object> deleteProject(@PathVariable String code,
                                             jakarta.servlet.http.HttpServletRequest req) {
        // 删课题连带其数据集与包的可追溯性，只留管理员
        AuthService.Session s = session(req);
        if (!com.ccr.web.auth.RolePolicy.can(s.role(),
                com.ccr.web.auth.RolePolicy.Capability.PROJECT_DELETE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "删除课题限管理员。当前角色："
                            + com.ccr.web.auth.RolePolicy.label(s.role()));
        }
        return projects.delete(code, s == null ? null : s.user());
    }

    /**
     * 数据集总览：分层资产真实表数/行数 + 已登记数据集。
     * <p><b>原先 {@code datasets.html} 把「1,642 行」「38 个数据集」直接写在 HTML 里</b>，
     * 与实测（dim_stay 6,623 / fact_score 1,130,878）不符。
     */
    @GetMapping("/datasets")
    public Map<String, Object> datasets(jakarta.servlet.http.HttpServletRequest req,
                                        @RequestParam(required = false) String tag) {
        Map<String, Object> m = datasets.overview();
        filterVisibleDatasets(m, session(req));
        Object holder = m.get("datasets");
        if (holder instanceof Map<?, ?> raw) {
            @SuppressWarnings("unchecked")
            Map<String, Object> rows = (Map<String, Object>) raw;
            attachResourceTags(rows, "DATASET", "datasetCode", tag);
        }
        return m;
    }

    /** Attach labels to already-authorized rows, then apply an optional tag filter. */
    private void attachResourceTags(Map<String, Object> response, String type,
                                    String codeKey, String tagCode) {
        if (tagBindings == null || response == null) return;
        Object rawRows = response.get("rows");
        if (!(rawRows instanceof java.util.List<?> rows)) return;
        Map<String, java.util.List<Map<String, Object>>> tagsByCode = tagBindings.tagsByObj(type);
        java.util.List<Map<String, Object>> visible = new java.util.ArrayList<>();
        for (Object raw : rows) {
            if (!(raw instanceof Map<?, ?> rowRaw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> row = (Map<String, Object>) rowRaw;
            Object code = row.get(codeKey);
            java.util.List<Map<String, Object>> tags = code == null
                    ? java.util.List.of()
                    : tagsByCode.getOrDefault(String.valueOf(code), java.util.List.of());
            row.put("tags", tags);
            if (tagCode == null || tagCode.isBlank() || tags.stream()
                    .anyMatch(t -> tagCode.equals(String.valueOf(t.get("tagCode"))))) {
                visible.add(row);
            }
        }
        response.put("rows", visible);
        if (tagCode != null && !tagCode.isBlank()) response.put("tagFiltered", true);
    }

    /**
     * 按访问级别过滤数据集清单。
     *
     * <p><b>为什么必须在服务端过滤，而不是前端藏：</b>清单里带着
     * {@code tableName} 与行数，前端藏掉只是看不见，接口仍然把
     * 「有哪些数据集、各多少行」告诉了每一个登录用户。数据集的名称本身
     * 就是信息（例如「HIV 合并感染队列」）。
     *
     * <p>同时返回 {@code hiddenCount}：让管理员知道「有人看不到 N 个」，
     * 否则「我这怎么少了两个」会被当成 bug 反复排查。
     */
    private void filterVisibleDatasets(Map<String, Object> overview, AuthService.Session s) {
        if (access == null) {
            // 单测直接 new ApiController(...) 时没有该依赖。
            // 生产路径由 Spring 注入，不会为 null。
            return;
        }
        Object slot = overview.get("datasets");
        if (!(slot instanceof Map<?, ?> holder)) {
            return;
        }
        Object rowsObj = holder.get("rows");
        if (!(rowsObj instanceof java.util.List<?> rows)) {
            return;
        }
        java.util.List<Map<String, Object>> visible = new java.util.ArrayList<>();
        int hidden = 0;
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> raw)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> r = (Map<String, Object>) raw;
            Object code = r.get("datasetCode");
            String level = code == null ? null
                    : access.datasetAccess(String.valueOf(code), s.user(), s.role());
            if (level == null) {
                hidden++;
            } else {
                // 把判定结果一并给前端：按钮该不该置灰由它决定，
                // 但真正的拦截仍在各端点
                r.put("accessLevel", level);
                visible.add(r);
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> writable = (Map<String, Object>) holder;
        writable.put("rows", visible);
        writable.put("hiddenCount", hidden);
    }

    /** 单表精确行数。大表上是全表扫描，仅供「点开某张表想看确切值」时使用 */
    @GetMapping("/datasets/{table}/count")
    public Map<String, Object> exactCount(@PathVariable String table) {
        return datasets.exactRowCount(table);
    }

    private void requireBuildAccess(jakarta.servlet.http.HttpServletRequest req, String projectCode) {
        if (access != null) {
            AuthService.Session current = session(req);
            if (projectCode == null || projectCode.isBlank()) {
                if (!"ADMIN".equals(RolePolicy.normalize(current.role()))) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "构建数据集必须选择有权限的课题");
                }
            } else if (!com.ccr.web.auth.UserService.atLeast(
                    access.projectAccess(projectCode, current.user(), current.role()), "EXPORT")) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权为该课题构建数据集");
            }
        }
    }

    @PostMapping("/datasets/preview-wide")
    public Map<String, Object> previewWide(@RequestBody Map<String, Object> body,
                                           jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        String project = body.get("projectCode") instanceof String p ? p : null;
        requireBuildAccess(req, project);
        if (!(body.get("variables") instanceof java.util.List<?> keys)
                || !(body.get("outputRules") instanceof java.util.List<?> rules)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择需要预览的列");
        }
        try {
            var filter = com.ccr.web.cohort.CohortFilterParser.fromBody(body.get("filter"));
            String batch = project == null || project.isBlank() ? null : projects.cohortBatchOf(project);
            Map<?, ?> chart = body.get("chart") instanceof Map<?, ?> config ? config : null;
            String diagnosis = body.get("findDiagnosis") instanceof String word ? word.trim() : "";
            if ((body.containsKey("chart") && chart == null) || (body.containsKey("findDiagnosis")
                    && (diagnosis.isEmpty() || chart != null))) throw new IllegalArgumentException("查询模式无效");
            return builder.queryWide(filter, project, batch, keys, rules,
                    com.ccr.web.stats.WideScope.parse(body.get("scope"), chart != null),
                    Integer.parseInt(String.valueOf(body.getOrDefault("page", 1))),
                    Integer.parseInt(String.valueOf(body.getOrDefault("size", 20))), diagnosis, chart,
                    body.get("previewKey") instanceof String key ? key : null);
        } catch (IllegalArgumentException | com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    /**
     * 从队列条件构建数据集宽表。
     *
     * <p>body 里的 {@code filter} 与 {@code /api/cohort} 同构 —— 复用同一个
     * {@link com.ccr.web.cohort.CohortFilter} 解析器，不另写一套条件语义。
     * 两套语义会让「页面上筛出 120 人、构建出的表里 118 行」这种矛盾无法解释。
     *
     * <p>限 ADMIN/RESEARCHER：构建会写物理表、消耗磁盘。
     * VIEWER 是只读角色，不该能创建数据资产。
     *
     * <p><b>批次只从课题行取，不从 body 取。</b>body 里已经有 {@code filter}，
     * 再让 body 带一个 {@code snapshotBatch} 就等于「条件一处、批次另一处」——
     * 请求方可以拼出一份分母、宽表、图表全都自洽却查无此据的数据集。
     * 这与 {@code Table1Controller} / {@code ChartController} 的做法一致：
     * 谁定义这批人，就用谁记下的批次。
     */
    @PostMapping("/datasets/build")
    public Map<String, Object> buildDataset(@RequestBody Map<String, Object> body,
                                            jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        String name = body.get("datasetName") instanceof String s ? s : null;
        String projectCode = body.get("projectCode") instanceof String p ? p : null;
        String description = body.get("description") instanceof String d ? d : null;
        requireBuildAccess(req, projectCode);

        com.ccr.web.cohort.CohortFilter filter =
                com.ccr.web.cohort.CohortFilterParser.fromBody(body.get("filter"));
        // 未关联课题时为 null（不是空串）：builder 用它区分「用户没选课题」
        // 与「课题存在但没记批次」，两者的提示文案不同
        String projectBatch = projectCode == null || projectCode.isBlank()
                ? null : projects.cohortBatchOf(projectCode);
        if (body.containsKey("scope") && !body.containsKey("outputRules")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "自选范围须先预览");
        }
        if (!body.containsKey("variables")) {
            if (body.containsKey("groupBy") || body.containsKey("expectedFingerprint") || body.containsKey("outputRules")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "冻结基线表需要明确选择变量");
            }
            return builder.build(name, projectCode, filter, description, projectBatch);
        }
        if (!(body.get("variables") instanceof java.util.List<?> keys)
                || !(body.getOrDefault("groupBy", "") instanceof String group)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "变量清单或分组格式错误");
        }
        String expected = null;
        if (body.containsKey("expectedFingerprint")) {
            if (!(body.get("expectedFingerprint") instanceof String fp) || !fp.matches("[0-9a-f]{64}")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的预览摘要");
            }
            expected = fp;
        }
        try {
            var freeze = new DatasetBuilderService.FreezeRequest(keys, group, expected, session(req).user());
            if (body.containsKey("outputRules") || body.containsKey("previewKey")) {
                if (!(body.get("outputRules") instanceof java.util.List<?> rules)
                        || !(body.get("previewKey") instanceof String key) || !key.matches("[a-f0-9]{64}")
                        || !group.isBlank() || expected != null) {
                    throw new IllegalArgumentException("请先预览所选宽表列");
                }
                freeze = new DatasetBuilderService.FreezeRequest(keys, "", null, session(req).user(), rules, key,
                        com.ccr.web.stats.WideScope.parse(body.get("scope"), true));
            }
            return builder.build(name, projectCode, filter, description, projectBatch, freeze);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    @GetMapping("/datasets/{code}/baseline")
    public Map<String, Object> frozenBaseline(@PathVariable String code,
                                               jakarta.servlet.http.HttpServletRequest req) {
        requireDatasetLevel(req, code, "READ");
        return builder.frozenBaseline(code);
    }

    /** 预览数据集前若干行，不必下载就能确认列与值是否正确 */
    @GetMapping("/datasets/{code}/preview")
    public Map<String, Object> previewDataset(@PathVariable String code,
                                              @RequestParam(defaultValue = "20") int limit,
                                              jakarta.servlet.http.HttpServletRequest req) {
        requireDatasetLevel(req, code, "READ");
        return builder.preview(code, limit);
    }

    /** 导出前的元数据：列清单、脱敏说明。前端用它展示「将导出什么」 */
    @GetMapping("/datasets/{code}/export-info")
    public Map<String, Object> exportInfo(@PathVariable String code,
                                          jakarta.servlet.http.HttpServletRequest req) {
        requireDatasetLevel(req, code, "READ");
        return exporter.exportOptions(code);
    }

    /**
     * 课题级校验：ADMIN 或该课题成员。
     *
     * <p>「未配置成员的课题」不拦 —— 与列表过滤同一口径。若这里拦而列表放行，
     * 用户会看到课题却改不动，且没有任何提示说明为什么。
     */
    private void requireProjectMember(jakarta.servlet.http.HttpServletRequest req, String code) {
        if (access == null) {
            return;
        }
        AuthService.Session s = session(req);
        if ("ADMIN".equals(com.ccr.web.auth.RolePolicy.normalize(s.role()))) {
            return;
        }
        java.util.Set<String> configured = access.configuredProjects();
        if (!configured.contains(code)) {
            return;
        }
        java.util.Set<String> memberOf = access.visibleProjects(s.user(), s.role());
        if (memberOf == null || !memberOf.contains(code)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该课题已限定成员，当前账号不是成员");
        }
    }

    /**
     * 数据集级别的访问校验。
     *
     * <p>与 {@code requireWriter}（角色级）并存：角色决定「能不能做这类动作」，
     * 这里决定「能不能动这一份数据」。只判角色会让任意研究助理导出全院的数据集。
     *
     * <p>{@code access} 为 null（单测环境）时直接放行，保持既有测试不变。
     */
    private void requireDatasetLevel(jakarta.servlet.http.HttpServletRequest req,
                                     String datasetCode, String required) {
        if (access == null) {
            return;
        }
        AuthService.Session s = session(req);
        String level = access.datasetAccess(datasetCode, s.user(), s.role());
        if (!com.ccr.web.auth.UserService.atLeast(level, required)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "无权访问该数据集（需要 " + required + " 级别，当前"
                            + (level == null ? "无权限" : level) + "）");
        }
    }

    /**
     * 导出数据集为 CSV 或 XLSX。
     *
     * <p><b>为什么这个接口直接写 {@code HttpServletResponse} 而不是返回 {@code Map}：</b>
     * 百万行数据不能先装进内存再序列化。返回 {@code Map} 意味着整个结果集
     * 要在堆里过一遍，数据量一大就是 OOM。这里逐行读、逐行写。
     *
     * <p><b>所有校验都在写第一个字节之前完成。</b>一旦开始写字节，
     * 状态码就无法再改。如果校验散落在写文件过程中，用户会拿到
     * 「200 + 半截 CSV」—— 那比明确报错更糟，因为他会以为导出成功了。
     * 故 {@link ExportService#prepare} 把全部判断前置，
     * 这里拿到 {@code Prepared} 才开始设响应头。
     *
     * <p><b>限 ADMIN/RESEARCHER：</b>导出是数据外发，VIEWER 是只读角色，
     * 不该能把数据带走。
     *
     * <p><b>审计必填 {@code recipient} 与 {@code purpose}：</b>见
     * {@link ExportService} 类注释 —— 不填就不导。
     */
    @GetMapping("/datasets/{code}/export")
    public void exportDataset(@PathVariable String code,
                              @RequestParam(defaultValue = "csv") String format,
                              @RequestParam(defaultValue = "") String recipient,
                              @RequestParam(defaultValue = "") String purpose,
                              jakarta.servlet.http.HttpServletRequest req,
                              jakarta.servlet.http.HttpServletResponse resp) throws java.io.IOException {
        requireWriter(req);
        requireDatasetLevel(req, code, "EXPORT");

        String fmt = format == null ? "csv" : format.trim().toLowerCase();
        if (!"csv".equals(fmt) && !"xlsx".equals(fmt)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "不支持的导出格式「" + format + "」，仅支持 csv / xlsx");
        }

        // 第 1 步：全部校验与元数据准备。抛异常时还没写任何字节
        ExportService.Prepared p;
        try {
            p = exporter.prepare(code, recipient, purpose);
        } catch (ExportService.ExportException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        // 第 2 步：写审计。先写而不是后写 —— 即使导出中途客户端断开，
        // 「有人尝试导出」这件事仍然留痕。失败尝试往往正是异常行为的信号
        String exportCode = ExportService.nextExportCode(
                (int) (System.currentTimeMillis() % 1000));
        String note = ExportService.desensitizeNote(p.columns());
        AuthService.Session session = session(req);
        try {
            exporter.insertAudit(exportCode, code,
                    new ExportService.Proposed(p.tableName(), p.columns()),
                    fmt, recipient, purpose, note,
                    session.user(), clientIp(req));
        } catch (java.sql.SQLException e) {
            // 审计写不进去就不导。审计不是「附加功能」，
            // 「导了但没记录」正是事后无法追溯的那种情况
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "写入导出审计失败，已取消导出：" + e.getMessage());
        }

        // 第 3 步：设响应头。文件名用 ASCII 安全的形式，中文数据集名走 filename*
        String safeName = p.datasetName() == null ? code
                : p.datasetName().replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
        String asciiName = code + "." + fmt;
        resp.setContentType("csv".equals(fmt)
                ? "text/csv; charset=UTF-8"
                : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        resp.setHeader("Content-Disposition",
                "attachment; filename=\"" + asciiName + "\"; filename*=UTF-8''"
                        + urlEncode((safeName + "." + fmt).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        // 审计与文件名要让前端能拿到编码（用于展示「本次导出批次」）
        resp.setHeader("X-Export-Code", exportCode);
        resp.setHeader("X-Desensitize-Note", urlEncode(note.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        // 第 4 步：流式写。此处起失败无法再改状态码，只能断开连接
        //
        // 传入 code 让导出文件自带快照证据：CSV 写注释头，XLSX 写「数据说明」sheet。
        // 证据不另发文件——导出后的文件会被转发、改名，附带的说明必然与数据分离，
        // 半年后拿到这份表的人不会回来查接口，他只会看文件本身。
        long rows;
        ByteCounter counter = new ByteCounter(resp.getOutputStream());
        try (java.sql.Connection c = exporter.openConnection()) {
            rows = "csv".equals(fmt)
                    ? exporter.writeCsv(c, p.tableName(), p.columns(), counter, code)
                    : exporter.writeXlsx(c, p.tableName(), p.columns(), counter, code);
        } catch (java.sql.SQLException | java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "导出中断：" + e.getMessage());
        } finally {
            resp.getOutputStream().flush();
        }

        exporter.completeAudit(exportCode, rows, counter.bytes());
    }

    @PostMapping("/datasets/workbook")
    public void exportWorkbook(@RequestParam java.util.List<String> codes,
                               @RequestParam(defaultValue = "false") boolean split,
                               @RequestParam String recipient, @RequestParam String purpose,
                               jakarta.servlet.http.HttpServletRequest req,
                               jakarta.servlet.http.HttpServletResponse resp) throws java.io.IOException {
        requireWriter(req);
        if (codes.isEmpty() || codes.size() > 12 || codes.stream().anyMatch(String::isBlank)
                || codes.stream().distinct().count() != codes.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择 1–12 个不同的数据集");
        }
        for (String code : codes) requireDatasetLevel(req, code, "EXPORT");
        try {
            var book = exporter.prepareWorkbook(codes, split, recipient, purpose);
            exporter.auditWorkbook(book, recipient, purpose, session(req).user(), clientIp(req));
            resp.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            resp.setHeader("Content-Disposition", "attachment; filename=\"" + book.id() + ".xlsx\"");
            resp.setHeader("X-Export-Code", book.id());
            var counter = new ByteCounter(resp.getOutputStream());
            var counts = exporter.writeWorkbook(book, counter);
            int index = 0;
            for (String code : codes) exporter.completeAudit(book.id() + "-" + (++index), counts.get(code), counter.bytes());
        } catch (ExportService.ExportException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (java.sql.SQLException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "工作簿导出失败，请核对数据集与审计记录", e);
        }
    }

    /** 客户端 IP。取 X-Forwarded-For 首段：本系统常部署在反向代理后 */
    private static String clientIp(jakarta.servlet.http.HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return req.getRemoteAddr();
    }

    /** URL 编码。RFC 5987 的 filename* 要求百分号编码，空格编成 %20 而非 + */
    private static String urlEncode(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            int v = b & 0xFF;
            if ((v >= 'A' && v <= 'Z') || (v >= 'a' && v <= 'z')
                    || (v >= '0' && v <= '9') || v == '-' || v == '_' || v == '.') {
                sb.append((char) v);
            } else {
                sb.append('%').append(String.format("%02X", v));
            }
        }
        return sb.toString();
    }

    /** 字节计数流包装。用于回填审计的 file_size，不必把内容缓存下来 */
    private static final class ByteCounter extends java.io.FilterOutputStream {
        private long n = 0L;

        ByteCounter(java.io.OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws java.io.IOException {
            out.write(b);
            n++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws java.io.IOException {
            out.write(b, off, len);
            n += len;
        }

        long bytes() {
            return n;
        }
    }

    /** 删除数据集：DROP 宽表 + 标记登记行。宽表可由 filter_json 重建，故物理删除 */
    @DeleteMapping("/datasets/{code}")
    public Map<String, Object> deleteDataset(@PathVariable String code,
                                             jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        // 删除比导出更重：导出只是带走副本，删除是不可逆的物理 DROP
        requireDatasetLevel(req, code, "EDIT");
        return builder.drop(code);
    }

    /**
     * ETL 任务队列。
     * <p>包含 {@code lastError}：界面只显示「失败」而不给原因，
     * 用户还得登服务器 grep 日志才知道为什么。
     */
    @GetMapping("/etl/tasks")
    public Map<String, Object> etlTasks() {
        return etl.taskList(0);
    }

    /**
     * 立即执行一轮 ETL，绕过 01:00–06:00 时间窗口。
     *
     * <p><b>限 ADMIN。</strong>这不是界面便利功能，而是能对生产源库施压的运维动作：
     * 白天跑批会读源库，VIEWER/RESEARCHER 不该有权限触发。
     * 拦截器只保证「已登录」，角色区分必须在这里做 —— 否则任何登录用户
     * 都能让系统在业务高峰拉全量数据。
     */
    @PostMapping("/etl/run")
    public Map<String, Object> runEtlNow(jakarta.servlet.http.HttpServletRequest req) {
        requireAdmin(req);
        return etl.runNow();
    }

    /** 把单条任务重置为 ready，供改完装载器后重跑 */
    @PostMapping("/etl/tasks/{id}/reset")
    public Map<String, Object> resetEtlTask(@PathVariable long id,
                                            jakarta.servlet.http.HttpServletRequest req) {
        requireAdmin(req);
        return etl.resetTask(id);
    }

    /**
     * 角色校验。拦截器已保证登录，这里只判角色。
     *
     * <p>用 {@code ResponseStatusException} 而不是返回 error 字段：
     * 权限不足是「这个请求不该被发出」，与「请求合法但执行失败」不同。
     * 前端 403 时不应重试，应提示用户找管理员。
     */
    private void requireAdmin(jakarta.servlet.http.HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.USER_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作限管理员。当前角色：" + RolePolicy.label(s.role()));
        }
    }

    /**
     * 写操作校验：ADMIN 或 RESEARCHER。
     *
     * <p>为什么构建数据集不要求 ADMIN：科研人员建队列、存数据集是本平台的
     * 主业。只有「对生产源库施压」这类动作（ETL）才收窄到 ADMIN。
     * 拒绝 VIEWER 是因为只读角色的存在意义就是「不会创建数据资产」，
     * 若它能建表，那这个角色就名不副实了。
     */
    private void requireWriter(jakarta.servlet.http.HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.WRITE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作需要科研人员或管理员权限。当前角色：" + RolePolicy.label(s.role()));
        }
    }

    /** 取会话。未登录时抛 401 —— 拦截器本应已拦下，这里是第二道防线 */
    private AuthService.Session session(jakarta.servlet.http.HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        return s;
    }

    @GetMapping("/quality/history-gaps")
    public Map<String, Object> historyGaps(@RequestParam(defaultValue = "lab") String module,
                                           @RequestParam(defaultValue = "earliest") String position) {
        try {
            return query.historyGaps(module, position);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @GetMapping("/quality/lab-review")
    public Map<String, Object> labCoverageReview() {
        return query.labCoverageReview();
    }

    @GetMapping("/quality/pipeline")
    public Map<String, Object> qualityPipeline() {
        return query.qualityPipeline();
    }

    @GetMapping("/quality/coverage")
    public Map<String, Object> qualityCoverage() {
        return query.sourceCoverage(true);
    }

    @GetMapping("/quality")
    public Map<String, Object> quality() {
        return query.quality();
    }

    /** 运行态信息：真实值，用于验证部署形态配置已生效 */
    @GetMapping("/settings/runtime")
    public Map<String, Object> runtime() {
        long uptime = ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        return PlaceholderData.runtime(
                deploy.getMode().name(),
                RuntimeDialect.current(),
                uptime,
                auth.activeSessions());
    }

    /** 健康自检：供测试断言「服务真能用，不只是端口通」 */
    @GetMapping("/ping")
    public Map<String, Object> ping() {
        return Map.of("ok", true, "uptimeSeconds",
                ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
    }
}

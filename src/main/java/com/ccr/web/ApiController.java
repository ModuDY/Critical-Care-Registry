package com.ccr.web;

import com.ccr.config.DeploymentProperties;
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
    private final EtlService etl;

    public ApiController(AuthService auth, DeploymentProperties deploy,
                         ResearchQueryService query,
                         ProjectService projects, DatasetService datasets,
                         DatasetBuilderService builder, EtlService etl) {
        this.auth = auth;
        this.deploy = deploy;
        this.query = query;
        this.projects = projects;
        this.datasets = datasets;
        this.builder = builder;
        this.etl = etl;
    }

    @GetMapping("/dashboard/kpis")
    public Map<String, Object> kpis() {
        return query.kpis();
    }

    /** 首页趋势图：按月聚合真实入科数（原先硬编码 7 个点） */
    @GetMapping("/dashboard/trend")
    public Map<String, Object> trend() {
        return query.trend();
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
            // 关键词与结构化条件合并：filter 里已有 keyword 时以 filter 为准
            com.ccr.web.cohort.CohortFilter effective =
                    (q == null || q.isBlank() || parsed.keyword() != null)
                            ? parsed
                            : new com.ccr.web.cohort.CohortFilter(
                                    q.trim(), parsed.ageMin(), parsed.ageMax(), parsed.genders(),
                                    parsed.sofaMin(), parsed.sofaMax(),
                                    parsed.apache2Min(), parsed.apache2Max(),
                                    parsed.kdigoMin(), parsed.kdigoMax(),
                                    parsed.inDepartFrom(), parsed.inDepartTo(),
                                    parsed.losDaysMin(), parsed.losDaysMax(),
                                    parsed.onlyDeceased(), parsed.sortBy(), parsed.sortDesc());
            return query.cohort(effective, limit);
        } catch (com.ccr.web.cohort.CohortFilterParser.InvalidFilterException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
    }

    @GetMapping("/variables")
    public Map<String, Object> variables() {
        return query.variables();
    }

    /**
     * 科研课题列表。
     * <p><b>原先返回 {@code PlaceholderData.projects()} 的 4 条写死数据</b>
     * （张医生 / 李医生 / 60% 等），看起来像真实在研课题，实际一个都不能创建。
     * 现改为读 {@code research_project} 表。
     */
    @GetMapping("/projects")
    public Map<String, Object> projects() {
        return projects.list();
    }

    /** 新建课题。body: projectName / ownerName / stage / progress / ethicNo / description */
    @PostMapping("/projects")
    public Map<String, Object> createProject(@RequestBody Map<String, String> body) {
        return projects.create(body);
    }

    /** 更新课题阶段与进度。body: stage / progress / projectStatus，只改给出的字段 */
    @PutMapping("/projects/{code}")
    public Map<String, Object> updateProject(@PathVariable String code,
                                             @RequestBody Map<String, String> body) {
        return projects.update(code, body);
    }

    /** 软删课题（del_flag=1），不物理删除以免破坏论文可复现性 */
    @DeleteMapping("/projects/{code}")
    public Map<String, Object> deleteProject(@PathVariable String code) {
        return projects.delete(code);
    }

    /**
     * 数据集总览：分层资产真实表数/行数 + 已登记数据集。
     * <p><b>原先 {@code datasets.html} 把「1,642 行」「38 个数据集」直接写在 HTML 里</b>，
     * 与实测（dim_stay 6,623 / fact_score 1,130,878）不符。
     */
    @GetMapping("/datasets")
    public Map<String, Object> datasets() {
        return datasets.overview();
    }

    /** 单表精确行数。大表上是全表扫描，仅供「点开某张表想看确切值」时使用 */
    @GetMapping("/datasets/{table}/count")
    public Map<String, Object> exactCount(@PathVariable String table) {
        return datasets.exactRowCount(table);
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
     */
    @PostMapping("/datasets/build")
    public Map<String, Object> buildDataset(@RequestBody Map<String, Object> body,
                                            jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
        String name = body.get("datasetName") instanceof String s ? s : null;
        String projectCode = body.get("projectCode") instanceof String p ? p : null;
        String description = body.get("description") instanceof String d ? d : null;

        com.ccr.web.cohort.CohortFilter filter =
                com.ccr.web.cohort.CohortFilterParser.fromBody(body.get("filter"));
        return builder.build(name, projectCode, filter, description);
    }

    /** 预览数据集前若干行，不必下载就能确认列与值是否正确 */
    @GetMapping("/datasets/{code}/preview")
    public Map<String, Object> previewDataset(@PathVariable String code,
                                              @RequestParam(defaultValue = "20") int limit) {
        return builder.preview(code, limit);
    }

    /** 删除数据集：DROP 宽表 + 标记登记行。宽表可由 filter_json 重建，故物理删除 */
    @DeleteMapping("/datasets/{code}")
    public Map<String, Object> deleteDataset(@PathVariable String code,
                                             jakarta.servlet.http.HttpServletRequest req) {
        requireWriter(req);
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
        if (!"ADMIN".equals(s.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作限管理员。当前角色：" + s.role());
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
        if (!"ADMIN".equals(s.role()) && !"RESEARCHER".equals(s.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作需要科研人员或管理员权限。当前角色：" + s.role());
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

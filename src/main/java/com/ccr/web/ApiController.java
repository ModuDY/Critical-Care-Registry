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
 * <p>
 * 除 {@code /api/settings/runtime} 外，全部返回占位数据并显式标注
 * {@code placeholder: true}。调用方不得把占位数据当作真实统计结果。
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private final AuthService auth;
    private final DeploymentProperties deploy;
    private final ResearchQueryService query;
    private final ProjectService projects;
    private final DatasetService datasets;

    public ApiController(AuthService auth, DeploymentProperties deploy,
                         ResearchQueryService query,
                         ProjectService projects, DatasetService datasets) {
        this.auth = auth;
        this.deploy = deploy;
        this.query = query;
        this.projects = projects;
        this.datasets = datasets;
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

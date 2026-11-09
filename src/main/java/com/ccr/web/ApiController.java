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
    private final ExportService exporter;
    private final VariableService variables;
    private final EtlService etl;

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
    public Map<String, Object> variables() {
        return variables.list();
    }

    /**
     * 单模块变量覆盖率：有多少病例（不是多少行）有这个变量。
     *
     * <p>单独成接口的原因见 {@link VariableService} 类注释 ——
     * 列表要快、统计要慢，合并会让页面白屏。
     */
    @GetMapping("/variables/{module}/stats")
    public Map<String, Object> variableStats(@PathVariable String module) {
        return variables.stats(module);
    }

    /** 单变量深度统计：数值范围、空值行数。用户点开某个变量才查 */
    @GetMapping("/variables/{module}/detail")
    public Map<String, Object> variableDetail(@PathVariable String module,
                                             @RequestParam String code) {
        return variables.detail(module, code);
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

    /** 导出前的元数据：列清单、脱敏说明。前端用它展示「将导出什么」 */
    @GetMapping("/datasets/{code}/export-info")
    public Map<String, Object> exportInfo(@PathVariable String code) {
        return exporter.exportOptions(code);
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

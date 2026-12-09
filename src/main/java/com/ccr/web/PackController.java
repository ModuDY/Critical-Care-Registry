package com.ccr.web;

import com.ccr.web.auth.RolePolicy;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.stats.pack.ConsistencyItem;
import com.ccr.web.stats.pack.PackFile;
import com.ccr.web.stats.pack.PackAuditReader;
import com.ccr.web.stats.pack.PackBuilder;
import com.ccr.web.stats.pack.PackDownloadService;
import com.ccr.web.stats.pack.PackRefused;
import com.ccr.web.stats.pack.PackService;
import com.ccr.web.stats.pack.PackSpec;
import com.ccr.web.stats.pack.PackStatus;
import com.ccr.web.stats.pack.PackTaskStore;
import com.ccr.web.stats.pack.PackTaskStore.PackTaskRow;
import com.ccr.web.stats.pack.PackTextWriter;
import com.ccr.web.stats.pack.PackWorker;
import com.ccr.web.stats.pack.PrecheckResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 研究包的对外接口。
 *
 * <p><b>为什么独立成一个控制器，而不是塞进 {@link ApiController}：</b>
 * 后者的构造器已有 9 个位置参数，且它自己的注释写明「继续加等于在已警告的路上
 * 继续走」；{@code ManifestController} 正为此独立过一次。
 * 更实际的理由是失败形态完全不同：本类的<b>状态码本身承载语义</b>
 * （202 已受理、400 校验不过、409 重复点击、410 文件已不在），
 * 而查询类接口的错误只有「错了」一种。
 *
 * <p><b>四个状态码为什么必须区分：</b>它们对应的用户动作不同——
 * <ul>
 *   <li><b>202</b>：已受理，请等待。用户下一步是「别关页面」。</li>
 *   <li><b>400</b>：条件或必填项有问题，响应体里逐条给原因。用户下一步是改条件。</li>
 *   <li><b>409</b>：同一请求已受理过一次（双重点击或以为没点上）。
 *       再建一个任务会产出两条外发记录、两个 ZIP，而内容完全相同——
 *       审计看起来像外发了两次。故返回已有任务 id，让用户去看那一个。</li>
 *   <li><b>410</b>：任务存在、记录是 ready，但磁盘上的文件已被清理。
 *       <b>不是 404</b>（任务确实存在）、<b>也不是 500</b>（系统没坏）。
 *       用 410 并在响应体里给出重生成入口，是唯一能让调用方知道下一步做什么的形态。</li>
 * </ul>
 *
 * <p><b>响应体里不得出现的东西：</b>数据库连接信息、宽表物理名、内网地址。
 * 这些字段会被复制进邮件与投稿材料，而「宽表叫什么」属于院内命名细节
 * （包内 {@code manifest.csv} 是唯一例外，那是数据集快照证据，由构建器产出）。
 */
@RestController
@RequestMapping("/api/packs")
public class PackController {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ccr.web.auth.ResourceAccessInterceptor resourceAccess;

    private static final Logger log = LoggerFactory.getLogger(PackController.class);

    private final PackService service;
    private final PackTaskStore store;
    private final PackDownloadService downloads;
    private final PackWorker worker;
    private final PackAuditReader audits;

    public PackController(PackService service, PackTaskStore store,
                          PackDownloadService downloads, PackWorker worker,
                          PackAuditReader audits) {
        this.service = service;
        this.store = store;
        this.downloads = downloads;
        this.worker = worker;
        this.audits = audits;
    }

    // ================================================================
    // 端点一：同步预检
    // ================================================================

    /**
     * 预检：这次条件能不能出包。
     *
     * <p>校验未通过<b>仍然返回 200</b>：FAIL 不是 HTTP 错误，而是「这次不等」的
     * 结论，诊断页要靠响应体里的差异表把它讲清。用 4xx 会让前端把它当异常吞掉，
     * 用户只看到一句「请求失败」，而真正的原因（差 1 例、条件与快照不符）
     * 就在响应体里却没人读。
     *
     * <p>只有<b>参数本身不合法</b>（数据集编码为空、条件 JSON 解析不了）才 400：
     * 那种情形下连「校验什么」都不存在。
     *
     * <p>会全量取数，可能几秒。这是「现在能不能出包」的唯一答案；
     * 缓存一份会让用户在数据被重算后拿到过期的绿灯。
     */
    @PostMapping("/precheck")
    public Map<String, Object> precheck(@RequestBody(required = false) Map<String, Object> body,
                                        HttpServletRequest req) {
        requireWriter(req);
        PackSpec spec = specOf(body, req);
        // 课题编码是可选上下文：给了就多判一项「课题快照 vs 数据集口径」，
        // 没给（从数据集页直接出包）就只按数据集自身的证据判
        return precheckJson(runPrecheck(spec, str(body == null ? null : body.get("projectCode"))));
    }

    /**
     * 同一判定的 CSV，供用户下载差异表。
     *
     * <p><b>为什么不让前端从 JSON 拼 CSV：</b>包内的
     * {@code consistency-check.csv} 与本端点必须<b>逐字同一份</b>。前端拼一份，
     * 接收方拿包内那份与用户手里这份对比时必然发现不同，于是他会怀疑整份包。
     * 故两者共用 {@link PackTextWriter#consistencyCsv} 这一个实现，
     * 本类不拼任何一列。
     *
     * <p>条件走查询参数（GET）而不是请求体：这是浏览器原生的一次下载，
     * 用 POST 会让「点链接下载」退化成一段脚本。
     */
    @GetMapping("/precheck.csv")
    public void precheckCsv(@RequestParam(defaultValue = "") String datasetCode,
                            @RequestParam(defaultValue = "") String filter,
                            @RequestParam(defaultValue = "") String groupKey,
                            @RequestParam(defaultValue = "") String projectCode,
                            HttpServletRequest req,
                            HttpServletResponse resp) throws IOException {
        requireWriter(req);
        Map<String, Object> query = queryBody(datasetCode, filter, groupKey, projectCode);
        PackSpec spec = specOf(query, req);
        // 必须与 POST /precheck 用同一组判据。少判一项 project.scope 的后果是
        // 「网页说被口径分叉拦住、下载的这份 CSV 却全绿」——用户手里拿着两张
        // 互相矛盾的纸，而他正要把其中一张交给接收方。两份结论不一致比两份都错更糟。
        PrecheckResult r = runPrecheck(spec, str(query.get("projectCode")));

        byte[] csv = PackTextWriter.consistencyCsv(r, spec.datasetCode(),
                // 预检阶段没有指纹（它要在任务里、取数之后才算），此处如实写「未计算」。
                // 编一个值会让接收方把它当可比对的凭据
                "(预检阶段未计算)",
                spec.filterEmpty() ? "(无附加条件)" : String.join("；", spec.filter().describe()));

        resp.setContentType("text/csv; charset=UTF-8");
        resp.setHeader("Content-Disposition",
                "attachment; filename=\"consistency-check.csv\"; filename*=UTF-8''"
                        + URLEncoder.encode("一致性校验记录.csv", StandardCharsets.UTF_8)
                                .replace("+", "%20"));
        resp.addHeader("Access-Control-Expose-Headers", "Content-Disposition");
        resp.setContentLength(csv.length);
        resp.getOutputStream().write(csv);
        resp.getOutputStream().flush();
    }

    // ================================================================
    // 端点二：创建任务
    // ================================================================

    /**
     * 创建出包任务。
     *
     * <p>顺序是「判重 → 预检 → 登记 → 提交线程池」，每一步失败对应一个状态码：
     * <ul>
     *   <li>该账号已有活动任务 → <b>409</b>，响应体给已有 {@code taskId}；</li>
     *   <li>预检不过 → <b>400</b>，响应体给 {@code blocks}（逐条中文整句）；</li>
     *   <li>登记成功但线程池不受理 → <b>503</b>，且任务已标失败，不留假的 202。</li>
     * </ul>
     *
     * <p><b>为什么判重放在这里、不靠数据库唯一约束：</b>「重复出包」不是数据冲突，
     * 而是「同一个人同时只想有一件在跑」。在库上做这件事需要一条活动态唯一索引，
     * 而它会把「同一个人连开两个不同数据集的包」也拦掉——那是合法需求。
     * 故判据是「同账号 + 活动态」，落在业务层。
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        requireWriter(req);
        PackSpec spec = specOf(body, req);

        Optional<PackTaskRow> running = service.activeTaskOf(spec.user());
        if (running.isPresent()) {
            PackTaskRow r = running.get();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("taskId", r.taskId());
            out.put("status", r.status().code());
            out.put("message", "该账号已有一件正在生成，先看这一件。"
                    + "同时跑两个任务会让两个都慢一倍，而它们争的是同一批库连接。");
            out.put("existingTaskUrl", "/api/packs/tasks/" + r.taskId());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(out);
        }

        long taskId;
        try {
            taskId = service.create(spec);
        } catch (PackRefused e) {
            return ResponseEntity.badRequest().body(refusedJson(e));
        }

        // 提交失败必须让调用方知道：202 的语义是「已受理」。
        // 留一条永远排队且无人执行的任务，用户会对着它等数十秒
        if (!worker.submit(taskId, service::runTask)) {
            String why = worker.isRunning()
                    ? "生成服务正在启动，请稍候再试（本次任务已撤销）。"
                    : "生成服务未启动，请联系管理员（本次任务已撤销）。";
            store.markFailed(taskId, why);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, why);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        out.put("status", PackStatus.QUEUED.code());
        // 附加图会改变件数；照抄常量会让 28 件的包在界面显示「0 / 24」
        out.put("totalFiles", PackFile.fileTotalWith(spec.extraFigureSpecs().size()));
        out.put("message", "已受理，正在排队。全量取数与组装需数十秒，请保持页面打开。");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    // ================================================================
    // 端点三、四：任务列表与详情
    // ================================================================

    /**
     * 任务列表。
     *
     * <p>{@code scope=all} 需要管理员：接收方与用途属于外发信息，研究者只应看到
     * 自己发起的任务。角色不足时<b>明确 403</b>，不静默降级成 mine——
     * 静默降级会让前端以错误的范围向用户声明「这是全部任务」。
     *
     * <p>{@code workerAlive} 必须随列表一起给出：它是「生成中」三个字的前提。
     * 服务没起来时页面要说「生成服务未启动」，而不是让用户对着一批永远不会
     * 被推进的任务等。
     */
    @GetMapping("/tasks")
    public Map<String, Object> tasks(@RequestParam(defaultValue = "mine") String scope,
                                     HttpServletRequest req) {
        requireWriter(req);
        AuthService.Session s = session(req);
        List<PackTaskRow> rows;
        try {
            rows = service.tasks(scope, s.user(), "ADMIN".equals(s.role()));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage());
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (PackTaskRow r : rows) {
            list.add(taskJson(r, false));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", "all".equalsIgnoreCase(scope) ? "all" : "mine");
        out.put("workerAlive", worker.isRunning());
        out.put("staleSeconds", PackTaskStore.HEARTBEAT_STALE_SECONDS);
        out.put("tasks", list);
        return out;
    }

    /**
     * 单任务详情。
     *
     * <p><b>非本账号与不存在都返回 404，不返回 403。</b>403 等于确认
     * 「这个 id 存在但不是你的」，于是可以逐个 id 试探别人出过哪些包。
     *
     * <p>详情必须给 {@code regenerateUrl}：它是「文件已清理」的唯一出路，
     * 页面在 ready 但文件不在时应直接显示这个入口，而不是让用户去猜。
     */
    @GetMapping("/tasks/{id}")
    public Map<String, Object> task(@PathVariable long id, HttpServletRequest req) {
        requireWriter(req);
        PackTaskRow row = requireOwned(id, req);
        Map<String, Object> out = taskJson(row, true);
        out.put("workerAlive", worker.isRunning());
        out.put("regenerateUrl", "/api/packs/tasks/" + row.taskId() + "/regenerate");
        out.put("downloadUrl", "/api/packs/tasks/" + row.taskId() + "/download");
        return out;
    }

    /**
     * 包内 24 件清单（路径 + 字节数 + 摘要），<b>不返回内容</b>。
     *
     * <p>两种来源（磁盘命中 / 当场重算）都归一成同一份形态，
     * 否则用户在「文件还在」与「文件被清理」两种时刻看到两种表格，
     * 会以为包的结构变了。{@code source} 字段如实告知本次是哪一种。
     */
    @GetMapping("/tasks/{id}/files")
    public Map<String, Object> files(@PathVariable long id, HttpServletRequest req) {
        requireWriter(req);
        PackTaskRow row = requireOwned(id, req);
        requireReady(row, "列出包内文件");

        PackDownloadService.Listing listing;
        try {
            listing = downloads.listing(row);
        } catch (PackDownloadService.StaleException e) {
            // 磁盘无文件、重算又是另一份包：清单描述的对象已不存在，故 409 而不是 200
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } catch (PackRefused e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.summary());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "读取包内清单失败：" + e.getMessage());
        }

        List<Map<String, Object>> list = new ArrayList<>();
        for (PackDownloadService.FileLine f : listing.files()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", f.path());
            m.put("bytes", f.bytes());
            m.put("sha256", f.sha256());
            m.put("verified", f.verified());
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", row.taskId());
        out.put("packId", row.packId());
        out.put("source", listing.source());
        out.put("fileCount", list.size());
        out.put("files", list);
        return out;
    }

    // ================================================================
    // 端点五、六：下载与重新生成
    // ================================================================

    /**
     * 下载 ZIP。
     *
     * <p><b>响应头必须给 {@code X-Pack-Source}：</b>磁盘上与刚重算出来的字节，
     * 对用户的意义不同——前者是当初发出去的那一份，后者是今天复现的。
     * 只给字节不给来源，接收方会以为两者随时等价。
     *
     * <p><b>磁盘未命中返回 410，而不是 404 或 500：</b>任务确实存在（不是 404），
     * 系统也没有故障（不是 500）。410 表达「这里曾有一份文件、现在没有」，
     * 且响应体给出重生成地址——这是唯一能让调用方知道下一步做什么的形态。
     *
     * <p><b>为什么不在这个方法里重算：</b>重算要几十秒。下载是浏览器点一下就
     * 期待开始的动作，把几十秒挂在同步响应上会被浏览器或反向代理判定超时，
     * 而超时之后用户不知道那次重算有没有发生。重算走独立端点。
     */
    @GetMapping("/tasks/{id}/download")
    public void download(@PathVariable long id, HttpServletRequest req,
                         HttpServletResponse resp) throws IOException {
        requireWriter(req);
        PackTaskRow row = requireOwned(id, req);
        requireReady(row, "下载");

        Optional<PackDownloadService.Served> served = downloads.openDisk(row);
        if (served.isEmpty()) {
            writeGone(resp, row);
            return;
        }
        writeZip(resp, row, served.get());
    }

    /**
     * 重新生成 ZIP（磁盘文件被清理后）。
     *
     * <p>成功时<b>直接返回字节流</b>，不返回 202 再让人另起一次下载：
     * 文件已不存在，用户要的就是这份内容；挂一个「已受理」只会让他在两处
     * 看到两个进度状态。
     *
     * <p><b>为什么不把状态改回 queued 再交给线程池：</b>任务状态机只允许
     * {@code queued → checking → building → ready}。回到 queued 会让
     * <b>一个外发批次号前后对应两份不同时刻的产物</b>，而审计的意义恰是
     * 「这个批次对应哪一次外发」。新建一行又会产生两个任务、两个批次，
     * 看起来像外发了两次。故重生成是<b>同一批次号下的重放</b>：
     * 内容身份必须与记录一致，否则拒绝。
     *
     * <p>数据已变时返回 <b>409</b> 并说明两份包的标识：那份包无法复现，
     * 而把新包当旧包交出去，等于给两份不同材料用同一个名字。
     */
    @PostMapping("/tasks/{id}/regenerate")
    public void regenerate(@PathVariable long id, HttpServletRequest req,
                           HttpServletResponse resp) throws IOException {
        requireWriter(req);
        PackTaskRow row = requireOwned(id, req);
        requireReady(row, "重新生成");

        PackDownloadService.Served served;
        try {
            served = downloads.regenerate(row);
        } catch (PackDownloadService.StaleException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } catch (PackRefused e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.summary());
        }
        writeZip(resp, row, served);
    }

    // ================================================================
    // 端点七：审计
    // ================================================================

    /**
     * 出包审计记录。
     *
     * <p>读的是既有的导出审计表，<b>只含「包」这一种形态</b>（数据集编码以
     * {@code pack:} 开头）。图表导出的历史行不会混进来——这一点靠正向过滤保证，
     * 而不是靠「除了图表都不算」的反向过滤。
     *
     * <p>{@code fileSize} 为 {@code null} 表示<b>未知（回填失败）</b>，不是 0。
     * 界面必须显示「未知」：显示「0 B」会让接收方以为拿到的是空包。
     */
    @GetMapping("/audits")
    public Map<String, Object> audits(@RequestParam(defaultValue = "mine") String scope,
                                      HttpServletRequest req) {
        requireWriter(req);
        AuthService.Session s = session(req);
        List<PackAuditReader.AuditRow> rows;
        try {
            rows = audits.list(scope, s.user(), s.role() != null && "ADMIN".equals(s.role()));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage());
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (PackAuditReader.AuditRow r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("exportCode", r.exportCode());
            m.put("datasetCode", r.datasetCode());
            m.put("packId", r.packId());
            m.put("taskId", r.taskId());
            m.put("recipient", r.recipient());
            m.put("purpose", r.purpose());
            m.put("exportBy", r.exportBy());
            m.put("fileCount", r.fileCount());
            // null 必须原样透出：前端据此显示「未知（回填失败）」，而不是 0 字节
            m.put("fileSize", r.fileSize());
            m.put("createTime", r.createTime() == null ? null : r.createTime().toString());
            m.put("downloadable", r.downloadable());
            // 结论短码解析失败一律给 null（页面显示「未预检」），绝不猜成 PASS
            m.put("verdict", PackAuditReader.verdictOf(r.note()));
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", list);
        out.put("fileSizeNote", "fileSize 为 null 表示该行未回填成功，属「未知」而非 0 字节");
        return out;
    }

    // ================================================================
    // 端点八：判定说明
    // ================================================================

    /**
     * 每条校验是什么意思。
     *
     * <p><b>为什么需要数据集与条件、不能返回一份静态规则表：</b>每条判定的说明里
     * 都带着<b>具体差值</b>（「两者不等：差额 1」），脱离数据只能给出空模板，
     * 而空模板会被读成「这些规则与我无关」。故这里跑一次预检，
     * 把每条的项名、分组、类型、是否阻断、中文解释原样交给页面。
     *
     * <p>它比「只给 key 列表」多出来的正是最关键的一列：<b>为什么这条要拦</b>。
     * 用户在压力下不会去查错误码表。
     */
    @GetMapping("/verdicts")
    public Map<String, Object> verdicts(@RequestParam(defaultValue = "") String datasetCode,
                                        @RequestParam(defaultValue = "") String filter,
                                        @RequestParam(defaultValue = "") String groupKey,
                                        @RequestParam(defaultValue = "") String projectCode,
                                        HttpServletRequest req) {
        requireWriter(req);
        if (datasetCode == null || datasetCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "请指定数据集：每条校验的说明都带着这次的实测数字，"
                            + "没有数据集就只能给空模板，而空模板会让人以为规则与他无关。");
        }
        Map<String, Object> query = queryBody(datasetCode, filter, groupKey, projectCode);
        PackSpec spec = specOf(query, req);
        // 同样带课题上下文：本端点是「为什么这条拦我」的唯一出处。漏判一项，
        // 用户在被挡住时翻遍说明页也找不到那条理由，只会以为系统坏了
        PrecheckResult r = runPrecheck(spec, str(query.get("projectCode")));

        List<Map<String, Object>> list = new ArrayList<>();
        for (ConsistencyItem it : r.items()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", it.key());
            m.put("name", it.name());
            m.put("group", it.group());
            m.put("type", it.itemClass().label());
            m.put("verdict", it.verdict().name());
            m.put("blocks", it.blocks());
            m.put("softGap", it.softGap());
            m.put("aLabel", it.aLabel());
            m.put("aValue", it.aValue());
            m.put("bLabel", it.bLabel());
            m.put("bValue", it.bValue());
            m.put("explain", it.explain());
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasetCode", spec.datasetCode());
        out.put("ok", r.ok());
        out.put("blocks", r.blocks());
        out.put("items", list);
        out.put("typeNote", "分母类的「判不了」视同失败——判不了一致，就不能声称一致；"
                + "证据类允许出包，但必须在包内标注缺口。");
        return out;
    }

    // ================================================================
    // 内部：入参
    // ================================================================

    /**
     * 从请求体解出出包输入。
     *
     * <p><b>为什么条件同时保留原文与解析结果：</b>原文要进任务行、进包内回显、
     * 进指纹输入；解析结果供取数。若只留解析结果，出包时再序列化一遍，
     * 键序与数字格式会与原请求不同——而这份文本正是要证明「用的是这组条件」。
     * 只留原文也不行：中途重新解析会在两次解析之间引入「解析器变了」的窗口。
     *
     * <p><b>附加图规格与条件原文同等待遇：</b>请求体里的 {@code extraFigureSpecs}
     * 解析后写进任务行的 {@code extra_figures_json}，重生成时从库里读回，
     * 不重新向页面要——否则「同一批次重出的包」会少几件图而没有报错。
     */
    private PackSpec specOf(Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> b = body == null ? Map.of() : body;
        String datasetCode = str(b.get("datasetCode"));
        if (datasetCode == null || datasetCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "请指定数据集编码：没有它就无从确定要出哪一份数据。");
        }
        if (resourceAccess != null) {
            resourceAccess.requireDataset(s, datasetCode, "EXPORT");
            String projectCode = str(b.get("projectCode"));
            if (projectCode != null && !projectCode.isBlank()) {
                resourceAccess.requireProject(s, projectCode, "READ");
            }
        }
        Object rawFilter = b.get("filter");
        String filterJson = filterJsonOf(rawFilter);
        CohortFilter filter;
        try {
            filter = CohortFilterParser.fromBody(rawFilter);
        } catch (CohortFilterParser.InvalidFilterException e) {
            // 条件不合法时明确 400，不静默按全院口径继续——那会让用户拿到
            // 一个「数字对但前提错」的包，而包里没有条件信息，事后没人能发现
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件不合法：" + e.getMessage(), e);
        }
        List<PackSpec.ExtraFigureSpec> extras = extraFigureSpecsOf(b.get("extraFigureSpecs"));
        try {
            return new PackSpec(datasetCode, filterJson, filter, str(b.get("groupKey")),
                    str(b.get("recipient")), str(b.get("purpose")), str(b.get("note")),
                    s.user(), clientIp(req), extras);
        } catch (IllegalArgumentException e) {
            // 规格重名等跨项校验发生在 PackSpec 构造器里。这里必须 400：
            // 静默丢掉非法项会让用户以为图进了包，实际重出的包里没有那几件
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "附加图规格不合法：" + e.getMessage(), e);
        }
    }

    /**
     * 请求体里的 {@code extraFigureSpecs} → 图规格列表。
     *
     * <p><b>任何非法形态都要 400，不静默丢弃：</b>漏一项规格的表现是
     * 「页面说图已选、包里没有图」，而包的形式完全合格（件数按实际 fewer 张算，
     * 校验全 PASS），只有接收方打开包才发现少了一张。故类型错、缺字段、
     * fileBase 非法、重名全部转成带位置的可读报文。
     *
     * <p>缺该字段（{@code null}）是合法的默认形态：等价于无附加图，走 24 件路径。
     *
     * <p>做成公有静态方法，是为了让「解析 → 入库 → 重放」的往返契约能被直接单测，
     * 不必伪造 HttpServletRequest 与会话。
     */
    public static List<PackSpec.ExtraFigureSpec> extraFigureSpecsOf(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> items)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "extraFigureSpecs 必须是数组，每项含 key/module/code/chartType/filterSummary/fileBase。");
        }
        List<PackSpec.ExtraFigureSpec> out = new ArrayList<>();
        int index = 0;
        for (Object item : items) {
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "extraFigureSpecs 第 " + index + " 项不是对象（应为键/值形式）。");
            }
            String key = str(map.get("key"));
            String fileBase = str(map.get("fileBase"));
            if (key == null || key.isBlank() || fileBase == null || fileBase.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "extraFigureSpecs 第 " + index + " 项缺 key 或 fileBase；"
                                + "缺字段的图不会被静默忽略，请补齐后重试。");
            }
            try {
                out.add(new PackSpec.ExtraFigureSpec(key,
                        str(map.get("module")), str(map.get("code")),
                        str(map.get("chartType")), str(map.get("filterSummary")), fileBase));
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "extraFigureSpecs 第 " + index + " 项不合法：" + e.getMessage(), e);
            }
        }
        return out;
    }

    /**
     * 查询参数转成与请求体同形的 Map，供两个 GET 端点复用同一套解析。
     *
     * <p>{@code projectCode} 也塞进这个 Map：它<b>不是</b> {@code PackSpec} 的字段
     * （包只认数据集，课题只是发起时的上下文），但两条 GET 端点都要把它原样带给
     * 预检，走同一个 Map 才能保证「POST 与两个 GET 拿到的是同一个课题」。
     */
    private static Map<String, Object> queryBody(String datasetCode, String filter,
                                                String groupKey, String projectCode) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("datasetCode", datasetCode);
        b.put("filter", filter);
        b.put("groupKey", groupKey);
        b.put("projectCode", projectCode);
        return b;
    }

    /**
     * 条件原文：字符串原样用，对象则序列化成 JSON 文本。
     *
     * <p>空条件保留空串，<b>不替换成 {@code "{}"}</b>：那会让「没传条件」
     * 与「传了空对象」变得不可区分，而审计要回答的恰是「他到底传了什么」。
     */
    private static String filterJsonOf(Object raw) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof String s) {
            return s;
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "筛选条件无法序列化：" + e.getMessage(), e);
        }
    }

    /**
     * 客户端 IP，与既有导出通路同一规则：取 {@code X-Forwarded-For} 首段。
     * 本系统常部署在反向代理之后，直取 {@code getRemoteAddr()} 会全部落成代理地址。
     */
    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return req.getRemoteAddr();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    // ================================================================
    // 内部：响应
    // ================================================================

    private PrecheckResult runPrecheck(PackSpec spec, String projectCode) {
        try {
            return service.precheck(spec, projectCode);
        } catch (PackRefused e) {
            // 数据集不存在 / 未就绪 / 无快照证据：这三种连「校验什么」都无从谈起，
            // 不该伪装成一份「未通过」的报告。400 让前端直接显示原因
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.summary(), e);
        }
    }

    private static Map<String, Object> precheckJson(PrecheckResult r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        List<Map<String, Object>> items = new ArrayList<>();
        for (ConsistencyItem it : r.items()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", it.key());
            m.put("name", it.name());
            m.put("group", it.group());
            m.put("type", it.itemClass().label());
            m.put("verdict", it.verdict().name());
            m.put("blocks", it.blocks());
            m.put("aLabel", it.aLabel());
            m.put("aValue", it.aValue());
            m.put("aSource", it.aSource());
            m.put("bLabel", it.bLabel());
            m.put("bValue", it.bValue());
            m.put("bSource", it.bSource());
            m.put("gap", it.gap());
            m.put("explain", it.explain());
            items.add(m);
        }
        out.put("items", items);
        out.put("blocks", r.blocks());
        out.put("softGaps", r.softGaps());
        out.put("denominators", r.denominators());
        out.put("dictionary", r.dictionaryCounts());
        out.put("whereCheck", whereJson(r));
        return out;
    }

    /** 冻结条件比对：三层降级里的「只比到已存前缀」必须让用户看见 */
    private static Map<String, Object> whereJson(PrecheckResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r.whereCheck() == null) {
            m.put("verdict", ConsistencyItem.Verdict.UNKNOWN.name());
            m.put("match", false);
            m.put("note", "未做冻结条件比对");
            return m;
        }
        m.put("verdict", r.whereCheck().verdict().name());
        m.put("match", r.whereCheck().verdict() == ConsistencyItem.Verdict.PASS);
        m.put("compiledWhere", r.whereCheck().compiledWhere());
        m.put("manifestWhere", r.whereCheck().manifestWhere());
        m.put("differences", r.whereCheck().differences());
        m.put("note", r.whereCheck().compareNote());
        return m;
    }

    private static Map<String, Object> refusedJson(PackRefused e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("message", e.getMessage());
        out.put("blocks", e.diagnosis());
        out.put("missingFiles", e.missingFiles());
        return out;
    }

    /**
     * 任务行的对外形态。
     *
     * <p>{@code stale} 是「活动态但心跳超时」，必须与 {@code status} 一起看：
     * 页面显示「生成中」的前提是「真的有人在推进它」。
     * 少了这一位，线程意外死掉的任务会永远显示生成中，而没有任何入口可点。
     *
     * <p>{@code fileSize} 为 0 时给 null：该列默认 0，0 与「未回填」在库里不可区分，
     * 显示「0 B」会让用户以为包是空的。
     */
    private static Map<String, Object> taskJson(PackTaskRow r, boolean detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", r.taskId());
        m.put("datasetCode", r.datasetCode());
        m.put("groupKey", r.groupKey());
        m.put("packId", r.packId());
        m.put("exportCode", r.exportCode());
        m.put("status", r.status().code());
        m.put("done", r.doneCount());
        m.put("total", r.totalCount());
        m.put("fileCount", r.fileCount());
        m.put("fileSize", r.fileSize() <= 0 ? null : r.fileSize());
        m.put("stale", r.staleAt(Instant.now(), PackTaskStore.HEARTBEAT_STALE_SECONDS));
        m.put("active", r.active());
        m.put("downloadable", r.downloadable());
        m.put("recipient", r.recipient());
        m.put("purpose", r.purpose());
        m.put("exportBy", r.exportBy());
        m.put("createTime", r.createTime() == null ? null : r.createTime().toString());
        m.put("heartbeatTime", r.heartbeatTime() == null ? null : r.heartbeatTime().toString());
        if (detail) {
            m.put("lastError", r.lastError());
            m.put("fingerprint", r.fingerprint());
            m.put("filterJson", r.filterJson());
        }
        return m;
    }

    /** 本账号的任务；否则 404（不 403，理由见 {@link #task}） */
    private PackTaskRow requireOwned(long id, HttpServletRequest req) {
        AuthService.Session s = session(req);
        Optional<PackTaskRow> row = service.find(id, s.user(), "ADMIN".equals(s.role()));
        PackTaskRow owned = row.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "任务不存在，或不属于当前账号。"));
        if (resourceAccess != null) resourceAccess.requireDataset(s, owned.datasetCode(), "EXPORT");
        return owned;
    }

    /**
     * 只有 ready 才能下载/列清单/重生成。
     *
     * <p>用 409 而不是 404：任务确实存在，只是还没到那一步。用 404 会让用户
     * 以为任务丢了，从而重新发起一次——而原来那件还在跑。
     */
    private static void requireReady(PackTaskRow row, String action) {
        if (row.status() != PackStatus.READY) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "任务尚未完成（当前状态 " + row.status().code() + "），暂不可" + action + "。");
        }
    }

    /** 限能出包的角色：出包是数据外发，只读账号不该能把数据带走 */
    private void requireWriter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.PACK_CREATE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "出包限研究员或管理员角色，当前角色：" + RolePolicy.label(s.role())
                            + "。只读账号不能把数据带走。");
        }
    }

    /** 取会话。拦截器本应已拦下，这里是第二道防线（本类每个端点都涉及数据外发） */
    private AuthService.Session session(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        return s;
    }

    // ================================================================
    // 内部：字节流
    // ================================================================

    /**
     * 写 ZIP 响应。
     *
     * <p>文件名给两种形态：ASCII 的 {@code pack_id} 与 UTF-8 的中文名。
     * 只用中文名会让部分客户端（老版 curl、某些邮件网关）拿到乱码文件名；
     * 只用 ASCII 名则用户看到一串 {@code pk…} 完全不知道这是什么。
     */
    private static void writeZip(HttpServletResponse resp, PackTaskRow row,
                                 PackDownloadService.Served served) throws IOException {
        String packId = served.packId() == null ? row.packId() : served.packId();
        String ascii = PackService.safeName(packId == null ? "pack" : packId) + ".zip";
        String utf8Name = "研究包_" + (row.datasetCode() == null ? "" : row.datasetCode()) + ".zip";

        resp.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        resp.setHeader("Content-Disposition",
                "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''"
                        + URLEncoder.encode(utf8Name, StandardCharsets.UTF_8).replace("+", "%20"));
        // 来源必须显式给出：磁盘那份是当初发出去的字节，重算那份是今天复现的
        resp.setHeader("X-Pack-Source", served.source());
        resp.setHeader("X-Pack-Id", packId == null ? "" : packId);
        resp.setHeader("X-Export-Code", row.exportCode() == null ? "" : row.exportCode());
        resp.setHeader("X-Dataset-Code", row.datasetCode() == null ? "" : row.datasetCode());
        resp.addHeader("Access-Control-Expose-Headers",
                "X-Pack-Source, X-Pack-Id, X-Export-Code, X-Dataset-Code, Content-Disposition");
        resp.setContentLength(served.bytes().length);
        resp.getOutputStream().write(served.bytes());
        resp.getOutputStream().flush();
    }

    /**
     * 410 Gone：任务在、磁盘文件不在。
     *
     * <p>响应体给四样东西：一句人能读懂的原因、任务 id、包标识、重生成地址。
     * 原因里必须提前说清「重算可能被拒绝」——否则用户点了重生成、拿到 409 时
     * 会以为系统坏了，而真相是「当初那个包已经无法复现」。
     */
    private static void writeGone(HttpServletResponse resp, PackTaskRow row) throws IOException {
        resp.setStatus(HttpServletResponse.SC_GONE);
        resp.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", "这份包的文件已不在服务器上（目录清理或机器重建），但任务记录仍在。"
                + "可按登记时的条件重新算出一份；若数据在出包后被重建过，重算的结果会被拒绝，"
                + "因为那不是同一份包。");
        body.put("taskId", row.taskId());
        body.put("packId", row.packId());
        body.put("regenerateUrl", "/api/packs/tasks/" + row.taskId() + "/regenerate");
        body.put("detailUrl", "/api/packs/tasks/" + row.taskId());
        log.info("任务 {} 磁盘文件未命中，返回 410 并给出重生成入口", row.taskId());
        resp.getWriter().write(json(body));
        resp.getWriter().flush();
    }

    private static String json(Map<String, Object> body) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 连一句原因都发不出去的极端情形：给一个最小 JSON，
            // 至少让调用方看到状态码 410 与一个重生成地址
            return "{\"message\":\"这份包的文件已不在服务器上\",\"taskId\":"
                    + body.get("taskId") + ",\"regenerateUrl\":\""
                    + body.get("regenerateUrl") + "\"}";
        }
    }
}

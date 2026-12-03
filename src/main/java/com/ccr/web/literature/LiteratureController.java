package com.ccr.web.literature;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文献检索接口。
 *
 * <p><b>【读写权限为什么不对称】</b>
 * 检索与详情<b>任何登录用户都能用</b>，导入<b>只有 ADMIN</b>。
 * 这不是「先松后紧」的临时安排，是两者的影响范围不同：
 * <ul>
 *   <li>检索是只读的，读到的东西是公开出版物元数据，给它设门槛的唯一效果是
 *       「研究助理查不了文献，于是绕去用百度」；</li>
 *   <li>导入写的是<b>全院共用的一份参照库</b>：一次导入，所有人的检索结果
 *       同时变；导错一批没有「撤回到上一版」的路径，只能再导一次覆盖。
 *       故只走 {@link RolePolicy.Capability#LITERATURE_MANAGE}，
 *       连 PI 都不给 —— PI 的 WRITE 管的是自己课题内的资产。</li>
 * </ul>
 *
 * <p><b>【为什么读接口不写审计】</b>
 * 审计表是给「谁动了什么」用的。一天几十次检索每次都记一条，会把真正的
 * 越权尝试和账号变更淹掉；而检索本身不产生任何状态改变，事后也不需要回答
 * 「谁查过脓毒症」。写接口（导入）必须留痕，理由与 {@code ExportService}
 * 一致：数据进站出站都要能追溯。
 *
 * <p><b>【403 已经有人留痕，不在这里重复记】</b>
 * {@code DeniedAuditAdvice} 对全部 {@code ResponseStatusException(403)} 统一写
 * {@code ACCESS_DENIED}，并按「同人同入口 10 分钟 5 次」发越权告警。
 * 这里再写一条会让同一件事在审计页出现两行，且两行的 detail 措辞不同 ——
 * 事后核对时反而要先判断「这是同一次还是两次」。
 *
 * <p><b>【为什么单独一个 Controller，而不塞进 ApiController】</b>
 * 与 {@code VariableDefController} 同一个理由：{@code ApiController} 的构造器
 * 已经有 9 个位置参数，加第 10 个要改三处 {@code new ApiController(...)}，
 * 而位置错位不会报错（多个服务都注入 Map 返回值），只会表现为「某个接口
 * 静默用了另一个服务」。
 */
@RestController
@RequestMapping("/api/literature")
public class LiteratureController {

    /** 审计动作码。与 027_rbac.sql 里 action 列的枚举注释同一套命名风格 */
    static final String ACTION_IMPORT = "LIT_IMPORT";

    /**
     * 从请求里取出上传的文件。
     *
     * <p><b>为什么不直接用 {@code MultipartFile} 参数</b>：理由写在 {@link #importCsv} 上——
     * 参数解析发生在方法体之前，会让 401/403 全部变成 500，也会让越权用户的
     * 大文件先被解包落盘。手动取之后，「先判身份再碰请求体」才真的成立。
     *
     * <p><b>为什么容忍非 multipart 请求而不是抛异常</b>：那种请求在语义上就是
     * 「没带文件」，与「带了个空文件」对用户是同一件事（表单没填对），
     * 都该得到同一句能照着改的 400。
     *
     * @return 文件内容；没有文件或文件为空时返回 {@code null}
     */
    private static UploadedFile readUpload(HttpServletRequest req) {
        if (!(req instanceof MultipartHttpServletRequest multipart)) {
            // 同时接受 Servlet 3.0 的 Part 接口：两种容器注册方式下都能取到
            if (!isMultipartContent(req)) {
                return null;
            }
            try {
                jakarta.servlet.http.Part part = req.getPart("file");
                if (part == null || part.getSize() == 0) {
                    return null;
                }
                try (java.io.InputStream in = part.getInputStream()) {
                    return new UploadedFile(part.getSubmittedFileName(), in.readAllBytes());
                }
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "读取上传文件失败：" + e.getMessage());
            }
        }
        MultipartFile f = multipart.getFile("file");
        if (f == null || f.isEmpty()) {
            return null;
        }
        try {
            return new UploadedFile(f.getOriginalFilename(), f.getBytes());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "读取上传文件失败：" + e.getMessage());
        }
    }

    private static boolean isMultipartContent(HttpServletRequest req) {
        String ct = req.getContentType();
        return ct != null && ct.toLowerCase(java.util.Locale.ROOT).startsWith("multipart/");
    }

    /** 一次上传的文件内容与名字 */
    private record UploadedFile(String originalName, byte[] bytes) {
        /** 安全形态的文件名，用于审计的 target 列（有长度上限） */
        String name() {
            return safeName(originalName);
        }
    }

    private final LiteratureService literature;
    private final LiteratureImportService importer;
    private final AuditService audit;

    public LiteratureController(LiteratureService literature, LiteratureImportService importer,
                               AuditService audit) {
        this.literature = literature;
        this.importer = importer;
        this.audit = audit;
    }

    /**
     * 检索。任何一个登录用户都可以调。
     *
     * <p><b>参数一律给默认值，不接受「缺参就报错」</b>：这一页打开时前端会先发
     * 一次空查询（为了拿到「库里有 N 篇」与排序条），若空查询返回 400，
     * 页面首屏就是一个红条 —— 而用户什么都没做错。
     *
     * <p><b>{@code mode}/{@code sort} 的非法值不报错</b>：分别回落成 FUZZY 与
     * 默认排序。理由见 {@code LiteratureService.Sort#of}：排序键拼错或前端版本
     * 错位不该让整页打不开。
     */
    @GetMapping
    public Map<String, Object> search(@RequestParam(defaultValue = "FUZZY") String mode,
                                      @RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "") String sort,
                                      @RequestParam(defaultValue = "1") int page,
                                      @RequestParam(defaultValue = "0") int size,
                                      HttpServletRequest req) {
        session(req);
        Map<String, Object> r = literature.search(mode, q, sort, page, size);
        // placeholder 是全局约定：前端据此决定是否挂「演示数据」提示条。
        // 文献库是从真实外部库导入的元数据，不是演的，故恒为 false ——
        // 但「引用数是快照」这件事必须由 snapshotMonth 与页面文案交代，
        // 不能靠 placeholder 表达（两者是不同的问题，混用会让提示条说谎）。
        r.put("placeholder", false);
        return r;
    }

    /**
     * 全库聚合（年份分布 / 来源通道 / 期刊 Top10）。任何登录用户都可以调，
     * 与 {@link #search} 同一权限：聚合是公开元数据的汇总，不含任何行级明细。
     *
     * <p><b>为什么不是前端拿当前页画</b>：列表一页只有 20 行，拿它画
     * 「全库构成」是把样本当总体。这里从 SQL 侧 GROUP BY 直出全量口径。
     */
    @GetMapping("/stats")
    public Map<String, Object> stats(HttpServletRequest req) {
        session(req);
        Map<String, Object> r = literature.stats();
        // placeholder 恒 false：与 search 同一理由（真实导入数据，不是演示）
        r.put("placeholder", false);
        return r;
    }

    /**
     * 详情：比列表多一个摘要。
     *
     * <p><b>找不到返回 404 而不是空对象</b>：前端对空对象的处理通常是渲染一张
     * 空白卡片，而用户看到的是「这篇文献没有内容」；404 才会走到提示条，
     * 说清「这条记录可能已被删除或从未导入」。
     */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
        session(req);
        LiteratureService.Row row = literature.detail(id);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "未找到该文献（id=" + id + "）。可能已被删除，或 " + LiteratureService.SCRIPT
                            + " 尚未执行。");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        m.put("row", row);
        return m;
    }

    /**
     * 记一次点击。
     *
     * <p><b>【为什么恒返回 ok:true，连「被去重挡了」也不说】</b>
     * 前端的调用是 fire-and-forget：读者点开标题，计数请求在后台发出，
     * 结果不影响任何界面。若这里回 409 或 {@code {counted:false}}，
     * 前端还得决定要不要提示 —— 而正确的答案是永远不提示
     * （读者点开一篇文献时不该看到「计数失败」或「你已点过了」）。
     * 既然前端不看，响应里就只保留一个形状，避免将来有人拿它当业务信号。
     *
     * <p>未登录不计数（由 {@code session} 抛 401 拦住，不走到这里）；
     * 同一人 5 分钟内重复点不累加（见 {@code LiteratureService#recordClick}）。
     */
    @PostMapping("/{id}/click")
    public Map<String, Object> click(@PathVariable long id, HttpServletRequest req) {
        AuthService.Session s = session(req);
        literature.recordClick(id, s.user());
        return Map.of("ok", true);
    }

    /**
     * 导入 CSV。仅 ADMIN。
     *
     * <p>解析与 upsert 在 {@link LiteratureImportService}；这里只做三件事：
     * 取会话、判权限、写审计。判权限<b>必须在读文件之前</b>——
     * 反过来（先 {@code transferTo} 再判权限）会让任何登录用户都能让服务端
     * 落盘一个 20MB 文件，而那是把一个鉴权问题变成了一个磁盘问题。
     *
     * <p><b>【为什么审计写在 finally 之前的分支里，而不是统一 try/finally】</b>
     * 需要留痕的是「一次真正的导入尝试」，包括失败的那次（要能回答
     * 「昨天那批为什么没进去」）。而 403（有人越权）由
     * {@code DeniedAuditAdvice} 统一记 {@code ACCESS_DENIED}，
     * 这里再记一条会让同一件事在审计页出现两行。
     * 所以：通过鉴权之后的所有结果都记，鉴权失败的不记。
     */
    @PostMapping("/import")
    public Map<String, Object> importCsv(@RequestParam(value = "batch", required = false) String batch,
                                         HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.LITERATURE_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "文献导入限管理员：文献库是全院共用的一份参照，导入一次所有人的检索结果"
                            + "都会变，且没有回退路径。当前角色：" + RolePolicy.label(s.role()));
        }
        // 【为什么文件不在方法签名里取，而是自己从 req 里拿】
        // 写成 @RequestParam("file") MultipartFile file 时，Spring 在<b>进入方法体之前</b>
        // 就完成参数解析：请求不是 multipart（或超过 max-file-size）会先抛
        // MultipartException → 500，本方法一行都没跑 —— 于是「未登录调导入应当 401」
        // 与「越权调导入应当 403」都变成了 500，而这正是本次写测试时抓到的实际缺陷。
        // 更要紧的是：越权用户的 20MB 上传会被容器完整解包落盘之后才被 Challenge，
        // 那我写在类注释里的「先判权限再读文件」就是假的。
        // 手动取 part 后，鉴权在同一线程里先发生，不通过就根本不会去解析请求体。
        UploadedFile up = readUpload(req);
        if (up == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "未收到文件。请选择 CSV 文件后再上传（表单字段名应为 file）。");
        }

        Map<String, Object> r;
        try {
            r = importer.importCsv(up.bytes(), batch, s.user());
        } catch (LiteratureCsv.CsvFormatException e) {
            // 解析层错误：整个文件都不该收。回 400 并把行号与原因带给前端，
            // 而不是回 200 + ok:false —— 后者在页面上与「部分导入成功」长得一样，
            // 而这两件事对管理员意味着完全不同的下一步。
            audit.write(s.user(), s.role(), ACTION_IMPORT, "literature", up.name(),
                    "失败：" + e.getMessage(), clientIp(req), AuditService.FAILED);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            // 库不可写（040 未执行 / 数据源未配置）。500 而不是 200：
            // 这种情况一条都没写进去，绝不能回 ok:true。
            audit.write(s.user(), s.role(), ACTION_IMPORT, "literature", up.name(),
                    "失败：" + e.getMessage(), clientIp(req), AuditService.FAILED);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "导入失败，库中未写入任何数据：" + e.getMessage());
        }

        // detail 记的是「这次导入把库改成了什么样」，不是文件名。
        // 半年后要回答「库里这批引用数是什么时候变的」，靠的是批次号与四个计数，
        // 文件名那时候早就被覆盖了。
        audit.write(s.user(), s.role(), ACTION_IMPORT, "literature", String.valueOf(r.get("batch")),
                "总数=" + r.get("total") + " 新增=" + r.get("inserted")
                        + " 更新=" + r.get("updated") + " 跳过=" + r.get("skipped")
                        + " 失败=" + r.get("failed"),
                clientIp(req),
                Integer.valueOf(0).equals(r.get("failed")) ? AuditService.SUCCESS
                        : AuditService.FAILED);
        return r;
    }

    // ---------------- 鉴权 ----------------

    /**
     * 取会话。未登录抛 401。
     *
     * <p>拦截器（{@code AuthInterceptor}）本应已拦下 {@code /api/**}，
     * 这里是第二道防线：将来若有人把某个路径加进 {@code isPublic}，
     * 或调整拦截器顺序，控制器仍然不会在「没有身份」的前提下返回数据。
     */
    private AuthService.Session session(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        return s;
    }

    /** 客户端 IP。取 X-Forwarded-For 首段：本系统常部署在反向代理后 */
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

    /**
     * 文件名的安全形态：只留文件名、去控制字符、截到 200。
     *
     * <p>审计的 target 是有长度上限的列（{@code VARCHAR(128)}）。浏览器传来的
     * {@code originalFilename} 完全由客户端决定，可以带路径分隔符、换行、
     * 甚至一兆字节——不裁剪就会在审计写入时抛「数据超长」，
     * 而那会让人以为「导入功能坏了」。
     */
    private static String safeName(String original) {
        String n = original;
        if (n == null || n.isBlank()) {
            return "(未命名)";
        }
        n = n.replaceAll("[\\r\\n\\t]", " ").trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) {
            n = n.substring(slash + 1);
        }
        return n.length() > 120 ? n.substring(0, 120) : n;
    }
}

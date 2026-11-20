package com.ccr.web.home;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 首页接口：个性化偏好、运营位、我的课题、推荐课题、保存的检索条件。
 *
 * <p><b>两级权限</b>：
 * <ul>
 *   <li>偏好 / 我的课题 / 推荐 / 检索条件 —— 任何登录用户，<b>且只能操作自己的</b>。
 *       这些数据里含"我在做哪些课题"，越权可见的代价比"少一个筛选"大得多。
 *       故所有 SQL 都在 Service 里带 {@code username = 当前用户}，<b>不额外提供
 *       "按用户名查看他人首页"的接口</b> —— 一旦有那个接口，前端就会用它做
 *       "领导的首页"，而权限模型需要重新推演一遍；</li>
 *   <li>运营内容写操作 —— 仅 ADMIN。首页横幅是所有用户登录后第一眼看到的位置，
 *       能改它就能对全院做定向误导，这不可能下放。</li>
 * </ul>
 *
 * <p><b>为什么 Controller 只做三件事</b>（取会话、判权限、调 Service）：
 * 首页五块内容的拼装逻辑都在 {@link HomeService}，因为"活跃度取两者较大者"
 * 这类口径必须能单测，放在 Controller 里就只能靠 HTTP 手工验证。
 */
@RestController
@RequestMapping("/api/home")
public class HomeController {

    private final AuthService auth;
    private final HomeService home;
    private final AuditService audit;

    public HomeController(AuthService auth, HomeService home, AuditService audit) {
        this.auth = auth;
        this.home = home;
        this.audit = audit;
    }

    // ---------------- 偏好 ----------------

    @GetMapping("/prefs")
    public Map<String, Object> prefs(HttpServletRequest req) {
        return home.prefs(session(req).user());
    }

    @PutMapping("/prefs")
    public Map<String, Object> savePrefs(@RequestBody Map<String, Object> body,
                                         HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> r = home.savePrefs(s.user(), body, s.user());
        audit.write(s.user(), s.role(), "HOME_PREF_SAVE", "home-pref", s.user(),
                "defaultPage=" + body.get("defaultPage"), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    // ---------------- 横幅 / 运营位 ----------------

    @GetMapping("/banner")
    public Map<String, Object> banner(HttpServletRequest req) {
        return home.banner(session(req).user());
    }

    @GetMapping("/content")
    public Map<String, Object> content(HttpServletRequest req) {
        return home.content(session(req).role());
    }

    @GetMapping("/content/all")
    public Map<String, Object> contentAll(@RequestParam(defaultValue = "") String type,
                                          HttpServletRequest req) {
        requireAdmin(req);
        return home.contentAll(type);
    }

    @PostMapping("/content")
    public Map<String, Object> createContent(@RequestBody Map<String, Object> body,
                                             HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = home.saveContent(body, s.user());
        audit.write(s.user(), s.role(), "HOME_CONTENT_SAVE", "home-content",
                String.valueOf(r.get("contentCode")), String.valueOf(body.get("title")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    @PutMapping("/content/{code}")
    public Map<String, Object> updateContent(@PathVariable String code,
                                             @RequestBody Map<String, Object> body,
                                             HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        body.put("contentCode", code);
        Map<String, Object> r = home.saveContent(body, s.user());
        audit.write(s.user(), s.role(), "HOME_CONTENT_SAVE", "home-content", code,
                String.valueOf(body.get("title")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    @DeleteMapping("/content/{code}")
    public Map<String, Object> deleteContent(@PathVariable String code, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = home.deleteContent(code);
        audit.write(s.user(), s.role(), "HOME_CONTENT_DELETE", "home-content", code, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    // ---------------- 我的课题 / 推荐 ----------------

    /**
     * 我的课题。ADMIN 看全量 —— 管理员维护账号与授权，需要知道"全院有哪些课题"。
     * 这不是"看别人的首页"：行里没有别人的偏好，只有课题本身。
     */
    @GetMapping("/projects")
    public Map<String, Object> projects(HttpServletRequest req) {
        AuthService.Session s = session(req);
        boolean includeAll = "ADMIN".equals(RolePolicy.normalize(s.role()));
        return home.projects(s.user(), includeAll);
    }

    @GetMapping("/recommendations")
    public Map<String, Object> recommendations(HttpServletRequest req) {
        return home.recommendations(session(req).user());
    }

    // ---------------- 保存的检索条件 ----------------

    @GetMapping("/searches")
    public Map<String, Object> searches(@RequestParam(defaultValue = "") String type,
                                        HttpServletRequest req) {
        return home.searches(session(req).user(), type);
    }

    /**
     * 保存检索条件。
     *
     * <p><b>请求体字段名（联调易错）</b>：{@code searchName} / {@code searchType} /
     * {@code paramsJson}。条件本体必须放在 {@code paramsJson}（JSON 字符串）里；
     * 传 {@code query} 之类的同名字段会被<b>静默忽略</b>——接口照样返回
     * {@code ok:true}，但库里 {@code params_json} 存成空串，于是「保存成功但
     * 一点开就是空条件」。这里不改语义（兼容既有调用方），只把正确字段名写清楚。
     */
    @PostMapping("/searches")
    public Map<String, Object> saveSearch(@RequestBody Map<String, Object> body,
                                          HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> r = home.saveSearch(s.user(), body, s.user());
        audit.write(s.user(), s.role(), "HOME_SEARCH_SAVE", "home-search",
                String.valueOf(r.get("searchCode")), String.valueOf(body.get("searchName")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    @PutMapping("/searches/{code}")
    public Map<String, Object> updateSearch(@PathVariable String code,
                                            @RequestBody Map<String, Object> body,
                                            HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> r = home.updateSearch(code, s.user(), body, s.user());
        audit.write(s.user(), s.role(), "HOME_SEARCH_SAVE", "home-search", code,
                String.valueOf(body.get("searchName")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    @DeleteMapping("/searches/{code}")
    public Map<String, Object> deleteSearch(@PathVariable String code, HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> r = home.deleteSearch(code, s.user());
        audit.write(s.user(), s.role(), "HOME_SEARCH_DELETE", "home-search", code, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    // ---------------- 鉴权 ----------------

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.USER_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作限管理员。当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }

    private AuthService.Session session(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        return s;
    }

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
}

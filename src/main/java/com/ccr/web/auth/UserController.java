package com.ccr.web.auth;

import com.ccr.web.AuthService;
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

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 账号、成员、授权、审计。
 *
 * <p><b>为什么独立成 Controller 而不并进 ApiController：</b>
 * ApiController 的构造器已经 9 个参数，类注释里明确写了「下一轮若还要加，
 * 应改为按需注入，而不是继续堆位置参数」。更重要的是职责不同：
 * ApiController 面向临床数据查询，本类只碰运维与研究资产的关系。
 *
 * <p><b>鉴权分三级：</b>
 * <ul>
 *   <li>账号与审计 —— 仅 ADMIN；</li>
 *   <li>课题成员 —— ADMIN 或该课题的 PI/CO_PI（不能管别人的课题）；</li>
 *   <li>数据集授权 —— ADMIN，或对它有 EDIT 级别的人（即课题 PI）。</li>
 * </ul>
 * 只判「是不是 PI」是不够的：任意 PI 能给对方课题加成员，等于项目级授权形同虚设。
 */
@RestController
@RequestMapping("/api")
public class UserController {

    private final AuthService auth;
    private final UserService users;
    private final AuditService audit;

    public UserController(AuthService auth, UserService users, AuditService audit) {
        this.auth = auth;
        this.users = users;
        this.audit = audit;
    }

    // ---------------- 账号 ----------------

    @GetMapping("/users")
    public Map<String, Object> listUsers(HttpServletRequest req) {
        requireAdmin(req);
        return users.listUsers();
    }

    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestBody Map<String, Object> body,
                                          HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        return users.createUser(str(body, "username"), str(body, "displayName"),
                str(body, "role"), str(body, "password"), s.user(), clientIp(req));
    }

    @PutMapping("/users/{username}")
    public Map<String, Object> updateUser(@PathVariable String username,
                                          @RequestBody Map<String, Object> body,
                                          HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        return users.updateUser(username, str(body, "displayName"), str(body, "role"),
                str(body, "status"), s.user(), clientIp(req));
    }

    @PostMapping("/users/{username}/password")
    public Map<String, Object> resetPassword(@PathVariable String username,
                                             @RequestBody Map<String, Object> body,
                                             HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        return users.resetPassword(username, str(body, "password"), s.user(), clientIp(req));
    }

    // ---------------- 课题成员 ----------------

    @GetMapping("/projects/{code}/members")
    public Map<String, Object> listMembers(@PathVariable String code, HttpServletRequest req) {
        // 成员名单对课题参与者可见：写论文时要知道谁在这个项目里。
        // 但不能是「任何登录用户都能枚举所有课题的成员」——故要求能看见这个课题
        requireProjectVisible(req, code);
        return users.listMembers(code);
    }

    @PostMapping("/projects/{code}/members")
    public Map<String, Object> addMember(@PathVariable String code,
                                         @RequestBody Map<String, Object> body,
                                         HttpServletRequest req) {
        AuthService.Session s = requireProjectManager(req, code);
        return users.addMember(code, str(body, "username"), str(body, "memberRole"),
                s.user(), clientIp(req));
    }

    @DeleteMapping("/projects/{code}/members/{username}")
    public Map<String, Object> removeMember(@PathVariable String code,
                                            @PathVariable String username,
                                            HttpServletRequest req) {
        AuthService.Session s = requireProjectManager(req, code);
        return users.removeMember(code, username, s.user(), clientIp(req));
    }

    // ---------------- 数据集授权 ----------------

    @GetMapping("/datasets/{code}/acl")
    public Map<String, Object> listAcl(@PathVariable String code, HttpServletRequest req) {
        requireDatasetManager(req, code);
        return users.listAcl(code);
    }

    @PostMapping("/datasets/{code}/acl")
    public Map<String, Object> grantAcl(@PathVariable String code,
                                        @RequestBody Map<String, Object> body,
                                        HttpServletRequest req) {
        AuthService.Session s = requireDatasetManager(req, code);
        return users.grantAcl(code, str(body, "granteeType"), str(body, "grantee"),
                str(body, "accessLevel"), s.user(), clientIp(req));
    }

    @DeleteMapping("/datasets/{code}/acl")
    public Map<String, Object> revokeAcl(@PathVariable String code,
                                         @RequestParam String granteeType,
                                         @RequestParam String grantee,
                                         HttpServletRequest req) {
        AuthService.Session s = requireDatasetManager(req, code);
        return users.revokeAcl(code, granteeType, grantee, s.user(), clientIp(req));
    }

    // ---------------- 审计 ----------------

    @GetMapping("/audit-logs")
    public Map<String, Object> auditLogs(@RequestParam(required = false) String actor,
                                         @RequestParam(required = false) String action,
                                         @RequestParam(required = false) String result,
                                         @RequestParam(defaultValue = "100") int limit,
                                         HttpServletRequest req) {
        requireAdmin(req);
        Map<String, Object> m = audit.list(actor, action, result, limit);
        m.put("actions", audit.actions());
        return m;
    }

    /**
     * 审计全表聚合（按日趋势 / 动作分布 / 结果构成）。仅 ADMIN。
     *
     * <p><b>为什么不是前端拿列表画</b>：列表截断在最近 100 条，
     * 拿它画趋势只有最近一两天。这里从 SQL 侧 GROUP BY 全表直出，
     * 口径是全表、不随筛选 —— 趋势回答「有没有异常」，
     * 筛选回答「找一条具体记录」，两件事用两份数据。
     */
    @GetMapping("/audit-logs/stats")
    public Map<String, Object> auditStats(HttpServletRequest req) {
        requireAdmin(req);
        return audit.stats();
    }

    // ---------------- 能力矩阵（供前端隐藏按钮） ----------------

    /**
     * 当前会话的能力清单。
     *
     * <p>前端据此隐藏按钮，但<b>隐藏不是鉴权</b>：每个写端点仍独立校验。
     * 只靠前端隐藏的做法，用 curl 一行就绕过去了 —— 而本项目此前在
     * pack/charts 两个页面已经吃过「按钮藏了、接口没拦」的亏。
     */
    @GetMapping("/permissions")
    public Map<String, Object> permissions(HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user", s.user());
        m.put("role", RolePolicy.normalize(s.role()));
        m.put("roleLabel", RolePolicy.label(s.role()));
        for (RolePolicy.Capability c : RolePolicy.Capability.values()) {
            m.put(c.name(), RolePolicy.can(s.role(), c));
        }
        return m;
    }

    // ---------------- 鉴权辅助 ----------------

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.USER_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作限管理员。当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }

    /**
     * 能管这个课题的人：ADMIN，或在本课题中是 PI / CO_PI。
     *
     * <p>数据集授权也走这里 —— 数据集最终挂在课题下，谁能管课题谁就能管它的数据。
     * 独立数据集（无课题）只有 ADMIN 能改授权。
     */
    private AuthService.Session requireProjectManager(HttpServletRequest req, String projectCode) {
        AuthService.Session s = session(req);
        if ("ADMIN".equals(RolePolicy.normalize(s.role()))) {
            return s;
        }
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.ACL_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "只有管理员或本课题负责人可以管理成员与授权");
        }
        Map<String, Object> members = users.listMembers(projectCode);
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> rows =
                (java.util.List<Map<String, Object>>) members.get("rows");
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                if (s.user().equals(r.get("username"))) {
                    Object mr = r.get("memberRole");
                    if ("PI".equals(mr) || "CO_PI".equals(mr)) {
                        return s;
                    }
                }
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "只有本课题负责人可以管理成员与授权");
    }

    private void requireProjectVisible(HttpServletRequest req, String projectCode) {
        AuthService.Session s = session(req);
        if ("ADMIN".equals(RolePolicy.normalize(s.role()))) {
            return;
        }
        java.util.Set<String> visible = users.visibleProjects(s.user(), s.role());
        if (visible == null) {
            return;
        }
        // visible 为空表示「没有配置成员的课题对全员可见」，此时不做限制：
        // 与 datasetAccess 的第 4 条保持同一口径，避免「列表能看见、成员看不了」
        if (!visible.isEmpty() && !visible.contains(projectCode)) {
            Map<String, Object> members = users.listMembers(projectCode);
            if (Boolean.TRUE.equals(members.get("configured"))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看该课题");
            }
        }
    }

    /** 对数据集有 EDIT 级别的人才能改它的授权；ADMIN 直接放行 */
    private AuthService.Session requireDatasetManager(HttpServletRequest req, String datasetCode) {
        AuthService.Session s = session(req);
        if ("ADMIN".equals(RolePolicy.normalize(s.role()))) {
            return s;
        }
        String level = users.datasetAccess(datasetCode, s.user(), s.role());
        if (!UserService.atLeast(level, "EDIT")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "只有管理员或数据集所属课题的负责人可以管理授权");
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

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? null : String.valueOf(v);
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

package com.ccr.web;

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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 变量定义（覆盖层）管理接口。
 *
 * <p><b>为什么单独一个 Controller，而不塞进 {@code ApiController}：</b>
 * {@code ApiController} 的构造器已经 9 个位置参数，加第 10 个要改三处
 * {@code new ApiController(...)}，而位置错位不会报错（两个服务都返回 Map）——
 * 那种错会表现为「某个接口静默用了另一个服务」。该类注释里已经写明
 * 「下一轮若还要加，应改为按需注入」，这里干脆另起一个类，一处都不动。
 *
 * <p><b>为什么四个方法全部限 ADMIN：</b>见
 * {@link RolePolicy.Capability#VARIABLE_DEF_MANAGE} —— 这层配置全院共用，
 * 改一次所有课题的变量清单与出包字典同时变。
 *
 * <p><b>为什么每个写操作都记审计：</b>「这条变量为什么叫这个名字」是三个月后
 * 一定会被问到的问题，而答案不在字典里（字典只有当前值）。审计是唯一能回答
 * 「谁在什么时候把 PLT 的中文名改了」的地方。
 *
 * <p><b>写操作一律返回 HTTP 200 + {@code {ok:false, message}}</b>：
 * 校验失败不是服务器错误，用 4xx 会让前端把「模块名填错了」显示成
 * 「请求失败 HTTP 400」，而真正的原因（可选值有哪些）就在 message 里。
 * 权限不足与未登录仍用 401/403 —— 那两件事前端要按状态码分流。
 */
@RestController
@RequestMapping("/api/variables/defs")
public class VariableDefController {

    private final VariableDefService defs;
    private final AuditService audit;

    public VariableDefController(VariableDefService defs, AuditService audit) {
        this.defs = defs;
        this.audit = audit;
    }

    /** 配置台账。ADMIN 之外不给看：里面是全院变量命名口径 */
    @GetMapping
    public Map<String, Object> list(HttpServletRequest req) {
        requireAdmin(req);
        return defs.list();
    }

    /** 模块白名单。前端下拉与后端校验同源，不在页面上再抄一份 */
    @GetMapping("/modules")
    public Map<String, Object> modules(HttpServletRequest req) {
        requireAdmin(req);
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("placeholder", false);
        m.put("modules", VariableDefService.moduleOptions());
        m.put("valueColumns", VariableDefService.VALUE_COLUMNS);
        return m;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body,
                                      HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = defs.create(body, s.user());
        audit.write(s.user(), s.role(), "VAR_DEF_CREATE", "variable-def",
                body == null ? null : str(body.get("code")),
                body == null ? null : (str(body.get("module")) + "/" + str(body.get("code"))
                        + " → " + str(body.get("displayName"))),
                clientIp(req), ok(r) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = defs.update(id, body, s.user());
        audit.write(s.user(), s.role(), "VAR_DEF_UPDATE", "variable-def", String.valueOf(id),
                body == null ? null : (str(body.get("module")) + "/" + str(body.get("code"))
                        + " → " + str(body.get("displayName"))),
                clientIp(req), ok(r) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable long id, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = defs.delete(id, s.user());
        audit.write(s.user(), s.role(), "VAR_DEF_DELETE", "variable-def", String.valueOf(id),
                null, clientIp(req), ok(r) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 鉴权 ----------------

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.VARIABLE_DEF_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "变量定义限管理员：这一层配置全院共用，改一次所有课题的变量清单同时变。"
                            + "当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }

    private static boolean ok(Map<String, Object> r) {
        return r != null && Boolean.TRUE.equals(r.get("ok"));
    }

    private static String str(Object v) {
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

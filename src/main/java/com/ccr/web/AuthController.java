package com.ccr.web;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;

/**
 * 登录 / 退出 / 会话查询。
 * <p>
 * Cookie 存 token，属性 HttpOnly + SameSite=Lax：前端 JS 读不到 token，
 * 降低 XSS 窃取风险。内网 HTTP 部署，故不设 Secure（设了会导致 cookie 不下发）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String COOKIE = "ccr_token";

    private final AuthService auth;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ccr.web.auth.AuditService audit;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    public record LoginRequest(String username, String password) { }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest req, jakarta.servlet.http.HttpServletRequest request) {
        AuthService.LoginResult r = auth.login(req.username(), req.password());
        if (r == null) {
            if (audit != null) audit.write(req.username(), "UNKNOWN", "LOGIN_FAIL", "AUTH", null,
                    "登录失败", request.getRemoteAddr(), com.ccr.web.auth.AuditService.FAILED);
            // 不区分「用户不存在」与「密码错误」，避免账号枚举
            return ResponseEntity.status(401).body(Map.of("message", "账号或密码不正确"));
        }
        ResponseCookie cookie = ResponseCookie.from(COOKIE, r.token())
                .httpOnly(true)
                .secure(request.isSecure())
                .path("/")
                .maxAge(Duration.ofHours(8))
                .sameSite("Lax")
                .build();
        AuthService.Session s = r.session();
        if (audit != null) audit.write(s.user(), s.role(), "LOGIN", "AUTH", null,
                "登录成功", request.getRemoteAddr(), com.ccr.web.auth.AuditService.SUCCESS);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(Map.of(
                        "username", s.user(),
                        "displayName", s.displayName(),
                        "role", s.role()));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(@CookieValue(name = COOKIE, required = false) String token,
                                    jakarta.servlet.http.HttpServletRequest request) {
        AuthService.Session session = auth.verify(token);
        auth.logout(token);
        if (session != null && audit != null) audit.write(session.user(), session.role(), "LOGOUT", "AUTH", null,
                "退出登录", request.getRemoteAddr(), com.ccr.web.auth.AuditService.SUCCESS);
        ResponseCookie clear = ResponseCookie.from(COOKIE, "")
                .httpOnly(true).path("/").maxAge(0).sameSite("Lax").build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, clear.toString())
                .body(Map.of("message", "已退出"));
    }

    /**
     * 供前端判断是否已登录，也供测试断言。
     *
     * <p><b>批次 2 起增返 {@code capabilities}</b>：前端据此裁按钮
     * （例如 VIEWER 不显示「构建数据集」、ENTERER 只显示「数据录入」）。
     * 键名就是 {@link com.ccr.web.auth.RolePolicy.Capability} 的枚举名：
     * 不在前端维护第二份「角色 → 能力」表 —— 那份表迟早与后端不一致，
     * 而不一致的表现是「按钮能点，点了 403」。
     *
     * <p><b>下发能力不等于鉴权</b>：每个接口仍各自调
     * {@code RolePolicy.can(...)} 校验。隐藏按钮挡的是误点，不是越权。
     */
    @GetMapping("/status")
    public ResponseEntity<?> status(@CookieValue(name = COOKIE, required = false) String token) {
        AuthService.Session s = auth.verify(token);
        if (s == null) {
            return ResponseEntity.status(401).body(Map.of("authenticated", false));
        }
        return ResponseEntity.ok(Map.of(
                "authenticated", true,
                "username", s.user(),
                "displayName", s.displayName(),
                "role", s.role(),
                "roleLabel", com.ccr.web.auth.RolePolicy.label(s.role()),
                "capabilities", com.ccr.web.auth.RolePolicy.capabilities(s.role())));
    }

}

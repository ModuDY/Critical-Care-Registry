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

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    public record LoginRequest(String username, String password) { }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest req) {
        AuthService.LoginResult r = auth.login(req.username(), req.password());
        if (r == null) {
            // 不区分「用户不存在」与「密码错误」，避免账号枚举
            return ResponseEntity.status(401).body(Map.of("message", "账号或密码不正确"));
        }
        ResponseCookie cookie = ResponseCookie.from(COOKIE, r.token())
                .httpOnly(true)
                .path("/")
                .maxAge(Duration.ofHours(8))
                .sameSite("Lax")
                .build();
        AuthService.Session s = r.session();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(Map.of(
                        "username", s.user(),
                        "displayName", s.displayName(),
                        "role", s.role()));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(@CookieValue(name = COOKIE, required = false) String token) {
        auth.logout(token);
        ResponseCookie clear = ResponseCookie.from(COOKIE, "")
                .httpOnly(true).path("/").maxAge(0).sameSite("Lax").build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, clear.toString())
                .body(Map.of("message", "已退出"));
    }

    /** 供前端判断是否已登录，也供测试断言 */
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
                "role", s.role()));
    }

}

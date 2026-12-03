package com.ccr.web;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 服务端鉴权拦截。
 * <p>
 * <b>为什么不能只靠前端跳转</b>：如果鉴权只在 JS 里判断，直接输入
 * {@code /app/dashboard} 就能绕过登录看到页面骨架。所以页面与 API 都在服务端拦。
 * <p>
 * 拦截策略：
 * <ul>
 *   <li>{@code /api/**}（除登录相关）：未登录返回 401 JSON，前端据此跳登录页</li>
 *   <li>页面（{@code /app/**}）：未登录 302 跳 {@code /login.html}</li>
 *   <li>静态资源、登录页、登录 API：放行</li>
 * </ul>
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private static final String COOKIE = "ccr_token";

    private final AuthService auth;

    public AuthInterceptor(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler)
            throws Exception {

        String path = req.getRequestURI();

        // 放行：登录页、静态资源、登录/退出接口
        if (isPublic(path)) {
            return true;
        }

        AuthService.Session s = auth.verify(token(req));
        if (s != null) {
            req.setAttribute("ccr.session", s);
            return true;
        }

        if (path.startsWith("/api/")) {
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write("{\"message\":\"未登录或会话已过期\",\"authenticated\":false}");
            return false;
        }

        // 页面请求：跳登录页，带上原目标便于登录后回到原处
        resp.sendRedirect("/login.html");
        return false;
    }

    private boolean isPublic(String path) {
        return path.equals("/")
                // ⚠️ /error 必须放行：Spring 把未处理异常转发到这里渲染错误页。
                // 不放行时它会被下面的「页面请求」分支接住，一次 500 被改写成
                // 302 跳登录页 —— 现场看到的是「被踢回登录」，真实原因只剩日志。
                // 错误页不含任何业务数据（生产 profile 下不显示堆栈），
                // 放行它的风险面只是「能看到错误码」。详见 AuthInterceptorErrorPathTest。
                || path.equals("/error")
                || path.startsWith("/login.html")
                || path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/img/")
                || path.startsWith("/favicon")
                || path.equals("/api/auth/login")
                || path.equals("/api/auth/logout")
                || path.equals("/api/auth/status")
                || path.startsWith("/actuator/health");
    }

    private String token(HttpServletRequest req) {
        Cookie[] cs = req.getCookies();
        if (cs == null) {
            return null;
        }
        for (Cookie c : cs) {
            if (COOKIE.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }
}

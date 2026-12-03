package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 鉴权拦截器对 {@code /error} 的处理。
 *
 * <p><b>这条守的是一个「错误被伪装成另一种错误」的缺陷</b>，真实启动时才被发现：
 * Spring 把任何未处理异常转发到 {@code /error} 再渲染错误页。而拦截器把它当成
 * 普通页面请求（它不在放行名单里），于是一次 500 被改写为
 * <b>302 跳登录页</b>。现场表现是「点了没反应、被踢回登录页」，
 * 而真实原因（例如数据源连不上）只留在日志里一池超时堆栈。
 *
 * <p><b>为什么这不是「放宽鉴权」</b>：{@code /error} 本身不返回任何业务数据，
 * 它渲染的是 Spring 默认错误页（状态码 + 时间戳 + 路径），不含库内容、
 * 不含会话、不含堆栈（生产 profile 下 server.error.include-* 均为 never）。
 * 放行它的风险面是「未登录者能看到错误码」，而不放行的代价是
 * <b>所有未登录场景下的服务端错误都变成一次静默重定向</b> ——
 * 后者会持续误导每一次故障排查。
 */
class AuthInterceptorErrorPathTest {

    private static MockHttpServletRequest req(String uri) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", uri);
        r.setRequestURI(uri);
        return r;
    }

    @Test
    @DisplayName("/error 不被拦截，否则 500 会被改写成 302 跳登录页")
    void errorPathIsNotRedirected() throws Exception {
        AuthService noDb = new AuthService();
        AuthInterceptor it = new AuthInterceptor(noDb);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean pass = it.preHandle(req("/error"), resp, new Object());

        assertTrue(pass, "/error 必须放行，否则服务端错误会被伪装成「未登录」");
        assertEquals(200, resp.getStatus(),
                "放行时不得顺手写状态码（错误页的状态码由 Spring 决定）");
        assertNull(resp.getRedirectedUrl(), "不得重定向到登录页");
    }

    @Test
    @DisplayName("普通页面未登录仍 302，放行 /error 不等于放宽页面鉴权")
    void normalPageStillRedirects() throws Exception {
        AuthInterceptor it = new AuthInterceptor(new AuthService());

        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean pass = it.preHandle(req("/app/literature"), resp, new Object());

        assertFalse(pass);
        assertEquals("/login.html", resp.getRedirectedUrl(),
                "普通页面必须仍然跳登录（这条防止上一用例被写成「全部放行」）");
    }

    @Test
    @DisplayName("API 未登录仍 401，且 /error 的放行不影响 API 分支")
    void apiStillReturns401() throws Exception {
        AuthInterceptor it = new AuthInterceptor(new AuthService());

        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean pass = it.preHandle(req("/api/literature"), resp, new Object());

        assertFalse(pass);
        assertEquals(401, resp.getStatus());
    }
}

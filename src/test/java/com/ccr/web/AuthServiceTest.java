package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 登录鉴权单测。 */
class AuthServiceTest {

    @Test
    @DisplayName("正确账号密码可登录，返回 token 与会话")
    void loginSuccess() {
        AuthService a = new AuthService();
        AuthService.LoginResult r = a.login("admin", "admin123");

        assertNotNull(r);
        assertNotNull(r.token());
        assertEquals("admin", r.session().user());
        assertEquals("ADMIN", r.session().role());
        assertTrue(r.session().expireAt() > System.currentTimeMillis());
    }

    @Test
    @DisplayName("错误密码登录失败")
    void wrongPassword() {
        AuthService a = new AuthService();
        assertNull(a.login("admin", "wrong"));
    }

    @Test
    @DisplayName("不存在的账号登录失败")
    void unknownUser() {
        AuthService a = new AuthService();
        assertNull(a.login("nobody", "whatever"));
    }

    @Test
    @DisplayName("空值不抛异常，直接失败")
    void nullInputs() {
        AuthService a = new AuthService();
        assertNull(a.login(null, null));
        assertNull(a.login("admin", null));
    }

    @Test
    @DisplayName("token 可校验，退出后立即失效")
    void tokenLifecycle() {
        AuthService a = new AuthService();
        String token = a.login("research", "research123").token();

        assertNotNull(a.verify(token), "刚登录的 token 应有效");

        a.logout(token);
        assertNull(a.verify(token), "退出后 token 必须立即失效");
    }

    @Test
    @DisplayName("伪造 token 无效")
    void forgedTokenRejected() {
        AuthService a = new AuthService();
        assertNull(a.verify("not-a-real-token"));
        assertNull(a.verify(""));
        assertNull(a.verify(null));
    }

    @Test
    @DisplayName("活跃会话数随登录/退出变化")
    void sessionCount() {
        AuthService a = new AuthService();
        assertEquals(0, a.activeSessions());

        a.login("admin", "admin123");
        assertEquals(1, a.activeSessions());

        String t2 = a.login("viewer", "viewer123").token();
        assertEquals(2, a.activeSessions());

        a.logout(t2);
        assertEquals(1, a.activeSessions());
    }

    @Test
    @DisplayName("账号两侧空白被忽略")
    void trimsUsername() {
        AuthService a = new AuthService();
        assertNotNull(a.login("  admin  ", "admin123"));
    }
}

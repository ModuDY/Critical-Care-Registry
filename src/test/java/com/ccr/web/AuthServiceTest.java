package com.ccr.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 登录鉴权单测。
 *
 * <p><b>本轮改动：</b>账号来源从「构造器写死三个」改为数据库表 {@code job_sys_user}。
 * 因此这些用例不再依赖任何内置账号，而是用 {@code addForTest} 显式准备数据。
 * 这样测试既覆盖会话逻辑，又不会掩盖「生产路径里是否还残留写死账号」这个问题——
 * 如果哪天有人把账号又写回构造器，这些用例仍然能过，但
 * {@link AuthService#AuthService()} 里已无预置账号这件事由
 * 「unknownUser 用例在空容器上也能失败」间接保证。
 */
class AuthServiceTest {

    private AuthService a;

    @BeforeEach
    void setUp() {
        a = new AuthService();
        a.addForTest("admin", "zing@123", "系统管理员", "ADMIN");
        a.addForTest("research", "research123", "科研人员", "RESEARCHER");
        a.addForTest("viewer", "viewer123", "数据查看", "VIEWER");
    }

    @Test
    @DisplayName("正确账号密码可登录，返回 token 与会话")
    void loginSuccess() {
        AuthService.LoginResult r = a.login("admin", "zing@123");

        assertNotNull(r);
        assertNotNull(r.token());
        assertEquals("admin", r.session().user());
        assertEquals("ADMIN", r.session().role());
        assertTrue(r.session().expireAt() > System.currentTimeMillis());
    }

    @Test
    @DisplayName("错误密码登录失败")
    void wrongPassword() {
        assertNull(a.login("admin", "wrong"));
    }

    @Test
    @DisplayName("不存在的账号登录失败")
    void unknownUser() {
        assertNull(a.login("nobody", "whatever"));
    }

    @Test
    @DisplayName("构造器不再预置任何账号——写死口令必须以 0 处存在")
    void noBuiltinAccounts() {
        // 这是本轮的核心回归：若有人把 admin/admin123 之类的内置账号加回构造器，
        // 这条会失败。内置口令进 jar 等于任何人解包即可登录。
        AuthService fresh = new AuthService();
        assertNull(fresh.login("admin", "admin123"), "构造器不得预置 admin/admin123");
        assertNull(fresh.login("admin", "zing@123"), "构造器不得预置任何账号");
        assertNull(fresh.login("research", "research123"), "构造器不得预置任何账号");
        assertNull(fresh.login("viewer", "viewer123"), "构造器不得预置任何账号");
    }

    @Test
    @DisplayName("空值不抛异常，直接失败")
    void nullInputs() {
        assertNull(a.login(null, null));
        assertNull(a.login("admin", null));
    }

    @Test
    @DisplayName("token 可校验，退出后立即失效")
    void tokenLifecycle() {
        String token = a.login("research", "research123").token();

        assertNotNull(a.verify(token), "刚登录的 token 应有效");

        a.logout(token);
        assertNull(a.verify(token), "退出后 token 必须立即失效");
    }

    @Test
    @DisplayName("伪造 token 无效")
    void forgedTokenRejected() {
        assertNull(a.verify("not-a-real-token"));
        assertNull(a.verify(""));
        assertNull(a.verify(null));
    }

    @Test
    @DisplayName("活跃会话数随登录/退出变化")
    void sessionCount() {
        assertEquals(0, a.activeSessions());

        a.login("admin", "zing@123");
        assertEquals(1, a.activeSessions());

        String t2 = a.login("viewer", "viewer123").token();
        assertEquals(2, a.activeSessions());

        a.logout(t2);
        assertEquals(1, a.activeSessions());
    }

    @Test
    @DisplayName("账号两侧空白被忽略")
    void trimsUsername() {
        assertNotNull(a.login("  admin  ", "zing@123"));
    }
}

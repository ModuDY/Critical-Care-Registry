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

    /**
     * 连库模式下「库连不上」必须被当成登录失败，而不是把异常放出去。
     *
     * <p><b>这条守的是真实启动时发现的一个缺陷</b>：{@code loadAccount} 只捕获
     * {@code SQLException | IllegalStateException}，而 Hikari 在「配置了 url 但主机连不通」
     * 时抛的是 {@code HikariPool$PoolInitializationException} —— 它继承
     * {@code RuntimeException}，不在这两个类型之下，于是异常穿透到控制器。
     *
     * <p>后果不是「登录失败」，而是「登录失败得看不见」：Spring 的 {@code /error}
     * 转发被鉴权拦截器当成页面请求，改成 302 跳登录页，于是运维看到的是一次
     * 莫名其妙的跳转，日志里却只有一池连接超时。故这里断言的是
     * <b>不抛异常</b>（返回 null），而不是某种具体异常类型。
     */
    @Test
    @DisplayName("数据源不可用（连不上）时按登录失败处理，不抛异常")
    void unreachableDataSourceFailsLoginQuietly() {
        // 关键差异：这里给的是**有 url 但连不通**的数据源，而不是 url 为空。
        //
        // 两者抛的异常完全不同类型：
        //   url 为空            → IllegalStateException（本项目自己抛的，已被捕获）
        //   url 有值但连不通     → HikariPool$PoolInitializationException（RuntimeException 子类）
        // 只有后者能暴露「catch 只写了两类」的漏洞。端口用 1（几乎不可能有服务），
        // 连接超时压到 1 秒以内，避免这条用例拖慢构建。
        com.ccr.config.DataSourceProperties props = new com.ccr.config.DataSourceProperties();
        com.ccr.config.DataSourceProperties.Research research =
                new com.ccr.config.DataSourceProperties.Research();
        research.setUrl("jdbc:mysql://127.0.0.1:1/none?connectTimeout=500");
        research.setUsername("nobody");
        research.setPassword("nobody");
        props.setResearch(research);

        AuthService dbMode = new AuthService(new com.ccr.db.DataSourceRegistry(props));

        assertDoesNotThrow(() -> dbMode.login("admin", "zing@123"),
                "库连不上时不得让异常穿透（否则 /error 转发会把 500 变成 302）");
        assertNull(dbMode.login("admin", "zing@123"), "拿不到账号就是登录失败");
    }
}

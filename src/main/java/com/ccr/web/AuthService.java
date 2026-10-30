package com.ccr.web;

import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 极简登录鉴权（单容器约束：不用 Redis，session 存进程内存）。
 * <p>
 * <b>这是占位实现</b>：账号密码来自内存表，仅用于跑通「登录 → 各页面」的流程测试。
 * 接入院方正式账号体系（LDAP / 统一认证）前，<b>不得用于生产</b>。
 * <p>
 * 已做的正确部分：口令以 SHA-256 摘要比对、不存明文；token 有时效；退出即失效。
 */
@Service
public class AuthService {

    /** token 有效期：8 小时（一个工作班次） */
    private static final long TTL_MS = 8L * 3600 * 1000;

    /** 占位账号表：用户名 -> {SHA-256(口令), 显示名, 角色} */
    private final Map<String, Account> accounts = new ConcurrentHashMap<>();

    /** token -> 会话 */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public AuthService() {
        // 仅测试用账号。生产必须改为外部认证源。
        add("admin", "admin123", "系统管理员", "ADMIN");
        add("research", "research123", "科研人员", "RESEARCHER");
        add("viewer", "viewer123", "数据查看", "VIEWER");
    }

    private void add(String user, String plainPwd, String displayName, String role) {
        accounts.put(user, new Account(sha256(plainPwd), displayName, role));
    }

    public record Account(String pwdHash, String displayName, String role) { }

    public record Session(String user, String displayName, String role, long expireAt) {
        public boolean expired() { return System.currentTimeMillis() > expireAt; }
    }

    /**
     * 登录结果：token 与 会话信息。
     * <p>
     * 单独包一层而不是把 token 塞进 {@link Session}，是为了让 Session 能安全地
     * 直接返回给前端（不含任何凭证）。
     */
    public record LoginResult(String token, Session session) { }

    /**
     * 登录。
     *
     * @return 成功返回 LoginResult，失败返回 null（不得区分「用户不存在」与「密码错误」，
     *         避免账号枚举）
     */
    public LoginResult login(String user, String plainPwd) {
        if (user == null || plainPwd == null) {
            return null;
        }
        Account acc = accounts.get(user.trim());
        if (acc == null) {
            return null;
        }
        // 定长摘要比对，避免长度差异泄露信息
        if (!MessageDigest.isEqual(acc.pwdHash().getBytes(), sha256(plainPwd).getBytes())) {
            return null;
        }
        String token = randomToken();
        Session s = new Session(user.trim(), acc.displayName(), acc.role(),
                System.currentTimeMillis() + TTL_MS);
        sessions.put(token, s);
        return new LoginResult(token, s);
    }

    /** 校验 token，过期或不存在返回 null 并顺带清理 */
    public Session verify(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        if (s.expired()) {
            sessions.remove(token);
            return null;
        }
        return s;
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /** 当前有效会话数，供 /api/auth/status 自检用 */
    public int activeSessions() {
        sessions.entrySet().removeIf(e -> e.getValue().expired());
        return sessions.size();
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String randomToken() {
        byte[] b = new byte[24];
        new java.security.SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}

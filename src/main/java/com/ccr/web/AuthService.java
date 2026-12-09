package com.ccr.web;

import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录鉴权（单容器约束：不用 Redis，session 存进程内存）。
 *
 * <p><b>账号来源已经从内存表改为数据库表 {@code job_sys_user}</b>。
 * 原先是构造器里写死三个占位账号，只能跑通登录流程，无法做权限管理
 * —— 账号不能停用、不能改口令、重启即丢失。用户表由
 * {@code sql/{mysql,dm}/013_sys_user.sql} 建，并插入初始管理员。
 *
 * <p><b>为什么保留无参构造器：</b>单元测试直接用 {@code new AuthService()}
 * 验证 token 生命周期等逻辑，那些用例不该为了一个会话对象去连数据库。
 * 无参构造器只装配会话表、<b>不预置任何可登录账号</b>——
 * 这样既让测试能跑，又不会在连库模式下留下一个「内存里有个 admin」的后门。
 * 生产连库时走 {@link #AuthService(DataSourceRegistry)}。
 *
 * <p><b>口令比对：</b>库里只存 SHA-256 摘要，不存明文；比对用定长摘要比较。
 *
 * <p><b>表不可读时怎么办：</b>返回 null（登录失败），并记一条告警。
 * 不抛异常的原因——登录页是唯一的入口，抛 500 会让用户看到堆栈而无从下手；
 * 记日志能让运维查到真实原因（连不上库 / 表没建）。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** token 有效期：8 小时（一个工作班次） */
    private static final long TTL_MS = 8L * 3600 * 1000;

    /**
     * 内存账号缓存，语义已变更：<b>只在无参构造器（单测）下被填充</b>。
     * 连库模式下本表始终为空，账号一律现查数据库 ——
     * 不做缓存是刻意的：账号被停用后应当<b>立刻</b>失效，
     * 而缓存会让「已停用的账号还能登录」持续一个 TTL。
     */
    private final Map<String, Account> accounts = new ConcurrentHashMap<>();

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** 连库模式下的数据源；为 null 表示单测/无库模式 */
    private final DataSourceRegistry registry;

    /**
     * 单测专用构造器：不连库、也不预置任何账号。
     * <p>刻意不再预置 admin/admin123 之类的账号：那会让「密码写死在代码里」
     * 这个已被修掉的问题以另一种形式回来。
     */
    public AuthService() {
        this.registry = null;
    }

    @Autowired
    public AuthService(DataSourceRegistry registry) {
        this.registry = registry;
    }

    /** 仅测试用：注册一个内存账号（供用例准备数据，不参与生产路径） */
    void addForTest(String user, String plainPwd, String displayName, String role) {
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
        String name = user.trim();
        Account acc = registry == null ? accounts.get(name) : loadAccount(name);
        if (acc == null) {
            return null;
        }
        // 定长摘要比对，避免长度差异泄露信息
        if (!MessageDigest.isEqual(acc.pwdHash().getBytes(), sha256(plainPwd).getBytes())) {
            return null;
        }
        String token = randomToken();
        Session s = new Session(name, acc.displayName(), acc.role(),
                System.currentTimeMillis() + TTL_MS);
        sessions.put(token, s);
        return new LoginResult(token, s);
    }

    /**
     * 从 {@code job_sys_user} 读取账号。不存在、已停用、已软删一律返回 null。
     *
     * <p>失败与不存在都返回 null（不区分），原因见类注释：
     * 登录页抛 500 对现场毫无帮助，而日志能定位真实原因。
     *
     * <p>强调 {@code del_flag} 与 {@code status} 两个判据都要看：
     * 业务上「停用」（status=DISABLED）是可恢复的，「删除」（del_flag=1）是终态。
     * 只判 del_flag 会让停用形同虚设 —— 那是最常见的运维操作。
     */
    private Account loadAccount(String name) {
        String sql = "SELECT pwd_hash, display_name, role FROM job_sys_user"
                + " WHERE username = ? AND del_flag = '0' AND status = 'ACTIVE'";
        try (Connection conn = registry.getResearch().getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Account(rs.getString(1), rs.getString(2), rs.getString(3));
            }
        } catch (SQLException | IllegalStateException e) {
            // 连不上库 / 表未建 / 无权限：都归到这里。登录失败但日志有真因。
            //
            // ⚠️ 必须同时捕获 IllegalStateException：无库模式（skip-db-checks）下
            // DataSourceRegistry.getResearch() 抛的是 IllegalStateException
            // （「数据源 research 的 url 未配置，无法建立连接池」），不是 SQLException。
            // 实测只捕 SQLException 时，异常会穿透到 Controller 变成 500 ——
            // 登录页只会显示"网络异常"，而真正原因（没配库）被藏起来了。
            log.warn("读取 job_sys_user 失败，本次登录按失败处理（账号 {}）：{}", name, e.getMessage());
            return null;
        } catch (RuntimeException e) {
            // ⚠️ 第三类异常，real 启动时才发现：**配置了 url 但主机连不通**。
            // 此时抛的是 HikariPool$PoolInitializationException —— 它是
            // RuntimeException 的子类，既不继承 SQLException 也不继承
            // IllegalStateException，于是前一个 catch 接不住，异常穿透到控制器。
            //
            // 为什么这条必须守住而不是「反正会 500，运维能看见」：
            // Spring 会把未处理异常转发到 /error，而 /error 不在鉴权拦截器的放行
            // 名单里（它只放行 /login.html、/js/ 等），于是 500 被改写成
            // **302 跳登录页**。现场看到的是一次莫名其妙的重定向，登录页只会说
            // 「账号或密码不正确」或「网络异常」，日志里是一池连接超时 ——
            // 三者都指不到「库连不上」这个真实原因。
            //
            // 放在最后而不是并进上一个 catch：上一个 catch 先接住已知的两类，
            // 这里兜底所有其它运行时异常，顺序不能反（父类在前会让前者永不可达）。
            log.warn("读取 job_sys_user 时数据源不可用，本次登录按失败处理（账号 {}）：{}",
                    name, e.getMessage());
            return null;
        }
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
        // 每次请求读取账号现值：停用、降权和删除不能等待八小时会话到期。
        if (registry != null) {
            Account current = loadAccount(s.user());
            if (current == null) {
                sessions.remove(token);
                return null;
            }
            Session refreshed = new Session(s.user(), current.displayName(), current.role(), s.expireAt());
            // 若查询期间发生退出或重置口令，不得用旧请求把已撤销会话重新放回。
            return sessions.computeIfPresent(token, (key, existing) -> refreshed);
        }
        return s;
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    public void invalidateUser(String username) {
        sessions.entrySet().removeIf(entry -> entry.getValue().user().equals(username));
    }

    /** 当前有效会话数，供 /api/auth/status 自检用 */
    public int activeSessions() {
        sessions.entrySet().removeIf(e -> e.getValue().expired());
        return sessions.size();
    }

    /**
     * 口令摘要。公开出来是为了让账号管理（{@link com.ccr.web.auth.UserService}）
     * 与登录走同一个实现 —— 两处各写一份 {@code MessageDigest} 的后果是
     * 「管理员重置了密码，用户仍登不上」，而且两边都不报错。
     */
    public static String hashPassword(String plain) {
        return sha256(plain);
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

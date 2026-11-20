package com.ccr.web.auth;

import com.ccr.web.AuthService;
import com.ccr.web.notify.NotifyEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 403 统一留痕。
 *
 * <p><b>为什么必须是全局 advice，而不是在每个 Controller 的 requireXxx 里写一行</b>：
 * 平台有十几个 Controller、几十个受保护入口。逐处写审计必然漏 ——
 * 而「谁在什么时候试图做什么被拒了」恰恰是安全审计里唯一事后补不回来的信息
 * （拒绝没有副作用，所以数据本身不留痕）。一处 advice 覆盖全部端点。
 *
 * <p><b>为什么只拦 403，不拦 401</b>：401 是「没登录」，未登录用户没有身份可记，
 * 每次过期会话都记一条会把审计表刷满，反而淹没真正的越权尝试。
 *
 * <p><b>为什么保留 Spring 默认错误体的字段</b>：本应用的
 * {@code server.error.include-message=always} 已让前端依赖响应体里的
 * {@code message}。若这里只回 {@code {message}}，页面里所有「读 timestamp/status」
 * 的兜底逻辑会静默失效。故手工补齐默认字段，形状与 {@code DefaultErrorAttributes} 一致。
 */
@RestControllerAdvice
public class DeniedAuditAdvice {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

    /**
     * 同一账号同一入口 10 分钟内被拒 {@value #DENY_THRESHOLD} 次才告警。
     *
     * <p><b>为什么是阈值而不是每次 403 都发</b>：正常角色错配（只读账号点了导出、
     * 非成员点了工作台）也会 403。每次报的话，管理员一周之内就会把这条规则关掉 ——
     * 那等于没做。而"同一个人反复撞同一个入口"才是值得看一眼的信号：
     * 要么是权限配错了（他本该能做这件事），要么是有人在试。
     */
    static final int DENY_THRESHOLD = 5;

    /** 滑动窗口长度：10 分钟 */
    static final long DENY_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * 窗口条数上限。
     *
     * <p>被人用脚本刷不同路径时，{@code user|path} 的键会无限增长。
     * 超过上限直接清空：丢几个窗口最多漏报一次，内存被顶爆是整站不可用。
     */
    static final int WINDOW_MAX_KEYS = 5000;

    /** 滑动窗口：{@code 登录名|路径} → 窗口内的被拒时刻（毫秒） */
    private static final Map<String, Deque<Long>> WINDOW = new ConcurrentHashMap<>();

    private final AuditService audit;
    private final NotifyEngine notifyEngine;

    public DeniedAuditAdvice(AuditService audit, NotifyEngine notifyEngine) {
        this.audit = audit;
        this.notifyEngine = notifyEngine;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handle(ResponseStatusException e,
                                                      HttpServletRequest req) {
        int code = e.getStatusCode().value();
        HttpStatus status = HttpStatus.resolve(code);
        String reason = status == null ? "Error" : status.getReasonPhrase();
        // 正文优先用异常自带的 reason（各 Controller 会写清「当前角色：只读」这类信息），
        // 没有才退回状态码的标准描述
        String message = e.getReason() != null && !e.getReason().isBlank()
                ? e.getReason() : reason;

        if (code == HttpStatus.FORBIDDEN.value()) {
            recordDenied(req, message);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", LocalDateTime.now().format(STAMP));
        body.put("status", code);
        body.put("error", reason);
        body.put("message", message);
        body.put("path", req.getRequestURI());
        return ResponseEntity.status(code).body(body);
    }

    /**
     * 写一条 {@code ACCESS_DENIED / DENIED} 审计。
     *
     * <p>整块 try/catch：审计表写不进去时，<b>403 本身必须照常返回</b>。
     * 若让审计异常冒出去，一次「审计表满/只读」就会把「越权被拒」变成「500」，
     * 前端看到的是系统坏了，而不是权限不足——那会让真正的越权尝试更容易被忽略。
     */
    private void recordDenied(HttpServletRequest req, String message) {
        try {
            Object attr = req.getAttribute("ccr.session");
            String user = "anonymous";
            String role = "VIEWER";
            if (attr instanceof AuthService.Session s) {
                user = s.user();
                role = s.role();
            }
            // target_type 用 HTTP 方法，target_code 用路径：
            // 「谁在哪个入口被拒」两个字段就能拼出来，不必再开一张表
            audit.write(user, role, "ACCESS_DENIED", safeMethod(req), safePath(req),
                    truncate(message, 500), clientIp(req), "DENIED");
            // 审计之后再看要不要告警。两步都在同一个 try 里：
            // 告警失败同样不许影响 403 的返回（纪律与审计一致）。
            maybeAlert(user, role, req);
        } catch (Exception ignored) {
            // 见方法注释：审计失败不许影响 403 的返回
        }
    }

    /**
     * 滑动窗口计数，达阈值才发一条越权告警。
     *
     * <p><b>key 用「账号|路径」</b>：同一个人反复撞同一个入口才可疑；
     * 跨入口各撞一次属于乱点，不构成信号。
     *
     * <p><b>报完立即清空该 key</b>：持续攻击时每 10 分钟只报一次，
     * 而不是第 5、6、7…次各报一条 —— 后者等于用告警本身做成新的噪音源。
     *
     * <p>整块在 {@link #recordDenied} 的 try 内：通知引擎内部已全包，
     * 这里是第二道防线。
     */
    private void maybeAlert(String user, String role, HttpServletRequest req) {
        if (notifyEngine == null) {
            return;
        }
        String path = safePath(req);
        String key = user + "|" + path;
        long now = System.currentTimeMillis();
        if (WINDOW.size() > WINDOW_MAX_KEYS) {
            WINDOW.clear();
        }
        Deque<Long> window = WINDOW.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        synchronized (window) {
            long from = now - DENY_WINDOW_MS;
            while (!window.isEmpty() && window.peekFirst() < from) {
                window.pollFirst();
            }
            window.addLast(now);
            if (window.size() < DENY_THRESHOLD) {
                return;
            }
            window.clear();
        }
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("bizType", "SECURITY");
        // bizCode 固定到「账号|路径」：同一入口持续被撞时，规则那层 60 分钟去重
        // 还能再挡一次，两道防线不冲突
        ctx.put("bizCode", "DENIED:" + key);
        ctx.put("user", user);
        ctx.put("role", role);
        ctx.put("path", path);
        ctx.put("method", safeMethod(req));
        ctx.put("count", DENY_THRESHOLD);
        ctx.put("actor", "system");
        notifyEngine.emit("ACCESS_DENIED", ctx);
    }

    private static String safeMethod(HttpServletRequest req) {
        String m = req.getMethod();
        return m == null ? "HTTP" : m.toUpperCase(java.util.Locale.ROOT);
    }

    private static String safePath(HttpServletRequest req) {
        String p = req.getRequestURI();
        return p == null ? "-" : truncate(p, 200);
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

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}

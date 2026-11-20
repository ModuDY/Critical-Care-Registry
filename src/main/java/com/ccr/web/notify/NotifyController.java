package com.ccr.web.notify;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通知与提醒接口。
 *
 * <p><b>三级权限</b>：
 * <ul>
 *   <li>读自己的通知、标记已读、删除自己的通知 —— 任何登录用户；</li>
 *   <li>手工发通知 —— PI 及以上（要通知课题组，不必惊动管理员）；</li>
 *   <li>提醒规则与通道配置 —— 仅 ADMIN。通道里有网关地址与凭证掩码，
 *       规则决定了「什么情况会往外发短信」，这两件事不能下放。</li>
 * </ul>
 *
 * <p><b>预览接口也是写权限</b>：它虽然只读不写，但返回的是完整报文与
 * 占位符变量（含 operator / visitorIp 这类内部字段）。让任意账号都能取到
 * 一份「本院短信平台报文长什么样」，等于把对接方式公开。
 */
@RestController
@RequestMapping("/api/notify")
public class NotifyController {

    private final AuthService auth;
    private final NotifyService notify;
    private final NotifyPrefService prefService;
    private final NotifyEngine engine;
    private final AuditService audit;

    public NotifyController(AuthService auth, NotifyService notify, NotifyPrefService prefService,
                           NotifyEngine engine, AuditService audit) {
        this.auth = auth;
        this.notify = notify;
        this.prefService = prefService;
        this.engine = engine;
        this.audit = audit;
    }

    // ---------------- 站内通知 ----------------

    @GetMapping("/messages")
    public Map<String, Object> messages(@RequestParam(defaultValue = "0") int unread,
                                        @RequestParam(defaultValue = "") String keyword,
                                        HttpServletRequest req) {
        AuthService.Session s = session(req);
        return notify.listMessages(s.user(), unread == 1, keyword);
    }

    @PostMapping("/messages")
    public Map<String, Object> send(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireWriter(req);
        Map<String, Object> r = notify.createMessage(body, s.user());
        audit.write(s.user(), s.role(), "NOTIFY_SEND", "notify",
                String.valueOf(body.get("receiver")), String.valueOf(body.get("title")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PutMapping("/messages/{id}/read")
    public Map<String, Object> markRead(@PathVariable long id,
                                        @RequestParam(defaultValue = "1") int read,
                                        HttpServletRequest req) {
        AuthService.Session s = session(req);
        return notify.markRead(id, s.user(), read == 1);
    }

    @PostMapping("/messages/read-all")
    public Map<String, Object> markAllRead(HttpServletRequest req) {
        AuthService.Session s = session(req);
        return notify.markAllRead(s.user());
    }

    @DeleteMapping("/messages/{id}")
    public Map<String, Object> deleteMessage(@PathVariable long id, HttpServletRequest req) {
        AuthService.Session s = session(req);
        return notify.deleteMessage(id, s.user());
    }

    // ---------------- 回执 ----------------

    /**
     * 确认一条 URGENT 通知。
     *
     * <p>权限只到"自己"：SQL 的 WHERE 里带 {@code receiver = 当前用户}，
     * 不需要额外判角色 —— 管理员也不能替别人确认，那会让回执失去意义。
     */
    @PostMapping("/{id}/ack")
    public Map<String, Object> ack(@PathVariable long id, HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> r = notify.ack(id, s.user());
        audit.write(s.user(), s.role(), "NOTIFY_ACK", "notify-message", String.valueOf(id),
                String.valueOf(r.get("ackTime")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    /** 「为什么我没收到短信」的查询入口：四态 + 原因，只看自己的 */
    @GetMapping("/deliveries")
    public Map<String, Object> deliveries(@RequestParam(defaultValue = "") String bizCode,
                                          @RequestParam(defaultValue = "") String msgCode,
                                          HttpServletRequest req) {
        AuthService.Session s = session(req);
        return notify.listDeliveries(s.user(), bizCode, msgCode);
    }

    // ---------------- 个人偏好 ----------------

    @GetMapping("/prefs")
    public Map<String, Object> prefs(HttpServletRequest req) {
        AuthService.Session s = session(req);
        return prefService.get(s.user());
    }

    /**
     * 保存个人偏好。
     *
     * <p>不接收 {@code siteEnabled}：站内信是留痕底线。传上来也忽略，
     * 而不是报错 —— 报错会让前端"顺手带上整表单"的提交方式失效。
     */
    @PutMapping("/prefs")
    public Map<String, Object> savePrefs(@RequestBody Map<String, Object> body,
                                         HttpServletRequest req) {
        AuthService.Session s = session(req);
        Map<String, Object> r = prefService.save(s.user(), body, s.user());
        audit.write(s.user(), s.role(), "NOTIFY_PREF_SAVE", "notify-pref", s.user(),
                "短信=" + body.get("smsEnabled") + " 邮件=" + body.get("emailEnabled")
                        + " 下限=" + body.get("minLevel"),
                clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    // ---------------- 演示触发 ----------------

    /**
     * 手工触发一次事件（仅 ADMIN）。
     *
     * <p><b>为什么需要一个"假事件"端点</b>：通知的价值在于"它会自动发"，
     * 而真实事件要等出包/抽取跑完 —— 现场演示时不可能为了证明通知能用
     * 就跑一次二十分钟的 ETL。这个端点只做一件事：拿一个事件类型 + 一份
     * 造出来的上下文，走<b>完全真实</b>的规则匹配/去重/偏好/投递链路。
     *
     * <p>它不绕过任何判断：去重照算、偏好照过滤、联系方式照缺 ——
     * 否则演示出来的"能发"是假的。
     */
    @PostMapping("/emit-test")
    public Map<String, Object> emitTest(@RequestBody Map<String, Object> body,
                                        HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        String eventType = body == null ? null : String.valueOf(body.get("eventType"));
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        if (body != null) {
            body.forEach((k, v) -> {
                if (!"eventType".equals(k)) {
                    ctx.put(k, v);
                }
            });
        }
        // 未传 bizCode 时造一个：去重要靠它，空 bizCode 会让去重静默失效
        Object bizCode = ctx.get("bizCode");
        if (bizCode == null || String.valueOf(bizCode).isBlank()) {
            ctx.put("bizCode", "TEST-" + System.currentTimeMillis());
        }
        if (!ctx.containsKey("bizType")) {
            ctx.put("bizType", "SYSTEM");
        }
        ctx.put("actor", s.user());
        Map<String, Object> r = engine.emit(eventType, ctx);
        audit.write(s.user(), s.role(), "NOTIFY_EMIT_TEST", "notify-engine", String.valueOf(eventType),
                "rules=" + r.get("rules") + " receivers=" + r.get("receivers")
                        + " site=" + r.get("site") + " sms=" + r.get("sms")
                        + " skipped=" + r.get("skipped") + " failed=" + r.get("failed"),
                clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? AuditService.SUCCESS : AuditService.FAILED);
        return r;
    }

    // ---------------- 提醒规则 ----------------

    @GetMapping("/rules")
    public Map<String, Object> rules(HttpServletRequest req) {
        requireAdmin(req);
        return notify.listRules();
    }

    @PostMapping("/rules")
    public Map<String, Object> saveRule(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = notify.saveRule(body, s.user());
        audit.write(s.user(), s.role(), "NOTIFY_RULE_SAVE", "notify-rule",
                String.valueOf(r.get("ruleCode")), String.valueOf(body.get("ruleName")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PutMapping("/rules/{code}/enabled")
    public Map<String, Object> toggleRule(@PathVariable String code,
                                          @RequestParam int enabled,
                                          HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = notify.toggleRule(code, enabled == 1);
        audit.write(s.user(), s.role(), "NOTIFY_RULE_TOGGLE", "notify-rule", code,
                enabled == 1 ? "启用" : "停用", clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @DeleteMapping("/rules/{code}")
    public Map<String, Object> deleteRule(@PathVariable String code, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = notify.deleteRule(code);
        audit.write(s.user(), s.role(), "NOTIFY_RULE_DELETE", "notify-rule", code, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 通道 ----------------

    @GetMapping("/channels")
    public Map<String, Object> channels(HttpServletRequest req) {
        requireAdmin(req);
        return notify.listChannels();
    }

    @PutMapping("/channels/{code}")
    public Map<String, Object> saveChannel(@PathVariable String code,
                                           @RequestBody Map<String, Object> body,
                                           HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = notify.saveChannel(code, body, s.user());
        audit.write(s.user(), s.role(), "NOTIFY_CHANNEL_SAVE", "notify-channel", code,
                String.valueOf(body.get("endpoint")), clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    /**
     * 报文渲染预览（演练，不外发）。
     *
     * <p>请求体里可带自定义变量，但只作为渲染输入，不会被存库 ——
     * 「试一下换个手机号长什么样」不该在库里留下痕迹。
     */
    @PostMapping("/channels/{code}/preview")
    public Map<String, Object> preview(@PathVariable String code,
                                       @RequestBody(required = false) Map<String, String> vars,
                                       HttpServletRequest req) {
        requireAdmin(req);
        return notify.preview(code, vars);
    }

    /**
     * 通知链路健康度：哪些事件已接线但没有任何启用规则（ADMIN）。
     *
     * <p><b>为什么需要这个接口</b>：{@code NotifyEngine.emit} 在
     * {@code rules.isEmpty()} 时只写一句 note 就返回 —— 调用点接好了线、接口 200、
     * 任务状态也对，就是没人收到通知。验收前一天跑一次这里，就能看出
     * 「出包失败会不会真的有人收到」，不必等到出事才发现。
     *
     * <p>返回 {@code missingRules}（已接线无规则，排除 ETL_DONE 这类
     * 故意不报的）与 {@code rulesByEvent}（每种事件几条启用规则）。
     * 规则表不可读时 {@code degraded=true} + {@code note}，HTTP 仍 200 ——
     * 自检本身坏掉不该表现成"通知系统坏了"。
     */
    @GetMapping("/health")
    public Map<String, Object> health(HttpServletRequest req) {
        requireAdmin(req);
        return engine.ruleCoverage();
    }

    // ---------------- 鉴权 ----------------

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.USER_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "该操作限管理员。当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }

    private AuthService.Session requireWriter(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.PROJECT_WRITE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "发通知限管理员或首席研究员。当前角色：" + RolePolicy.label(s.role()));
        }
        return s;
    }

    private AuthService.Session session(HttpServletRequest req) {
        Object attr = req.getAttribute("ccr.session");
        if (!(attr instanceof AuthService.Session s)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        return s;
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

    /** 供前端渲染下拉：事件类型字典 */
    @GetMapping("/event-types")
    public Map<String, Object> eventTypes() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventTypes", NotifyService.EVENT_TYPES);
        return m;
    }
}

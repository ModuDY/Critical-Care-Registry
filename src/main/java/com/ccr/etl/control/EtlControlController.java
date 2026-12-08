package com.ccr.etl.control;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * ETL 运行控制接口：暂停 / 恢复 / 任务级启停。
 *
 * <p><b>全部限 ADMIN</b>：这些动作决定「夜里那份数据更新跑不跑」。
 * 让 RA 也能暂停，等于让「某个人今天不想等」变成「全科数据停止更新」，
 * 而界面上的表现只是少了一天数据。用 {@link RolePolicy.Capability#ETL_RUN}
 * 判定（该能力目前只有 ADMIN 为真）。
 *
 * <p><b>为什么每个写操作都记审计</b>：暂停/停用会留下「某几天的数据没更新」
 * 这种事后无法从数据本身看出来的痕迹。审计是唯一能回答
 * 「11 月 20 日的 ETL 为什么没跑」的地方。
 */
@RestController
@RequestMapping("/api/etl")
public class EtlControlController {

    private final EtlControlService control;
    private final AuditService audit;

    public EtlControlController(EtlControlService control, AuditService audit) {
        this.control = control;
        this.audit = audit;
    }

    /** 控制页清单：代码里的通道 ∪ 库里的配置行，DB 无行补默认值 */
    @GetMapping("/control")
    public Map<String, Object> list(HttpServletRequest req) {
        requireAdmin(req);
        return control.listTasks();
    }

    /**
     * 通道依赖图：节点 = 已注册通道，边 = 代码里声明的前置依赖。
     *
     * <p>拓扑来自处理器本身（与调度器前置闸门同一份事实），不查库，
     * 库不可读时依赖视图仍能渲染——排障时恰恰最需要它。
     */
    @GetMapping("/graph")
    public Map<String, Object> graph(HttpServletRequest req) {
        requireAdmin(req);
        return control.graph();
    }

    /**
     * 暂停一个通道。
     *
     * <p>请求体 {@code {taskCode, reason?}}。{@code reason} 会写进任务表的
     * {@code last_error}，让「这条任务为什么没跑」在页面上直接可见，
     * 而不必去 grep 审计日志。
     *
     * <p><b>字段名</b>：正确字段是 {@code reason}。为兼容把 {@code remark} 当
     * 同义词传的调用方（此前这种传法会被静默忽略：返回 {@code ok:true}，
     * 但 {@code reason} 落库为 NULL），这里一并接受 {@code remark}。
     * 两者都传时以 {@code reason} 为准。
     */
    @PostMapping("/pause")
    public Map<String, Object> pause(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        String taskCode = body == null ? null : str(body.get("taskCode"));
        String reason = body == null ? null : str(body.get("reason"));
        if ((reason == null || reason.isBlank()) && body != null) {
            reason = str(body.get("remark"));
        }
        Map<String, Object> r = control.pause(taskCode, reason, s.user());
        audit.write(s.user(), s.role(), "ETL_PAUSE", "etl-task", taskCode, reason,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PostMapping("/resume")
    public Map<String, Object> resume(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        String taskCode = body == null ? null : str(body.get("taskCode"));
        Map<String, Object> r = control.resume(taskCode, s.user());
        audit.write(s.user(), s.role(), "ETL_RESUME", "etl-task", taskCode, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PostMapping("/control/global")
    public Map<String, Object> global(@RequestParam boolean paused, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> result = control.setGlobalPaused(paused, s.user());
        audit.write(s.user(), s.role(), paused ? "ETL_PAUSE" : "ETL_RESUME", "etl-task",
                EtlControlService.GLOBAL_CODE, null, clientIp(req),
                Boolean.TRUE.equals(result.get("ok")) ? "SUCCESS" : "FAILED");
        return result;
    }

    /**
     * 任务级启停。
     *
     * <p>{@code enabled=0} 停用：不再登记新批次，历史与统计全留。
     * 与「暂停」的区别写在 {@link EtlControlService} 的类注释里。
     *
     * <p><b>为什么 {@code enabled} 必须是 query 参数、且缺参报 400</b>：
     * 这个开关只有两个方向，猜错方向比报错危险得多。此前写成
     * {@code @RequestParam(defaultValue = "1")}，调用方把 {@code {"enabled":0}}
     * 放在 body 里时查询参数根本取不到，默认值 1 生效 —— 于是「停用」被执行成
     * 「启用」，还返回 {@code ok:true}。这种静默反向操作不会有任何人发现，
     * 直到某天问「这条通道为什么还在跑」。宁可直接给一个明确的 400。
     */
    @PostMapping("/tasks/{code}/toggle")
    public Map<String, Object> toggle(@PathVariable String code,
                                      @RequestParam(required = false) String enabled,
                                      HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        if (enabled == null || enabled.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "参数 enabled 必填（0=停用 / 1=启用），且必须放在 query string 上"
                            + "（body 里的同名字段会被忽略）");
        }
        String flag = "0".equals(enabled.trim()) ? "0" : "1";
        Map<String, Object> r = control.toggle(code, flag, s.user());
        audit.write(s.user(), s.role(), "ETL_TASK_TOGGLE", "etl-task", code,
                "enabled=" + flag, clientIp(req),
                Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    // ---------------- 鉴权 ----------------

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.ETL_RUN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "ETL 运行控制限管理员。当前角色：" + RolePolicy.label(s.role()));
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

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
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
}

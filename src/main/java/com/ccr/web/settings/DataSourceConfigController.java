package com.ccr.web.settings;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.RolePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 多数据库配置接口。
 *
 * <p><b>为什么限 ADMIN</b>：这里有全院数据库的地址、端口、库名与账号。
 * 能读这张表的人等于拿到了一份内网拓扑，能写的人等于能让未来的抽取指向
 * 任意一台机器。LIMITED 都不够，只给管理员。
 *
 * <p><b>为什么「检测」是 POST 而不是 GET</b>：它接收一整份草稿配置
 * （可能是还没保存的表单），请求体里有连接串。用 GET 就得把连接串塞进
 * query string，而那会被网关访问日志原样记下来。
 */
@RestController
@RequestMapping("/api/settings")
public class DataSourceConfigController {

    private final AuthService auth;
    private final DataSourceConfigService configs;
    private final AuditService audit;

    public DataSourceConfigController(AuthService auth, DataSourceConfigService configs,
                                      AuditService audit) {
        this.auth = auth;
        this.configs = configs;
        this.audit = audit;
    }

    @GetMapping("/datasources")
    public Map<String, Object> list(HttpServletRequest req) {
        requireAdmin(req);
        return configs.list();
    }

    @PostMapping("/datasources")
    public Map<String, Object> save(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = configs.save(body, s.user());
        audit.write(s.user(), s.role(), "DATASOURCE_SAVE", "datasource",
                String.valueOf(r.get("dsCode")), String.valueOf(body.get("dbType")),
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    @PostMapping("/datasources/check")
    public Map<String, Object> check(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        requireAdmin(req);
        return configs.checkDraft(body);
    }

    @DeleteMapping("/datasources/{code}")
    public Map<String, Object> delete(@PathVariable String code, HttpServletRequest req) {
        AuthService.Session s = requireAdmin(req);
        Map<String, Object> r = configs.delete(code);
        audit.write(s.user(), s.role(), "DATASOURCE_DELETE", "datasource", code, null,
                clientIp(req), Boolean.TRUE.equals(r.get("ok")) ? "SUCCESS" : "FAILED");
        return r;
    }

    private AuthService.Session requireAdmin(HttpServletRequest req) {
        AuthService.Session s = session(req);
        if (!RolePolicy.can(s.role(), RolePolicy.Capability.USER_MANAGE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "数据源配置限管理员。当前角色：" + RolePolicy.label(s.role()));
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
}

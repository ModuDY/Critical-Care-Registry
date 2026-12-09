package com.ccr.web.auth;

import com.ccr.web.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.Map;

/** 所有 HTTP 资源入口统一校验，避免新增详情、快照或分析接口时漏掉资源权限。 */
@Component
public class ResourceAccessInterceptor implements HandlerInterceptor {
    private final UserService users;

    public ResourceAccessInterceptor(UserService users) {
        this.users = users;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) {
        if (!(req.getAttribute("ccr.session") instanceof AuthService.Session session)) return true;
        String path = req.getRequestURI().substring(req.getContextPath().length());
        boolean read = "GET".equals(req.getMethod()) || "HEAD".equals(req.getMethod());
        if (!read) rejectCrossSiteWrite(req);
        String role = RolePolicy.normalize(session.role());
        if ("ENTERER".equals(role) && isAnalysis(path)) deny("数据录入员无权查看汇总分析或数据集");
        if (!path.startsWith("/api/")) return true;
        resp.setHeader("Cache-Control", "no-store");

        Object raw = req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        Map<?, ?> vars = raw instanceof Map<?, ?> map ? map : Map.of();
        if ((path.equals("/api/projects") && "POST".equals(req.getMethod())
                || path.startsWith("/api/projects/") && vars.size() == 1 && "PUT".equals(req.getMethod()))
                && !RolePolicy.can(role, RolePolicy.Capability.PROJECT_WRITE)) deny("当前角色无课题维护权限");
        if (path.startsWith("/api/projects/") && vars.get("code") instanceof String code
                && !path.contains("/entries")) {
            // 成员的管理动作由 UserController 验证 PI/CO_PI 身份。
            String level = read || path.contains("/members") ? "READ" : "EDIT";
            requireProject(session, code, level);
        }
        if (path.startsWith("/api/datasets/") && vars.get("code") instanceof String code
                && !path.endsWith("/acl")) {
            if ("DELETE".equals(req.getMethod()) && !RolePolicy.can(role, RolePolicy.Capability.DATASET_DELETE)) {
                deny("当前角色无数据集删除权限");
            }
            requireDataset(session, code, path.endsWith("/export") ? "EXPORT" : read ? "READ" : "EDIT");
        }
        // 物理表统计不等同于数据集权限；仅允许管理员查看。
        if (path.startsWith("/api/datasets/") && vars.containsKey("table") && !"ADMIN".equals(role)) {
            deny("物理表统计限管理员查看");
        }
        String project = req.getParameter("projectCode");
        if (project != null && !project.isBlank()) {
            requireProject(session, project, path.endsWith("/export") ? "EXPORT" : "READ");
        }
        String dataset = req.getParameter("datasetCode");
        if (dataset != null && !dataset.isBlank()) {
            requireDataset(session, dataset, path.startsWith("/api/packs") ? "EXPORT" : "READ");
        }
        return true;
    }

    private boolean isAnalysis(String path) {
        return path.startsWith("/api/dashboard") || path.startsWith("/api/cohort")
                || path.startsWith("/api/stats") || path.startsWith("/api/charts")
                || path.startsWith("/api/visualize") || path.startsWith("/api/datasets")
                || path.startsWith("/api/packs") || path.startsWith("/api/variables")
                || path.startsWith("/api/quality") || path.startsWith("/api/lineage");
    }

    public void requireProject(AuthService.Session s, String code, String level) {
        if (!UserService.atLeast(users.projectAccess(code, s.user(), s.role()), level)) {
            deny("无权访问该课题，所需权限：" + level);
        }
    }

    public void requireDataset(AuthService.Session s, String code, String level) {
        if ("EXPORT".equals(level) && !RolePolicy.can(s.role(), RolePolicy.Capability.EXPORT)) {
            deny("当前角色无数据导出权限");
        }
        if (!UserService.atLeast(users.datasetAccess(code, s.user(), s.role()), level)) {
            deny("无权访问该数据集，所需权限：" + level);
        }
    }

    private static void rejectCrossSiteWrite(HttpServletRequest req) {
        if ("cross-site".equalsIgnoreCase(req.getHeader("Sec-Fetch-Site"))) deny("拒绝跨站写入请求");
        String origin = req.getHeader("Origin");
        if (origin == null) return; // 非浏览器客户端没有 Origin，由会话身份与资源权限继续校验。
        try {
            URI value = URI.create(origin);
            URI target = URI.create(req.getRequestURL().toString());
            if (!java.util.Objects.equals(value.getScheme(), target.getScheme())
                    || !java.util.Objects.equals(value.getHost(), target.getHost())
                    || port(value) != port(target)) deny("拒绝跨源写入请求");
        } catch (IllegalArgumentException e) {
            deny("请求来源不合法");
        }
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static void deny(String message) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
    }
}

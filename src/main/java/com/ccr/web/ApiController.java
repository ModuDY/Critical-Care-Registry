package com.ccr.web;

import com.ccr.config.DeploymentProperties;
import org.springframework.web.bind.annotation.*;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 页面数据接口。
 * <p>
 * 除 {@code /api/settings/runtime} 外，全部返回占位数据并显式标注
 * {@code placeholder: true}。调用方不得把占位数据当作真实统计结果。
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    private final AuthService auth;
    private final DeploymentProperties deploy;

    public ApiController(AuthService auth, DeploymentProperties deploy) {
        this.auth = auth;
        this.deploy = deploy;
    }

    @GetMapping("/dashboard/kpis")
    public Map<String, Object> kpis() {
        return PlaceholderData.kpis();
    }

    /** 首页趋势图：近 7 日入 ICU 人数 */
    @GetMapping("/dashboard/trend")
    public Map<String, Object> trend() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", true);
        m.put("labels", new String[]{"03-02", "03-05", "03-08", "03-11", "03-15", "03-18", "03-21"});
        m.put("values", new int[]{12, 9, 14, 11, 8, 13, 10});
        return m;
    }

    @GetMapping("/cohort")
    public Map<String, Object> cohort(@RequestParam(defaultValue = "") String q) {
        if (q == null || q.isBlank()) {
            return PlaceholderData.cohortRows();
        }
        // 简单过滤：验证前后端参数传递链路是通的
        Map<String, Object> all = PlaceholderData.cohortRows();
        @SuppressWarnings("unchecked")
        var rows = (java.util.List<Map<String, Object>>) all.get("rows");
        var filtered = rows.stream()
                .filter(r -> r.values().stream()
                        .anyMatch(v -> String.valueOf(v).contains(q)))
                .toList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", true);
        m.put("total", filtered.size());
        m.put("rows", filtered);
        return m;
    }

    @GetMapping("/variables")
    public Map<String, Object> variables() {
        return PlaceholderData.variables();
    }

    @GetMapping("/projects")
    public Map<String, Object> projects() {
        return PlaceholderData.projects();
    }

    @GetMapping("/quality")
    public Map<String, Object> quality() {
        return PlaceholderData.quality();
    }

    /** 运行态信息：真实值，用于验证部署形态配置已生效 */
    @GetMapping("/settings/runtime")
    public Map<String, Object> runtime() {
        long uptime = ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        return PlaceholderData.runtime(
                deploy.getMode().name(),
                RuntimeDialect.current(),
                uptime,
                auth.activeSessions());
    }

    /** 健康自检：供测试断言「服务真能用，不只是端口通」 */
    @GetMapping("/ping")
    public Map<String, Object> ping() {
        return Map.of("ok", true, "uptimeSeconds",
                ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
    }
}

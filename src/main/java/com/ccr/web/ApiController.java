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
    private final ResearchQueryService query;

    public ApiController(AuthService auth, DeploymentProperties deploy,
                         ResearchQueryService query) {
        this.auth = auth;
        this.deploy = deploy;
        this.query = query;
    }

    @GetMapping("/dashboard/kpis")
    public Map<String, Object> kpis() {
        return query.kpis();
    }

    /** 首页趋势图：按月聚合真实入科数（原先硬编码 7 个点） */
    @GetMapping("/dashboard/trend")
    public Map<String, Object> trend() {
        return query.trend();
    }

    @GetMapping("/cohort")
    public Map<String, Object> cohort(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "100") int limit) {
        return query.cohort(q, limit);
    }

    @GetMapping("/variables")
    public Map<String, Object> variables() {
        return query.variables();
    }

    @GetMapping("/projects")
    public Map<String, Object> projects() {
        return PlaceholderData.projects();
    }

    @GetMapping("/quality")
    public Map<String, Object> quality() {
        return query.quality();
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

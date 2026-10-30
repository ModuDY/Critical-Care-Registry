package com.ccr.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 页面路由。
 * <p>
 * 使用 Thymeleaf 之外的方案：直接转发静态 HTML，页面数据全部由前端调 {@code /api}。
 * 这样前端产物与后端解耦，也符合单容器「静态资源由内嵌 Web 容器托管」的约定（§16.1.1）。
 * <p>
 * 登录校验由 {@link AuthInterceptor} 统一处理，这里不重复判断。
 */
@Controller
public class PageController {

    @GetMapping({"/", "/index.html"})
    public String root() {
        return "redirect:/app/dashboard";
    }

    @GetMapping("/app/dashboard")
    public String dashboard() {
        return "forward:/app/dashboard.html";
    }

    @GetMapping("/app/cohort")
    public String cohort() {
        return "forward:/app/cohort.html";
    }

    @GetMapping("/app/datasets")
    public String datasets() {
        return "forward:/app/datasets.html";
    }

    @GetMapping("/app/variables")
    public String variables() {
        return "forward:/app/variables.html";
    }

    @GetMapping("/app/projects")
    public String projects() {
        return "forward:/app/projects.html";
    }

    @GetMapping("/app/quality")
    public String quality() {
        return "forward:/app/quality.html";
    }

    @GetMapping("/app/settings")
    public String settings() {
        return "forward:/app/settings.html";
    }
}

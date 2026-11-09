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

    /**
     * 课题工作台。
     *
     * <p>{@code 6deb1e3} 提交了页面文件却没提交这条路由，
     * 于是 workspace.html 在库里、界面上的入口点进去是 404。
     */
    @GetMapping("/app/workspace")
    public String workspace() {
        return "forward:/app/workspace.html";
    }

    /**
     * 基线表 Table 1。
     * <p>单独成页而不塞进队列页：队列页回答「哪些人进了队列」，
     * 这张表回答「这批人是什么样的」。同一份 filter 下会反复切换分组变量
     * （按结局、按性别、按病区），挤在队列页会让筛选表单与统计表互相挤压。
     * <p>接口在 {@code /api/stats} 下而非 {@code /api/cohort}，
     * 路径与页面归属保持一致。
     */
    @GetMapping("/app/baseline")
    public String baseline() {
        return "forward:/app/baseline.html";
    }

    /**
     * 科研图表。
     * <p>单独成页而不挂在基线表下：Table 1 是「这批人各变量的组间比较」，
     * 图表是「整体构成是什么样的」。前者按变量逐行读，后者按图形整体读，
     * 两种阅读方式放在一页会让读者不知道该看哪。
     * <p>接口在 {@code /api/charts} 下，不接受队列筛选——本版三张图是全院口径。
     */
    @GetMapping("/app/charts")
    public String charts() {
        return "forward:/app/charts.html";
    }

    @GetMapping("/app/quality")
    public String quality() {
        return "forward:/app/quality.html";
    }

    /**
     * ETL 任务运维页。
     * <p>单独成页而不是塞进「数据质量」：它回答的是「数据为什么没更新」，
     * 与「数据质量好不好」是两件事。合在一起会让排障时先看到一堆质量指标，
     * 才找到那条 failed 的任务。
     */
    @GetMapping("/app/etl")
    public String etl() {
        return "forward:/app/etl.html";
    }

    @GetMapping("/app/settings")
    public String settings() {
        return "forward:/app/settings.html";
    }

    /**
     * 研究包：出包任务与历史包。
     * <p>单独成页而不并入数据集页：数据集页回答「哪些宽表已就绪」，
     * 这一页回答「哪一次外发出了什么、现在还在不在」。后者是一次外发的结果，
     * 而数据集只是它的输入之一；两者混排会让「数据集有问题」与
     * 「这份包已无法复现」看起来像同一类事。
     */
    @GetMapping("/app/pack")
    public String pack() {
        return "forward:/app/pack.html";
    }
}

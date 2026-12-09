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

    @GetMapping("/app/entry")
    public String entry() {
        return "forward:/app/entry.html";
    }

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
     * 研究路径：一次研究要从头走到尾的七步，以及每一步该留下什么。
     *
     * <p><b>为什么单独成页，而不是扩进课题工作台：</b>工作台回答「这个课题下一步做什么」，
     * 前提是<b>已经有一个课题</b>；而「流程不清晰」的实际发生时刻，往往是在建课题之前——
     * 此时五个功能页彼此无关，用户手里没有任何可以串联它们的线索。
     * 两条讯息的对象不同：一条对「已有的课题」，一条对「还不知道该先做什么的人」。
     *
     * <p><b>为什么导航放在「选题」组首位：</b>底层流程的起点是它。若放在末尾，
     * 用户要先经过三页能力入口才看到说明，等于把说明书放在书架最后一格。
     */
    @GetMapping("/app/guide")
    public String guide() {
        return "forward:/app/guide.html";
    }

    /**
     * 课题工作台：一个课题的五步研究流程。
     * <p>
     * 单独成页而不扩进课题列表：列表回答「有哪些课题、各自到哪了」，
     * 这一页回答「这个课题下一步该做什么」。此前平台只有前者——
     * 新建课题保存后回到列表就没有下一步，等于把「科研该怎么做」
     * 全部留给用户自己判断，而七个功能页与课题之间没有任何关联字段。
     * <p>
     * 课题编码由前端从 {@code ?code=} 取，页面本身不含服务端渲染。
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

    /**
     * 自助绘图：选字段画柱状、折线、散点、饼图。
     *
     * <p>与 {@code /app/charts} 的区别：那里是"平台定好的三张图"，
     * 这里是"用户自己选字段、自己挑图型"。前者回答"整体构成是什么样的"，
     * 后者回答"我想看这两个变量之间的关系"。同属图表入口，但前者只需读，
     * 后者要配字段与口径，合在一页会让"读结论"与"配图表"互相打断。
     *
     * <p>接口在 {@code /api/visualize} 下（{@code VisualizeController}）。
     */
    @GetMapping("/app/visualize")
    public String visualize() {
        return "forward:/app/visualize.html";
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

    @GetMapping("/app/gateway")
    public String gateway() {
        return "forward:/app/gateway.html";
    }

    /**
     * 血缘视图：数据从源系统到研究变量的全链路。
     * <p>与 ETL 页的依赖视图互补——依赖讲「执行顺序与失败传播」，
     * 血缘讲「数据从哪来到哪去」。分开成页：血缘图五十个节点起，
     * 塞进 ETL 页会让排障的人在任务列表里翻半天才找到图。
     */
    @GetMapping("/app/lineage")
    public String lineage() {
        return "redirect:/app/gateway?view=lineage";
    }

    @GetMapping("/app/settings")
    public String settings() {
        return "forward:/app/settings.html";
    }

    /**
     * 文献检索：离线文献库的检索与排序。
     *
     * <p>页面本身不判角色（与其余页面一致）：检索对任何登录用户开放，
     * 导入只对 ADMIN 开放，两者都由 {@code /api/literature/*} 统一回答
     * 403。页面里把上传区块对非管理员整体隐藏，那是体验不是安全边界。
     *
     * <p><b>为什么单独成页而不挂进「科研主题」</b>：主题回答「我们科在做什么
     * 方向」，文献回答「别人写过什么」。前者是内部组织，后者是外部参照，
     * 合成一页会让「我们没做过」与「别人没写过」看起来是同一件事。
     */
    @GetMapping("/app/literature")
    public String literature() {
        return "forward:/app/literature.html";
    }

    /**
     * 科研主题：树、标签、跨项目成果。
     *
     * <p>独立成页而不并入课题列表：课题列表回答「有哪些课题、各到哪一步」，
     * 这一页回答「我们科在做什么方向、这些方向产出了什么」。主题是课题
     * 上面的一层，两者不是同一个问题的两个视图。
     */
    @GetMapping("/app/topics")
    public String topics() {
        return "forward:/app/topics.html";
    }

    /**
     * 通知与提醒：收件箱、提醒规则、通知通道。
     *
     * <p>三个页签放在一页而不是三页：它们的改动往往连着做 ——
     * 改了规则就想立刻看通道配没配，配了通道就想发一条试试。
     * 分成三个左侧入口会让这条路径变成三次页面跳转。
     */
    @GetMapping("/app/notify")
    public String notifyPage() {
        return "forward:/app/notify.html";
    }

    /**
     * 用户与权限：账号、课题成员、数据集授权、操作审计。
     *
     * <p>页面本身不判角色（与其余页面一致），由 {@code /api/users} 等端点
     * 统一返回 403。侧栏入口对非管理员隐藏，但那只是体验，不是安全边界。
     */
    @GetMapping("/app/admin")
    public String admin() {
        return "forward:/app/admin.html";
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

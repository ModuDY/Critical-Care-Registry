package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 导航项 · 页面路由 · 页面文件三者的完整性守卫。
 *
 * <p><b>为什么需要这条测试：</b>一处入口要成立需要三样东西同时存在——
 * 侧栏导航里的一项（{@code js/app.js} 的 {@code CCR.NAV}）、
 * 一个转发路由（{@code PageController}）、一个页面文件（{@code static/app/*.html}）。
 * 三者缺任何一个，症状都<b>不一样</b>，而且都不报错：
 * <ul>
 *   <li>有导航无路由 —— 点进去 404，看起来像服务没部署好</li>
 *   <li>有路由无文件 —— {@code forward} 到不存在的资源，返回 404 但日志里只有一行</li>
 *   <li>有文件无导航 —— 这个入口在界面上根本不存在，等于白做</li>
 * </ul>
 * 三者都是「改一处忘改另一处」的典型形态，且单测、编译、门禁<b>全部照绿</b>。
 *
 * <p>本条测试就是用来自动发现这类断链的，而不是靠人记住「加页面要改三处」。
 *
 * <p><b>为什么不写在 check-all.js：</b>那里是命名/注释/敏感信息门禁，
 * 面向仓库产物；而这条是 Web 层的内部一致性，与 {@link PageController}
 * 的改动同源，放在同一个测试包里，改路由时能第一时间看到。
 */
class PageRouteConsistencyTest {

    private static final Path APP_DIR = Path.of("src/main/resources/static/app");
    private static final Path APP_JS = Path.of("src/main/resources/static/js/app.js");
    private static final Path PAGE_CONTROLLER =
            Path.of("src/main/java/com/ccr/web/PageController.java");

    /** 导航项形如 {@code ['dashboard', '数据概览', '...']} */
    private static final Pattern NAV_ITEM =
            Pattern.compile("\\['([a-z0-9-]+)'\\s*,\\s*'");

    /** 路由形如 {@code @GetMapping("/app/dashboard")} */
    private static final Pattern ROUTE =
            Pattern.compile("@GetMapping\\(\"/app/([a-z0-9-]+)\"\\)");

    /** 转发目标形如 {@code forward:/app/dashboard.html} */
    private static final Pattern FORWARD =
            Pattern.compile("forward:/app/([a-z0-9-]+)\\.html");

    /**
     * 详情页：必须带参数才能进入，因此<b>不该</b>占用顶级导航项。
     *
     * <p>目前只有一个：{@code workspace}（课题工作台，入口是
     * {@code /app/workspace?code=PRJ-…}，从课题列表的「工作台」进）。
     *
     * <p><b>为什么不直接把它加进 CCR.NAV：</b>导航项是不带参数的链接，
     * 点进去会得到「未找到课题」。把详情页塞进主导航，用户看到的是一个
     * 点了就报错的入口——比没有这个入口更糟。
     *
     * <p><b>为什么白名单不会让本测试失效：</b>白名单里的页面必须
     * <b>真的被某个页面链接到</b>（见 {@link #linkedFromSomePage}）。
     * 所以「加了页面但忘了接入口」仍然会被抓住；只是接入方式从
     * 「进导航」变成了「从列表进」。
     */
    private static final Set<String> DETAIL_PAGES = Set.of("workspace");

    private static Set<String> navKeys() throws IOException {
        String js = Files.readString(APP_JS, StandardCharsets.UTF_8);
        Set<String> out = new LinkedHashSet<>();
        // 只在 CCR.NAV 数组区间内匹配：文件其他位置也有 ['x', 'y'] 形态的字面量，
        // 全文件扫描会把它们当成导航项。
        int start = js.indexOf("CCR.NAV = [");
        assertTrue(start >= 0, "app.js 里找不到 CCR.NAV 定义，结构已变，本测试需要同步更新");
        int end = js.indexOf("\n    ];", start);
        assertTrue(end > start, "CCR.NAV 数组未正常闭合");
        Matcher m = NAV_ITEM.matcher(js.substring(start, end));
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static Set<String> routePaths() throws IOException {
        String src = Files.readString(PAGE_CONTROLLER, StandardCharsets.UTF_8);
        Set<String> out = new LinkedHashSet<>();
        Matcher m = ROUTE.matcher(src);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static Set<String> forwardTargets() throws IOException {
        String src = Files.readString(PAGE_CONTROLLER, StandardCharsets.UTF_8);
        Set<String> out = new LinkedHashSet<>();
        Matcher m = FORWARD.matcher(src);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static Set<String> pageFiles() throws IOException {
        Set<String> out = new LinkedHashSet<>();
        try (var files = Files.list(APP_DIR)) {
            files.filter(f -> f.toString().endsWith(".html"))
                    .forEach(f -> out.add(
                            f.getFileName().toString().replaceAll("\\.html$", "")));
        }
        return out;
    }

    /**
     * 某个页面是否被至少一个其他页面链接到。
     *
     * <p>详情页不能进导航，那它就必须有别的入口。这里扫全部页面文件里
     * 是否出现过 {@code /app/<key>} 这个串——它正是列表页「工作台」按钮
     * 与新建后跳转用的那个地址前缀。扫不到，说明这个页面做了等于没做。
     */
    private static boolean linkedFromSomePage(String key) throws IOException {
        List<Path> all = new ArrayList<>();
        try (var files = Files.list(APP_DIR)) {
            files.filter(f -> f.toString().endsWith(".html")).forEach(all::add);
        }
        for (Path f : all) {
            if (Files.readString(f, StandardCharsets.UTF_8).contains("/app/" + key)) {
                return true;
            }
        }
        return false;
    }

    @Test
    @DisplayName("每个导航项都必须有路由和页面文件——否则点进去是 404")
    void everyNavItemHasRouteAndPage() throws IOException {
        Set<String> nav = navKeys();
        Set<String> routes = routePaths();
        Set<String> pages = pageFiles();

        assertFalse(nav.isEmpty(), "导航项解析为空，解析逻辑已失效");

        List<String> problems = new ArrayList<>();
        for (String k : nav) {
            if (!routes.contains(k)) {
                problems.add("导航项 '" + k + "' 没有对应的 PageController 路由");
            }
            if (!pages.contains(k)) {
                problems.add("导航项 '" + k + "' 没有对应的 static/app/" + k + ".html");
            }
        }
        assertTrue(problems.isEmpty(),
                "导航存在断链（用户在侧栏能看到入口，点进去却打不开）：\n"
                        + String.join("\n", problems));
    }

    @Test
    @DisplayName("每个页面文件都必须能从导航到达——否则做了等于没做")
    void everyPageFileIsReachable() throws IOException {
        Set<String> nav = navKeys();
        Set<String> pages = pageFiles();
        Set<String> routes = routePaths();

        List<String> problems = new ArrayList<>();
        for (String p : pages) {
            if (nav.contains(p)) {
                continue;
            }
            // 详情页不必进导航，但必须被别人链接到。
            // 若只是加进白名单、页面上却没有任何入口，仍是「做了等于没做」。
            if (DETAIL_PAGES.contains(p)) {
                if (!linkedFromSomePage(p)) {
                    problems.add("详情页 " + p + ".html 不在导航里，也没有任何页面链接到 /app/"
                            + p + "，用户无法到达");
                } else if (!routes.contains(p)) {
                    // 【为什么白名单还必须配一条路由判据】
                    // 白名单降低的是「进导航」的要求，不是「能被访问」的要求。
                    // 没有这一支时，删掉 PageController 里详情页那条 @GetMapping，
                    // 本用例仍然全绿——而页面上那几处 /app/<详情>?code=… 链接会变成 404，
                    // 且没有任何用例会红。实测过：删掉 /app/workspace 整块路由，
                    // 本类 4/4 全绿、BUILD SUCCESS，而入口链接当场失效。
                    problems.add("详情页 " + p + ".html 有入口链接，但没有 PageController 路由"
                            + "——点进去是 404");
                }
                continue;
            }
            problems.add("页面文件 " + p + ".html 不在导航里，用户无法到达");
        }
        assertTrue(problems.isEmpty(),
                "存在无入口的页面（文件在库里，但界面上根本看不到）：\n"
                        + String.join("\n", problems));
    }

    @Test
    @DisplayName("每个路由的 forward 目标都真实存在")
    void everyForwardTargetExists() throws IOException {
        Set<String> forwards = forwardTargets();
        Set<String> pages = pageFiles();

        assertFalse(forwards.isEmpty(), "路由解析为空，解析逻辑已失效");

        List<String> problems = new ArrayList<>();
        for (String f : forwards) {
            if (!pages.contains(f)) {
                problems.add("forward:/app/" + f + ".html 指向的文件不存在");
            }
        }
        assertTrue(problems.isEmpty(),
                "路由转发了不存在的页面（请求会得到 404，但日志里只有一行）：\n"
                        + String.join("\n", problems));
    }

    @Test
    @DisplayName("路由数量与页面前缀一一对应，不多不少")
    void routesMatchPagesExactly() throws IOException {
        Set<String> routes = routePaths();
        Set<String> forwards = forwardTargets();
        Set<String> pages = pageFiles();

        // 路由与 forward 必须成对：只写路由不写 forward（或反之）都不会走通
        List<String> problems = new ArrayList<>();
        for (String r : routes) {
            if ("lineage".equals(r)) {
                assertEquals("redirect:/app/gateway?view=lineage", new PageController().lineage());
                assertTrue(forwards.contains("gateway"), "旧血缘地址应跳转到有效的接入工作台");
                continue;
            }
            if (!forwards.contains(r)) {
                problems.add("路由 /app/" + r + " 缺少 forward 语句");
            }
        }
        for (String f : forwards) {
            if (!routes.contains(f)) {
                problems.add("forward:" + f + ".html 没有对应的 /app/" + f + " 路由");
            }
            if (!pages.contains(f)) {
                problems.add("forward 目标 " + f + ".html 不存在");
            }
        }
        assertTrue(problems.isEmpty(),
                "路由与转发不成对：\n" + String.join("\n", problems));
    }
}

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
 * 「研究路径」页（{@code guide.html}）的守卫。
 *
 * <p><b>这一页存在的理由，决定它必须被守住什么：</b>它回答的是
 * 「一次研究从头到尾分几步、每步留下什么」。如果它上面写的某一步
 * 指向一个不存在的页面，或者某一步缺了「留下什么」，那这一页就从
 * 说明书退化成了一段看起来很像说明书的文字——而它恰恰是用户用来
 * 替代「自己记流程」的东西，错的说明书比没有更糟。
 *
 * <p>三条判据：
 * <ol>
 *   <li>路径里每个 {@code href="/app/xxx"} 都对应真实页面文件；</li>
 *   <li>每一步都写了产出（{@code out}）和判据（{@code crit}）；</li>
 *   <li>系统不覆盖的能力（文献全文、统计回归、写作）在页面上被显式声明为边界，
 *       不能只字不提——否则用户会以为走完七步就得到一篇文章。</li>
 * </ol>
 */
class GuideRouteGuardTest {

    private static final Path GUIDE = Path.of("src/main/resources/static/app/guide.html");
    private static final Path APP_DIR = Path.of("src/main/resources/static/app");

    private static String readGuide() throws IOException {
        assertTrue(Files.exists(GUIDE), "研究路径页不存在：" + GUIDE);
        return Files.readString(GUIDE, StandardCharsets.UTF_8);
    }

    /**
     * 路径里出现的全部 /app/xxx 目标（去掉查询串）。
     *
     * <p>两种写法都要扫：静态 HTML 里的 {@code href="/app/x"}，
     * 以及步骤定义里 JS 字面量的 {@code href: '/app/x'}。
     *
     * <p><b>为什么必须两种都扫：</b>第一版只扫了 HTML 那种，
     * 而七步的链接全部写在 JS 里——把某一步的 href 改成不存在的页面，
     * 测试照绿。反向验证时实测确认了这个洞（改坏后 4/4 通过），
     * 故补上第二支。守卫漏掉主要写法等于没有守卫。
     */
    private static Set<String> routeTargets(String src) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = Pattern.compile("href\\s*[:=]\\s*[\"']/app/([a-z0-9-]+)").matcher(src);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /**
     * 步骤定义块：{@code { key: 'x', ... }} 一直到下一个 key 之前。
     *
     * <p>不用 HTML 解析器：这一页的步骤是 JS 字面量，HTML 解析器看不见它。
     * 按 {@code key:} 切块足以覆盖「某一步漏写 out / crit」这类结构性遗漏。
     */
    private static List<String> stepBlocks(String src) {
        List<String> blocks = new ArrayList<>();
        int arrStart = src.indexOf("var ROUTE = [");
        assertTrue(arrStart > 0, "找不到 ROUTE 定义，页面结构已变，本测试需同步");
        int arrEnd = src.indexOf("\n        ];", arrStart);
        assertTrue(arrEnd > arrStart, "ROUTE 数组未正常闭合");
        String body = src.substring(arrStart, arrEnd);

        Matcher m = Pattern.compile("\\{\\s*\\n?\\s*key:\\s*'([a-z]+)'").matcher(body);
        List<Integer> starts = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        while (m.find()) {
            starts.add(m.start());
            keys.add(m.group(1));
        }
        for (int i = 0; i < starts.size(); i++) {
            int end = (i + 1 < starts.size()) ? starts.get(i + 1) : body.length();
            blocks.add(body.substring(starts.get(i), end));
        }
        return blocks;
    }

    @Test
    @DisplayName("路径里的每个链接都指向真实存在的页面")
    void everyRouteLinkResolves() throws IOException {
        Set<String> targets = routeTargets(readGuide());
        assertFalse(targets.isEmpty(), "路径里一个 /app/ 链接都没有，解析已失效或页面未填内容");

        List<String> problems = new ArrayList<>();
        for (String t : targets) {
            Path page = APP_DIR.resolve(t + ".html");
            if (!Files.exists(page)) {
                problems.add("路径链接到 /app/" + t + "，但 " + page + " 不存在——点进去 404");
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    @Test
    @DisplayName("每一步都必须写清「留下什么」和「怎样算做完」")
    void everyStepDeclaresOutputAndCriterion() throws IOException {
        List<String> blocks = stepBlocks(readGuide());
        assertTrue(blocks.size() >= 5,
                "路径只有 " + blocks.size() + " 步，少于一次真实研究的最低环节数，解析或内容有问题");

        List<String> problems = new ArrayList<>();
        for (String b : blocks) {
            String key = Pattern.compile("key:\\s*'([a-z]+)'").matcher(b).results()
                    .findFirst().map(r -> r.group(1)).orElse("?");
            // out 与 crit 都必须是字符串字面量，不能是空串。
            // 只判「字段存在」不够：写一句空的 out: '' 也能过，而结果与没写一样。
            if (!Pattern.compile("out:\\s*'[^']{6,}'").matcher(b).find()) {
                problems.add("步骤 " + key + " 没有写「这一步要留下什么」（out 缺失或过短）");
            }
            if (!Pattern.compile("crit:\\s*'[^']{6,}'").matcher(b).find()) {
                problems.add("步骤 " + key + " 没有写「怎样算做完」（crit 缺失或过短）");
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    @Test
    @DisplayName("系统做不到的事必须写在页面上，不能只字不提")
    void boundariesAreDeclared() throws IOException {
        String src = readGuide();
        // 这三条缺口是实测结论，不是猜测：统计只到描述性、文献只有题录、
        // 写作不在系统内。任何一条从页面上消失，用户都会以为七步走完等于一篇论文。
        assertTrue(src.contains("多因素") || src.contains("回归"),
                "页面没有说明「不做多因素回归/生存分析」，用户会以为系统能出完整统计");
        assertTrue(src.contains("题录") || src.contains("全文"),
                "页面没有说明文献只有题录、不含全文");
        assertTrue(src.contains("写作") || src.contains("正文"),
                "页面没有说明写作不在系统内");
    }

    @Test
    @DisplayName("「不要从导航直接点」这条规则必须在页面上写出来")
    void theOneRuleIsStated() throws IOException {
        String src = readGuide();
        // 这是整页最容易被忽略、也最容易踩的一条：同样的队列页，带 code 进去
        // 与不带进去是两种东西。规则不写在说明页上，等于没这个规则。
        assertTrue(src.contains("课题工作台") || src.contains("不要从左侧导航"),
                "页面没有提醒「从课题工作台进入、不要从导航直接点」，"
                        + "用户仍会进无上下文的独立工具模式");
    }
}

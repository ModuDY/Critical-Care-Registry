package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 静态资源缓存策略的守线测试。
 *
 * <p><b>守的是一个「服务器全对、用户看不到」的缺陷</b>，2026-12-04 现场发生：
 * 交付包 sha256 与服务器 jar 逐位相同、进程已在包生成后重启、{@code ?v=} 也升过，
 * 但用户浏览器里的侧栏始终缺新增入口。根因不在部署，而在响应头：
 *
 * <ol>
 *   <li>Spring 默认只发 {@code Last-Modified}，<b>没有 {@code Cache-Control}、
 *       没有 {@code ETag}</b>；</li>
 *   <li>本项目 jar 为可重现构建把文件时间戳统一归零到 {@code 2026-01-01}；</li>
 *   <li>于是「文件已 198 天未变」→ 浏览器启发式缓存约 20 天，
 *       <b>连条件请求都不发</b>；</li>
 *   <li>即使发了，服务端比对「mtime 是否晚于 If-Modified-Since」得到 false，
 *       回 <b>304</b> —— 内容已换却告诉浏览器「没变」。</li>
 * </ol>
 *
 * <p>第 4 条是最恶劣的一环：{@code Ctrl+Shift+R} 只能救一次，因为浏览器刷新后
 * 又存下那个假时间，下一次正常访问继续命中 304。故本测试要求
 * <b>不依赖 {@code Last-Modified}，改用按内容计算的 ETag</b>。
 *
 * <p>测试只读源码文本，不起 Spring 容器：这些是「配置写没写」的断言，
 * 一旦有人删掉 {@code setUseLastModified(false)} 或 {@code setEtagGenerator}，
 * 这里立即变红，而不必等到现场再排查六轮。
 */
class StaticCachePolicyTest {

    private static String webConfigSource() throws Exception {
        // 测试的工作目录是模块根（Maven surefire 的 basedir）
        Path p = Path.of("src", "main", "java", "com", "ccr", "web", "WebConfig.java");
        assertTrue(Files.exists(p), "找不到 WebConfig.java，测试路径假设已失效：" + p.toAbsolutePath());
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    /**
     * 去掉注释，避免「注释里写了但代码没写」被误判为通过。
     *
     * <p><b>不能用正则 {@code /\*.*?\*&#47;} 了事</b>：本文件要检查的代码里含有
     * {@code "/*.html"} 这样的<b>字符串字面量</b>，它的 {@code /*} 会被当成注释开头，
     * 然后一路匹配到下一个 javadoc 的 {@code *&#47;}，把整个方法体删掉 ——
     * 测试于是对所有断言报「没写」，而代码其实是写了的。
     * 这个坑在写这条测试时真实踩过一次（5 项全红，原因却是测试自己的 bug）。
     *
     * <p>故按字符扫描，能识别 {@code "..."} / {@code '...'} 字面量与转义。
     */
    private static String codeOnly(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            // 字符串 / 字符字面量：原样保留，内部的 // 与 /* 不算注释
            if (c == '"' || c == '\'') {
                char q = c;
                out.append(c);
                i++;
                while (i < n) {
                    char d = src.charAt(i);
                    out.append(d);
                    i++;
                    if (d == '\\' && i < n) {         // 转义：连下一个字符一起吞
                        out.append(src.charAt(i));
                        i++;
                    } else if (d == q) {
                        break;
                    }
                }
                continue;
            }
            // 行注释
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            // 块注释
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    i++;
                }
                i += 2;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    @Test
    @DisplayName("必须关掉 Last-Modified 校验，否则归零时间戳会让内容已换仍回 304")
    void lastModifiedMustBeDisabled() throws Exception {
        String code = codeOnly(webConfigSource());
        assertTrue(code.contains("setUseLastModified(false)"),
                """
                静态资源处理器必须调用 setUseLastModified(false)。
                原因：jar 内文件时间戳被 tools/pack.js 统一归零为 2026-01-01，
                服务端据此比对 If-Modified-Since 会永远判定「未修改」，
                内容换了也回 304 —— 用户升级后看到旧页面，且强制刷新只能救一次。""");
        assertFalse(code.contains("setUseLastModified(true)"), "不得开启 Last-Modified 校验");
    }

    @Test
    @DisplayName("必须挂内容 ETag，否则浏览器无法判断「这份到底变没变」")
    void contentEtagMustBeConfigured() throws Exception {
        String code = codeOnly(webConfigSource());
        assertTrue(code.contains("setEtagGenerator"), "必须用 setEtagGenerator 挂内容哈希");
        assertTrue(code.contains("SHA-256") || code.contains("SHA256"),
                "ETag 必须基于内容哈希（SHA-256），不能用 mtime+length");
        // 两处注册（HTML 与 css/js）都要挂，只挂一处会出现「页面新、脚本旧」的半新半旧
        int n = code.split("setEtagGenerator", -1).length - 1;
        assertTrue(n >= 2, "HTML 与 css/js 两处资源注册都应挂 ETag，实际只挂了 " + n + " 处");
    }

    @Test
    @DisplayName("HTML 必须 no-cache：它是 ?v= 版本号唯一的传递通道")
    void htmlMustBeNoCache() throws Exception {
        String code = codeOnly(webConfigSource());
        assertTrue(code.contains("noCache()"),
                """
                HTML 必须是 no-cache（可存但每次回源确认）。
                HTML 里写着 /js/app.js?v=6.1，这是「要不要换资源」的唯一开关；
                若 HTML 自己被长期缓存，升版本号这件事永远传不到浏览器。""");
    }

    @Test
    @DisplayName("css/js 走有期限的强缓存，且绝不加 immutable")
    void assetsUseBoundedMaxAge() throws Exception {
        String code = codeOnly(webConfigSource());
        assertTrue(code.contains("maxAge("), "css/js 应设 max-age，否则每次都要全量重传");
        assertFalse(code.contains("immutable"),
                """
                不得使用 immutable：它会让浏览器在有效期内连 Ctrl+Shift+R 都不理，
                现场排障时「强制刷新」这个最后的自救手段就没了。
                本项目 2026-11-10 已因缓存吃过一次同类苦头。""");
        assertFalse(code.contains("maxAge(365") || code.contains("maxAge(1, TimeUnit.YEARS)"),
                "本项目 ?v= 是手写数字，缓存期不宜设到一年，否则一次漏升号会变成长期事故");
    }

    @Test
    @DisplayName("静态资源不得被鉴权拦截（否则未登录连登录页样式都拿不到）")
    void staticPathsAreExcluded() throws Exception {
        String code = codeOnly(webConfigSource());
        for (String p : new String[]{"/css/**", "/js/**", "/img/**"}) {
            assertTrue(code.contains("excludePathPatterns") && code.contains(p),
                    "拦截器必须放行 " + p + "，否则登录页自己都没有样式");
        }
    }
}

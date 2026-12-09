package com.ccr.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 注册鉴权拦截器与静态资源缓存策略。
 * <p>
 * 拦截规则本身在 {@link AuthInterceptor} 里，这里只做挂载。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(WebConfig.class);

    private final AuthInterceptor authInterceptor;

    @org.springframework.beans.factory.annotation.Autowired
    private com.ccr.web.auth.ResourceAccessInterceptor resourceAccess;

    public WebConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns("/css/**", "/js/**", "/img/**");
        if (resourceAccess != null) registry.addInterceptor(resourceAccess).addPathPatterns("/**");
    }

    /**
     * 静态资源缓存策略。
     *
     * <p><b>为什么必须显式写，而不能靠 Spring 默认</b>：默认响应只有
     * {@code Last-Modified}，<b>既无 {@code Cache-Control} 也无 {@code ETag}</b>。
     * 浏览器对这种响应按 RFC 9111 §4.2.2 的「启发式缓存」处理 —— 典型算法是
     * {@code (now - Last-Modified) × 10%}。而本项目的 jar 为了可重现构建，
     * 把包内所有文件时间戳统一归零到 {@code 2026-01-01}（见 tools/pack.js），
     * 于是「这份文件已经 198 天没变过」→ 浏览器判定可缓存 <b>约 20 天</b>。
     *
     * <p>后果是一类极难自查的现场故障：jar 换了、进程重启了、{@code ?v=} 也升了，
     * 但用户浏览器<b>连条件请求都不发</b>，直接用本地副本 —— 页面是旧的，
     * 而服务端日志里连一条 304 都看不到，看起来像「部署没生效」。
     * 2026-12-04 那次排查即为实例：服务端 sha256 与交付包逐位相同，
     * 用户侧侧栏却没有新增入口。
     *
     * <p><b>为何 HTML 与 css/js 分开</b>：
     * <ul>
     *   <li>HTML 必须 {@code no-cache}（允许存、但每次回源确认）。HTML 里写着
     *       {@code ?v=6.1} 这种版本号，它是「要不要换资源」的唯一开关；
     *       若 HTML 自己被长期缓存，升版本号这件事永远传不到浏览器。</li>
     *   <li>css/js 带 {@code ?v=} 指纹，内容变了版本号必变（由
     *       {@code tools/check-static-version.js} 强制），故可长缓存。
     *       注意这里只给 7 天而非常见的 1 年：本项目 {@code ?v=} 是手写数字，
     *       门禁能保证「内容变则号变」，但无法保证「号变则一定有新内容」——
     *       7 天足够覆盖一个发布周期，又不会让一次漏升号变成长期事故。</li>
     * </ul>
     *
     * <p><b>不加 immutable</b>：加上它后浏览器在有效期内<b>连 Ctrl+Shift+R 都不理</b>，
     * 现场排障时连「强制刷新」这个最后的自救手段都没了。这个项目踩过一次
     * （见 check-static-version.js 注释里 2026-11-10 那次），不重复。
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // /app/*.html 与根目录的 login.html：每次回源，靠 304 省流量
        registry.addResourceHandler("/*.html", "/app/*.html")
                .addResourceLocations("classpath:/static/", "classpath:/static/app/")
                .setCacheControl(CacheControl.noCache().cachePrivate())
                .setUseLastModified(false)
                .setEtagGenerator(CONTENT_ETAG);

        // 带 ?v= 指纹的样式与脚本：短周期强缓存
        registry.addResourceHandler("/css/**", "/js/**", "/img/**")
                .addResourceLocations("classpath:/static/css/", "classpath:/static/js/",
                        "classpath:/static/img/")
                .setCacheControl(CacheControl.maxAge(7, TimeUnit.DAYS).cachePrivate())
                .setUseLastModified(false)
                .setEtagGenerator(CONTENT_ETAG);
    }

    /**
     * 按响应体内容算 ETag。
     *
     * <p><b>为什么不能用 {@code Last-Modified}</b>：本项目的 jar 为了可重现构建，
     * 把包内所有文件的时间戳统一归零到 {@code 2026-01-01T00:00:00Z}
     * （见 tools/pack.js）。这意味着：
     * <ul>
     *   <li>v1.4.9 的 {@code app.js} 与 v1.5.0 的 {@code app.js} 自报同一个
     *       修改时间 —— 时间戳<b>不具备区分版本的能力</b>；</li>
     *   <li>浏览器发出 {@code If-Modified-Since: 2026-01-01} 时，服务端比对
     *       「文件 mtime 是否晚于该时刻」得到 false，于是回 <b>304 Not Modified</b>。
     *       实测确认过：即便内容已换，304 照发。</li>
     * </ul>
     * 结果是「升级后页面不更新」且<b>连 Ctrl+Shift+R 都只能救一次</b>——
     * 强制刷新后浏览器重新存下 2026-01-01 这个假时间，下一次正常访问又命中 304。
     * 2026-12-04 现场那次「侧栏没有文献检索」即为这条路径。
     *
     * <p>改为按内容哈希后，ETag 只随字节变化：内容变了 ETag 必变，304 就不会误发。
     * 这与 {@code ?v=} 是两道独立的闸——{@code ?v=} 防的是「浏览器压根不发请求」，
     * ETag 防的是「发了请求却被 304 挡回去」。
     *
     * <p><b>用 SHA-256 而非 mtime+length</b>：length 相同而内容不同的情况真实存在
     * （改一个字、换一个汉字宽度都一样），拿它做校验等于没有校验。
     * 单个文件最大 60KB 量级，每次请求算一次哈希的开销远小于一次网络往返。
     */
    private static final Function<Resource, String> CONTENT_ETAG = res -> {
        if (res == null || !res.isReadable()) {
            return null;   // 返回 null 表示本次不提供 ETag，退化为无条件 200
        }
        try (InputStream in = res.getInputStream()) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {   // 取前 16 字节（128 位）足够防碰撞
                sb.append(String.format("%02x", d[i]));
            }
            return "\"" + sb + "\"";
        } catch (IOException | NoSuchAlgorithmException e) {
            // 算不出 ETag 不应让请求失败：退回「每次都 200 全量返回」，
            // 这是慢但正确的方向；反过来说，宁可多传 60KB 也不能给错内容。
            log.warn("静态资源 ETag 计算失败（{}）：{}", res.getFilename(), e.toString());
            return null;
        }
    };
}

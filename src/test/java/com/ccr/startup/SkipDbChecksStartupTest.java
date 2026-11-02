package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「无库模式真的能起」的守护。
 *
 * <p><b>为什么这组用例必须存在：</b>README 与 {@code DeploymentProperties} 都写着
 * {@code deployment.skip-db-checks=true} 可以「跳过连库、只看页面流程」。
 * 但实测发现它<b>从来没起过</b>，卡在两处：
 *
 * <pre>
 * 第一次：源库与目标库名不能为空
 *   ← DimItemDictionaryLoader 构造期校验，而配置里 schema 是空串占位
 * 第二次：启动自检失败（5 项）: datasources.icu.url 未配置 ...
 *   ← runWithoutDb() 把连接串与 schema 也当必填
 * </pre>
 *
 * <p>两处都合理却互相矛盾：ETL 通道需要在生产环境配错时早失败，
 * 而无库模式的前提就是「还没有库、所以没有这些值」。
 *
 * <p>这个缺陷之所以长期没被发现，是因为它只在「没有数据库的机器上启动」
 * 这一种场景暴露，而开发机通常有库可连——于是开关写了、文档写了、
 * 却从没有人真正用它启动过一次。
 *
 * <p>因此这里做两层守护：
 * <ol>
 *   <li><b>白盒</b>：{@code runWithoutDb} 源码里不得再出现 url / schema 的非空校验；</li>
 *   <li><b>覆盖面</b>：所有 ETL 通道配置类都必须带 {@code @DbBoundEtlConfig}，
 *       否则无库模式会在创建 Bean 阶段再次炸掉。</li>
 * </ol>
 * 第 2 条是源码扫描而非行为测试——因为新增通道配置类时不会有人想起加注解，
 * 而报错会指向某个具体 loader，很难联想到真正的遗漏点。
 */
class SkipDbChecksStartupTest {

    private static final Path VERIFIER = Path.of(
            "src/main/java/com/ccr/startup/StartupVerifier.java");
    private static final Path MAIN_JAVA = Path.of("src/main/java/com/ccr");

    @Test
    @DisplayName("无库模式不得要求 url / schema 非空——它的前提就是这些值为空")
    void withoutDbDoesNotRequireConnectionConfig() throws Exception {
        String src = Files.readString(VERIFIER, StandardCharsets.UTF_8);
        String body = methodBody(src, "runWithoutDb");

        assertFalse(body.contains("requireText(errors, ds.getIcu().getUrl()"),
                "无库模式不得要求 datasources.icu.url 非空："
                        + "该模式的用途就是「目标库还没建好时也能起服务看页面」，"
                        + "要求填连接串会让它永远无法使用");
        assertFalse(body.contains("requireText(errors, ds.getResearch().getUrl()"),
                "同上，research.url 在无库模式下必然为空");
        assertFalse(body.contains("requireText(errors, ds.getIcu().getSchema()"),
                "同上，schema 在无库模式下必然为空");
    }

    @Test
    @DisplayName("无库模式仍要校验与库无关的项：只读标志、目标库命名")
    void withoutDbStillValidatesDbIndependentRules() throws Exception {
        String src = Files.readString(VERIFIER, StandardCharsets.UTF_8);
        String body = methodBody(src, "runWithoutDb");

        assertTrue(body.contains("isReadonly()"),
                "只读标志与库无关，无库模式也必须拦（配错会让源库被写）");
        assertTrue(body.contains("TargetSchemaGuard.violations"),
                "目标库命名约束与库无关，无库模式也要拦——"
                        + "等到连库模式才暴露「目标库指向存量库」就太晚了");
        assertTrue(body.contains("detectPlaceholders"),
                "空值可以放行，但「填了一半的 <ICU_HOST>」必须拦住，那才是真配错");
    }

    @Test
    @DisplayName("所有 ETL 通道配置类都必须标 @DbBoundEtlConfig")
    void allEtlConfigsAreDbBound() throws Exception {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN_JAVA)) {
            for (Path f : files.filter(p -> p.toString().endsWith("EtlConfig.java")).toList()) {
                String name = f.getFileName().toString();
                if (name.equals("DbBoundEtlConfig.java")) {
                    continue;   // 注解定义本身
                }
                String src = Files.readString(f, StandardCharsets.UTF_8);
                if (!src.contains("@DbBoundEtlConfig")
                        && !src.contains("@com.ccr.config.DbBoundEtlConfig")) {
                    violations.add(name);
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "以下 ETL 配置类未标 @DbBoundEtlConfig，无库模式会在创建 Bean 时失败："
                        + violations + "。报错会指向某个具体 loader（如「源库与目标库名不能为空」），"
                        + "很难联想到真正原因是漏了注解");
    }

    @Test
    @DisplayName("注解条件必须是「skip-db-checks 为 false 或缺失时才生效」")
    void annotationConditionIsCorrect() throws Exception {
        String src = Files.readString(
                MAIN_JAVA.resolve("config/DbBoundEtlConfig.java"), StandardCharsets.UTF_8);

        assertTrue(src.contains("name = \"deployment.skip-db-checks\""),
                "条件必须绑在 deployment.skip-db-checks 上");
        assertTrue(src.contains("havingValue = \"false\""),
                "只有开关为 false 时才注册 ETL 通道");
        assertTrue(src.contains("matchIfMissing = true"),
                "缺失时必须默认注册——否则生产环境不写这个键就完全没有 ETL 通道，"
                        + "而症状是「调度器正常但什么都不跑」");
    }

    /** 取方法体（从签名到配对的大括号），用于「某方法里不得出现 X」这类断言 */
    private static String methodBody(String src, String methodName) {
        int at = src.indexOf("private void " + methodName + "(");
        if (at < 0) {
            at = src.indexOf("void " + methodName + "(");
        }
        assertTrue(at >= 0, "找不到方法: " + methodName);
        int braceStart = src.indexOf('{', at);
        int depth = 0;
        for (int i = braceStart; i < src.length(); i++) {
            char ch = src.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return src.substring(braceStart, i + 1);
                }
            }
        }
        return src.substring(braceStart);
    }
}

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

    @Test
    @DisplayName("配置为空时必须在容器刷新前给出可执行提示，不能只抛 Bean 堆栈")
    void preflightReportsMissingConfigBeforeContextRefresh() throws Exception {
        // 【实测踩到的装机阻塞】ETL 通道 Bean 在构造期要求 schema 非空，
        // 而它们由 Spring 在容器刷新阶段创建；StartupVerifier 是 ApplicationRunner，
        // 在刷新<b>之后</b>才跑。于是配置为空时：
        //   Bean 构造抛 IllegalArgumentException → 刷新失败 → 自检根本没机会运行
        //   → DBA 看到 200 行 UnsatisfiedDependencyException 堆栈，
        //     而真正该说的话「datasources.icu.url 未配置」一句都没出现。
        //
        // 修法不是削弱 Loader 的构造期校验（那是对的，生产配错必须早失败），
        // 而是让预检比它更早——挂在 ApplicationEnvironmentPreparedEvent 上。
        Path preflight = MAIN_JAVA.resolve("startup/ConfigPreflight.java");
        assertTrue(Files.exists(preflight),
                "必须有一个在容器刷新前运行的配置预检，否则空配置只会得到 Bean 堆栈");

        String src = Files.readString(preflight, StandardCharsets.UTF_8);
        assertTrue(src.contains("ApplicationEnvironmentPreparedEvent"),
                "预检必须挂在环境准备完成事件上——那是刷新之前最后一个能干预的时点");
        assertTrue(src.contains("datasources.icu.schema")
                        && src.contains("datasources.research.schemas.core"),
                "必须检查两个 schema：任一为空都会让 ETL Bean 在构造期抛异常");
        assertTrue(src.contains("SKIP_DB_CHECKS"),
                "跳库模式下配置本来就允许为空，预检必须让路，"
                        + "否则会与 StartupVerifier.runWithoutDb 的设计冲突");
        assertTrue(src.contains("System.exit("),
                "预检失败必须终止启动，且用退出码而不是抛异常——"
                        + "抛异常会让 Spring 再打 200 行内部堆栈，"
                        + "把真正有用的提示淹没在中间");
    }

    @Test
    @DisplayName("预检只在生产路径生效，跳库模式必须直接放行")
    void preflightSkipsWhenDbChecksDisabled() throws Exception {
        String src = Files.readString(
                MAIN_JAVA.resolve("startup/ConfigPreflight.java"), StandardCharsets.UTF_8);

        int skipAt = src.indexOf("deployment.skip-db-checks");
        int requireAt = src.indexOf("require(env");
        assertTrue(skipAt > 0, "预检必须识别 skip-db-checks");
        assertTrue(requireAt > skipAt,
                "skip 判断必须排在必填检查之前，否则跳库模式会被误拦");
        assertTrue(src.contains("return;"),
                "跳库模式应直接返回，交给 StartupVerifier.runWithoutDb 处理");
    }

    @Test
    @DisplayName("不得为了提示好看而削弱 Loader 的构造期校验")
    void loaderStillFailsFastOnMissingConfig() throws Exception {
        // 这是一条反向守护：上一版曾试图把「schema 为空」做进 @Conditional，
        // 结果 StgEtlConfigTest 里「缺 LIS 编码必须建不出来」的用例一个 Bean 都拿不到，
        // 等于把「早失败」这条保护悄悄关掉了。
        //
        // 保护不能被削弱，只能被提前——所以真正的修法是 ConfigPreflight 比它更早。
        String src = Files.readString(
                MAIN_JAVA.resolve("config/DbBoundEtlConfig.java"), StandardCharsets.UTF_8);

        assertFalse(src.contains("datasources.icu.schema"),
                "条件里不得判断 schema 是否为空：那会让单元测试（故意不提供 schema）"
                        + "一个 Bean 都拿不到，把「缺配置必须建不出来」这条保护关掉。"
                        + "空配置的提示应由 ConfigPreflight 在刷新前给出");
    }

    @Test
    @DisplayName("StartupVerifier 必须是 ApplicationRunner——它是唯一能给出可执行提示的地方")
    void verifierRunsAfterContextRefresh() throws Exception {
        String src = Files.readString(VERIFIER, StandardCharsets.UTF_8);
        assertTrue(src.contains("implements ApplicationRunner")
                        || src.contains("ApplicationRunner"),
                "StartupVerifier 依赖 ApplicationRunner 的时机（容器刷新之后）。"
                        + "若改成 Bean 的 @PostConstruct 或构造期校验，"
                        + "会与 ETL 通道 Bean 争抢同一个阶段，"
                        + "结果是「谁先炸就看谁的堆栈」，提示质量不可控");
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

package com.ccr.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记「只在连库模式生效」的 ETL 通道配置类。
 *
 * <p><b>为什么需要它：</b>{@code deployment.skip-db-checks=true} 的语义是
 * 「跳过连库、只看页面流程」（README 与 {@link DeploymentProperties#isSkipDbChecks()}
 * 都这么写）。但实测发现它<b>根本起不来</b>：
 *
 * <pre>
 * 启动失败：源库与目标库名不能为空
 *   ← DimItemDictionaryLoader 构造期校验
 *   ← dimLabItemLoader Bean
 *   ← etlScheduler 需要全部 EtlTaskHandler
 * </pre>
 *
 * <p>原因是 ETL 通道的 Bean 在<b>构造期</b>就把 schema 名当必填参数校验
 * （这是对的——生产环境配错必须早失败），而开发配置里 schema 是空串占位。
 * 两边都合理，冲突点在于「无库模式不该创建需要库的 Bean」。
 *
 * <p><b>这个注解只管「跳库模式」，不管「配置填没填」。</b>
 * 后者是另一件事，由 {@code CcrApplication} 的启动前预检负责——
 * 那里能在 Spring 容器刷新之前就检查配置并给出可执行提示，
 * 避免用户看到 200 行 Bean 创建失败的堆栈。
 * 两者分开的原因：本注解会被单元测试的 {@code AnnotationConfigApplicationContext}
 * 一并求值，而测试故意不提供 schema（用来验证「缺配置必须失败」）。
 * 若把「schema 为空」也做进条件里，那些用例会一个 Bean 都拿不到，
 * 等于把「早失败」这条保护悄悄关掉。
 *
 * <p><b>不用 {@code @Profile}：</b>那是按 Spring profile 分支，
 * 而「是否跳库」是业务配置项，与 profile 正交。
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnProperty(
        name = "deployment.skip-db-checks",
        havingValue = "false",
        matchIfMissing = true)
public @interface DbBoundEtlConfig {
}

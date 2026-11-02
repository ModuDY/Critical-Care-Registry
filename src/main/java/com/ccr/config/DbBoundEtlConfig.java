package com.ccr.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记「需要数据库才能成立」的 ETL 通道配置类。
 *
 * <p><b>为什么需要这个注解：</b>{@code deployment.skip-db-checks=true} 的语义是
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
 * <p>所以给全部 ETL 通道配置类加上本注解：无库模式下它们不注册，
 * 调度器也就没有通道可跑——这恰好是无库模式的正确语义。
 *
 * <p><b>不用 {@code @Profile}：</b>那是按 Spring profile 分支，
 * 而「是否跳库」是业务配置项，与 profile 正交。
 * 混用会让「生产 profile + 误开 skip」这种组合失去保护。
 *
 * <p><b>写成元注解而不是在每个类上重复 {@code @ConditionalOnProperty}：</b>
 * 条件只写一次。新增通道配置类时漏写一个，无库模式又起不来，
 * 而报错信息指向的是某个具体 loader，很难联想到「还有配置类没加注解」。
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnProperty(
        name = "deployment.skip-db-checks",
        havingValue = "false",
        matchIfMissing = true)
public @interface DbBoundEtlConfig {
}

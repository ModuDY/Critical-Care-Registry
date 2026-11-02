package com.ccr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 重症医学临床科研数据平台 · 单容器应用入口。
 * <p>
 * 启动顺序（方案 §16.1.3）：配置 → 连通性 → 方言 → 只读标志 → 部署形态指纹 → schema。
 * 任一失败即拒绝启动，绝不进入「起来了但不可用」的半可用状态。
 * <p>
 * <b>排除 {@link DataSourceAutoConfiguration} 是必须的</b>：本项目是配置驱动的三数据源，
 * 连接由 {@code StartupVerifier} 按配置文件在运行时创建，不使用 Spring 的 DataSource bean。
 * 若保留自动配置，它会因 {@code spring.datasource.url} 缺失而抢先失败，
 * 把「配置没填」这一条真实原因淹没在框架报错里，自检也就永远跑不到。
 *
 * <p><b>{@link ConfigPreflight} 解决同一类问题的第二个变种：</b>
 * ETL 通道的 Bean 在容器刷新阶段创建，构造期就要求 schema 非空。
 * 配置为空时它先于 {@code StartupVerifier} 抛异常，用户看到的是
 * 200 行 Bean 创建失败堆栈，而不是「datasources.icu.url 未配置」。
 * 把预检挂到 {@code ApplicationEnvironmentPreparedEvent} 上，
 * 就能在刷新之前给出同样的可执行提示。
 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class CcrApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(CcrApplication.class);
        app.addListeners(new com.ccr.startup.ConfigPreflight());
        app.run(args);
    }
}

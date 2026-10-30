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
 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class CcrApplication {

    public static void main(String[] args) {
        SpringApplication.run(CcrApplication.class, args);
    }
}

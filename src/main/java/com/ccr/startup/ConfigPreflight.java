package com.ccr.startup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;

/**
 * 配置预检：在 Spring 容器刷新<b>之前</b>检查关键配置是否存在。
 *
 * <p><b>为什么需要在容器刷新之前再查一遍：</b>{@link StartupVerifier} 是
 * {@code ApplicationRunner}，它跑在容器刷新之后。而 ETL 通道的 Bean 在刷新阶段
 * 创建，构造期就要求 schema 非空。于是配置为空时的实际顺序是：
 *
 * <pre>
 * ETL Bean 构造抛 IllegalArgumentException("源库与目标库名不能为空")
 *   → 容器刷新失败
 *   → StartupVerifier 根本没机会运行
 *   → 用户看到 200 行 UnsatisfiedDependencyException 堆栈
 * </pre>
 *
 * <p>实测就发生在装机第一次启动：install.sh 生成的配置模板里 url / schema
 * 本来就留空（等运维填），启动直接吐出一大段 Bean 创建失败堆栈，
 * 而真正该说的话——「datasources.icu.url 未配置」——一句都没出现。
 * 装机现场最容易在这种地方卡住：堆栈里全是 Spring 内部类，看不出要改什么。
 *
 * <p><b>为什么不改那些 Loader 的构造期校验：</b>那个校验是对的。
 * 生产环境配错必须早失败，不能等到凌晨跑 ETL 时才发现。
 * 问题不在校验本身，而在<b>它比提示更早发生</b>。
 *
 * <p><b>为什么不把条件做成「schema 为空就不创建 Bean」：</b>试过，会误伤测试。
 * {@code StgEtlConfigTest} 用 {@code AnnotationConfigApplicationContext}
 * 故意不提供 schema，用来验证「缺 LIS 编码时必须建不出来」——
 * 一旦把 schema 为空也做进条件，那些用例一个 Bean 都拿不到，
 * 等于把「早失败」这条保护悄悄关掉。**保护不能为了提示好看而被削弱。**
 *
 * <p>本类只做一件事：把「配置缺失」翻译成与 {@link StartupVerifier} 同样格式的
 * 可执行提示。它<b>不做</b>连通性、方言、指纹等检查——那些必须有连接才能做。
 */
public class ConfigPreflight implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

    private static final Logger log = LoggerFactory.getLogger(ConfigPreflight.class);

    /** 与 StartupVerifier 一致：true 表示跳过连库（开发/演示），此时不要求配置齐全 */
    private static final String SKIP_DB_CHECKS = "deployment.skip-db-checks";

    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        var env = event.getEnvironment();

        // 跳库模式：配置本来就允许为空，交给 StartupVerifier 的 runWithoutDb 处理
        if ("true".equalsIgnoreCase(env.getProperty(SKIP_DB_CHECKS, "false"))) {
            return;
        }

        // 只查「哪些必填项是空的」。有值时不判断对错——例如还是 <ICU_HOST> 占位符时
        // 由 StartupVerifier 的 detectPlaceholders 报告，两处不重复。
        java.util.List<String> missing = new java.util.ArrayList<>();
        require(env, missing, "datasources.icu.url");
        require(env, missing, "datasources.icu.schema");
        require(env, missing, "datasources.doctor.url");
        require(env, missing, "datasources.doctor.schema");
        require(env, missing, "datasources.research.url");
        require(env, missing, "datasources.research.schemas.core");

        if (missing.isEmpty()) {
            return;
        }

        // 用与 StartupVerifier.fail 完全相同的版式：运维在两处看到的是同一种格式，
        // 不必判断「这次是哪个阶段报的」。
        StringBuilder banner = new StringBuilder();
        banner.append("\n==================== 启动自检失败，拒绝启动 ====================\n");
        for (int i = 0; i < missing.size(); i++) {
            banner.append("  ").append(i + 1).append(") ").append(missing.get(i))
                    .append(" 未配置\n");
        }
        banner.append("---------------------------------------------------------------\n");
        banner.append("  配置文件：由 install.sh 生成在 config/application.yml，\n");
        banner.append("            或由 -Dspring.config.additional-location 指定。\n");
        banner.append("  提示：install.sh 首次生成的模板里这些值是空的，需要手工填写。\n");
        banner.append("        也可重跑时传环境变量，如：\n");
        banner.append("        ICU_URL=jdbc:dm://host:5236 ICU_SCHEMA=zing_icu_db_prod \\\n");
        banner.append("        RESEARCH_URL=... bash install.sh\n");
        banner.append("===============================================================\n");
        log.error(banner.toString());

        // 【为什么直接退出，而不是抛异常让 Spring 去终止】
        // 抛异常时 Spring 会再打一段 "Application run failed" 加完整堆栈——
        // 而堆栈里全是 Spring 内部类，真正有用的那 5 行提示被淹没在中间。
        // 装机现场对着 200 行堆栈找「我该改哪个配置」，就是这个体验。
        //
        // 这里已经完成了日志输出，退出码非 0 足以让 docker restart policy
        // 与运维脚本判定失败。少打那 200 行，换来提示出现在输出末尾。
        System.exit(1);
    }

    private static void require(org.springframework.core.env.Environment env,
                                java.util.List<String> missing, String key) {
        String v = env.getProperty(key);
        if (v == null || v.isBlank()) {
            missing.add(key);
        }
    }
}

package com.ccr.startup;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.dialect.Dialect;
import com.ccr.dialect.InstanceFingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动自检：把配置错误挡在启动阶段（方案 §16.1.3）。
 * <p>
 * 核心原则：<b>宁可不启动，也不要起来了但不可用</b>。配置驱动的最大风险是
 * 「配置写的和实际部署不一致，程序却照跑」——那样错误会流到生产数据里。
 */
@Component
@Order(1)
public class StartupVerifier implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupVerifier.class);

    private final DataSourceProperties ds;
    private final DeploymentProperties deploy;

    public StartupVerifier(DataSourceProperties ds, DeploymentProperties deploy) {
        this.ds = ds;
        this.deploy = deploy;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 开发/演示跳过：只跳过「连库相关」的检查，配置合法性与只读标志仍校验。
        // 必须显著告警——否则会让人误以为服务已具备生产可用性。
        if (deploy.isSkipDbChecks()) {
            log.warn("");
            log.warn("############################################################");
            log.warn("#  deployment.skip-db-checks = true                        #");
            log.warn("#  数据库自检已跳过，服务在「无数据」模式下运行              #");
            log.warn("#  仅限开发与流程测试，生产环境必须为 false                 #");
            log.warn("############################################################");
            log.warn("");
            com.ccr.web.RuntimeDialect.set("skipped");
            runWithoutDb();
            return;
        }

        List<String> errors = new ArrayList<>();

        // --- 第 4 步：只读标志校验（不依赖连接，先做，失败最快） ---
        if (ds.getResearch().isReadonly()) {
            errors.add("research.readonly=true，目标库必须可写");
        }
        if (!ds.getIcu().isReadonly()) {
            errors.add("icu.readonly=false，源库绝不可写");
        }
        if (!ds.getDoctor().isReadonly()) {
            errors.add("doctor.readonly=false，源库绝不可写");
        }

        // --- 必填项校验：配置漏填要明确报错，而不是抛出空指针 ---
        requireText(errors, ds.getIcu().getUrl(), "datasources.icu.url");
        requireText(errors, ds.getDoctor().getUrl(), "datasources.doctor.url");
        requireText(errors, ds.getResearch().getUrl(), "datasources.research.url");
        requireText(errors, ds.getIcu().getSchema(), "datasources.icu.schema");
        requireText(errors, ds.getDoctor().getSchema(), "datasources.doctor.schema");

        // 占位符未替换（样例文件里的 <HOST> 之类被原样带入生产是常见事故）
        detectPlaceholders(errors, "datasources.icu.url", ds.getIcu().getUrl());
        detectPlaceholders(errors, "datasources.doctor.url", ds.getDoctor().getUrl());
        detectPlaceholders(errors, "datasources.research.url", ds.getResearch().getUrl());

        // 目标 schema 命名约束：必须 ICU_* 且不得与源库同名（见 TargetSchemaGuard 类注释）
        errors.addAll(TargetSchemaGuard.violations(ds));

        if (!errors.isEmpty()) {
            fail(errors);
        }

        // --- 第 2、3 步：连通性 + 方言判定 ---
        Map<String, InstanceFingerprint> fps = new LinkedHashMap<>();
        Map<String, Dialect> dialects = new LinkedHashMap<>();

        connect("icu", ds.getIcu().getUrl(), ds.getIcu().getUsername(), ds.getIcu().getPassword(),
                List.of(ds.getIcu().getSchema()), errors, fps, dialects);
        connect("doctor", ds.getDoctor().getUrl(), ds.getDoctor().getUsername(), ds.getDoctor().getPassword(),
                List.of(ds.getDoctor().getSchema()), errors, fps, dialects);
        var targetSchemas = ds.getResearch().getSchemas();
        connect("research", ds.getResearch().getUrl(), ds.getResearch().getUsername(),
                ds.getResearch().getPassword(),
                List.of(targetSchemas.getStg(), targetSchemas.getCore(), targetSchemas.getDerived(),
                        targetSchemas.getResearch()),
                errors, fps, dialects);

        if (!errors.isEmpty()) {
            fail(errors);
        }

        // 方言必须一致：目标库与源库方言不同意味着要走跨产品同步，属于分机部署场景
        Dialect researchDialect = dialects.get("research");
        log.info("dialect={} ({})", researchDialect.templateDir(), researchDialect);
        // 写入运行期持有者，供 /api/settings/runtime 展示（否则设置页永远是 unknown）
        com.ccr.web.RuntimeDialect.set(researchDialect.templateDir());

        // --- 第 5 步：mode 与指纹交叉校验 ---
        boolean sameInstance = allSameInstance(fps);
        if (deploy.getMode() == DeploymentProperties.Mode.COLOCATED && !sameInstance) {
            errors.add("deployment.mode=colocated 但三个数据源指纹不一致，实际是分机部署；"
                    + "继续运行会走错抽取路径（应改为 separated）");
        }
        if (deploy.getMode() == DeploymentProperties.Mode.SEPARATED && sameInstance) {
            log.warn("deployment.mode=separated 但三个数据源指纹一致，疑似同机部署未改配置（允许但记录）");
        }

        // 注意：SLF4J 不支持 "%-9s" / "{:<9}" 这类宽度对齐（那是 Python 语法），
        // 写成 "{:<9}" 会被原样打印成字面量，指纹信息就完全看不到——
        // 而排查同机/分机恰恰依赖这一行。这里用 String.format 显式补齐。
        for (Map.Entry<String, InstanceFingerprint> e : fps.entrySet()) {
            log.info("{}: {}", String.format("%-9s", e.getKey()), e.getValue());
        }
        log.info("deployment.mode={}, 同实例判定={}", deploy.getMode(), sameInstance ? "是" : "否");

        if (!errors.isEmpty()) {
            fail(errors);
        }
        log.info("启动自检通过");
    }

    /**
     * 跳过连库的自检路径：仍然校验配置合法性（只读标志、必填项、占位符、目标 schema 命名）。
     * <p>
     * 这些校验不依赖数据库，跳过它们等于放弃配置校验，所以必须保留。
     */
    private void runWithoutDb() {
        List<String> errors = new ArrayList<>();

        if (ds.getResearch().isReadonly()) {
            errors.add("research.readonly=true，目标库必须可写");
        }
        if (!ds.getIcu().isReadonly()) {
            errors.add("icu.readonly=false，源库绝不可写");
        }
        if (!ds.getDoctor().isReadonly()) {
            errors.add("doctor.readonly=false，源库绝不可写");
        }

        requireText(errors, ds.getIcu().getUrl(), "datasources.icu.url");
        requireText(errors, ds.getDoctor().getUrl(), "datasources.doctor.url");
        requireText(errors, ds.getResearch().getUrl(), "datasources.research.url");
        requireText(errors, ds.getIcu().getSchema(), "datasources.icu.schema");
        requireText(errors, ds.getDoctor().getSchema(), "datasources.doctor.schema");

        detectPlaceholders(errors, "datasources.icu.url", ds.getIcu().getUrl());
        detectPlaceholders(errors, "datasources.doctor.url", ds.getDoctor().getUrl());
        detectPlaceholders(errors, "datasources.research.url", ds.getResearch().getUrl());

        errors.addAll(TargetSchemaGuard.violations(ds));

        if (!errors.isEmpty()) {
            fail(errors);
        }
        log.warn("已跳过数据库自检，配置合法性校验通过");
    }

    private void connect(String name, String url, String user, String pwd, List<String> schemas,
                         List<String> errors, Map<String, InstanceFingerprint> fps,
                         Map<String, Dialect> dialects) {
        try (Connection conn = DriverManager.getConnection(url, user, pwd)) {
            // 连通性：真正执行一条语句，不能只靠 getConnection 成功
            try (var st = conn.createStatement()) {
                st.execute("SELECT 1");
            }
            try {
                InstanceFingerprint fp = InstanceFingerprint.read(conn);
                fps.put(name, fp);
                dialects.put(name, fp.dialect());
                List<String> missing = SchemaVerifier.missingSchemas(conn, fp.dialect(), schemas);
                if (!missing.isEmpty()) {
                    errors.add(name + " schema 不存在或当前账号不可见: " + String.join(", ", missing));
                } else {
                    log.info("{} schema 校验通过: {}", name, String.join(", ", schemas));
                }
            } catch (IllegalStateException e) {
                errors.add(name + ": " + e.getMessage());
            }
        } catch (SQLException e) {
            errors.add(name + " 连接或元数据校验失败: " + e.getMessage());
        }
    }

    private boolean allSameInstance(Map<String, InstanceFingerprint> fps) {
        if (fps.size() < 3) {
            return false;
        }
        InstanceFingerprint first = fps.values().iterator().next();
        return fps.values().stream().allMatch(first::sameInstanceAs);
    }

    private void requireText(List<String> errors, String value, String key) {
        if (value == null || value.isBlank()) {
            errors.add(key + " 未配置");
        }
    }

    private void detectPlaceholders(List<String> errors, String key, String value) {
        if (value != null && value.contains("<") && value.contains(">")) {
            errors.add(key + " 仍含未替换的占位符: " + value);
        }
    }

    private void fail(List<String> errors) {
        // 容器日志里最该看到的是这几行，而不是后面的调用栈。
        // 用醒目分隔线把失败原因与框架噪声隔开（方案 §16.1.3）。
        StringBuilder banner = new StringBuilder();
        banner.append("\n==================== 启动自检失败，拒绝启动 ====================\n");
        for (int i = 0; i < errors.size(); i++) {
            banner.append("  ").append(i + 1).append(") ").append(errors.get(i)).append('\n');
        }
        banner.append("===============================================================\n");
        log.error(banner.toString());

        // 异常消息里必须也带上具体原因：日志只给人看，异常还要被程序捕获与断言。
        // 只写「失败（N 项）」会让调用方（测试、上层包装）拿不到任何线索。
        throw new IllegalStateException(
                "启动自检失败（" + errors.size() + " 项）: " + String.join("; ", errors));
    }
}

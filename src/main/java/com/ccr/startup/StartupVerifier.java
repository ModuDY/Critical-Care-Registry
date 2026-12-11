package com.ccr.startup;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.config.DiagnosisProperties;
import com.ccr.config.EtlProperties;
import com.ccr.core.DeidentificationProperties;
import com.ccr.dq.DqProperties;
import com.ccr.dq.DqTemplateGuard;
import com.ccr.db.DataSourceRegistry;
import com.ccr.dialect.Dialect;
import com.ccr.dialect.InstanceFingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.sql.Connection;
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
    private final EtlProperties etl;
    private final DeidentificationProperties deid;
    private final DqProperties dq;
    private final DqTemplateGuard dqGuard;
    private final DiagnosisProperties diagnosis;
    private final DataSourceRegistry registry;

    public StartupVerifier(DataSourceProperties ds, DeploymentProperties deploy,
                           EtlProperties etl, DeidentificationProperties deid,
                           DqProperties dq, DqTemplateGuard dqGuard,
                           DiagnosisProperties diagnosis, DataSourceRegistry registry) {
        this.ds = ds;
        this.deploy = deploy;
        this.etl = etl;
        this.deid = deid;
        this.dq = dq;
        this.dqGuard = dqGuard;
        this.diagnosis = diagnosis;
        this.registry = registry;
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

        // 第 1 步：ETL 参数校验。纯配置项，与是否连库无关，两条路径都要做。
        errors.addAll(etl.validate());

        // 脱敏密钥：只在真正连库（生产）路径强制。
        // 开发模式不生成 map_patient，允许无密钥启动；一旦连库就必须有密钥，
        // 否则 map_patient.src_hash 会用空密钥生成"看似脱敏、实际可反查"的假哈希。
        errors.addAll(deid.validate());

        // DQ 参数与模板完整性：同样是纯配置/打包问题，与是否连库无关。
        // 模板缺失必须在启动期暴露：DQ 是夜间跑的，缺一条要到当天凌晨才发现，
        // 而"未执行"在报表上看起来只是"这项没数据"。
        errors.addAll(dq.validate());
        errors.addAll(dqGuard.validate());

        // 「什么算主要诊断」的类型优先级：同样是纯配置项，与是否连库无关。
        //
        // 【为什么必须在启动期拦】本项配错的表现是 is_primary_final 恒 '0' ——
        // 也就是 2026-12 那次现场事故的形态：队列页主要诊断覆盖 0/148、诊断列整列「—」，
        // 而对账完全平衡、页面不报错。空列表就是那个 bug 本身，不允许它出现在配置里。
        errors.addAll(diagnosis.validate());

        // 第 4 步：只读标志校验。不依赖连接，先做，失败最快。
        if (ds.getResearch().isReadonly()) {
            errors.add("research.readonly=true，目标库必须可写");
        }
        if (!ds.getIcu().isReadonly()) {
            errors.add("icu.readonly=false，源库绝不可写");
        }
        if (!ds.getDoctor().isReadonly()) {
            errors.add("doctor.readonly=false，源库绝不可写");
        }

        // 必填项校验：配置漏填要明确报错，而不是抛出空指针
        requireText(errors, ds.getIcu().getUrl(), "datasources.icu.url");
        requireText(errors, ds.getDoctor().getUrl(), "datasources.doctor.url");
        requireText(errors, ds.getResearch().getUrl(), "datasources.research.url");
        requireText(errors, ds.getIcu().getSchema(), "datasources.icu.schema");
        requireText(errors, ds.getDoctor().getSchema(), "datasources.doctor.schema");

        // 占位符未替换（样例文件里的 <HOST> 之类被原样带入生产是常见事故）
        detectPlaceholders(errors, "datasources.icu.url", ds.getIcu().getUrl());
        detectPlaceholders(errors, "datasources.doctor.url", ds.getDoctor().getUrl());
        detectPlaceholders(errors, "datasources.research.url", ds.getResearch().getUrl());

        // LIS 项目编码：不配就等于静默不取检验数据。
        //
        // 为什么必须在启动期拦：两院编码体系完全不同（A 院 502227/502330/502338，
        // B 院 200050/100010/100210），漏配时 LIS 会抽到 0 行，
        // 而 scope 机制让对账报「通过 0 = 0」——等式确实闭合、范围外行数如实报告，
        // 一路绿灯。直到有人发现 fact_lab 是空的、SOFA 凝血/肝/肾三项全缺。
        // 这种「静默地什么都没取」比丢数据更难发现，必须在启动时大声报错。
        if (ds.getIcu().getLisSofaCodes().size() != 3) {
            errors.add("datasources.icu.lis-sofa-codes 必须配置 3 个 LIS 项目编码"
                    + "（血小板计数 / 总胆红素 / 肌酐），当前 "
                    + ds.getIcu().getLisSofaCodes()
                    + "。实测两院编码不同：A 院 502227/502330/502338，"
                    + "B 院 200050/100010/100210；未配置时 LIS 会抽到 0 行"
                    + "且对账仍显示通过，fact_lab 将永久为空");
        }

        // 目标 schema 命名约束：必须 ICU_* 且不得与源库同名（见 TargetSchemaGuard 类注释）
        errors.addAll(TargetSchemaGuard.violations(ds));

        if (!errors.isEmpty()) {
            fail(errors);
        }

        // 【这一行是「现场配的和实际生效的是不是同一份」的唯一凭据】
        // 升级作业单要求现场在启动日志里核对它：条数与顺序必须与 yml 里写的一致。
        // 配置不热更新（无 @RefreshScope），所以这一行在进程生命周期内不会再变。
        log.info(diagnosis.describe());

        Map<String, InstanceFingerprint> fps = new LinkedHashMap<>();
        Map<String, Dialect> dialects = new LinkedHashMap<>();

        connect("icu", List.of(ds.getIcu().getSchema()), errors, fps, dialects);
        connect("doctor", List.of(ds.getDoctor().getSchema()), errors, fps, dialects);
        var targetSchemas = ds.getResearch().getSchemas();
        connect("research",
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

        // 第 5 步：mode 与指纹交叉校验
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

        // 第 6 步：事实表主键一致性（详见 FactPrimaryKeyGuard 类注释）
        //
        // 【为什么放在启动期硬拦，而不是只写进运维手册】
        // 020 是「存量库升级」脚本，按设计不自动执行。但漏跑的后果是静默的：
        // 按业务键的 DELETE+INSERT 对含 load_batch 的旧主键不判重，跨批次重复照旧产生，
        // 不报错、不告警，只是统计报表把同一行算两遍。
        // 实测吃过这个亏：fact_score 曾静默积累 560,051 条重复（98%），
        // 是人工比对行数才发现的。既然重复本身无声，就必须在启动时替它出声。
        //
        // 这里的 SQLException 也要记为错误：查不出主键就无法确认迁移是否完成，
        // 「查失败」不能当成「没问题」——那正是这类校验最容易被绕过的方式。
        try (Connection conn = registry.get("research").getConnection()) {
            errors.addAll(FactPrimaryKeyGuard.violations(
                    conn, researchDialect, targetSchemas.getCore()));
        } catch (SQLException e) {
            errors.add("无法校验事实表主键（不能确认 020 迁移是否已执行）: " + e.getMessage());
        }

        if (!errors.isEmpty()) {
            fail(errors);
        }
        log.info("启动自检通过");
    }

    /**
     * 跳过连库的自检路径：仍然校验配置合法性（只读标志、ETL 参数、目标 schema 命名）。
     * <p>
     * 这些校验不依赖数据库，跳过它们等于放弃配置校验，所以必须保留。
     *
     * <p><b>但「连接串与 schema 必填」这条不能保留</b>，否则本方法与它自己的前提矛盾：
     * 无库模式的整个用途就是「目标库还没建好时也能起服务看页面」，
     * 而那时 `url` / `schema` 恰恰是空的。实测踩到——
     * 加上必填校验后，即使 {@code deployment.skip-db-checks=true}，
     * 启动也会因「datasources.icu.url 未配置」等 5 项失败而被拒绝，
     * 于是这个开关<b>从来没有真正可用过</b>，README 里写的「跳过时仍可启动」是假的。
     * <p>
     * 无库模式真正的价值在于：能在<b>没有任何数据库</b>的机器上验证
     * 「镜像能起、页面能开、登录能走」这三件事。要求填连接串就把它变成了
     * 「必须有库才能验证无库模式」，逻辑上不成立。
     * <p>
     * 与库有关的校验（连通性、方言、指纹、schema 存在性）本来就在
     * {@link #connect} 里，本路径不会走到。
     */
    private void runWithoutDb() {
        List<String> errors = new ArrayList<>();

        errors.addAll(etl.validate());
        // DQ 参数是纯配置项，开发模式下也要拦非法值；
        // 但不校验模板完整性——开发模式不跑 DQ，缺模板不影响本次流程测试
        errors.addAll(dq.validate());
        // 主要诊断类型优先级：纯配置项，不连库也能校验。
        // 开发/演示模式下空列表同样危险 —— 演示用的数据集若没有主要诊断，
        // 页面会显示「诊断列全空」，而那正是本项要防的形态。
        errors.addAll(diagnosis.validate());

        if (ds.getResearch().isReadonly()) {
            errors.add("research.readonly=true，目标库必须可写");
        }
        if (!ds.getIcu().isReadonly()) {
            errors.add("icu.readonly=false，源库绝不可写");
        }
        if (!ds.getDoctor().isReadonly()) {
            errors.add("doctor.readonly=false，源库绝不可写");
        }

        // 【刻意不校验 url / schema 非空】见方法注释。已配置的值仍要查占位符——
        // 空值放行，但「填了一半的 <ICU_HOST>」必须拦住，那才是真配错。
        detectPlaceholders(errors, "datasources.icu.url", ds.getIcu().getUrl());
        detectPlaceholders(errors, "datasources.doctor.url", ds.getDoctor().getUrl());
        detectPlaceholders(errors, "datasources.research.url", ds.getResearch().getUrl());

        // 目标库命名约束与连接串无关：即使不连库，也能提前发现
        // 「目标库指向了存量库」或「四层 schema 填成四个不同值」。
        // 这两类错误在正式切到连库模式时才暴露就太晚了。
        errors.addAll(TargetSchemaGuard.violations(ds));

        if (!errors.isEmpty()) {
            fail(errors);
        }
        // 无库模式也要打这一行：现场排查「诊断列为什么全空」时，
        // 第一件事就是确认生效的规则清单——无库启动同样有这份配置。
        log.info(diagnosis.describe());
        log.warn("已跳过数据库自检，配置合法性校验通过（未校验连通性 / 方言 / schema 存在性）");
    }

    /**
     * 通过连接池做连通性校验：这样校验的是<b>池本身</b>能否建立连接，
     * 而不是另开一条 {DriverManager} 直连却漏掉池参数错误。
     */
    private void connect(String name, List<String> schemas,
                         List<String> errors, Map<String, InstanceFingerprint> fps,
                         Map<String, Dialect> dialects) {
        try (Connection conn = registry.get(name).getConnection()) {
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
        } catch (RuntimeException e) {
            // HikariCP 建池失败抛的是 PoolInitializationException（RuntimeException），
            // 不是 SQLException。只接 SQLException 会让它穿透出去，
            // 用户就看不到「启动自检失败」横幅，只能对着原始堆栈猜。
            errors.add(name + " 连接池初始化失败: " + rootMessage(e));
        }
    }

    /**
     * 把异常链上每一层的消息拼起来。
     * <p>
     * 单纯取 {@code e.getMessage()} 只能拿到 "Failed to initialize pool: 网络通信异常"，
     * 看不出是端口不通、认证失败还是库名错。真正的线索在最内层的 cause 里。
     */
    private String rootMessage(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 6) {
            String m = t.getMessage();
            if (m != null && !m.isBlank() && sb.indexOf(m) < 0) {
                if (sb.length() > 0) {
                    sb.append(" <- ");
                }
                sb.append(m);
            }
            t = t.getCause();
        }
        return sb.length() == 0 ? e.getClass().getSimpleName() : sb.toString();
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

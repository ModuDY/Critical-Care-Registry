package com.ccr.startup;

import com.ccr.config.DataSourceProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 目标 schema 的命名约束校验（方案 §3.2 / §3.7）。
 * <p>
 * 存在的理由来自一次真实事故：为了让启动自检「通过」，把 research 的目标
 * schema 填成了存量库 {@code zing_sci_db_prod}。自检确实过了，但那是自欺——
 * 它把<b>只读的存量科研库</b>当成了可写目标库，真正跑 ETL 会直接污染它，
 * 同时也掩盖了「ICU_* 四个 schema 尚未创建」这个真实待办。
 * <p>
 * 所以这里把「目标 schema 必须是本系统自建的 ICU_*、且不得与任何源库同名」
 * 变成硬约束，让下次同类错误在启动阶段就被挡住。
 */
public final class TargetSchemaGuard {

    /**
     * 目标 schema 的统一前缀：本系统自建对象必须以此开头。
     * <p>
     * 全小写，与 {@link DataSourceProperties.Research.Schemas} 的默认值和
     * {@code deploy/sql} 的建库脚本一致。比较时统一转大写，
     * 这样即使院方 DBA 手写成 {@code ICU_STG} 也能通过——这里要拦的是
     * 「指向存量库」，不是大小写风格。
     */
    public static final String TARGET_PREFIX = "ICU_";

    private TargetSchemaGuard() {
    }

    /**
     * @return 违反约束的说明；为空表示通过
     */
    public static List<String> violations(DataSourceProperties ds) {
        List<String> problems = new ArrayList<>();
        DataSourceProperties.Research.Schemas s = ds.getResearch().getSchemas();

        List<String> targets = List.of(s.getStg(), s.getCore(), s.getDerived(), s.getResearch());

        // 1) 目标 schema 必须是 ICU_* 前缀
        for (String t : targets) {
            if (t == null || t.isBlank()) {
                problems.add("research.schemas 存在空值，四个目标 schema 必须显式配置");
                continue;
            }
            if (!t.toUpperCase(Locale.ROOT).startsWith(TARGET_PREFIX)) {
                problems.add("research schema '" + t + "' 不是本系统自建对象（应以 " + TARGET_PREFIX
                        + " 开头）。若指向存量库，抽取会污染该库");
            }
        }

        // 2) 目标 schema 不得与源库同名——同名意味着「读的就是写的」，必须禁止
        List<String> sources = new ArrayList<>();
        if (ds.getIcu().getSchema() != null) sources.add(ds.getIcu().getSchema());
        if (ds.getDoctor().getSchema() != null) sources.add(ds.getDoctor().getSchema());
        for (String t : targets) {
            if (t == null) continue;
            for (String src : sources) {
                if (t.equalsIgnoreCase(src)) {
                    problems.add("research schema '" + t + "' 与源库 schema 同名，"
                            + "读写同一 schema 会污染源数据");
                }
            }
        }

        // 3) 四个目标 schema 必须物理隔离，不得重复
        // 注意：只在非空项之间比较，空值问题已由上一条报出，避免重复报错
        List<String> nonNull = targets.stream().filter(t -> t != null && !t.isBlank())
                .map(t -> t.toUpperCase(Locale.ROOT)).toList();
        if (nonNull.stream().distinct().count() < nonNull.size()) {
            problems.add("research 四个目标 schema 存在重复: " + String.join(", ", targets)
                    + "；STG/CORE/DERIVED/RESEARCH 必须物理隔离");
        }

        return problems;
    }
}

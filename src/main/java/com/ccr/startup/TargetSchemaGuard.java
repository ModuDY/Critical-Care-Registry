package com.ccr.startup;

import com.ccr.config.DataSourceProperties;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 目标库的命名约束校验（方案 §3.2 / §3.7）。
 * <p>
 * 存在的理由来自一次真实事故：为了让启动自检「通过」，把 research 的目标
 * schema 填成了存量库 {@code zing_sci_db_prod}。自检确实过了，但那是自欺——
 * 它把<b>只读的存量科研库</b>当成了可写目标库，真正跑 ETL 会直接污染它，
 * 同时也掩盖了「目标库尚未创建」这个真实待办。
 * <p>
 * 所以这里把「目标库必须是本系统自建的、且不得与任何源库同名」变成硬约束，
 * 让下次同类错误在启动阶段就被挡住。
 *
 * <p><b>2026-10 架构调整：四库 → 单库。</b>
 * 原先四个独立 schema（{@code icu_stg/core/derived/research}）改为一个库
 * {@code zing_ccr_db_prod}，四层靠表名前缀区分（{@code stg_ / map_ / dim_ /
 * fact_ / derived_ / research_ / job_}）。
 * 因此「四个目标必须互不相同」这条旧规则**反过来**了：
 * <ul>
 *   <li>四层取不同值 ⇒ 意味着四库分家，属未完成的架构迁移，拒绝启动；</li>
 *   <li>四层取同一个值 ⇒ 单库，正常。</li>
 * </ul>
 * 这个反转必须显式校验，否则改一半的配置（比如只改了 core）会静默把数据写进两个库。
 */
public final class TargetSchemaGuard {

    /**
     * 目标库的命名前缀：本系统自建对象必须以此开头。
     * <p>
     * 沿用院方 {@code zing_<系统>_db_<环境>} 的实测规律，{@code ccr} 标识本平台。
     * 比较时统一转大写——这里要拦的是「指向存量库」，不是大小写风格。
     */
    public static final String TARGET_PREFIX = "ZING_CCR_";

    private TargetSchemaGuard() {
    }

    /**
     * @return 违反约束的说明；为空表示通过
     */
    public static List<String> violations(DataSourceProperties ds) {
        List<String> problems = new ArrayList<>();
        DataSourceProperties.Research.Schemas s = ds.getResearch().getSchemas();

        List<String> targets = List.of(s.getStg(), s.getCore(), s.getDerived(), s.getResearch());

        // 1) 目标库必须显式配置且带本系统前缀
        for (String t : targets) {
            if (t == null || t.isBlank()) {
                problems.add("research.schemas 存在空值，目标库必须显式配置");
                continue;
            }
            if (!t.toUpperCase(Locale.ROOT).startsWith(TARGET_PREFIX)) {
                problems.add("research schema '" + t + "' 不是本系统自建对象（应以 " + TARGET_PREFIX
                        + " 开头）。若指向存量库，抽取会污染该库");
            }
        }

        // 2) 目标库不得与源库同名——同名意味着「读的就是写的」，必须禁止
        Set<String> sources = new LinkedHashSet<>();
        if (ds.getIcu().getSchema() != null) {
            sources.add(ds.getIcu().getSchema());
        }
        if (ds.getDoctor().getSchema() != null) {
            sources.add(ds.getDoctor().getSchema());
        }
        for (String t : targets) {
            if (t == null || t.isBlank()) {
                continue;
            }
            for (String src : sources) {
                if (t.equalsIgnoreCase(src)) {
                    problems.add("research schema '" + t + "' 与源库 schema 同名，"
                            + "读写同一 schema 会污染源数据");
                }
            }
        }

        // 3) 单库方案：四层必须指向同一个库
        // 与旧规则相反——旧规则禁止重复（四库必须隔离），现在禁止不一致（必须同库）。
        // 半改状态的危害：数据分散到两个库，页面能跑但报表缺一半，且很难看出问题在哪。
        List<String> nonBlank = targets.stream()
                .filter(t -> t != null && !t.isBlank())
                .map(t -> t.toUpperCase(Locale.ROOT))
                .toList();
        if (nonBlank.size() == targets.size()
                && nonBlank.stream().distinct().count() > 1) {
            problems.add("research 四层 schema 必须指向同一个库（当前为单库方案），实际: "
                    + String.join(", ", targets)
                    + "；四层靠表名前缀区分，不是靠分库");
        }

        return problems;
    }
}

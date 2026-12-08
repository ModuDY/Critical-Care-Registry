package com.ccr.web.auth;

import java.util.List;
import java.util.Locale;

/**
 * 角色的唯一判定处。
 *
 * <p><b>为什么必须收敛到这里：</b>原先 {@code requireAdmin}/{@code requireWriter}
 * 在 ApiController、PackController、ChartExportController 三个类里各写一份，
 * 判断条件是「字符串等不等于 ADMIN / RESEARCHER」。加第四、第五个角色时，
 * 漏改其中任意一处不会报错 —— 只会让某个角色在某个入口被放行。
 * 权限判定散落的代价不是编译失败，而是「看起来都对」。
 *
 * <p><b>角色与清单的对应：</b>
 * <ul>
 *   <li>{@code ADMIN} 管理员 —— 全权，含账号管理与审计</li>
 *   <li>{@code PI} 首席研究员 —— 建课题、管成员、管授权、出包</li>
 *   <li>{@code RA} 研究助理 —— 建队列与数据集、出包</li>
 *   <li>{@code ANALYST} 数据分析师 —— 建数据集、导出分析，不管理账号与他人授权</li>
 *   <li>{@code VIEWER} 只读 —— 只能看，不能产生任何数据资产</li>
 * </ul>
 *
 * <p><b>{@code RESEARCHER} 的兼容：</b>上线前的账号只有 ADMIN / RESEARCHER / VIEWER
 * 三种。RESEARCHER 归一化为 RA —— 它原来的能力（建数据集、导出、出包）
 * 与 RA 完全重合。不保留这个映射，升级当天所有研究者账号会集体失去写权限，
 * 而现场只会看到「按钮点了没反应」。
 *
 * <p><b>为什么不用 Spring Security：</b>本平台的鉴权只有「登录 + 角色能力」两层，
 * 引入一整套框架要新增配置、过滤器链与表达式语言，而验收要的是可解释的矩阵。
 * 一个枚举表比一堆 {@code @PreAuthorize} 字符串更好核对。
 */
public final class RolePolicy {

    /** 可分配给账号的角色，顺序即前端下拉顺序 */
    public static final List<String> ROLES =
            List.of("ADMIN", "PI", "RA", "ANALYST", "VIEWER", "ENTERER");

    /** 能力点。新增能力时在此加一项，并在 {@link #can} 的 switch 里显式给结论 */
    public enum Capability {
        /** 账号增删改、重置口令、看审计 */
        USER_MANAGE,
        /** 建课题、改课题 */
        PROJECT_WRITE,
        /** 删课题 */
        PROJECT_DELETE,
        /** 建/重建数据集 */
        DATASET_BUILD,
        /** 删数据集 */
        DATASET_DELETE,
        /** 导出数据（数据集 CSV/XLSX、图表） */
        EXPORT,
        /** 出研究包 */
        PACK_CREATE,
        /** 触发 ETL、重置任务 */
        ETL_RUN,
        /** 管理项目成员与数据集授权 */
        ACL_MANAGE,
        /** 通用写操作（沿用旧的 requireWriter 语义：能产生数据资产） */
        WRITE,
        /**
         * 研究侧录入（录入目标是一张受限的研究录入表，<b>不落 {@code fact_*} 事实表</b>）。
         *
         * <p><b>它和 {@link #WRITE} 是两件事</b>：WRITE 意味着「能建数据集、能出包、
         * 能改课题」，而 DATA_ENTRY 只意味着「能往一个受限入口写几行录入数据」。
         * 把 DATA_ENTRY 等同于 WRITE 会让数据录入员拿到建表与导出的能力，
         * 那正好是甲方最不想要的那个组合。
         *
         * <p><b>当前没有端点消费它</b>（录入范围与字段尚未确认）。它只通过
         * {@code GET /api/auth/status} 的 {@code capabilities} 下发，
         * 供前端决定是否显示「数据录入」入口；接口侧仍逐个用
         * {@link #can} 校验，隐藏按钮不等于鉴权。
         */
        DATA_ENTRY,
        /**
         * 变量字典定义（显示名 / 单位 / 分组 / 排序 / 是否启用）。
         *
         * <p><b>为什么不是 {@link #WRITE}：</b>这一层配置是<b>全院共用</b>的 ——
         * 改一个变量的中文名，所有课题的变量清单与出包字典同时变。
         * 让 PI/RA/ANALYST 都能改，等于让「某个人顺手改个单位」变成
         * 「所有人下次出包的单位都换了」，而这个改动不会出现在任何课题记录里。
         * 故只给 ADMIN。
         */
        VARIABLE_DEF_MANAGE,
        /**
         * 文献库导入（把 CSV 灌进 {@code research_literature}）。
         *
         * <p><b>为什么是独立一项，而不是复用 {@link #WRITE}：</b>WRITE 的语义是
         * 「能建本课题的数据集、能出包」——那是我自己的研究动作，影响范围限于
         * 自己名下。文献库是<b>全院共用的一份参照</b>：导入一次，所有人的检索结果
         * 都跟着变；导错一批（重复、错期刊、兽医文献混进来）也没有「撤回到上一版」
         * 的路径，只能靠再导一次覆盖。把这件事和「建数据集」放在同一项能力上，
         * 等于让每个研究助理都能改全院的文献库。
         *
         * <p><b>为什么只给 ADMIN（而不是按 §10 第 3 问另设「文献管理员」）：</b>
         * 现网账号不到二十个、维护人就是管理员本人；多一个角色意味着登录页、
         * 账号页、审计页三处都要多一档说明，而实际收益是零。等图书馆或科研处
         * 真的要代管时再加角色，那时也只改这一个 switch。
         *
         * <p><b>只读文献不需要它</b>：检索与详情任何登录用户都能用 ——
         * 「能查别人写过什么」是研究的起点，给只读角色也开着。
         */
        LITERATURE_MANAGE,
        /**
         * 课题伦理与方案信息的维护（伦理状态 / 批件号 / 批件日期 / 有效期 /
         * 知情同意状态 / 方案版本 / 伦理负责人 / 数据使用范围 + 修订记录）。
         *
         * <p><b>为什么不复用 {@link #WRITE}：</b>WRITE 给 PI / RA / ANALYST
         * （见 {@link #can}），而伦理状态是<b>课题能否对外发数据的合规凭据</b>。
         * 让 ANALYST 能改，等于让数据分析师能把自己的课题标成「已批准」——
         * 而这份凭据最后会被抄进论文方法学与伦理申报材料。
         *
         * <p><b>为什么不复用 {@link #ACL_MANAGE}：</b>那是「管成员与授权」，
         * 与伦理合规无关。混用会让「谁能改伦理状态」这个问题只能靠读两个
         * 不相关能力的注释才能回答。
         *
         * <p><b>为什么不复用 {@link #PROJECT_WRITE}：</b>PROJECT_WRITE 已经是
         * 「PI 能改课题」，语义上最接近，但它同时是「建课题/改课题」的总开关。
         * 课题的日常字段（阶段、进度、描述、队列快照）本就该由 PI 改，
         * 而伦理凭据需要更窄的授权面 —— 两者合成一项，将来想放开
         * 「RA 可以改课题阶段」时就必须连带放开伦理，或者再加一个能力。
         *
         * <p>与 {@link #VARIABLE_DEF_MANAGE} / {@link #LITERATURE_MANAGE}
         * 同一族：<b>影响范围超出「我自己的研究动作」的操作，必须独立成项。</b>
         *
         * <p><b>它收窄了现有权限吗？没有。</b>本轮之前 {@code ProjectService.update}
         * 根本不认伦理字段，所以 ANALYST 通过 WRITE 走不到这里；
         * 实际是「从不能改变成不能改」。但 <b>{@code update} 一旦扩展伦理字段，
         * 若不同时加这项校验，ANALYST 立刻就能改伦理状态</b> ——
         * 这两件事必须同一个任务完成，不能拆。
         */
        ETHICS_MANAGE
    }

    private RolePolicy() {
    }

    /**
     * 角色归一化。未知值一律降级为 VIEWER —— 宁可少给权限。
     *
     * <p>取不到角色（null/空）也按 VIEWER 处理：这是「表里少一列」或
     * 「历史数据没填」时的安全侧默认，不抛异常。抛异常会让登录成功但每个
     * 页面都 500，现场无法自行恢复。
     */
    public static String normalize(String role) {
        if (role == null || role.isBlank()) {
            return "VIEWER";
        }
        String r = role.trim().toUpperCase(Locale.ROOT);
        if ("RESEARCHER".equals(r)) {
            return "RA";
        }
        return ROLES.contains(r) ? r : "VIEWER";
    }

    /** 角色中文名，仅供展示 */
    public static String label(String role) {
        return switch (normalize(role)) {
            case "ADMIN" -> "管理员";
            case "PI" -> "首席研究员";
            case "RA" -> "研究助理";
            case "ANALYST" -> "数据分析师";
            case "ENTERER" -> "数据录入员";
            default -> "只读";
        };
    }

    /**
     * 是否具备某项能力。
     *
     * <p>写成显式 switch 而不是「角色集合 contains」，是为了新增能力时
     * 编译器不会提醒你（枚举加项不报错），但代码评审时这一屏能一眼看出
     * 每个角色给了什么 —— 权限表最怕的是「顺手都给了 true」。
     */
    public static boolean can(String role, Capability cap) {
        String r = normalize(role);
        if ("ADMIN".equals(r)) {
            return true;
        }
        return switch (cap) {
            case USER_MANAGE -> false;
            case PROJECT_WRITE -> "PI".equals(r);
            case PROJECT_DELETE -> false;
            case DATASET_BUILD -> "PI".equals(r) || "RA".equals(r) || "ANALYST".equals(r);
            case DATASET_DELETE -> "PI".equals(r);
            case EXPORT -> "PI".equals(r) || "RA".equals(r) || "ANALYST".equals(r);
            case PACK_CREATE -> "PI".equals(r) || "RA".equals(r);
            case ETL_RUN -> false;
            case ACL_MANAGE -> "PI".equals(r);
            case WRITE -> "PI".equals(r) || "RA".equals(r) || "ANALYST".equals(r);
            // ENTERER 是「只能往一个受限入口写」的角色，不是「VIEWER + 写」：
            // 它拿不到 WRITE / EXPORT / DATASET_BUILD / PACK_CREATE 中的任何一项。
            // PI 与 RA 顺手也有录入能力——他们本来就能建数据集，
            // 挡住录入只会让他们改用「先建一个一人数据集」的绕路。
            case DATA_ENTRY -> "ENTERER".equals(r) || "PI".equals(r) || "RA".equals(r);
            // 变量字典定义是全院共用的显示层配置：只有 ADMIN 能改。
            // 理由见 Capability.VARIABLE_DEF_MANAGE 的注释
            case VARIABLE_DEF_MANAGE -> false;
            // 文献导入同理但更强：文献库全院共用，且没有版本回退路径，
            // 导错一批只能再导一次覆盖。故也只给 ADMIN（理由见能力注释）
            case LITERATURE_MANAGE -> false;
            // 伦理凭据只给 PI：它是课题能否对外发数据的合规依据，
            // 而 ANALYST / RA 若能改，就能把自己的课题标成「已批准」。
            // ADMIN 已在上面全权返回 true。理由见 Capability.ETHICS_MANAGE 的注释
            case ETHICS_MANAGE -> "PI".equals(r);
        };
    }

    /**
     * 当前角色的能力快照，供 {@code GET /api/auth/status} 下发。
     *
     * <p><b>下发的用途只是「裁按钮」</b>，不是鉴权。每个接口仍然各自调
     * {@link #can} 校验 —— 隐藏按钮挡住的是「误点」，不是「越权」。
     *
     * <p>键名用能力枚举名（{@code WRITE}/{@code DATA_ENTRY}…），前端按名取，
     * 不在前端维护第二份角色-能力矩阵：那份表迟早与这里不一致，
     * 而不一致的表现是「按钮能点但点了 403」。
     */
    public static java.util.Map<String, Boolean> capabilities(String role) {
        java.util.Map<String, Boolean> m = new java.util.LinkedHashMap<>();
        for (Capability cap : Capability.values()) {
            m.put(cap.name(), can(role, cap));
        }
        return m;
    }
}

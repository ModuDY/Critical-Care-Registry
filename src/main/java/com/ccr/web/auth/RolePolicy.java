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
    public static final List<String> ROLES = List.of("ADMIN", "PI", "RA", "ANALYST", "VIEWER");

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
        WRITE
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
        };
    }
}

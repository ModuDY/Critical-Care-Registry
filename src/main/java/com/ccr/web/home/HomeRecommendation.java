package com.ccr.web.home;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 首页「推荐课题」的排序规则 —— 纯函数，不碰库。
 *
 * <p><b>为什么单独抽一个类</b>：推荐的排序规则是这条需求里唯一会被反复讨论的部分
 * （"为什么给我推这个？"）。把它放在 Service 里、混在三条 SQL 中间，每次调规则
 * 都要连库验证；抽成纯函数之后，规则本身可以用固定输入直接断言。
 *
 * <p><b>规则为什么是三条而不是推荐模型</b>：本平台没有用户行为日志
 * （点过什么、看过多久都没记），任何"协同过滤"在数据上都是假的。
 * 三条规则全部来自库里已有的事实：
 * <ol>
 *   <li>{@code 同主题} —— 我参与的课题与我关注的主题，和候选课题有交集。
 *       这是最像"研究方向相近"的一条；</li>
 *   <li>{@code 同负责人} —— 候选课题的负责人与我的课题负责人相同。
 *       院内真实协作形态是"跟着老板的几个课题跑"；</li>
 *   <li>{@code 最近活跃} —— 前两条都不成立时的兜底，按最近活跃排。
 *       至少不会推一个三年没动过的课题。</li>
 * </ol>
 *
 * <p><b>{@code 同主题} 优先于 {@code 同负责人}</b>：主题是学科方向，
 * 负责人是组织关系。一个已结题的课题挂在同一个负责人名下时，
 * 它对"我现在该做什么"的参考价值低于另一个同方向、还在推进的课题。
 */
public final class HomeRecommendation {

    public static final String REASON_TOPIC = "同主题";
    public static final String REASON_OWNER = "同负责人";
    public static final String REASON_ACTIVE = "最近活跃";

    private HomeRecommendation() {
    }

    /**
     * 一个候选课题。
     *
     * @param topicCodes 该课题关联的科研主题编码（可为空列表）
     * @param lastActiveTime 最近活跃时刻，格式 {@code yyyy-MM-dd HH:mm:ss}；可空
     */
    public record Candidate(String projectCode, String projectName, String ownerName,
                            String stage, List<String> topicCodes, String lastActiveTime) {
    }

    /**
     * 一条推荐结果。
     *
     * @param reason       规则名（同主题 / 同负责人 / 最近活跃）
     * @param reasonDetail 一句人话依据，页面直接显示
     */
    public record Item(String projectCode, String projectName, String reason, String reasonDetail) {
    }

    /**
     * 排序 + 去重 + 截断。
     *
     * @param candidates     全部候选（调用方已从库里取全量，不做 SQL 筛选）
     * @param myProjectCodes 我已是成员的课题 —— <b>必须排除</b>：
     *                       推一个我已经在做的课题，是最容易被当成"推荐坏了"的一种结果
     * @param myTopicCodes   我关注的主题集合
     * @param myOwnerNames   与我相关的负责人名集合（我的课题负责人 + 本人显示名）
     * @param limit          最多几条（首页固定 3）
     */
    public static List<Item> recommend(List<Candidate> candidates, Set<String> myProjectCodes,
                                       Set<String> myTopicCodes, Set<String> myOwnerNames,
                                       int limit) {
        List<Item> items = new ArrayList<>();
        if (candidates == null || limit <= 0) {
            return items;
        }
        Set<String> mine = myProjectCodes == null ? Set.of() : myProjectCodes;
        Set<String> topics = myTopicCodes == null ? Set.of() : myTopicCodes;
        Set<String> owners = myOwnerNames == null ? Set.of() : myOwnerNames;

        List<Ranked> ranked = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Candidate c : candidates) {
            if (c == null || c.projectCode() == null || c.projectCode().isBlank()) {
                continue;
            }
            if (mine.contains(c.projectCode()) || !seen.add(c.projectCode())) {
                continue;
            }
            String sharedTopic = firstSharedTopic(c.topicCodes(), topics);
            if (sharedTopic != null) {
                ranked.add(new Ranked(0, c, REASON_TOPIC, "同属主题 " + sharedTopic));
            } else if (c.ownerName() != null && owners.contains(c.ownerName())) {
                ranked.add(new Ranked(1, c, REASON_OWNER, "负责人 " + c.ownerName()));
            } else {
                ranked.add(new Ranked(2, c, REASON_ACTIVE,
                        "最近更新 " + day(c.lastActiveTime())));
            }
        }
        // 同规则内按最近活跃倒序；时间相同再按编码，保证输出可复现
        // （不确定的顺序会让"顺序变了"无法判断是数据变了还是排序不稳）
        ranked.sort(Comparator.comparingInt(Ranked::rank)
                .thenComparing((Ranked r) -> nullToEmpty(r.candidate().lastActiveTime()),
                        Comparator.reverseOrder())
                .thenComparing(r -> r.candidate().projectCode()));
        for (Ranked r : ranked) {
            if (items.size() >= limit) {
                break;
            }
            items.add(new Item(r.candidate().projectCode(), r.candidate().projectName(),
                    r.reason(), r.detail()));
        }
        return items;
    }

    private static String firstSharedTopic(List<String> topicCodes, Set<String> mine) {
        if (topicCodes == null || mine.isEmpty()) {
            return null;
        }
        for (String t : topicCodes) {
            if (t != null && mine.contains(t)) {
                return t;
            }
        }
        return null;
    }

    private static String day(String ts) {
        if (ts == null || ts.isBlank()) {
            return "（无记录）";
        }
        return ts.length() >= 10 ? ts.substring(0, 10) : ts;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private record Ranked(int rank, Candidate candidate, String reason, String detail) {
    }
}

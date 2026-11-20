package com.ccr.web.home;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 推荐规则与首页纯函数的断言。
 *
 * <p><b>为什么这些断言值得写</b>：推荐是首页唯一"用户会追问为什么"的地方。
 * 规则错了不会有任何报错 —— 只会推一个不对的课题，而看代码时每条规则
 * 都长得完全合理。故把三条规则的优先级、排除、去重、截断逐条钉死。
 */
class HomeRecommendationTest {

    private static HomeRecommendation.Candidate c(String code, String name, String owner,
                                                  List<String> topics, String active) {
        return new HomeRecommendation.Candidate(code, name, owner, "analysis", topics, active);
    }

    @Test
    @DisplayName("同主题优先于同负责人，同负责人优先于最近活跃")
    void reasonPriority() {
        List<HomeRecommendation.Candidate> candidates = List.of(
                // 最近活跃：主题与负责人都不同
                c("P-003", "丙", "张主任", List.of("T-9"), "2026-11-20 10:00:00"),
                // 同负责人
                c("P-002", "乙", "李主任", List.of("T-9"), "2026-11-19 10:00:00"),
                // 同主题（也同负责人，但按同主题计）
                c("P-001", "甲", "李主任", List.of("T-1"), "2026-11-18 10:00:00"));

        List<HomeRecommendation.Item> items = HomeRecommendation.recommend(
                candidates, Set.of(), Set.of("T-1"), Set.of("李主任"), 3);

        assertEquals(3, items.size());
        assertEquals("P-001", items.get(0).projectCode(), "同主题必须排第一");
        assertEquals(HomeRecommendation.REASON_TOPIC, items.get(0).reason());
        assertEquals("P-002", items.get(1).projectCode(), "同负责人排第二");
        assertEquals(HomeRecommendation.REASON_OWNER, items.get(1).reason());
        assertEquals("P-003", items.get(2).projectCode(), "其余按最近活跃兜底");
        assertEquals(HomeRecommendation.REASON_ACTIVE, items.get(2).reason());
        assertTrue(items.get(2).reasonDetail().contains("2026-11-20"),
                "兜底项的说明里要带日期，否则用户看不出为什么是它");
    }

    @Test
    @DisplayName("我已是成员的课题必须排除——推荐自己在做的课题是最容易被当成坏了")
    void excludesMyProjects() {
        List<HomeRecommendation.Candidate> candidates = List.of(
                c("P-001", "甲", "李主任", List.of("T-1"), "2026-11-20 10:00:00"),
                c("P-002", "乙", "李主任", List.of("T-1"), "2026-11-19 10:00:00"));

        List<HomeRecommendation.Item> items = HomeRecommendation.recommend(
                candidates, Set.of("P-001"), Set.of("T-1"), Set.of("李主任"), 3);

        assertEquals(1, items.size());
        assertEquals("P-002", items.get(0).projectCode());
    }

    @Test
    @DisplayName("同一规则内按最近活跃倒序，且最多 3 条")
    void recentFirstAndLimit() {
        List<HomeRecommendation.Candidate> candidates = List.of(
                c("P-001", "甲", "张三", List.of(), "2026-11-01 10:00:00"),
                c("P-002", "乙", "张三", List.of(), "2026-11-03 10:00:00"),
                c("P-003", "丙", "张三", List.of(), "2026-11-02 10:00:00"),
                c("P-004", "丁", "张三", List.of(), "2026-11-04 10:00:00"));

        List<HomeRecommendation.Item> items = HomeRecommendation.recommend(
                candidates, Set.of(), Set.of(), Set.of(), 3);

        assertEquals(3, items.size(), "首页固定最多 3 条");
        assertEquals("P-004", items.get(0).projectCode());
        assertEquals("P-002", items.get(1).projectCode());
        assertEquals("P-003", items.get(2).projectCode());
        assertFalse(items.stream().anyMatch(i -> i.projectCode().equals("P-001")),
                "最久没活跃的那条应被截掉");
    }

    @Test
    @DisplayName("活跃时间相同时按编码排序，保证顺序可复现")
    void stableOrderOnTie() {
        List<HomeRecommendation.Candidate> candidates = List.of(
                c("P-009", "壬", "张三", List.of(), "2026-11-03 10:00:00"),
                c("P-008", "辛", "张三", List.of(), "2026-11-03 10:00:00"));

        List<HomeRecommendation.Item> items = HomeRecommendation.recommend(
                candidates, Set.of(), Set.of(), Set.of(), 3);

        assertEquals("P-008", items.get(0).projectCode());
        assertEquals("P-009", items.get(1).projectCode());
    }

    @Test
    @DisplayName("首页纯函数：活跃度取两者较大者；生效状态三态 + 已停用")
    void pureHelpers() {
        assertEquals("2026-11-20 10:00:00",
                HomeService.later("2026-11-18 10:00:00", "2026-11-20 10:00:00"));
        assertEquals("2026-11-18 10:00:00",
                HomeService.later("2026-11-18 10:00:00", null));
        assertEquals(null, HomeService.later(null, null));

        LocalDateTime now = LocalDateTime.of(2026, 11, 20, 12, 0);
        assertEquals("生效中", HomeService.stateOf(null, null, "1", now));
        assertEquals("未开始", HomeService.stateOf(
                java.sql.Timestamp.valueOf("2026-12-01 00:00:00"), null, "1", now));
        assertEquals("已过期", HomeService.stateOf(null,
                java.sql.Timestamp.valueOf("2026-11-01 00:00:00"), "1", now));
        assertEquals("已停用", HomeService.stateOf(null, null, "0", now),
                "停用的内容一律显示已停用，不参与生效期判断");
    }
}

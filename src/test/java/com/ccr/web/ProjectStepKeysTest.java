package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 课题列表的 stepKeys 分组与排期回归（使用内存库）。
 *
 * <p>守的是「同一个课题的步骤键只出现一次、顺序稳定、只含五步」。
 * 这里出错的后果很隐蔽：某课题少一项或多一项，列表页显示 3/5 而工作台显示 4/5，
 * 两个页面各自看都「有依据」，只有并排比对才发现矛盾——
 * 所以判据只能有一处，而这一处依赖的输入必须是对的。
 */
class ProjectStepKeysTest {

    @Test
    @DisplayName("仅排期不算完成，排期后确认可持久化，撤销后重新排期不恢复旧进度")
    void planAndConfirmationAreIndependent() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var registry = mock(DataSourceRegistry.class);
        when(registry.getResearch()).thenReturn(source);
        var props = new DataSourceProperties();
        props.getResearch().getSchemas().setCore("public");
        var service = new ProjectService(registry, props);
        try (var connection = source.getConnection(); var st = connection.createStatement()) {
            st.execute("CREATE TABLE research_project_step (project_code VARCHAR, step_key VARCHAR, "
                    + "plan_date DATE, done_time TIMESTAMP, done_by VARCHAR, evidence_json VARCHAR, note VARCHAR, "
                    + "create_by VARCHAR, create_time TIMESTAMP, update_by VARCHAR, update_time TIMESTAMP, "
                    + "del_flag VARCHAR, del_by VARCHAR, del_time TIMESTAMP, PRIMARY KEY(project_code,step_key))");
            st.execute("CREATE TABLE research_project (project_code VARCHAR, cohort_filter VARCHAR, cohort_size INT, del_flag VARCHAR)");
            st.execute("CREATE TABLE research_topic_project (project_code VARCHAR, topic_code VARCHAR, relation_type VARCHAR, del_flag VARCHAR)");
            st.execute("CREATE TABLE research_topic (topic_code VARCHAR, topic_name VARCHAR, del_flag VARCHAR)");
            assertEquals("2027-01-01", service.setStepPlan("P", "literature", "2027-01-01").get("planDate"));
            assertEquals(List.of(), service.steps("P").get("stepKeys"));
            var mark = service.markStep("P", "literature", Map.of("evidence", "", "note", ""));
            assertEquals(true, mark.get("done"));
            assertEquals(List.of("literature"), service.steps("P").get("stepKeys"));
            assertEquals(true, service.markStep("P", "literature", Map.of()).get("unchanged"));
            assertEquals("2027-02-01", service.setStepPlan("P", "literature", "2027-02-01").get("planDate"));
            assertEquals(List.of("literature"), service.steps("P").get("stepKeys"));
            assertEquals(1, service.clearStep("P", "literature").get("cleared"));
            assertEquals("2027-03-01", service.setStepPlan("P", "literature", "2027-03-01").get("planDate"));
            assertEquals(List.of(), service.steps("P").get("stepKeys"));
        }
    }

    private static String[] pair(String code, String key) {
        return new String[]{code, key};
    }

    @Test
    @DisplayName("同一课题多行：聚成一组，按五步流程排序")
    void groupsMultipleRowsInFlowOrder() {
        // 故意打乱顺序：数据库没有 ORDER BY，返回顺序不保证
        Map<String, List<String>> m = ProjectService.groupStepKeys(Arrays.asList(
                pair("PRJ-1", "table"),
                pair("PRJ-1", "pico"),
                pair("PRJ-1", "cohort")));

        assertEquals(1, m.size());
        assertEquals(List.of("pico", "cohort", "table"), m.get("PRJ-1"));
    }

    @Test
    @DisplayName("重复行去重：唯一键之外的脏数据不会把一步算两次")
    void duplicateRowsAreCollapsed() {
        Map<String, List<String>> m = ProjectService.groupStepKeys(Arrays.asList(
                pair("PRJ-1", "vars"),
                pair("PRJ-1", "vars")));

        assertEquals(List.of("vars"), m.get("PRJ-1"));
    }

    @Test
    @DisplayName("无证据行：返回空表，不凭空造出 0 步的课题条目")
    void noRowsGivesEmptyMap() {
        assertTrue(ProjectService.groupStepKeys(new ArrayList<>()).isEmpty());
    }

    @Test
    @DisplayName("步骤表缺失（读不到，传 null）：返回空表而不是抛异常")
    void nullInputMeansTableMissing() {
        // list() 在步骤表缺失时拿到的是空结果；这里把「拿不到」也归一成同一个出口，
        // 避免调用方对 null 与空集合写两套分支，其中一套忘了判空。
        assertTrue(ProjectService.groupStepKeys(null).isEmpty());
    }

    @Test
    @DisplayName("五步之外的键被丢弃：分母恒为 5，历史遗留的 var 不能算一步")
    void unknownKeysAreDropped() {
        Map<String, List<String>> m = ProjectService.groupStepKeys(Arrays.asList(
                pair("PRJ-1", "var"),
                pair("PRJ-1", "pico")));

        assertEquals(List.of("pico"), m.get("PRJ-1"));
    }

    @Test
    @DisplayName("空编码被丢弃：不能把一堆孤儿行聚成一个空字符串课题")
    void blankCodeIsDropped() {
        Map<String, List<String>> m = ProjectService.groupStepKeys(Arrays.asList(
                pair(" ", "pico"),
                pair(null, "vars")));

        assertTrue(m.isEmpty());
    }

    @Test
    @DisplayName("多课题互不串味")
    void projectsAreSeparated() {
        Map<String, List<String>> m = ProjectService.groupStepKeys(Arrays.asList(
                pair("PRJ-1", "pico"),
                pair("PRJ-2", "pack"),
                pair("PRJ-1", "vars")));

        assertEquals(List.of("pico", "vars"), m.get("PRJ-1"));
        assertEquals(List.of("pack"), m.get("PRJ-2"));
    }
}

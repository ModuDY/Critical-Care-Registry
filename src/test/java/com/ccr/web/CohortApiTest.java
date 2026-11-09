package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.db.DataSourceRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 队列接口的参数处理（T5.2）。
 *
 * <p><b>这组用例只测「参数进来到生成 SQL 之前」这一段，刻意不连数据库。</b>
 * 原因是它要守的那件事与数据无关：非法条件必须变成 400，
 * 而不是「忽略该条件照常返回结果」。
 *
 * <p>后一种行为最危险——用户填了「年龄 200 岁」，系统不报错、
 * 直接把这条条件丢掉，返回全库 6,600 条。用户看到的是一个正常结果页，
 * 完全不知道自己的条件被吃了。所以这条必须钉死。
 *
 * <p>用 {@code MockMvcBuilders.standaloneSetup} 而不是 {@code @SpringBootTest}：
 * 后者要拉起整个容器（含脱敏密钥、数据库连接池校验），
 * 与本节要验的东西无关，还会让测试依赖环境。
 */
class CohortApiTest {

    /** 只装配到 Controller 为止；ResearchQueryService 传入 null 也不会在参数校验阶段被调用 */
    private MockMvc mvc() {
        DataSourceProperties ds = new DataSourceProperties();
        AuthService auth = new AuthService();
        DeploymentProperties deploy = new DeploymentProperties();
        ResearchQueryService query = new ResearchQueryService(new DataSourceRegistry(ds), ds) {
            @Override
            public java.util.Map<String, Object> cohort(
                    com.ccr.web.cohort.CohortFilter filter, int limit, String batch) {
                // 不连库：只把「解析后的条件」回显出来，让用例断言解析结果。
                // 【必须覆盖三参版本】二参版本已不存在；只覆盖二参会变成
                // 「声明了一个不被任何人调用的方法」，于是这条用例会真的去连库，
                // 在没有数据库的环境里因为连不上而红 —— 而它想验的是参数解析。
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("placeholder", false);
                m.put("rows", java.util.List.of());
                m.put("total", 0);
                m.put("filter", filter.describe());
                m.put("filterEmpty", filter.isEmpty());
                m.put("sortBy", filter.sortBy());
                m.put("ageMin", filter.ageMin());
                m.put("keyword", filter.keyword());
                return m;
            }
        };
        // 本用例只测 /api/cohort 的参数解析，课题/数据集服务不会在此路径上被调用。
        // 传 null 而不是造桩：constructor 只做赋值，不会解引用；若将来有人把
        // 这两个依赖挪进构造期逻辑，这里会立刻 NPE —— 那正是我们希望被测出来的。
        return MockMvcBuilders.standaloneSetup(
                new ApiController(auth, deploy, query, null, null, null, null, null, null)).build();
    }

    @Test
    @DisplayName("不带任何参数时应按「不筛选」处理，而不是报错")
    void noParamsMeansNoFilter() throws Exception {
        mvc().perform(get("/api/cohort"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filterEmpty").value(true));
    }

    @Test
    @DisplayName("合法筛选条件应被解析并回显")
    void validFilterIsParsed() throws Exception {
        String filter = "{\"ageMin\":18,\"ageMax\":65,\"genders\":[\"女\"]}";
        mvc().perform(get("/api/cohort").param("filter", filter))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filterEmpty").value(false))
                .andExpect(jsonPath("$.ageMin").value(18))
                // 回显条数 = 年龄 + 性别 = 2
                .andExpect(jsonPath("$.filter.length()").value(2));
    }

    @Test
    @DisplayName("旧的关键词参数仍然可用——既有页面与 E2E 都依赖它")
    void legacyKeywordStillWorks() throws Exception {
        mvc().perform(get("/api/cohort").param("q", "184600"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filterEmpty").value(false))
                .andExpect(jsonPath("$.keyword").value("184600"));
    }

    @Test
    @DisplayName("关键词与结构化条件同时给出时应合并，不能只取其一")
    void keywordAndFilterAreMerged() throws Exception {
        String filter = "{\"ageMin\":18}";
        mvc().perform(get("/api/cohort").param("q", "184600").param("filter", filter))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyword").value("184600"))
                .andExpect(jsonPath("$.ageMin").value(18))
                // 关键词 + 年龄 = 2 条回显
                .andExpect(jsonPath("$.filter.length()").value(2));
    }

    @Test
    @DisplayName("非法条件必须返回 400 并说明原因，不能静默忽略")
    void invalidFilterReturns400() throws Exception {
        // 年龄越界：这是最容易被「静默丢掉」的一类输入
        mvc().perform(get("/api/cohort").param("filter", "{\"ageMax\":200}"))
                .andExpect(status().isBadRequest())
                .andExpect(status().reason(org.hamcrest.Matchers.containsString("年龄")));
    }

    @Test
    @DisplayName("未知字段必须返回 400——否则前端改名后后端会「成功」返回未筛选结果")
    void unknownFieldReturns400() throws Exception {
        mvc().perform(get("/api/cohort").param("filter", "{\"ageMinimum\":18}"))
                .andExpect(status().isBadRequest())
                .andExpect(status().reason(org.hamcrest.Matchers.containsString("ageMinimum")));
    }

    @Test
    @DisplayName("畸形 JSON 必须返回 400")
    void malformedJsonReturns400() throws Exception {
        mvc().perform(get("/api/cohort").param("filter", "{not json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("评分排序字段应被接受并保留")
    void sortByIsPreserved() throws Exception {
        mvc().perform(get("/api/cohort").param("filter", "{\"sortBy\":\"sofa\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sortBy").value("sofa"));
    }

    @Test
    @DisplayName("队列页的挂载点必须存在——E2E DOM 与浏览器验证都依赖它")
    void cohortPageHasMountPoints() throws Exception {
        // 这里只断言模板文件本身包含关键 id，不拉页面（页面需要登录态）
        String html = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/resources/static/app/cohort.html"),
                java.nio.charset.StandardCharsets.UTF_8);
        for (String id : new String[]{"filterForm", "tableSlot", "total", "filterError"}) {
            assertTrue(html.contains("id=\"" + id + "\""),
                    "cohort.html 缺少挂载点 " + id);
        }
        // 字段名必须与后端 cohortRow 返回的键一致；写成 unit/admitDate 会静默显示空
        assertTrue(html.contains("'ward'") && html.contains("'inDepart'")
                        && html.contains("'losDays'"),
                "列表列名必须与后端返回键一致：ward / inDepart / losDays");
        assertFalse(html.contains("['unit'") || html.contains("['admitDate'"),
                "不得再使用后端并不存在的 unit / admitDate 字段名");
    }
}

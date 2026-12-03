package com.ccr.web.literature;

import com.ccr.web.AuthService;
import com.ccr.web.auth.AuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 文献接口的权限契约。
 *
 * <p><b>这里守的不是「接口能不能返回数据」，而是「谁不能进来」。</b>
 * 这一类错误全部是静默的：
 * <ul>
 *   <li>少判一道 —— 只读账号能调导入接口，页面上看起来一切正常；</li>
 *   <li>判错对象 —— 用 {@code WRITE} 代替 {@code LITERATURE_MANAGE}，
 *       于是 PI/RA/ANALYST 都能改全院共用的文献库，而代码读起来「明显有鉴权」；</li>
 *   <li>漏判会话 —— 直接判角色，未登录时 {@code ccr.session} 为空而 NPE 变 500，
 *       运维看到的是「服务坏了」而不是「你没登录」。</li>
 * </ul>
 * 三条都不会让编译或集成测试变红，只会在某天被人试出来。
 *
 * <p><b>用 standaloneSetup + mock 服务，刻意不连库</b>：本类要验的是鉴权分支，
 * 与数据无关。连库会让这几条用例在无库环境（CI、办公机）里红，
 * 而它们红的原因（连不上 3306）与被测语义毫无关系。
 */
class LiteratureControllerTest {

    private static AuthService.Session session(String user, String role) {
        return new AuthService.Session(user, user, role, Long.MAX_VALUE);
    }

    /** 只装配到 Controller 为止；两个服务都是桩，任何调用都不会碰数据库 */
    private MockMvc mvc(LiteratureService service) {
        return mvc(service, mock(LiteratureImportService.class));
    }

    private MockMvc mvc(LiteratureService service, LiteratureImportService importer) {
        return MockMvcBuilders.standaloneSetup(
                new LiteratureController(service, importer, mock(AuditService.class))).build();
    }

    /** 一份「全部成功」的导入结果，字段与 LiteratureImportService.resultShape 对齐 */
    private static Map<String, Object> okResult(int inserted, int updated, int failed) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("batch", "20261203-01");
        r.put("total", inserted + updated);
        r.put("inserted", inserted);
        r.put("updated", updated);
        r.put("skipped", 0);
        r.put("failed", failed);
        r.put("errors", List.of());
        r.put("errorsTruncated", false);
        return r;
    }

    private static LiteratureService stubService() {
        LiteratureService svc = mock(LiteratureService.class);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("rows", java.util.List.of());
        r.put("total", 0);
        r.put("rowTotal", 0);
        when(svc.search(anyString(), anyString(), anyString(), anyInt(), anyInt())).thenReturn(r);
        when(svc.detail(1L)).thenReturn(null);
        return svc;
    }

    // ---------------- 读：任何登录用户 ----------------

    @Test
    @DisplayName("未登录调用检索返回 401，而不是 500")
    void searchWithoutSessionIs401() throws Exception {
        mvc(stubService()).perform(get("/api/literature"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("只读账号也能检索——「能查别人写过什么」是研究的起点")
    void viewerCanSearch() throws Exception {
        mvc(stubService())
                .perform(get("/api/literature")
                        .param("q", "sepsis")
                        .requestAttr("ccr.session", session("v1", "VIEWER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placeholder").value(false));
    }

    @Test
    @DisplayName("检索响应必须带 placeholder=false —— 文献不是演示数据")
    void searchMarksNotPlaceholder() throws Exception {
        // 该字段由 Controller 补，不依赖 Service：Service 返回的 Map 里没有它。
        // 若哪天 Service 自己也塞了一个 true，这条会红 —— 那正是要拦的
        // 「把快照数据说成演示数据」，两种提示条的语义完全不同。
        LiteratureService svc = stubService();
        Map<String, Object> withWrongFlag = new LinkedHashMap<>();
        withWrongFlag.put("placeholder", true);
        withWrongFlag.put("rows", java.util.List.of());
        when(svc.search(anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(withWrongFlag);

        mvc(svc).perform(get("/api/literature")
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.placeholder").value(false));
    }

    @Test
    @DisplayName("详情查不到返回 404，而不是一张空卡片")
    void detailNotFoundIs404() throws Exception {
        mvc(stubService()).perform(get("/api/literature/1")
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("详情未登录返回 401")
    void detailWithoutSessionIs401() throws Exception {
        mvc(stubService()).perform(get("/api/literature/1"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("详情能真的序列化成 JSON——record 是包私有，别指望「显然能转」")
    void detailSerializesToJson() throws Exception {
        // 【这条守的是一个只能在运行时炸的坑】
        // Row 是包私有 record（LiteratureService 内部类型），由 Controller 直接
        // 塞进 Map 交给 Jackson。Jackson 默认只认 public 的访问器与属性，
        // 对「public record 的包私有嵌套类型」在部分配置下会抛
        // InvalidDefinitionException —— 表现为详情接口 500，而列表接口正常
        // （列表里放进 rows 的是同一个类型，但它先经过 List，报错位置不同）。
        // 桩测试只断言 status，不经过序列化，因此完全抓不到这一类问题：
        // 用 mock(service) 返回 null 的用例全绿，真机上点开一篇文献就 500。
        LiteratureService svc = mock(LiteratureService.class);
        LiteratureService.Row row = new LiteratureService.Row(
                7L, "10.1007/s00134-021-06506-y", "Surviving Sepsis Campaign",
                "Intensive Care Medicine", 2021, "2021-07-01", "47", "7", "1181-1192",
                "10.1007/s00134-021-06506-y", "33880508", 3878, 42, 9,
                "Evans L", "Evans L, Rhodes A, et al", "sepsis;guideline", "eng",
                "2026-12", 12, "Sepsis is life-threatening organ dysfunction...");
        when(svc.detail(7L)).thenReturn(row);

        mvc(svc).perform(get("/api/literature/7")
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.row.title").value("Surviving Sepsis Campaign"))
                // 引用数与快照月份必须成对出现在同一份响应里：
                // 只要有一个字段被序列化丢掉，页面就只能显示裸数字，
                // 而裸数字在三个月后一定会被当成实时值
                .andExpect(jsonPath("$.row.citedByCount").value(3878))
                .andExpect(jsonPath("$.row.snapshotMonth").value("2026-12"));
    }

    // ---------------- 点击计数 ----------------

    @Test
    @DisplayName("点开一条要计数，且恒回 ok:true（前端不看结果）")
    void clickRecordsAndAlwaysOk() throws Exception {
        // 【为什么恒回 ok:true】
        // 前端的调用是 fire-and-forget。若这里因为「被去重挡了」回 409，
        // 前端还得决定要不要提示 —— 而正确答案是永远不提示
        // （读者点开一篇文献时不该看到「计数失败」或「你已点过了」）。
        LiteratureService svc = stubService();
        when(svc.recordClick(7L, "v1")).thenReturn(true);

        mvc(svc).perform(post("/api/literature/7/click")
                        .requestAttr("ccr.session", session("v1", "VIEWER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        // 只读账号也能计数：关注一篇文献不需要写权限
        verify(svc).recordClick(7L, "v1");
    }

    @Test
    @DisplayName("被 5 分钟窗口挡掉时仍是 200")
    void clickDeduplicatedStillOk() throws Exception {
        LiteratureService svc = stubService();
        // recordClick 返回 false 表示「被窗口挡了」，不是失败
        when(svc.recordClick(7L, "v1")).thenReturn(false);

        mvc(svc).perform(post("/api/literature/7/click")
                        .requestAttr("ccr.session", session("v1", "VIEWER")))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("未登录点击返回 401，不计数")
    void clickWithoutSessionIs401() throws Exception {
        // 未登录不该产生点击：那是爬虫与预取的主要来源，
        // 而点击量的含义是「这篇被谁关注过」——没有「谁」就没有意义。
        LiteratureService svc = stubService();
        mvc(svc).perform(post("/api/literature/7/click"))
                .andExpect(status().isUnauthorized());
        verify(svc, never()).recordClick(anyLong(), any());
    }

    // ---------------- 写：只有 ADMIN ----------------

    @Test
    @DisplayName("PI 调导入返回 403——判的是 LITERATURE_MANAGE，不是 WRITE")
    void piCannotImport() throws Exception {
        // 这条是「判错对象」的那个陷阱的正面反证：PI 有 WRITE / PROJECT_WRITE /
        // PACK_CREATE，若实现里误用了 WRITE，PI 就会被放行，而本用例会红。
        MockMvc mvc = mvc(stubService());
        var result = mvc.perform(post("/api/literature/import")
                        .requestAttr("ccr.session", session("p1", "PI")))
                .andExpect(status().isForbidden())
                .andReturn();

        assertTrue(result.getResolvedException() instanceof ResponseStatusException e
                        && e.getReason() != null && e.getReason().contains("限管理员"),
                "403 的正文必须说清「限管理员」——只说 403 的话，PI 会去问「为什么我不能导」，"
                        + "而答案（全院共用、没有回退路径）只有这句 reason 里才有");
    }

    @Test
    @DisplayName("RA / ANALYST / VIEWER / ENTERER 调导入一律 403")
    void otherRolesCannotImport() throws Exception {
        for (String role : new String[]{"RA", "ANALYST", "VIEWER", "ENTERER"}) {
            mvc(stubService()).perform(post("/api/literature/import")
                            .requestAttr("ccr.session", session("u", role)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("管理员上传 CSV 得到四个计数，且文件字节真的交给了导入服务")
    void adminCanImport() throws Exception {
        // 桩返回一份成功结果；这里要验的是「Controller 没有把文件丢掉」——
        // 曾经有一类写法是先判权限、再 `if (file != null)`，参数名写错时
        // file 恒为 null，接口永远回 400，而单元测试只断言状态码时全是绿的。
        LiteratureImportService importer = mock(LiteratureImportService.class);
        when(importer.importCsv(any(byte[].class), any(), anyString()))
                .thenReturn(okResult(722, 0, 0));

        mvc(stubService(), importer).perform(multipart("/api/literature/import")
                        .file(new MockMultipartFile("file", "seed.csv", "text/csv",
                                "title\nA\n".getBytes(StandardCharsets.UTF_8)))
                        .param("batch", "20261203-T1")
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inserted").value(722))
                .andExpect(jsonPath("$.failed").value(0));

        verify(importer).importCsv(any(byte[].class), eq("20261203-T1"), eq("a"));
    }

    @Test
    @DisplayName("没选文件就上传返回 400，而不是「导入成功 0 条」")
    void emptyUploadIs400() throws Exception {
        // 【这条防的是最容易被当成成功的失败】
        // 一个空的 multipart 请求若走到导入服务，解析器会读到「文件是空的」
        // 然后回 ok:true + total=0。管理员看到绿色提示，以为导完了。
        mvc(stubService()).perform(multipart("/api/literature/import")
                        .file(new MockMultipartFile("file", "empty.csv", "text/csv", new byte[0]))
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("CSV 格式错（GBK 编码）回 400 并带上「另存为 UTF-8」的处置办法")
    void badEncodingIs400WithHint() throws Exception {
        LiteratureImportService importer = mock(LiteratureImportService.class);
        when(importer.importCsv(any(byte[].class), any(), anyString()))
                .thenThrow(new LiteratureCsv.CsvFormatException(0,
                        "文件不是 UTF-8 编码（用 Excel 直接「另存为 CSV」得到的是 GBK）。"
                                + "请在 Excel 里选「CSV UTF-8（逗号分隔）」另存后重传。"));

        var result = mvc(stubService(), importer).perform(multipart("/api/literature/import")
                        .file(new MockMultipartFile("file", "gbk.csv", "text/csv", new byte[]{1, 2}))
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isBadRequest())
                .andReturn();

        ResponseStatusException e = (ResponseStatusException) result.getResolvedException();
        assertNotNull(e);
        // 只说「格式错」等于没帮上忙：现场的下一步动作必须是明确的
        assertTrue(e.getReason() != null && e.getReason().contains("UTF-8"),
                "400 的正文必须给出处置办法（另存为 UTF-8），否则管理员只能来问");
    }

    @Test
    @DisplayName("库不可写时回 500，绝不回 200 + ok:true")
    void dbUnavailableIs500() throws Exception {
        // 这是 A4 最关键的一条：导入失败而回了 200，管理员会认为「导进去了」，
        // 库里却一条都没变 —— 等到检索结果不对时，已经没人记得那天发生过什么。
        LiteratureImportService importer = mock(LiteratureImportService.class);
        when(importer.importCsv(any(byte[].class), any(), anyString()))
                .thenThrow(new IllegalStateException("文献表不可写，请确认 040_literature.sql 已执行"));

        var result = mvc(stubService(), importer).perform(multipart("/api/literature/import")
                        .file(new MockMultipartFile("file", "seed.csv", "text/csv", "a".getBytes()))
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isInternalServerError())
                .andReturn();

        ResponseStatusException e = (ResponseStatusException) result.getResolvedException();
        assertNotNull(e);
        assertTrue(e.getReason() != null && e.getReason().contains("未写入任何数据"),
                "500 的正文必须明说「未写入」，否则管理员会去查「是不是写了一半」");
    }

    @Test
    @DisplayName("未登录调导入返回 401 而不是 403")
    void importWithoutSessionIs401() throws Exception {
        // 401 与 403 的分流是硬要求：前端对 401 跳登录页、对 403 提示找管理员。
        // 顺序写反（先判角色再判会话）会在未登录时 NPE → 500，
        // 现场看到的是「服务坏了」。
        mvc(stubService()).perform(post("/api/literature/import"))
                .andExpect(status().isUnauthorized());
    }

    // ---------------- 参数宽容度 ----------------

    @Test
    @DisplayName("不传任何参数也能拿到结果（首屏空查询不能报 400）")
    void emptyQueryIsNotAnError() throws Exception {
        // 页面打开时会先发一次空查询，为了拿到「库里有 N 篇」与排序条。
        // 若空查询返回 400，首屏就是一个红条，而用户什么都没做错。
        LiteratureService svc = stubService();
        mvc(svc).perform(get("/api/literature")
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isOk());

        verify(svc).search("FUZZY", "", "", 1, 0);
    }

    @Test
    @DisplayName("非法 mode/sort 原样交给 Service 回落，Controller 不抛 400")
    void bogusModeAndSortAreForwarded() throws Exception {
        // 回落策略在 Service（Sort.of / search 的 mode 归一化），Controller 不做第二份判断。
        // 若这里也加一层白名单校验，两处规则迟早不一致 ——
        // 表现是「接口接受但页面用不了」或反向。
        LiteratureService svc = stubService();
        mvc(svc).perform(get("/api/literature")
                        .param("mode", "<script>")
                        .param("sort", "'; DROP TABLE")
                        .requestAttr("ccr.session", session("a", "ADMIN")))
                .andExpect(status().isOk());

        verify(svc).search("<script>", "", "'; DROP TABLE", 1, 0);
    }
}

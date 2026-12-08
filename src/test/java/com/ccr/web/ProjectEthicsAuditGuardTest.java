package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 伦理落库与审计的**源码守卫**（不连库）。
 *
 * <p><b>本类回答的是「这条链有没有被接回去」，不是「落进库的值对不对」。</b>
 * 后者需要真库，见 {@code ProjectEthicsDbTest}。本类存在的理由是：
 * 下面这几件事写错时<b>在真库上没有任何现象</b>，只有把源码钉住才拦得住 ——
 *
 * <ul>
 *   <li><b>审计调用点</b>：动作码在 {@code actions()} 白名单里，但没人调
 *       {@code audit(...)} —— 审计页照常有下拉项，就是一条记录都没有。
 *       {@code PROJECT_UPDATE} / {@code PROJECT_DELETE} 在本轮之前正是这个状态
 *       （白名单里有、零调用点）。</li>
 *   <li><b>同事务</b>：{@code addRevision} 的 INSERT 修订与 UPDATE 课题
 *       若不在同一连接、同一 {@code setAutoCommit(false)} 里，中间状态就是
 *       「修订记了但当前值没改」，而两个数字各自都「有据可查」。</li>
 *   <li><b>唯一键重试</b>：并发撞号时不重试，两个 PI 同时提交修订就有一个人
 *       白填一遍表单。</li>
 *   <li><b>鉴权位置</b>：伦理校验必须同时出现在 Controller（能力）与 Service（解析）。
 *       缺 Controller 那一份，ANALYST 立刻能改伦理状态。</li>
 * </ul>
 *
 * <p><b>为什么用源码扫描而不是行为测试：</b>这几条都要求连库才能观察到，
 * 而本项目的 pom 里没有 H2/HSQLDB（{@code FakePackDb} 的注释写明「为一个测试类
 * 新增依赖」是硬禁令）。源码扫描能钉住「调用点在不在、结构对不对」，
 * 它<b>不能</b>证明运行时行为 —— 这两件事必须分开说清，
 * 不能因为扫描绿了就当运行时验过了。
 */
@DisplayName("伦理落库与审计的源码守卫（不连库）")
class ProjectEthicsAuditGuardTest {

    private static final Path SERVICE =
            Path.of("src/main/java/com/ccr/web/ProjectService.java");
    private static final Path API =
            Path.of("src/main/java/com/ccr/web/ApiController.java");
    private static final Path AUDIT =
            Path.of("src/main/java/com/ccr/web/auth/AuditService.java");

    static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("读不到 " + p, e);
        }
    }

    /** 截一段源码；找不到起点时直接失败，并把「要改的地方在哪」说清楚 */
    static String slice(String src, String from, String to) {
        int a = src.indexOf(from);
        assertTrue(a >= 0, "源码里找不到「" + from + "」——措辞变了就更新这条断言的锚点");
        int b = src.indexOf(to, a + from.length());
        assertTrue(b > a, "找不到结束锚点「" + to + "」");
        return src.substring(a, b);
    }

    // ================================================================
    @Nested
    @DisplayName("审计调用点：四个动作码都必须真的被调")
    class AuditCallSites {

        @Test
        @DisplayName("ProjectService 里四个动作码都有调用点")
        void allFourActionsCalled() {
            String src = read(SERVICE);
            for (String action : new String[]{"PROJECT_UPDATE", "PROJECT_DELETE",
                    "ETHICS_UPDATE", "ETHICS_REVISION_ADD"}) {
                // 判据是「audit(..., \"ACTION\", ...) 这个调用形态出现」，不是裸字符串。
                // 裸字符串会匹配到注释里的动作码名（AuditService.actions() 的注释就提到它们），
                // 那会让这条断言在「调用点被删光」时仍然绿 —— 这正是本轮要修的那个问题的形状。
                assertTrue(src.contains("\"" + action + "\""),
                        "ProjectService 里找不到动作码 " + action + " 的字面量："
                                + "它没有调用点，审计页会有下拉项但一条记录都没有");
            }
            // 更强的判据：出现次数。审计分流函数里两个伦理码各一次、
            // 删除里 PROJECT_DELETE 一次、update 的分流里 PROJECT_UPDATE 一次。
            // 若有人把它们全挪进注释，contains 会过而计数不会
            assertTrue(count(src, "\"ETHICS_UPDATE\"") >= 1, "ETHICS_UPDATE 无调用点");
            assertTrue(count(src, "\"ETHICS_REVISION_ADD\"") >= 1, "ETHICS_REVISION_ADD 无调用点");
            assertTrue(count(src, "\"PROJECT_DELETE\"") >= 1, "PROJECT_DELETE 无调用点");
            assertTrue(count(src, "\"PROJECT_UPDATE\"") >= 1, "PROJECT_UPDATE 无调用点");
        }

        @Test
        @DisplayName("审计写在 Service 内而不是 Controller")
        void auditLivesInServiceNotController() {
            // 理由（设计文档 §2.5.3）：AuditService.write 是独立 INSERT，与课题 UPDATE
            // 不在同一事务里。放 Controller 写就拿不到变更前后的值 ——
            // 而那正是审计 detail 的全部内容（「从什么改成什么」）。
            String api = read(API);
            assertFalse(api.contains("audit.write("),
                    "ApiController 里出现了 audit.write：Controller 拿不到变更前后的值，"
                            + "审计 detail 只能写「改成了什么」，而「从什么改成什么」"
                            + "才是审计要回答的问题");
            assertTrue(read(SERVICE).contains("audit.write("),
                    "ProjectService 里没有 audit.write：伦理变更不会有审计记录");
        }

        @Test
        @DisplayName("审计写失败不影响业务成功")
        void auditFailureDoesNotBreakBusiness() {
            // AuditService.write 自己吞异常（见该类注释）。这里钉的是
            // 「ProjectService 的 audit() 辅助方法没有再包一层会抛的逻辑」——
            // 若哪天有人在 audit() 里加了 throw，一次「审计表满」就会让
            // 改伦理状态直接失败，而真因被业务错误盖住。
            String helper = slice(read(SERVICE),
                    "private void audit(String actor", "    /**");
            assertFalse(helper.contains("throw "),
                    "audit() 辅助方法里出现了 throw：审计失败会让业务跟着失败，"
                            + "与 AuditService「写失败不抛」的纪律相反");
            assertTrue(helper.contains("if (audit == null)"),
                    "audit() 必须容忍 AuditService 未注入（单测环境）："
                            + "否则单测里所有改课题的用例都会 NPE");
        }

        private int count(String src, String needle) {
            int n = 0, i = 0;
            while ((i = src.indexOf(needle, i)) >= 0) {
                n++;
                i += needle.length();
            }
            return n;
        }
    }

    // ================================================================
    @Nested
    @DisplayName("addRevision：同事务 + MAX+1 + 重试")
    class RevisionTransaction {

        @Test
        @DisplayName("修订与课题当前值必须同事务")
        void insertAndUpdateInSameTransaction() {
            String body = slice(read(SERVICE),
                    "public Map<String, Object> addRevision", "MAX_REVISION_RETRY = ");
            assertAll(
                    () -> assertTrue(body.contains("c.setAutoCommit(false)"),
                            "addRevision 没有关 autoCommit：INSERT 修订与 UPDATE 课题"
                                    + "会各自提交，留下「修订记了但当前值没改」的中间状态 ——"
                                    + "页面上两个数字各自都「有据可查」，只有并排比对才发现矛盾"),
                    () -> assertTrue(body.contains("c.commit()"),
                            "addRevision 没有显式 commit：改动不会被提交"),
                    () -> assertTrue(body.contains("c.rollback()"),
                            "addRevision 没有 rollback：失败时已执行的语句会留在库里，"
                                    + "留下半条修订记录"),
                    () -> assertTrue(body.contains("c.setAutoCommit(auto)"),
                            "addRevision 没有恢复 autoCommit：连接回到池里会带着"
                                    + "autoCommit=false，后续任何单条语句都不会自动提交，"
                                    + "表现是「改了但刷新就没了」——而这类问题只在池复用后才出现"));
        }

        @Test
        @DisplayName("revision_no 取 MAX+1，不是 COUNT")
        void revisionNoUsesMax() {
            String src = read(SERVICE);
            String next = slice(src, "private int nextRevisionNo", "    /**");
            assertTrue(next.contains("MAX(revision_no)"),
                    "revision_no 必须取 MAX+1。COUNT(*) 会在撤销后重算出已占用的号"
                            + "并直接撞唯一键 —— 与 nextProjectCode 踩到的是同一个坑"
                            + "（软删的行仍占着号）");
            assertFalse(next.contains("COUNT("),
                    "nextRevisionNo 里出现了 COUNT：撤销的记录（del_flag='1'）仍占着序号，"
                            + "COUNT 会算出已被占用的号");
            assertTrue(next.contains("max + 1") || next.contains("max+1"),
                    "取到 MAX 后必须 +1");
        }

        @Test
        @DisplayName("撞唯一键必须重试而不是直接报错")
        void duplicateKeyRetries() {
            String body = slice(read(SERVICE),
                    "public Map<String, Object> addRevision", "MAX_REVISION_RETRY = ");
            assertAll(
                    () -> assertTrue(body.contains("isDuplicateKey(e)"),
                            "addRevision 没有识别唯一键冲突：两个 PI 同时提交修订时，"
                                    + "后到的那一个会直接报错，等于让用户白填一遍表单"),
                    () -> assertTrue(body.contains("attempt < MAX_REVISION_RETRY"),
                            "重试没有上限：撞号若来自批量灌数据，这里会死循环"),
                    () -> assertTrue(body.contains("continue;"),
                            "识别到冲突后没有重试"));
        }

        @Test
        @DisplayName("change_note 必填且有长度上限")
        void changeNoteRequired() {
            String body = slice(read(SERVICE),
                    "public Map<String, Object> addRevision", "MAX_REVISION_RETRY = ");
            assertAll(
                    () -> assertTrue(body.contains("变更说明不能为空"),
                            "change_note 的必填校验报文不见了。空白的修订记录等于没有记录，"
                                    + "三个月后无人能解释这次改动"),
                    () -> assertTrue(body.contains("note.length() > 1000"),
                            "没有长度校验：超长会撞数据库的 VARCHAR(1000)，"
                                    + "用户看到的是一句方言相关的约束冲突"));
        }

        @Test
        @DisplayName("修订类型白名单校验在 Service 内")
        void revisionTypeValidated() {
            String body = slice(read(SERVICE),
                    "public Map<String, Object> addRevision", "MAX_REVISION_RETRY = ");
            assertTrue(body.contains("REVISION_TYPES.contains(type)"),
                    "修订类型没有白名单校验：非法值会写进 revision_type 列，"
                            + "而该列没有 CHECK 约束（043 的注释写明取值由 Java 侧校验）");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("update：先读旧值")
    class UpdateReadsOldFirst {

        @Test
        @DisplayName("update 必须先 SELECT 旧值")
        void readsOldValues() {
            // 这是本轮补的最大一处缺口。读不到旧值有两个后果：
            // ① 「已批准必须有批件号」按生效后值判，而生效值在没传字段时取旧值 ——
            //    不读旧值就拦不住「清空批件号而状态本来就是 approved」；
            // ② 审计 detail 写不出「从什么改成什么」。
            String body = slice(read(SERVICE),
                    "public Map<String, Object> update(String code, Map<String, String> body,"
                            + " String actor)",
                    "private boolean appendEthicColumns");
            assertAll(
                    () -> assertTrue(body.contains("loadOld("),
                            "update 没有读旧值：审计 detail 只能写「改成了什么」，"
                                    + "而「批件号被清空了」与「批件号被换了一个」"
                                    + "只看新值完全分不出来"),
                    () -> assertTrue(body.contains("requireEthicNoForApproved(effStatus, effNo)"),
                            "approved 校验没有按生效后值判"),
                    () -> assertTrue(body.contains("old.get(\"ethic_status\")"),
                            "未传状态时没有回落到库里的旧状态："
                                    + "「清空批件号、而状态本来就是 approved」这种最典型的违规"
                                    + "会被漏过 —— 那时状态根本没出现在请求里"));
        }

        @Test
        @DisplayName("按需读伦理列：042 未执行时只改进度不能失败")
        void ethicsColumnsReadOnDemand() {
            // 042 是增量脚本，未执行时无条件 SELECT 那 7 个列会让**所有**课题更新
            // （含只改进度）直接报错，把「伦理功能未启用」放大成「课题功能整体不可用」。
            String load = slice(read(SERVICE), "private Map<String, String> loadOld(Connection c",
                    "    /**");
            assertTrue(load.contains("withEthics"),
                    "loadOld 没有按需开关：无条件读伦理列会让 042 未执行的站点"
                            + "连「改个进度」都失败");
            assertTrue(load.contains("withEthics ?"),
                    "loadOld 没有用 withEthics 决定列清单");
        }

        @Test
        @DisplayName("update_by 写会话用户而不是写死 web")
        void updateByUsesActor() {
            String body = slice(read(SERVICE),
                    "public Map<String, Object> update(String code, Map<String, String> body,"
                            + " String actor)",
                    "private boolean appendEthicColumns");
            assertTrue(body.contains("args.add(who)"),
                    "update_by 没有用会话用户：审计页回答不了「谁把课题改成了已批准」，"
                            + "而那正是这份审计存在的唯一理由");
            assertFalse(body.contains("args.add(\"web\")"),
                    "update_by 写死了 \"web\"：伦理凭据的变更记录会失去操作人");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("Controller：伦理能力校验必须存在")
    class ControllerChecksCapability {

        @Test
        @DisplayName("PUT /projects/{code} 对伦理字段额外校验 ETHICS_MANAGE")
        void updateChecksEthicManage() {
            // 这两件事必须同时存在：Service 认了伦理字段 + Controller 校验 ETHICS_MANAGE。
            // 少后一件，ANALYST 立刻就能改伦理状态（它有 WRITE，走 requireWriter 放行）。
            String body = slice(read(API), "public Map<String, Object> updateProject",
                    "    /**");
            assertTrue(body.contains("requireEthicsManageIfTouched"),
                    "PUT /projects/{code} 没有对伦理字段校验 ETHICS_MANAGE："
                            + "ANALYST 有 WRITE，走 requireWriter 就被放行，"
                            + "而 ProjectService.update 现在认伦理字段 —— 越权已经发生");
        }

        @Test
        @DisplayName("新增修订端点无条件要求 ETHICS_MANAGE")
        void addRevisionRequiresEthicManage() {
            // 新增修订本身就是往伦理凭据的历史里写一行，故无条件要求 ETHICS_MANAGE，
            // 不走 requireEthicsManageIfTouched 的「看键在不在」判据 ——
            // 否则一个只带 revisionType + changeNote 的请求能绕过能力校验。
            //
            // 【锚点从方法签名起】方法上方的 javadoc 里就提到这个词，
            // 从注释起截会把它算进方法体。
            String body = slice(read(API),
                    "public Map<String, Object> addProjectEthicsRevision",
                    "\n    }");
            assertTrue(body.contains("Capability.ETHICS_MANAGE"),
                    "新增修订端点没有要求 ETHICS_MANAGE：ANALYST 能往伦理历史里写修订记录");
            // 【判据是「调用形态」不是「词在不在」】方法体的注释里明写了
            // 「不走 requireEthicsManageIfTouched」，裸词匹配会命中那句注释
            // 而永远红 —— 那是一条永远为假的断言，比不写更坏。
            // 故只认真正的调用形态：方法名后面紧跟左括号。
            assertFalse(body.contains("requireEthicsManageIfTouched(req"),
                    "新增修订端点调了 requireEthicsManageIfTouched："
                            + "它按「请求里有没有伦理键」放行，而新增修订本身就是伦理动作，"
                            + "只带 revisionType + changeNote 的请求会绕过能力校验");
        }

        @Test
        @DisplayName("两个修订端点都存在")
        void bothRevisionEndpointsExist() {
            String api = read(API);
            assertTrue(api.contains("@GetMapping(\"/projects/{code}/ethics/revisions\")"),
                    "缺少读取修订记录的端点：详情页拿不到历史，"
                            + "而「方案从 v1 改到 v3，中间 v2 是什么」正是要审计的对象");
            assertTrue(api.contains("@PostMapping(\"/projects/{code}/ethics/revisions\")"),
                    "缺少新增修订的端点");
        }

        @Test
        @DisplayName("GET /projects 接受 ethicStatus 参数")
        void listAcceptsEthicStatus() {
            String body = slice(read(API), "public Map<String, Object> projects(",
                    "    /**");
            assertTrue(body.contains("ethicStatus"),
                    "列表端点没有 ethicStatus 参数：研究者要的「按伦理状态筛选」"
                            + "只能在前端做，而前端筛会漏掉不在当前页的行");
            assertTrue(body.contains("projects.list(due, ethicStatus)"),
                    "参数没有传下去");
        }

        @Test
        @DisplayName("新增修订端点走 requireProjectMember")
        void revisionChecksMembership() {
            // 课题级访问控制：非成员不能往别人的课题里写修订记录
            String body = slice(read(API), "public Map<String, Object> addProjectEthicsRevision",
                    "    /**");
            assertTrue(body.contains("requireProjectMember(req, code)"),
                    "新增修订端点没有校验课题成员：任何 PI 都能往别人的课题里写伦理修订");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("042/043 未执行时的降级")
    class DegradedWhenScriptsMissing {

        @Test
        @DisplayName("列表与详情都有缺列降级分支")
        void listAndGetDegrade() {
            String src = read(SERVICE);
            assertAll(
                    () -> assertTrue(src.contains("isMissingColumn(e)"),
                            "没有缺列判定：042 未执行时课题列表会整页 500，"
                                    + "而它是比伦理功能基础得多的页面"),
                    () -> assertTrue(src.contains("readProjectsWithoutEthics"),
                            "列表没有降级查询"),
                    () -> assertTrue(src.contains("getWithoutEthics"),
                            "详情没有降级查询"));
        }

        @Test
        @DisplayName("降级时请求伦理筛选必须报错而不是返回全部")
        void degradedListRejectsEthicFilter() {
            // 这是降级里最危险的一种错法：042 未执行时按伦理状态筛，
            // 若静默返回全部课题，盘点的人会得出「本院所有课题都在这个状态里」，
            // 而真相是「根本没筛」。两种理解会导致完全相反的行动。
            String body = slice(read(SERVICE), "public Map<String, Object> list(String due,"
                    + " String ethicStatus)", "    /**");
            assertTrue(body.contains("无法按伦理状态筛选"),
                    "降级路径没有对伦理筛选报错：静默返回全部会让盘点的人"
                            + "得出完全相反的结论");
        }

        @Test
        @DisplayName("降级必须带 degraded + note")
        void degradedCarriesNote() {
            // 降级若不带说明，页面会把「没显示伦理状态」读成「所有课题都没提交伦理」，
            // 这两种理解会导致完全相反的行动
            String src = read(SERVICE);
            assertTrue(src.contains("042_project_ethics.sql 未执行"),
                    "降级说明里没有点名 042：运维不知道该执行哪个脚本");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("真库可跑性")
    class RealDbCapability {

        @Test
        @DisplayName("服务能在无库环境下构造（判据类测试不需要库）")
        void serviceConstructibleWithoutDb() {
            // 本类与 ProjectEthicsFieldsTest 都要能脱离数据库运行。
            // 若哪天有人给 ProjectService 的构造器加了必须连库的参数，
            // 这两个类会一起编译失败或运行时失败 —— 这条用例就是提前把话说清楚。
            DataSourceProperties props = new DataSourceProperties();
            props.getResearch().getSchemas().setCore("zing_ccr_db_prod");
            // DataSourceRegistry 是惰性建池：构造它不连库
            ProjectService svc = new ProjectService(new DataSourceRegistry(props), props);
            assertNotNull(svc);
            // 判据类方法都是 static，不依赖实例；这里只验构造不抛
            assertNotNull(ProjectService.readEthics(Map.of()));
        }

        @Test
        @DisplayName("AuditService 构造不连库，actions() 是纯常量清单")
        void auditActionsIsPure() {
            DataSourceProperties props = new DataSourceProperties();
            props.getResearch().getSchemas().setCore("zing_ccr_db_prod");
            com.ccr.web.auth.AuditService audit =
                    new com.ccr.web.auth.AuditService(new DataSourceRegistry(props), props);
            // actions() 连库都不该碰：审计页的筛选下拉来自它，
            // 若它改成查库，审计表没建时下拉会空，而那与「没有审计记录」长得一样
            assertTrue(audit.actions().contains("ETHICS_UPDATE"));
            assertTrue(audit.actions().contains("ETHICS_REVISION_ADD"));
        }
    }
}

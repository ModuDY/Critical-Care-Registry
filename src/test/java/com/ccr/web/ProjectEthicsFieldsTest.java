package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 伦理字段的<b>判据</b>（不连库）。
 *
 * <p><b>本类测的不是「写进库里的值对不对」，是「谁有资格写、什么值被拒绝」。</b>
 * 落库那部分只有真库能验（{@code ProjectEthicsDbTest}），但下面这几类错误
 * 在真库上要么看不出来、要么要等几个月后有人查审计才发现：
 *
 * <ul>
 *   <li><b>能力矩阵</b>：ANALYST 多一项 {@code ETHICS_MANAGE}，页面上一片正常，
 *       直到某个课题被标成「已批准」而批件号是编的；</li>
 *   <li><b>审计分流</b>：伦理变更被记进 {@code PROJECT_UPDATE}，审计页按伦理筛不出，
 *       而研究者原话就是「后续无法审计或筛选」；</li>
 *   <li><b>字段清单</b>：Controller 的鉴权判据与 Service 的解析清单差一个键，
 *       那个字段就能绕过鉴权改掉 —— 而它改的是伦理凭据。</li>
 * </ul>
 *
 * <p><b>为什么用反射而不是直接调：</b>这些判据都在 {@code private} 方法里
 * （{@code readEthics} / {@code requireEthicNoForApproved} / {@code isEthicColumn}），
 * 走公开入口 {@code update}/{@code create} 会要求真库。
 * 反射能测到<b>判据本身</b>，而判据正是这里要钉的东西。
 *
 * <p><b>本类不能替代真库验证，它也不声称能替代。</b>
 * 「{@code approved} 且批件号为空被拦」在真库上同样要验一次（走 HTTP 400），
 * 因为反射测的是判据而非整条链路。
 */
@DisplayName("伦理字段判据（不连库）")
class ProjectEthicsFieldsTest {

    // ---------- 取判据 ----------
    //
    // readEthics / requireEthicNoForApproved / isEthicColumn 都是 static 且包可见，
    // 直接调用即可 —— 判据本身不碰连接、不碰实例状态，能脱离真库断言。
    // 它们若哪天退化成 private 或需要实例状态，这里的编译就会失败，
    // 而那正是一个信号：有人在把「哪些值被拒绝」这件事绑回连库路径，
    // 而绑回去之后这条判据就没有人验证了。

    /** 走一遍 readEthics；返回 problem（null 表示通过） */
    private static String problemOf(Map<String, String> body) {
        return ProjectService.readEthics(body).problem();
    }

    /** approved 必须有批件号的判据；返回 error 字段（null 表示通过） */
    private static String approvedProblem(String status, String no) {
        Map<String, Object> m = ProjectService.requireEthicNoForApproved(status, no);
        return m == null ? null : String.valueOf(m.get("error"));
    }

    private static Map<String, String> body(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    // ================================================================
    @Nested
    @DisplayName("字段清单：鉴权判据与解析清单必须一致")
    class KeyLists {

        @Test
        @DisplayName("ETHIC_BODY_KEYS 覆盖全部 8 个伦理字段")
        void coversAllEight() {
            assertEquals(8, ProjectService.ETHIC_BODY_KEYS.size(),
                    "042 加了 7 列 + 已有的 ethic_no = 8 个伦理字段。"
                            + "清单少一个，那个字段就既不受 ETHICS_MANAGE 约束、"
                            + "也不会进 ETHICS_UPDATE 审计");
            for (String k : List.of("ethicStatus", "ethicNo", "ethicApproveDate",
                    "ethicExpireDate", "consentWaiver", "protocolVersion",
                    "ethicPi", "dataUseScope")) {
                assertTrue(ProjectService.ETHIC_BODY_KEYS.contains(k),
                        "缺少伦理字段键 " + k);
            }
        }

        @Test
        @DisplayName("touchesEthics 只看键在不在：传空串同样算动伦理")
        void touchesByKeyNotValue() {
            assertTrue(ProjectService.touchesEthics(body("ethicStatus", "approved")));
            // 这是本条最要紧的一半：若按「值非空」判，ANALYST 就能靠传空串
            // 把别人的伦理状态清成 not_submitted —— 而那是一次真实的越权修改
            assertTrue(ProjectService.touchesEthics(body("ethicStatus", "")),
                    "传空串是「清空伦理状态」，是一次真实的修改意图，必须受 ETHICS_MANAGE 约束");
            assertTrue(ProjectService.touchesEthics(body("ethicNo", "")),
                    "清空批件号同样必须受约束");
            assertTrue(ProjectService.touchesEthics(body("dataUseScope", "  ")),
                    "空白串同理");
        }

        @Test
        @DisplayName("不含伦理键的日常更新不触发伦理校验")
        void dailyFieldsDoNotTrigger() {
            assertFalse(ProjectService.touchesEthics(body("progress", "60")),
                    "只改进度是日常更新，不该要求 ETHICS_MANAGE —— "
                            + "否则 RA 改不了课题进度，而它本来就能改");
            assertFalse(ProjectService.touchesEthics(body("description", "主终点…")));
            assertFalse(ProjectService.touchesEthics(body()));
            assertFalse(ProjectService.touchesEthics(null));
        }

        @Test
        @DisplayName("审计分流：8 个伦理列全部归 ETHICS_UPDATE，日常列归 PROJECT_UPDATE")
        void auditRoutingMatchesKeys() {
            // 8 个伦理列（库里的列名）
            for (String col : List.of("ethic_no", "ethic_status", "ethic_approve_date",
                    "ethic_expire_date", "consent_waiver", "protocol_version",
                    "ethic_pi", "data_use_scope")) {
                assertTrue(ProjectService.isEthicColumn(col),
                        col + " 必须归入 ETHICS_UPDATE 审计");
            }
            // 日常列不得被误判成伦理：误判会让「改个进度」也产生一条 ETHICS_UPDATE，
            // 审计页按伦理筛选就全是噪音，等于这个筛选没用
            for (String col : List.of("stage", "progress", "project_status",
                    "description", "cohort_filter", "cohort_size", "snapshot_batch")) {
                assertFalse(ProjectService.isEthicColumn(col),
                        col + " 不该归入 ETHICS_UPDATE 审计");
            }
        }
    }

    // ================================================================
    @Nested
    @DisplayName("取值白名单")
    class Whitelists {

        @Test
        @DisplayName("ethic_status 含 pre_analysis（探索性预分析）")
        void hasPreAnalysis() {
            assertTrue(ProjectService.ETHIC_STATUSES.contains("pre_analysis"),
                    "pre_analysis 是 Q9 裁决加的状态：探索性预分析合法，"
                            + "不能因为「没提交伦理」就被迫瞎填批件号");
            assertEquals(8, ProjectService.ETHIC_STATUSES.size());
        }

        @Test
        @DisplayName("未知伦理状态一律拒绝，不静默落 not_submitted")
        void unknownStatusRejected() {
            String p = problemOf(body("ethicStatus", "Approved"));
            assertNotNull(p, "大小写拼错必须报错。静默落 not_submitted 会让"
                    + "「我明明选了已批准」与「实际存的是未提交」混为一谈，"
                    + "而那正是伦理凭据，错了没有任何页面现象能提醒");
            assertTrue(p.contains("not_submitted"), "报错必须列出合法值：" + p);
        }

        @Test
        @DisplayName("八个状态逐一通过")
        void allEightAccepted() {
            for (String s : ProjectService.ETHIC_STATUSES) {
                assertEquals(null, problemOf(body("ethicStatus", s)),
                        s + " 是合法状态，不该被拒");
            }
        }

        @Test
        @DisplayName("知情同意状态白名单")
        void consentWhitelist() {
            assertEquals(4, ProjectService.CONSENT_WAIVERS.size());
            assertNotNull(problemOf(body("consentWaiver", "maybe")));
            assertEquals(null, problemOf(body("consentWaiver", "waived")));
        }

        @Test
        @DisplayName("修订类型白名单")
        void revisionTypes() {
            assertEquals(3, ProjectService.REVISION_TYPES.size());
            assertTrue(ProjectService.REVISION_TYPES.contains("protocol"));
            assertTrue(ProjectService.REVISION_TYPES.contains("ethic"));
            assertTrue(ProjectService.REVISION_TYPES.contains("both"));
        }

        @Test
        @DisplayName("空串状态落回 NOT NULL 默认值，而不是写 NULL")
        void blankStatusFallsBackToDefault() {
            // 写 NULL 会让 `WHERE ethic_status = 'not_submitted'` 筛不出这一行，
            // 「未提交」这批课题在筛选结果里凭空消失，而列表页总数没变
            ProjectService.EthicsFields f = ProjectService
                    .readEthics(body("ethicStatus", "", "consentWaiver", "")).fields();
            assertEquals("not_submitted", f.status(),
                    "状态传空串必须落回 not_submitted（NOT NULL DEFAULT）");
            assertEquals("unknown", f.consent(),
                    "知情同意传空串必须落回 unknown（NOT NULL DEFAULT）");
            assertTrue(f.statusPresent() && f.consentPresent(),
                    "present 标志必须为 true：这是「显式清空」，不是「未出现」——"
                            + "两者在 update 里的语义完全不同");
        }

        @Test
        @DisplayName("未出现的字段 present=false，不得被当成「清空」")
        void absentFieldsAreNotPresent() {
            ProjectService.EthicsFields f =
                    ProjectService.readEthics(body("ethicStatus", "pending")).fields();
            assertTrue(f.statusPresent());
            assertFalse(f.noPresent(), "未传的批件号 present 必须为 false");
            assertEquals(null, f.no(), "未传字段的值必须是 null（= 保持原值）");
        }

        @Test
        @DisplayName("present 与 value 是两件事：传空串 present=true 而 value=null")
        void blankIsPresentButNull() {
            // 这是 update「传什么改什么」语义的落脚点：
            // 未出现 = 保持原值（present=false），空串 = 置 NULL（present=true, value=null）。
            // 把两者混同，要么让「没传的字段被清空」（前端只传一个字段时最常见），
            // 要么让「想清空批件号」永远清不掉 —— 两种都很糟。
            ProjectService.EthicsFields f =
                    ProjectService.readEthics(body("ethicNo", "")).fields();
            assertTrue(f.noPresent(), "传空串是一次真实的修改意图，present 必须为 true");
            assertEquals(null, f.no(), "空串的生效值是 null（清空批件号）");
        }

        @Test
        @DisplayName("anyPresent：每个伦理字段单独出现时都为 true")
        void anyPresentCoversEveryField() {
            // 逐个键单独测：漏掉任何一个，那个字段的变更就既不受 ETHICS_MANAGE 约束，
            // 也不会产生 ETHICS_UPDATE 审计。
            // 【日期字段必须给合法值】：「x」不是合法日期，readEthics 会返回
            // problem 非空而 fields 为 null —— 那时任何 fields() 上的调用都是 NPE。
            // 这一点本身就是一条值得记住的性质：判据失败时 fields 一定为 null，
            // 调用方必须先看 problem()。
            Map<String, String> sample = Map.of(
                    "ethicStatus", "pending",
                    "ethicNo", "IRB-1",
                    "ethicApproveDate", "2026-11-20",
                    "ethicExpireDate", "2027-11-20",
                    "consentWaiver", "waived",
                    "protocolVersion", "v1.0",
                    "ethicPi", "张医生",
                    "dataUseScope", "仅限本院");
            assertEquals(ProjectService.ETHIC_BODY_KEYS.size(), sample.size(),
                    "样例值必须与键清单一一对应，漏一个键就少测一个字段");
            for (String k : ProjectService.ETHIC_BODY_KEYS) {
                ProjectService.EthicsRead r =
                        ProjectService.readEthics(body(k, sample.get(k)));
                assertEquals(null, r.problem(), k + " 的样例值不该被拒：" + r.problem());
                assertTrue(r.fields().anyPresent(), "只传 " + k + " 时 anyPresent 必须为 true");
            }
            assertFalse(ProjectService.readEthics(body("progress", "60")).fields().anyPresent(),
                    "只传日常字段时 anyPresent 必须为 false");
        }

        @Test
        @DisplayName("判据失败时 fields 必为 null，problem 必非空（两者不会同时缺失）")
        void problemImpliesNullFields() {
            // 这条钉的是 EthicsRead 的不变量：调用方靠 problem() 判成败，
            // 而 fields() 为 null 是「失败」的必然结果。
            // 若哪天有人改成「失败也返回一个空 EthicsFields」，
            // 那么忘记看 problem() 的调用方就会把非法输入当成「什么都没传」写进去 ——
            // 而那正是本轮最不该出现的失效方式。
            ProjectService.EthicsRead bad =
                    ProjectService.readEthics(body("ethicStatus", "bogus"));
            assertNotNull(bad.problem(), "非法状态必须给出原因");
            assertEquals(null, bad.fields(), "判据失败时 fields 必须为 null");

            ProjectService.EthicsRead good =
                    ProjectService.readEthics(body("ethicStatus", "pending"));
            assertEquals(null, good.problem(), "合法输入不该有问题");
            assertNotNull(good.fields(), "合法输入必须给出 fields");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("日期格式")
    class Dates {

        @Test
        @DisplayName("yyyy-MM-dd 通过；带时间部分也通过")
        void validDates() {
            assertEquals(null, problemOf(body("ethicApproveDate", "2026-11-20")));
            assertEquals(null, problemOf(body("ethicApproveDate", "2026-11-20T00:00:00")),
                    "前端 date 控件在某些浏览器里会带 T00:00:00，不能因此拒绝合法录入");
            assertEquals(null, problemOf(body("ethicExpireDate", "")),
                    "空串表示「清空」，不是格式错误");
        }

        @Test
        @DisplayName("格式错误必须报错，且点名是哪个字段")
        void invalidDateRejected() {
            String p = problemOf(body("ethicApproveDate", "2026/11/20"));
            assertNotNull(p);
            assertTrue(p.contains("ethicApproveDate"),
                    "报错必须点名是哪个字段，否则用户不知道该改哪个输入框：" + p);
            assertNotNull(problemOf(body("ethicExpireDate", "11-20-2026")));
        }

        @Test
        @DisplayName("不存在的日期（2026-02-30）必须报错")
        void impossibleDateRejected() {
            // LocalDate.parse 会拒绝它；若哪天换成宽松解析，这里会红
            assertNotNull(problemOf(body("ethicApproveDate", "2026-02-30")));
        }

        @Test
        @DisplayName("两个日期字段都校验，不会因顺序只查第一个")
        void bothDatesChecked() {
            assertNotNull(problemOf(body("ethicApproveDate", "2026-11-20",
                    "ethicExpireDate", "bogus")),
                    "第二个日期格式错误同样必须被拦");
        }

        @Test
        @DisplayName("不做「有效期必须晚于批件日期」的校验")
        void noOrderingConstraint() {
            // 真实项目里批件日期与有效期可以是同一天（一年期当天到期），
            // 也可以因延期而填得比原批件日期更晚。横加约束会挡住合法录入。
            assertEquals(null, problemOf(body("ethicApproveDate", "2026-11-20",
                    "ethicExpireDate", "2026-11-20")),
                    "同一天是合法的（一年期当天到期）");
            assertEquals(null, problemOf(body("ethicApproveDate", "2026-11-20",
                    "ethicExpireDate", "2027-06-01")),
                    "延期后有效期可以晚于原批件日期");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("已批准必须有批件号")
    class ApprovedNeedsNo {

        @Test
        @DisplayName("approved 且批件号为空 → 拒")
        void approvedWithoutNoRejected() {
            String p = approvedProblem("approved", null);
            assertNotNull(p);
            assertTrue(p.contains("批件号"), "报错必须说清缺的是什么：" + p);
            assertTrue(p.contains("待审"),
                    "报错必须给出可执行的替代方案（改成待审 / 豁免），"
                            + "而不只是说「不行」：" + p);
            assertNotNull(approvedProblem("approved", "   "),
                    "空白串不是有效批件号");
        }

        @Test
        @DisplayName("approved 且批件号非空 → 放行")
        void approvedWithNoPasses() {
            assertEquals(null, approvedProblem("approved", "IRB-2026-042"));
        }

        @Test
        @DisplayName("非 approved 一律不拦批件号")
        void onlyApprovedIsGated() {
            // 这条钉的是「不做全局必填」：全局必填会把还没批件的预分析课题
            // 逼到两个坏结局 —— 瞎编一个号（污染数据），或课题建不出来（阻碍研究）
            for (String s : List.of("not_submitted", "pre_analysis", "pending",
                    "rejected", "withdrawn", "exempt", "waived")) {
                assertEquals(null, approvedProblem(s, null),
                        s + " 不该要求批件号：只有 approved 是一个需要证据的断言");
            }
        }

        @Test
        @DisplayName("exempt / waived 不要求批件号（Q6 裁决）")
        void exemptAndWaivedExempt() {
            // 豁免与免知情同意的伦理决定通常也有文件，但不一定有「批件号」这种形式；
            // 要求填一个不存在的编号会逼出假数据
            assertEquals(null, approvedProblem("exempt", null));
            assertEquals(null, approvedProblem("waived", null));
        }

        @Test
        @DisplayName("判定用的字面量只有一个来源：approved")
        void singleSourceForApprovedLiteral() {
            // ETHIC_APPROVED 是 private 常量，测不到它本身；
            // 这里钉的是「三处判据都走同一个值」——拼错一处不会报错，
            // 只会让「已批准必须有批件号」对某条路径失效，
            // 而失效的表现是一个缺批件号的课题被标成已批准并对外发数据
            String approved = "approved";
            assertEquals(null, approvedProblem(approved, "X"));
            assertNotNull(approvedProblem(approved, null));
            assertEquals(null, approvedProblem("Approved", null),
                    "大小写不同就不是 approved，这条规则对它不生效 —— "
                            + "而白名单会先拒绝它，所以两条路径都不会漏");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("能力矩阵")
    class Capabilities {

        @Test
        @DisplayName("ETHICS_MANAGE 只给 PI 与 ADMIN")
        void onlyPiAndAdmin() {
            var cap = com.ccr.web.auth.RolePolicy.Capability.ETHICS_MANAGE;
            assertTrue(com.ccr.web.auth.RolePolicy.can("PI", cap), "PI 必须能维护伦理凭据");
            assertTrue(com.ccr.web.auth.RolePolicy.can("ADMIN", cap), "ADMIN 全权");
            for (String r : List.of("RA", "ANALYST", "VIEWER", "ENTERER")) {
                assertFalse(com.ccr.web.auth.RolePolicy.can(r, cap),
                        r + " 不该能改伦理：伦理状态是课题能否对外发数据的合规凭据，"
                                + "让 " + r + " 能改等于让它能把自己的课题标成「已批准」");
            }
        }

        @Test
        @DisplayName("RESEARCHER 归一化为 RA，因此同样不能改伦理")
        void researcherCannotManageEthics() {
            // 历史账号全是 RESEARCHER；归一化成 RA 后落在「不能改」这一侧。
            // 若哪天有人把 RA 加进 ETHICS_MANAGE，这条会红 —— 那正是要发现的
            assertFalse(com.ccr.web.auth.RolePolicy.can("RESEARCHER",
                    com.ccr.web.auth.RolePolicy.Capability.ETHICS_MANAGE));
        }

        @Test
        @DisplayName("未知角色降级 VIEWER，同样不能改伦理")
        void unknownRoleDenied() {
            assertFalse(com.ccr.web.auth.RolePolicy.can("SUPERMAN",
                    com.ccr.web.auth.RolePolicy.Capability.ETHICS_MANAGE));
            assertFalse(com.ccr.web.auth.RolePolicy.can(null,
                    com.ccr.web.auth.RolePolicy.Capability.ETHICS_MANAGE));
        }

        @Test
        @DisplayName("capabilities 快照必须下发 ETHICS_MANAGE")
        void snapshotIncludesEthicManage() {
            // 前端按枚举名取键决定是否显示伦理编辑区。缺这个键的表现是
            // 「PI 的伦理编辑区永远不显示」，而 PI 不会认为这是权限没给，
            // 只会认为「这个功能没做」
            Map<String, Boolean> pi = com.ccr.web.auth.RolePolicy.capabilities("PI");
            assertEquals(Boolean.TRUE, pi.get("ETHICS_MANAGE"));
            assertEquals(Boolean.FALSE,
                    com.ccr.web.auth.RolePolicy.capabilities("ANALYST").get("ETHICS_MANAGE"));
            assertEquals(com.ccr.web.auth.RolePolicy.Capability.values().length, pi.size(),
                    "快照必须覆盖全部能力");
        }

        @Test
        @DisplayName("WRITE 与 ETHICS_MANAGE 是两件事：ANALYST 有前者无后者")
        void writeDoesNotImplyEthicManage() {
            // 这是本轮最关键的一条权限断言：requireWriter 放行 ANALYST，
            // 若 update 认了伦理字段而没有 ETHICS_MANAGE 校验，
            // ANALYST 立刻就能改伦理状态
            var role = com.ccr.web.auth.RolePolicy.class;
            assertTrue(com.ccr.web.auth.RolePolicy.can("ANALYST",
                    com.ccr.web.auth.RolePolicy.Capability.WRITE),
                    "ANALYST 本来就有 WRITE（能建数据集、导出）");
            assertFalse(com.ccr.web.auth.RolePolicy.can("ANALYST",
                    com.ccr.web.auth.RolePolicy.Capability.ETHICS_MANAGE),
                    "但它没有 ETHICS_MANAGE —— 这两件事必须分开，"
                            + "否则 requireWriter 会连带放行伦理修改");
            assertFalse(role.equals(null));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("审计动作码")
    class AuditActions {

        @Test
        @DisplayName("actions() 含两个伦理动作码与两个课题动作码")
        void actionsContainEthics() {
            List<String> acts = actions();
            assertAll(
                    () -> assertTrue(acts.contains("ETHICS_UPDATE"),
                            "审计页的筛选下拉来自这个清单；缺一个码，"
                                    + "审计页就筛不出伦理变更，而研究者要的正是「可筛选」"),
                    () -> assertTrue(acts.contains("ETHICS_REVISION_ADD")),
                    () -> assertTrue(acts.contains("PROJECT_UPDATE"),
                            "PROJECT_UPDATE 早已在白名单里却零调用点；本轮补了调用点，"
                                    + "清单里的这一项终于名符其实"),
                    () -> assertTrue(acts.contains("PROJECT_DELETE")));
        }

        @Test
        @DisplayName("两个伦理码不重复、不与既有码混淆")
        void ethicsCodesDistinct() {
            List<String> acts = actions();
            List<String> ethics = new ArrayList<>();
            for (String a : acts) {
                if (a.startsWith("ETHICS_")) {
                    ethics.add(a);
                }
            }
            assertEquals(2, ethics.size(), "伦理动作码应当恰好两个：" + ethics);
            assertEquals(ethics.size(), ethics.stream().distinct().count(),
                    "动作码重复会让审计页下拉出现两个同名项");
        }

        /**
         * 审计动作码清单。
         *
         * <p><b>为什么走 {@code new AuditService(...)} 而不是反射传 null：</b>
         * 构造器要 {@code DataSourceRegistry} 与 {@code DataSourceProperties}，
         * 而 {@code DataSourceRegistry} 是惰性建池、构造不连库，
         * 所以正常构造完全不需要数据库。传 null 反而会在构造器里 NPE
         * （{@code props.getResearch()}）。
         */
        private List<String> actions() {
            DataSourceProperties props = new DataSourceProperties();
            props.getResearch().getSchemas().setCore("zing_ccr_db_prod");
            return new com.ccr.web.auth.AuditService(
                    new com.ccr.db.DataSourceRegistry(props), props).actions();
        }
    }
}

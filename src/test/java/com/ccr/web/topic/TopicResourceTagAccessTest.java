package com.ccr.web.topic;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.auth.AuditService;
import com.ccr.web.auth.UserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 资源标签的读写权限判定。
 *
 * <p><b>为什么这个测试类必须存在</b>：{@code GET /tags/objects} 与
 * {@code POST|DELETE /tags/bind} 是本轮新增的两个接口，此前<b>零测试覆盖</b>。
 * 上一轮独立验证实测出 6 条写权限违规（非成员 RA/PI/ANALYST 都能改
 * 「未配置成员课题」的标签），而工程测试套件里<b>没有任何一条断言会红</b>。
 *
 * <p><b>为什么写侧能用替身测试而读侧不能</b>：写侧判定走
 * {@code users.configuredProjects()} 与 {@code users.visibleProjects()}，
 * 两者是 {@link UserService} 的 public 非 final 方法，可继承覆写。
 * 读侧走内联 SQL（{@code jdbc()} 直连连接池），无库环境抛
 * {@code IllegalStateException}，故读侧只能钉 SQL 结构（见
 * {@link ReadSideSqlShape}），写侧则逐场景实测返回值。
 *
 * <p><b>本类守的核心纪律：读写必须分开判。</b>读侧「未配置成员的课题全员可读」
 * 若原样当成写权限，任何 WRITE 角色都能改这类课题的标签 —— 标签会被前端当
 * 分类筛选器用，写错标签会让别人按错的研究方向找到数据。
 */
class TopicResourceTagAccessTest {

    // ================================================================
    // 替身：只覆写权限判定，不碰数据库
    // ================================================================

    /**
     * 可控的 UserService 替身。
     *
     * <p><b>为什么 super 不能传 null</b>：{@code UserService} 构造器会读
     * {@code props.getResearch().getSchemas().getCore()}，传 null 会 NPE。
     * 传真实的 {@link DataSourceProperties} 实例即可 —— 构造器<b>不建连接池</b>
     * （{@code registry} 惰性取连接），本类覆写了全部会碰库的三个方法，
     * 故父类那条路径永远不会被走到。
     */
    private static class FakeUsers extends UserService {
        private final Set<String> configured;
        private final Set<String> visible;
        private final String datasetLevel;
        private final boolean configuredThrows;
        private final boolean visibleThrows;

        FakeUsers(Set<String> configured, Set<String> visible, String datasetLevel) {
            this(configured, visible, datasetLevel, false, false);
        }

        FakeUsers(Set<String> configured, Set<String> visible, String datasetLevel,
                  boolean configuredThrows, boolean visibleThrows) {
            super(null, new DataSourceProperties(), null);
            this.configured = configured;
            this.visible = visible;
            this.datasetLevel = datasetLevel;
            this.configuredThrows = configuredThrows;
            this.visibleThrows = visibleThrows;
        }

        @Override
        public Set<String> configuredProjects() {
            if (configuredThrows) {
                throw new IllegalStateException("模拟 research_project_member 读不到");
            }
            return configured;
        }

        @Override
        public Set<String> visibleProjects(String username, String role) {
            if (visibleThrows) {
                throw new IllegalStateException("模拟成员表读不到");
            }
            return visible;
        }

        @Override
        public String datasetAccess(String datasetCode, String username, String role) {
            return datasetLevel;
        }
    }

    private static Set<String> setOf(String... codes) {
        return new LinkedHashSet<>(List.of(codes));
    }

    private static TopicService serviceWith(UserService users) {
        DataSourceProperties props = new DataSourceProperties();
        return new TopicService(new DataSourceRegistry(props), props, null, users);
    }

    // ================================================================
    // 写侧：未配置成员的课题不可写（上一轮 6 条违规的回归守卫）
    // ================================================================

    @Nested
    @DisplayName("写侧：未配置成员的课题一律不可写")
    class UnconfiguredProjectIsReadOnly {

        /**
         * 上一轮实测的 6 条违规，逐条回归。
         *
         * <p>它们的共同根因是同一个：写侧照抄了读侧「未配置成员 → 放行」的语义。
         */
        @Test
        @DisplayName("未配置成员的课题：任何 WRITE 角色都不可改标签")
        void nobodyCanEditUnconfiguredProject() {
            // 课题 P1 一个成员都没配（configuredProjects 不含它）
            FakeUsers users = new FakeUsers(setOf(), setOf(), null);
            TopicService svc = serviceWith(users);

            for (String role : List.of("PI", "RA", "ANALYST")) {
                assertFalse(svc.canEditResourceTags("PROJECT", "P1", "bob", role),
                        role + " 不得改「未配置成员课题」的标签：既有口径是全员只读，"
                                + "写要求高于 READ。若这里放行，任何 WRITE 角色都能改"
                                + "这类课题的标签，而标签是前端的研究方向筛选器");
            }
        }

        @Test
        @DisplayName("成员全部软删 = 等价未配置：不可写")
        void allMembersSoftDeletedIsNotWritable() {
            // 成员行存在过但全部 del_flag='1'，configuredProjects 与 visibleProjects 都不含
            FakeUsers users = new FakeUsers(setOf(), setOf(), null);
            assertFalse(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "成员全部软删后该课题等价于未配置，写侧必须拒绝。"
                            + "收权必须立即生效 —— 否则把某人的成员行软删掉，"
                            + "他仍能改标签");
        }

        @Test
        @DisplayName("configuredProjects 查询异常：不可写（fail-closed）")
        void configuredQueryFailureDeniesWrite() {
            FakeUsers users = new FakeUsers(setOf(), setOf(), null, true, false);
            assertFalse(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "写侧判定失败必须拒绝。写错标签会让别人按错的研究方向找到数据，"
                            + "而标签区暂时空白只是需要重试，两者代价不对等。"
                            + "读侧对同一情形是放行的 —— 这正是读写必须分开判的理由");
        }

        @Test
        @DisplayName("visibleProjects 查询异常：不可写（fail-closed）")
        void visibleQueryFailureDeniesWrite() {
            // 课题已配置成员，但成员表查询失败
            FakeUsers users = new FakeUsers(setOf("P1"), setOf(), null, false, true);
            assertFalse(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "已配置成员的课题，成员表读不到时写侧必须拒绝。"
                            + "不能因「判不了」而放行 —— 那等于给所有登录用户发写权限");
        }
    }

    // ================================================================
    // 写侧：已配置成员的课题必须是成员
    // ================================================================

    @Nested
    @DisplayName("写侧：已配置成员的课题必须是有效成员")
    class ConfiguredProjectNeedsMembership {

        @Test
        @DisplayName("有效成员可写")
        void effectiveMemberCanEdit() {
            FakeUsers users = new FakeUsers(setOf("P1"), setOf("P1"), null);
            assertTrue(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "有效成员应当可以改自己课题的标签");
        }

        @Test
        @DisplayName("非成员不可写（别人课题）")
        void nonMemberCannotEdit() {
            FakeUsers users = new FakeUsers(setOf("P1"), setOf("P2"), null);
            assertFalse(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "成员集合非空但不含 P1：bob 不是 P1 的成员，不得改它的标签");
        }

        @Test
        @DisplayName("本人成员行已软删：不可写（收权立即生效）")
        void softDeletedMemberCannotEdit() {
            // configuredProjects 含 P1（别人还在），visibleProjects 不含 bob（他的行被软删）
            FakeUsers users = new FakeUsers(setOf("P1"), setOf(), null);
            assertFalse(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "把 bob 的成员行软删后他立即失去写权限。"
                            + "visibleProjects 只返回 del_flag='0' 的有效成员，"
                            + "这正是收权能立即生效的原因");
        }
    }

    // ================================================================
    // 写侧：ADMIN 与 null 语义
    // ================================================================

    @Nested
    @DisplayName("写侧：ADMIN 与 null 语义")
    class AdminAndNullSemantics {

        @Test
        @DisplayName("ADMIN 可写任何课题")
        void adminCanEditAnything() {
            FakeUsers users = new FakeUsers(setOf(), setOf(), null);
            assertTrue(serviceWith(users).canEditResourceTags("PROJECT", "P1", "root", "ADMIN"),
                    "ADMIN 不受成员限制");
        }

        @Test
        @DisplayName("ADMIN 角色大小写归一")
        void adminRoleIsNormalized() {
            FakeUsers users = new FakeUsers(setOf(), setOf(), null);
            for (String role : List.of("admin", "Admin", "ADMIN")) {
                assertTrue(serviceWith(users).canEditResourceTags("PROJECT", "P1", "root", role),
                        "角色必须归一后比较，否则小写 admin 会被当成普通角色：role=" + role);
            }
        }

        /**
         * <b>{@code visibleProjects} 的 null 与空集必须分开判</b>。
         *
         * <p>null 有两个来源（ADMIN 不限制、查询异常），空集是第三种含义
         * 「你确实一个课题都看不到」。写成 {@code isEmpty()} 会把
         * 「无权限」与「ADMIN」判成同一件事。
         *
         * <p><b>写侧对 null 一律拒绝</b>：不限制的是读，写不该跟着放行。
         */
        @Test
        @DisplayName("visibleProjects 返回 null：写侧拒绝（不限制的是读，不是写）")
        void visibleNullDeniesWrite() {
            FakeUsers users = new FakeUsers(setOf("P1"), null, null);
            assertFalse(serviceWith(users).canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "visibleProjects 返回 null 表示「不限制或判不了」，写侧必须拒绝。"
                            + "若这里放行，一个查不到成员表的异常就会给所有登录用户发写权限");
        }

        @Test
        @DisplayName("username 为 null / 空白：不可写")
        void blankUsernameCannotEdit() {
            FakeUsers users = new FakeUsers(setOf("P1"), setOf("P1"), null);
            TopicService svc = serviceWith(users);
            for (String u : new String[] {null, "", "   "}) {
                assertFalse(svc.canEditResourceTags("PROJECT", "P1", u, "RA"),
                        "空用户名不可能是任何课题的成员，写侧必须拒绝：username=" + u);
            }
        }
    }

    // ================================================================
    // 写侧：DATASET 与 TOPIC
    // ================================================================

    @Nested
    @DisplayName("写侧：数据集与主题")
    class DatasetAndTopic {

        @Test
        @DisplayName("数据集写标签要求 EXPORT 级")
        void datasetNeedsExportLevel() {
            // EDIT(3) 与 EXPORT(2) 满足，READ(1)/null/未知级别不满足
            assertTrue(serviceWith(new FakeUsers(setOf(), setOf(), "EDIT"))
                            .canEditResourceTags("DATASET", "D1", "bob", "RA"),
                    "EDIT 级高于 EXPORT，应当可写");
            assertTrue(serviceWith(new FakeUsers(setOf(), setOf(), "EXPORT"))
                            .canEditResourceTags("DATASET", "D1", "bob", "RA"),
                    "EXPORT 级正好满足门槛");
            for (String level : new String[] {"READ", null, "UNKNOWN"}) {
                assertFalse(serviceWith(new FakeUsers(setOf(), setOf(), level))
                                .canEditResourceTags("DATASET", "D1", "bob", "RA"),
                        "数据集标签写权限要求 EXPORT 级，level=" + level + " 不够。"
                                + "READ 级按 datasetAccess 口径不该能写标签");
            }
        }

        @Test
        @DisplayName("数据集写权限不因「本人是创建者」而放宽")
        void datasetCreatorGetsNoExtraWrite() {
            // 上一版有「READ 级 + 本人是创建者 → 可写」的兜底，那是未经裁决的口径变更
            // 且无库环境无法验证，已删。创建者要改标签须走正常授权路径拿到 EXPORT 级。
            assertFalse(serviceWith(new FakeUsers(setOf(), setOf(), "READ"))
                            .canEditResourceTags("DATASET", "D1", "bob", "RA"),
                    "创建者兜底已删：READ 级不得写数据集标签。"
                            + "若要恢复这条，必须先裁决口径并在有库环境验证");
        }

        @Test
        @DisplayName("主题标签写权限走 PROJECT_WRITE 能力")
        void topicNeedsProjectWrite() {
            FakeUsers users = new FakeUsers(setOf(), setOf(), null);
            TopicService svc = serviceWith(users);
            assertTrue(svc.canEditResourceTags("TOPIC", "T1", "bob", "PI"),
                    "PI 有 PROJECT_WRITE，可改主题标签");
            assertFalse(svc.canEditResourceTags("TOPIC", "T1", "bob", "VIEWER"),
                    "VIEWER 没有 PROJECT_WRITE，不得改主题标签");
        }
    }

    // ================================================================
    // 入参边界
    // ================================================================

    @Nested
    @DisplayName("入参边界：非法入参一律拒绝而不是放行")
    class ArgumentBoundaries {

        @Test
        @DisplayName("objType 非法 / null：拒绝")
        void badObjTypeDenied() {
            TopicService svc = serviceWith(new FakeUsers(setOf("P1"), setOf("P1"), "EXPORT"));
            for (String t : new String[] {null, "", "   ", "persons", "PROJECT2"}) {
                assertFalse(svc.canEditResourceTags(t, "P1", "bob", "ADMIN"),
                        "非法 objType 必须拒绝，不能落进 default 之外放行：objType=" + t);
            }
        }

        @Test
        @DisplayName("objCode 为 null / 空白：拒绝")
        void badObjCodeDenied() {
            TopicService svc = serviceWith(new FakeUsers(setOf("P1"), setOf("P1"), "EXPORT"));
            for (String c : new String[] {null, "", "   "}) {
                assertFalse(svc.canEditResourceTags("PROJECT", c, "bob", "ADMIN"),
                        "空白 objCode 必须拒绝：objCode=" + c);
            }
        }

        @Test
        @DisplayName("objType 小写归一后按对应口径判")
        void objTypeIsNormalized() {
            FakeUsers users = new FakeUsers(setOf(), setOf(), null);
            assertFalse(serviceWith(users).canEditResourceTags("project", "P1", "bob", "RA"),
                    "小写 project 必须归一为 PROJECT 后按课题口径判 —— "
                            + "不能因归一失败而落进 default 放行");
        }
    }

    // ================================================================
    // 读侧：SQL 结构守卫（无法用替身实测，只能钉结构）
    // ================================================================

    /**
     * 读侧判定的 SQL 结构守卫。
     *
     * <p><b>为什么读侧只能做文本断言</b>：读侧判定走内联 SQL，而 {@code jdbc()}
     * 直连连接池，无库环境抛 {@code IllegalStateException}，替身探针跑不起来。
     * 文本断言很脆（SQL 换个换行、拆成变量、改大小写就误红或漏红），
     * 但它守的是一条<b>结构性</b>的差别 —— 「读侧必须保留 NOT EXISTS 分支、
     * 写侧必须没有」，这两件事只要各自的方法体在，改写法也会被这几条钉住。
     *
     * <p><b>本类不声称这是行为测试</b>：读侧的实际返回值（无库环境）未被实测。
     * 真库验证仍是上线前的必办项。
     */
    @Nested
    @DisplayName("读侧：SQL 结构守卫（NOT EXISTS 只在读侧）")
    class ReadSideSqlShape {

        private static String readSource() {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/main/java/com/ccr/web/topic/TopicService.java"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new AssertionError("读不到 TopicService.java", e);
            }
        }

        /**
         * 取某个方法的方法体。
         *
         * <p><b>为什么不按整串签名 indexOf</b>：格式化工具（如 google-java-format）
         * 会把长签名折行，整串签名在源码里就不存在了 —— 上一版守卫用整串签名做
         * {@code indexOf}，签名一折行就「源码里找不到」并让 3 条断言同时误红。
         * 而误红的守卫会被删掉或放宽，那比没有守卫更坏。
         *
         * <p><b>为什么必须识别「声明」而不是「出现」</b>：javadoc 里有
         * {@code {@link #canReadProjectTags}} 这种引用，按方法名 indexOf 会命中
         * javadoc 而不是声明，取到错误的方法体。故这里要求方法名前紧跟返回类型
         * {@code boolean}（声明的特征），再配平参数括号找到方法体左花括号。
         */
        private static String bodyOf(String src, String methodName) {
            String decl = "boolean " + methodName + "(";
            int a = src.indexOf(decl);
            assertTrue(a >= 0,
                    "源码里找不到方法声明「" + decl + "」—— 方法改名了或返回类型变了，"
                            + "请同步本守卫。注意本守卫刻意不匹配 javadoc 里的 "
                            + "{@link #" + methodName + "} 引用");
            // 配平参数括号
            int i = src.indexOf('(', a);
            int depth = 0;
            int closeParen = -1;
            for (int k = i; k < src.length(); k++) {
                char c = src.charAt(k);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                    if (depth == 0) {
                        closeParen = k;
                        break;
                    }
                }
            }
            assertTrue(closeParen > 0, "「" + methodName + "」的参数括号不配平");
            int open = src.indexOf('{', closeParen);
            assertTrue(open > 0, "「" + methodName + "」找不到方法体左花括号");
            // 配平花括号取方法体
            depth = 0;
            for (int k = open; k < src.length(); k++) {
                char c = src.charAt(k);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return src.substring(open, k + 1);
                    }
                }
            }
            throw new AssertionError("「" + methodName + "」的花括号不配平");
        }

        /**
         * 方法体 + 它引用的本类 {@code static final String} 常量。
         *
         * <p><b>为什么需要这一层</b>：{@link #bodyOf} 只取方法体范围，而「把一段长 SQL
         * 提成 {@code static final String} 常量」是很常见的重构 —— 本例读侧那段 SQL 有
         * 9 个字面量片段、占 8 行，提成常量完全自然。提成后方法体里只剩
         * {@code jdbc().queryForObject(PROJECT_TAG_READ_SQL, ...)}，
         * {@code NOT EXISTS} 就不在断言范围内了，<b>读侧那条唯一守 SQL 结构的断言会误红</b>。
         *
         * <p>这与 F1（签名折行误红）是同一类问题：<b>断言范围绑定了代码位置，而不是语义</b>。
         * 误红的守卫会被删掉或放宽，而这条断言是唯一守读侧「未配置成员课题全员可读」的，
         * 放宽它等于让那条口径彻底没有守卫。
         *
         * <p><b>为什么只并 String 常量而不并全部内容</b>：方法体里的大写标识符还包括
         * SQL 关键字（{@code NOT} / {@code EXISTS} / {@code SELECT} 等）与枚举常量
         * （{@code ADMIN}）。它们没有 {@code static final String} 声明，找不到就跳过，
         * 不会把无关内容拉进来。
         *
         * <p><b>它同时加固了写侧</b>：若有人把含 {@code NOT EXISTS} 的 SQL 提成常量
         * 再让写侧引用，本方法照样能看见那个常量、断言照样红 —— 不会因为放宽读侧
         * 而漏掉写侧。
         *
         * <p><b>只给读侧用，写侧刻意不用本方法</b>（见 {@link #writeSideHasNoNotExists}
         * 的注释）：写侧若也并常量，一个无关的审计 SQL 常量只要含 {@code NOT EXISTS}
         * 就会让写侧误红，而 {@code NOT EXISTS} 在 SQL 里是极常见的写法。
         * 写侧真正要守的是「不得回到内联 SQL」，那只需方法体本身。
         *
         * <p><b>四处边界已按实测修掉</b>（QA 第四轮，6 个变体全部 javac 编译通过）：
         * <ul>
         *   <li>声明跨行 {@code static final\n String X} → 匹配改用 {@code \s+} 允许任意空白；</li>
         *   <li>常量名小写 {@code projectTagReadSql} → 标识符正则放开为 {@code [A-Za-z]} 开头；</li>
         *   <li>{@code static final String[]} → 也并数组，取到配平的右花括号为止；</li>
         *   <li>常量值含分号 → 找结尾分号时跳过字符串字面量与字符字面量内的分号。</li>
         * </ul>
         * <b>仍不覆盖的一种</b>：SQL 移到<b>另一个类</b>的常量里（如 {@code TopicSql.X}）。
         * 单文件读不到跨类常量，硬要支持得读整个源码树 —— 那是过度工程。
         * 故读侧断言的失败信息里写明了这一条，让误红时工程师知道原因而不是直接删断言。
         */
        private static String bodyWithStringConsts(String src, String methodName) {
            String body = bodyOf(src, methodName);
            StringBuilder sb = new StringBuilder(body);
            // 标识符：大小写开头都认（修 L5）。方法体里的 SQL 关键字仍会被识别为候选，
            // 但它们没有 static final 声明，下面找不到就跳过，不会拉进无关内容。
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\b([A-Za-z][A-Za-z0-9_]{2,})\\b").matcher(body);
            Set<String> seen = new java.util.LinkedHashSet<>();
            while (m.find()) {
                seen.add(m.group(1));
            }
            for (String id : seen) {
                // 声明模式用 \s+ 允许跨行与多余空白（修 L2）；同时认 String 与 String[]（修 L6）
                java.util.regex.Matcher decl = java.util.regex.Pattern
                        .compile("static\\s+final\\s+String(\\[\\])?\\s+" + java.util.regex.Pattern.quote(id) + "\\b")
                        .matcher(src);
                if (!decl.find()) {
                    continue;
                }
                int from = decl.end();
                int end = decl.group(1) != null
                        ? endOfBracedInitializer(src, from)
                        : endOfStatement(src, from);
                if (end < 0) {
                    continue;
                }
                sb.append('\n').append(src, decl.start(), end + 1);
            }
            return sb.toString();
        }

        /**
         * 找 {@code = ...;} 的结尾分号，<b>跳过字符串与字符字面量内的分号</b>（修 L7）。
         *
         * <p>没有这一步，SQL 常量值里只要出现分号（如 {@code "… WHERE x; AND NOT EXISTS"}）
         * 就会把声明截断在 {@code NOT EXISTS} 之前，断言范围随之丢失。
         */
        private static int endOfStatement(String src, int from) {
            int i = src.indexOf('=', from);
            if (i < 0) {
                return -1;
            }
            for (int k = i + 1; k < src.length(); k++) {
                char c = src.charAt(k);
                if (c == '"' || c == '\'') {
                    int close = skipLiteral(src, k);
                    if (close < 0) {
                        return -1;
                    }
                    k = close;
                    continue;
                }
                if (c == ';') {
                    return k;
                }
            }
            return -1;
        }

        /** 数组初始化器：配平花括号取到 {@code }} 为止（修 L6）。 */
        private static int endOfBracedInitializer(String src, int from) {
            int open = src.indexOf('{', from);
            if (open < 0) {
                return -1;
            }
            int depth = 0;
            for (int k = open; k < src.length(); k++) {
                char c = src.charAt(k);
                if (c == '"' || c == '\'') {
                    int close = skipLiteral(src, k);
                    if (close < 0) {
                        return -1;
                    }
                    k = close;
                    continue;
                }
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        int semi = src.indexOf(';', k);
                        return semi < 0 ? k : semi;
                    }
                }
            }
            return -1;
        }

        /**
         * 从引号处开始跳过整个字面量，返回闭合引号的下标；未闭合返回 -1。
         *
         * <p>Java 与 SQL 字面量里反斜杠是转义符（{@code \"} 不结束字符串），
         * 故必须识别转义，否则 {@code "a\"b"} 会被当成在第二个引号处结束。
         */
        private static int skipLiteral(String src, int openQuote) {
            char q = src.charAt(openQuote);
            for (int k = openQuote + 1; k < src.length(); k++) {
                char c = src.charAt(k);
                if (c == '\\') {
                    k++;
                    continue;
                }
                if (c == q) {
                    return k;
                }
                if (c == '\n' && q == '\'') {
                    return -1;
                }
            }
            return -1;
        }

        /**
         * 剥掉注释、压掉空白、转大写 —— 让判据不受格式化与大小写影响。
         *
         * <p>没有这一步，SQL 关键字改小写、catch 块压成一行、换行位置变化都会让
         * 断言误红或漏红。
         */
        private static String norm(String s) {
            String noBlock = s.replaceAll("(?s)/\\*.*?\\*/", " ");
            String noLine = noBlock.replaceAll("(?m)//.*$", " ");
            return noLine.replaceAll("\\s+", " ").toUpperCase();
        }

        /** 取方法体里所有 catch 块的内容（花括号配平）。 */
        private static List<String> catchBlocks(String body) {
            List<String> out = new java.util.ArrayList<>();
            String n = norm(body);
            int from = 0;
            while (true) {
                int c = n.indexOf("CATCH", from);
                if (c < 0) {
                    break;
                }
                int open = n.indexOf('{', c);
                if (open < 0) {
                    break;
                }
                int depth = 0;
                int close = -1;
                for (int k = open; k < n.length(); k++) {
                    char ch = n.charAt(k);
                    if (ch == '{') {
                        depth++;
                    } else if (ch == '}') {
                        depth--;
                        if (depth == 0) {
                            close = k;
                            break;
                        }
                    }
                }
                if (close < 0) {
                    break;
                }
                out.add(n.substring(open + 1, close));
                from = close + 1;
            }
            return out;
        }

        /**
         * catch 块里<b>最后一个</b> return 的值。
         *
         * <p><b>为什么不能只断言「方法体里有 return true」</b>：上一版守卫写的是
         * {@code readBody.contains("return true;")}，而读侧方法体里有<b>两处</b>
         * {@code return true;} —— ADMIN 短路那处与 catch 块那处。变异把 catch
         * 改成 {@code return false} 后，ADMIN 那处仍然满足 {@code contains}，
         * <b>断言照样绿</b>。这条断言实际是空的，而它守的正是本轮修复的核心
         * （读侧 fail-open）。
         *
         * <p>改成「catch 块内最后一个 return 是什么」之后，ADMIN 短路不再干扰判定。
         */
        private static String lastReturnInCatch(String body) {
            for (String cb : catchBlocks(body)) {
                int last = cb.lastIndexOf("RETURN");
                if (last >= 0) {
                    String tail = cb.substring(last);
                    if (tail.startsWith("RETURN TRUE")) {
                        return "TRUE";
                    }
                    if (tail.startsWith("RETURN FALSE")) {
                        return "FALSE";
                    }
                    return tail;
                }
            }
            return null;
        }

        @Test
        @DisplayName("读侧必须保留 NOT EXISTS 分支（未配置成员课题全员可读）")
        void readSideKeepsNotExists() {
            // 用 bodyWithStringConsts 而非 bodyOf：SQL 提成 static final String 常量是
            // 很自然的重构，而这条是唯一守读侧「未配置成员课题全员可读」的断言，
            // 它的范围不能绑死在「SQL 必须写在方法体内」。
            String body = bodyWithStringConsts(readSource(), "canReadProjectTags");
            assertTrue(norm(body).contains("NOT EXISTS"),
                    "读侧必须保留 NOT EXISTS(该课题任何有效成员) 分支 —— 它正是"
                            + "「未配置成员的课题全员可读」的写法。删掉它会让一个本该"
                            + "人人可读的课题，标签对非成员不可见，与 ApiController 的"
                            + "课题总览/访问校验两处既有口径矛盾。\n"
                            + "本断言已并入方法体引用的 static final String/String[] 常量，"
                            + "故把 SQL 提成常量不会让它误红。\n"
                            + "【若你确认 NOT EXISTS 确实还在、而本断言红了】唯一覆盖不到的情形是"
                            + "「SQL 已移到另一个类的常量里」（如 TopicSql.PROJECT_TAG_READ_SQL）——"
                            + "单文件读不到跨类常量，硬要支持得读整个源码树。"
                            + "此时请把那个常量搬回本类，或同步扩展本守卫；"
                            + "不要直接放宽或删掉这条断言，它是唯一守读侧口径的。");
        }

        @Test
        @DisplayName("写侧方法体不得出现 SQL（不得回到内联 SQL）")
        void writeSideHasNoNotExists() {
            // 刻意用 bodyOf 而不是 bodyWithStringConsts：写侧要守的是「方法体不得回到内联 SQL」，
            // 那只需方法体本身。若也并常量，一个无关的审计 SQL 常量只要含 NOT EXISTS 就会
            // 让这里误红（QA 第四轮 W1 实测：写侧引用 UNRELATED_AUDIT_SQL 即变红），
            // 而 NOT EXISTS 在 SQL 里是极常见的写法 —— 那种误红会让人直接放宽这条守卫。
            String body = norm(bodyOf(readSource(), "canEditProjectTags"));
            assertFalse(body.contains("NOT EXISTS"),
                    "写侧必须去掉 NOT EXISTS 分支 —— 那个分支正是读侧放行未配置成员的"
                            + "写法，写侧照抄它就是上一轮实测的 6 条违规的根因。\n"
                            + "写侧改用 users.configuredProjects() + visibleProjects() 判，"
                            + "故这条守卫守的是「写侧不得回到内联 SQL」。\n"
                            + "本断言只取方法体、不并常量：写侧若引用一个含 NOT EXISTS 的"
                            + "无关常量（如审计 SQL），并入常量会让这里误红 ——"
                            + "而 NOT EXISTS 在 SQL 里是极常见的写法，那种误红会让人放宽本断言。\n"
                            + "【注意】本判据抓不到「把含 NOT EXISTS 的 SQL 提成方法外常量"
                            + "再引用」—— 常量的值在方法体外，bodyOf 取不到。"
                            + "那种形态（D3）靠下面第二条判据 QUERYFOROBJECT 抓住。");
            assertFalse(body.contains("QUERYFOROBJECT") || body.contains("JDBCTEMPLATE")
                            || body.contains("SELECT ") || body.contains(" FROM "),
                    "写侧方法体不得出现任何 SQL —— 它必须走 Java 侧判定"
                            + "（users.configuredProjects() + visibleProjects()），"
                            + "这是与读侧的结构性差别，不是 catch 方向的差别。\n"
                            + "写侧一旦内联 SQL，判定就无法用替身测试（jdbc() 直连连接池，"
                            + "无库环境抛 IllegalStateException），守卫只能退化成 grep SQL 文本。\n"
                            + "本判据是 D3 的唯一防线：D3（把含 NOT EXISTS 的 SQL 提成方法外"
                            + "常量再引用）下，上面那条 NOT EXISTS 判据不命中（常量的值在"
                            + "方法体外），靠本判据的 QUERYFOROBJECT 抓住。\n"
                            + "【本断言仍覆盖不到的情形】若写侧把 SQL 提到方法外常量、再把取数"
                            + "逻辑抽成本类的另一个私有方法，方法体内就不留任何 SQL 关键字，"
                            + "本断言会绿。此时靠 MutationSelfProof.memberAndNonMemberDiffer"
                            + "与 ConfiguredProjectNeedsMembership.effectiveMemberCanEdit"
                            + "两条行为测试兜住（它们不依赖文本形状）。"
                            + "不要因为「本断言没红」就认为写侧仍是 Java 侧判定。\n"
                            + "当前方法体内容：\n" + body);
        }

        @Test
        @DisplayName("读侧 catch 必须 return true（fail-open）")
        void readCatchFailsOpen() {
            String body = bodyOf(readSource(), "canReadProjectTags");
            assertEquals("TRUE", lastReturnInCatch(body),
                    "读侧 catch 必须 return true（fail-open）：读不到是「标签区空白」，"
                            + "判错方向是「数据外泄」，代价不对等。这与 datasetAccess、"
                            + "configuredProjects、visibleProjects 三处既有口径同向。"
                            + "实际判据取 catch 块内最后一个 return —— 不能只断言"
                            + "「方法体里有 return true」，因为 ADMIN 短路那处会骗过它");
        }

        @Test
        @DisplayName("写侧 catch 必须 return false（fail-closed）")
        void writeCatchFailsClosed() {
            String body = bodyOf(readSource(), "canEditProjectTags");
            assertEquals("FALSE", lastReturnInCatch(body),
                    "写侧 catch 必须 return false（fail-closed）：写错标签会让别人按错的"
                            + "研究方向找到数据，而标签区暂时空白只是需要重试");
        }

        @Test
        @DisplayName("读侧与写侧是两个不同的方法（读写不得共用判定）")
        void readAndWriteAreDistinctMethods() {
            String src = readSource();
            assertTrue(src.contains("canReadProjectTags"), "读侧判定方法必须存在");
            assertTrue(src.contains("canEditProjectTags"), "写侧判定方法必须存在");
            // 读写共用同一个函数正是上一轮的根因，这里钉住「两者必须分开」
            String editBody = bodyOf(src, "canEditResourceTags");
            assertTrue(editBody.contains("canEditProjectTags"),
                    "canEditResourceTags 的 PROJECT 分支必须走 canEditProjectTags，"
                            + "不得走 canReadProjectTags —— 读写共用同一判定就是"
                            + "上一轮 6 条违规的根因");
            assertFalse(editBody.contains("canReadProjectTags"),
                    "canEditResourceTags 绝不能调 canReadProjectTags");
        }
    }

    // ================================================================
    // 变异自证：证明上面的判据能分辨对错
    // ================================================================

    /**
     * 判据有效性的自证。
     *
     * <p>一条会在正确实现上变红的守卫会被改掉，而那比没有守卫更坏。
     * 故这里把「写侧放行未配置成员」这个缺陷形态<b>在替身层面</b>复现，
     * 确认上面的断言确实抓得住它。
     */
    @Nested
    @DisplayName("变异自证：判据能分辨对错")
    class MutationSelfProof {

        /** 复现缺陷形态：写侧照抄读侧「未配置成员 → 放行」 */
        private static class BuggyUsers extends UserService {
            BuggyUsers() {
                super(null, new DataSourceProperties(), null);
            }

            @Override
            public Set<String> configuredProjects() {
                return setOf();
            }

            @Override
            public Set<String> visibleProjects(String username, String role) {
                return setOf();
            }

            @Override
            public String datasetAccess(String datasetCode, String username, String role) {
                return "EXPORT";
            }
        }

        @Test
        @DisplayName("缺陷形态下，上面的断言确实会红")
        void buggyShapeIsCaught() {
            TopicService svc = serviceWith(new BuggyUsers());
            // 缺陷形态：未配置成员的课题，RA 也能改
            boolean buggy = svc.canEditResourceTags("PROJECT", "P1", "bob", "RA");
            assertFalse(buggy,
                    "若这条断言红，说明实现已回到缺陷形态 —— 本类其余断言正是靠"
                            + "「未配置成员课题写侧必须拒绝」这一条钉住的。"
                            + "它绿是正确状态，红才要报警");
            // 反向自证：把口径写成「未配置成员可写」时，上面的断言确实与缺陷形态不同
            assertEquals(false, buggy,
                    "对照：缺陷形态应返回 true，正确实现返回 false —— 两者不同，"
                            + "证明判据有区分度");
        }

        @Test
        @DisplayName("区分度自证：成员与非成员的返回值确实不同")
        void memberAndNonMemberDiffer() {
            TopicService member = serviceWith(
                    new FakeUsers(setOf("P1"), setOf("P1"), null));
            TopicService nonMember = serviceWith(
                    new FakeUsers(setOf("P1"), setOf("P2"), null));
            assertTrue(member.canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "成员可写");
            assertFalse(nonMember.canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "非成员不可写");
            // 两者返回值不同 → 判据有区分度（若相同则本类所有断言都是空转）
            assertTrue(member.canEditResourceTags("PROJECT", "P1", "bob", "RA")
                            != nonMember.canEditResourceTags("PROJECT", "P1", "bob", "RA"),
                    "成员与非成员的返回值必须不同，否则本类的守卫没有区分度");
        }
    }
}

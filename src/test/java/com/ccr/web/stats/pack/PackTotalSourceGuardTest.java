package com.ccr.web.stats.pack;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Table1Service.total()} 与 {@code build()} 的 {@code total} 必须同源。
 *
 * <p><b>为什么这个守卫不比对 SQL 字符串（这是本类最重要的一段说明）：</b>
 * 「{@code total} 与 {@code build} 的 FROM/WHERE 完全相同」这条断言<b>必然红</b>，
 * 因为 {@code total} 走的是「{@code dim_stay + dim_patient} 的轻量 FROM」，
 * 而 {@code build} 要再挂 4 个派生 LEFT JOIN（它要真正的派生列，不只是分母）。
 * 两段 FROM 本来就要一繁一简。
 *
 * <p>而「必然红」的断言会造成比缺陷更坏的后果：<b>红了之后工程师第一反应是
 * 去改测试</b>，改法是把它放宽成「长度差不多」或直接删掉。那时守卫已经不存在了，
 * 而缺陷还在。<b>测试比实现更容易被改对，这是最坏的失败模式。</b>
 *
 * <p>故守卫拆成两条，各守一件事：
 * <ol>
 *   <li><b>结构守卫</b>（本类，可离线跑）：{@code whereClause()} 的直接拼接
 *       在 {@code Table1Service} 里只出现在 {@link #cohortWhere} 一处，
 *       且 {@code build} 与 {@code total} 都必须经过它；</li>
 *   <li><b>真库行为等价守卫</b>（需 {@code research.url} 有值，见 {@link Behavioral}）：
 *       {@code total(f) == build(f, null).get("total")}，空条件与
 *       {@code losDaysMin=3} 两组都测。
 *       行为断言能抓「改了 WHERE 忘改另一处」，字符串相等恰恰抓不住
 *       「两处文本相同但语义错」。</li>
 * </ol>
 * <p>两条都守住了，才等于「同源」这件事被证明了。
 *
 * <p><b>【怎么跑真库那一组 —— 三个环境变量，缺一个就等于没跑】</b>
 * <pre>
 *   CCR_RESEARCH_URL=jdbc:mariadb://&lt;主机&gt;:&lt;端口&gt;/&lt;库名&gt; \
 *   CCR_RESEARCH_USERNAME=root \
 *   CCR_RESEARCH_PASSWORD='&lt;口令&gt;' \
 *   mvn -o test -Dtest=PackTotalSourceGuardTest
 * </pre>
 * <b>具体主机/端口/库名不入代码</b>：{@code tools/scan-secrets.js} 会把任何内网地址
 * 判为阻断，而它拦得对 —— 真实实例地址一旦进了测试代码就会随仓库扩散。
 * 走环境变量，两院各自填自己那套。
 *
 * <p><b>只设 {@code CCR_RESEARCH_URL} 会让这组「跳过」而不是「失败」</b>，而跳过在
 * {@code mvn test} 的汇总里只体现为一个 Skipped 计数 —— 与「本来就没有真库」长得一样。
 * 更糟的是早期版本连 {@code username} 都没传：Hikari 用空口令建池，报
 * {@code Access denied for user 'xxx'@'...' (using password: NO)}，<b>字面意思是
 * 「权限不足」，于是排查会跑到库权限与账号上去，而真因只是测试没把口令传进来</b>。
 * 故现在有三道判据：{@code CCR_RESEARCH_URL} 有值、{@code CCR_RESEARCH_PASSWORD} 非空，
 * 以及 {@code assumeTrue} 的跳过信息里明写「未设 CCR_RESEARCH_PASSWORD：连接会被拒。
 * 跳过不等于通过」。
 *
 * <p><b>实测记录（A 院研发库，2026-11-07 首跑、2026-11-08 复跑）：</b>
 * {@code Behavioral} 1 例通过、{@code StructuralGuard} 6 例通过，共 7 例、
 * <b>0 跳过</b>；<b>6,623 / 6,623 与 3,849 / 3,849 四组数字两次全部对上</b>。
 * 复跑那次同时把全量用例一起跑过：<b>0 跳过、0 失败</b>——本组不再退化为 skip，
 * 故在这台机器上「跳过」与「通过」是可分辨的两件事，不必只靠 Skipped 计数猜。
 * 于是「{@code PackMeasures.table1Total} 在两个工厂里同名」这个理由<b>是被验证过的事实，
 * 不再是推理</b>。无库环境下退化正确：{@code Tests run: 7, Skipped: 1}（跳过而非失败）。
 */
import com.ccr.web.stats.Table1Service;

class PackTotalSourceGuardTest {

    private static final String SRC = "src/main/java/com/ccr/web/stats/Table1Service.java";

    // ================================================================
    @Nested
    @DisplayName("结构守卫：WHERE 的拼接只允许一处")
    class StructuralGuard {

        @Test
        @DisplayName("whereClause() 的直接拼接只出现在 cohortWhere 一处")
        void whereClauseConcatIsSinglePoint() throws IOException {
            // 【这是本项的核心】**两处各拼一遍**的后果是「页面上的 Table 1 是 6,623 例、
            // 预检里的分母是 6,624 例」，而两个接口单独看都正常 ——
            // 只能靠人工对数字才发现，而人工不会每次都去对
            String body = methodBody(sansComments(), "cohortWhere");
            assertAll(
                    () -> assertTrue(body.contains("where.whereClause()"),
                            "cohortWhere 必须真的拼接编译结果"),
                    () -> assertTrue(body.contains("where.hasWhere()"),
                            "空条件时不拼 AND (…)：空括号在 DM8 上会报语法错误"),
                    () -> assertEquals(1, countOf(sansComments(), "where.whereClause()"),
                            "全类只允许一处直接拼接编译结果，实际出现 "
                                    + countOf(sansComments(), "where.whereClause()") + " 处"));
        }

        @Test
        @DisplayName("build 与 total 都必须经过 cohortWhere，不得自己拼 WHERE")
        void bothPathsGoThroughCohortWhere() throws IOException {
            String body = sansComments();
            assertAll(
                    () -> assertTrue(methodBody(body, "selectSql").contains("cohortWhere(where)"),
                            "selectSql（build 的取数语句）必须经 cohortWhere"),
                    () -> assertTrue(methodBody(body, "total").contains("cohortWhere(where)"),
                            "total 必须经 cohortWhere"),
                    // 两条路径都不能自己写 WHERE s.del_flag
                    () -> assertEquals(1, countOf(body, "WHERE s.del_flag = '0'"),
                            "del_flag 的过滤只允许在 cohortWhere 里写一次，实际 "
                                    + countOf(body, "WHERE s.del_flag = '0'") + " 处"));
        }

        @Test
        @DisplayName("total 只做 COUNT，不读表体")
        void totalIsCountOnly() throws IOException {
            // 预检 5 秒预算的来源正是这里：build() 会把最多 5 万行读进内存
            // 再算 SMD 与 p 值，为一个分母付整张 Table 1 的代价是不可接受的。
            // 反过来说，若谁把 total 改回复用 build，预检就会退化成一次重活
            String body = methodBody(sansComments(), "total");
            assertAll(
                    () -> assertTrue(body.contains("\"SELECT COUNT(*)\""),
                            "total 必须是 COUNT(*)"),
                    () -> assertFalse(body.contains("loadRows"),
                            "total 不得复用 loadRows：那条路径会把 5 万行读进内存"),
                    () -> assertFalse(body.contains("build("),
                            "total 不得调用 build()"),
                    () -> assertTrue(body.contains("cohortFromLite()"),
                            "total 用轻量 FROM：派生子查询只引用 s.，不影响计数"));
        }

        @Test
        @DisplayName("total 不带 groupKey —— total 与怎么分组无关")
        void totalHasNoGroupKey() throws IOException {
            // 带上分组键会让「分组变量有缺失」时多出一个「（缺失）」组，
            // 于是 total 变成一个不该存在的量。方法签名层面就该挡住
            Method total = onlyMethodNamed(Table1Service.class, "total");
            assertAll(
                    () -> assertEquals(1, total.getParameterCount(),
                            "total 只接一个 filter 参数"),
                    () -> assertEquals(com.ccr.web.cohort.CohortFilter.class,
                            total.getParameterTypes()[0]),
                    () -> assertFalse(List.of(total.getParameterTypes()).contains(String.class),
                            "不得出现 groupKey 参数"));
        }

        @Test
        @DisplayName("total 不吞异常（把失败折成 0 会让预检得出「分母 0 = 0 → PASS」）")
        void totalDeclaresSqlException() throws IOException {
            Method total = onlyMethodNamed(Table1Service.class, "total");
            assertAll(
                    () -> assertTrue(
                            List.of(total.getExceptionTypes()).contains(java.sql.SQLException.class),
                            "读库失败必须抛出去，不能折成 0"),
                    () -> assertTrue(methodBody(sansComments(), "total").contains("getConnection()"),
                            "total 自己开连接（不依赖 build 的连接生命周期）"));
        }

        @Test
        @DisplayName("轻量 FROM 只挂 dim_stay + dim_patient，完整 FROM 在其之上加 4 个派生表")
        void liteAndFullFromDifferByDerivedJoins() throws IOException {
            // 派生表必须按 stay_id 取 MAX：一个停留可能有多行
            // （不同 algorithm_version / 评分时点），直接 JOIN 会扇出成多行，
            // n 凭空变大且不报错 —— 而那种错误在页面上完全看不出来
            String body = sansComments();
            String lite = methodBody(body, "cohortFromLite");
            String full = methodBody(body, "cohortFromFull");
            assertAll(
                    () -> assertTrue(lite.contains("dim_stay s")),
                    () -> assertTrue(lite.contains("dim_patient p")),
                    () -> assertFalse(lite.contains("derived_" + "sofa"),
                            "轻量 FROM 不得挂派生表"),
                    () -> assertTrue(full.contains("cohortFromLite()"),
                            "完整 FROM 必须复用轻量 FROM，不得再抄一遍 dim_stay 的拼法"),
                    () -> assertTrue(full.contains("MAX(sofa_total)")),
                    () -> assertTrue(full.contains("GROUP BY stay_id"),
                            "派生子查询必须按 stay_id 取 MAX 去扇出"),
                    () -> assertEquals(4, countOf(full, "derived_"),
                            "四个派生表一个不能少：SOFA / APACHE2 / KDIGO / fluid"));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("行为等价守卫（需真库；无库时自动跳过）")
    class Behavioral {

        @Test
        @DisplayName("空条件与 losDaysMin=3 两组下 total == build().get(\"total\")")
        void totalEqualsBuildTotal() {
            // 【这一条是本项唯一能真正证明「同源」的断言】
            // 它需要真库（research.url 有值）。单测环境没有数据库
            // （application.yml 里 url 是空串，本项目刻意允许无库启动），
            // 故无库时用 assumeTrue 跳过，而不是让整个构建红。
            //
            // 反过来说：**这条用例被跳过时不算通过**。它必须在有库的环境里跑过一次，
            // 三个数字（6,623 / 6,623 / 3,849 / 3,849）都被看见，才等于验证过。
            // 故本方法把「跳过」这件事显式写在断言信息里，避免有人以为它一直绿。
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    hasResearchUrl(),
                    "无 research.url：行为等价守卫跳过（须在有库环境执行一次）。"
                            + "注意：跳过不等于通过 —— 6,623 与 3,849 两组等价性未验证");

            // 【为什么必须同时传账号与口令】
            // 只设 CCR_RESEARCH_URL 时 DataSourceRegistry 会用空口令建池，
            // 报 "Access denied for user '<OS 用户名>'@... (using password: NO)" ——
            // 那条错误的字面意思是「权限不足」，于是排查会跑到库权限与账号上去，
            // 而真因只是测试没把口令传进来。跳过判据（hasResearchUrl）与实际所需配置
            // 不匹配，是这类"守卫自身坏掉"最常见的形态：它要么永远跳过，要么永远红。
            com.ccr.config.DataSourceProperties props = new com.ccr.config.DataSourceProperties();
            props.getResearch().setUrl(System.getenv("CCR_RESEARCH_URL"));
            props.getResearch().setUsername(envOr("CCR_RESEARCH_USERNAME", "root"));
            props.getResearch().setPassword(envOr("CCR_RESEARCH_PASSWORD", ""));
            com.ccr.db.DataSourceRegistry registry = new com.ccr.db.DataSourceRegistry(props);
            Table1Access svc = new Table1Access(registry, props);
            // 让 Hikari 的报错直接带上「口令为空」这一事实，而不是伪装成权限问题
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    !props.getResearch().getPassword().isBlank(),
                    "未设 CCR_RESEARCH_PASSWORD：连接会被拒。跳过不等于通过");

            com.ccr.web.cohort.CohortFilter empty = com.ccr.web.cohort.CohortFilter.empty();
            com.ccr.web.cohort.CohortFilter los3 =
                    new com.ccr.web.cohort.CohortFilter(null, null, null, java.util.Set.of(),
                            null, null, null, null, null, null, null, null, 3.0, null, false,
                            com.ccr.web.cohort.CohortFilter.DEFAULT_SORT, true);

            assertAll(
                    () -> assertEquals(6623L, svc.total(empty), "空条件实测 6,623"),
                    () -> assertEquals(6623L,
                            ((Number) svc.build(empty, null).get("total")).longValue()),
                    () -> assertEquals(3849L, svc.total(los3), "停留≥3天实测 3,849"),
                    () -> assertEquals(3849L,
                            ((Number) svc.build(los3, null).get("total")).longValue()));
        }
    }

    /**
     * 只为反射调用 {@code Table1Service} 的两个方法。
     *
     * <p>用它而不是直接 {@code new Table1Service(...)}：{@code total} 是 {@code public}，
     * 但 {@code build} 也在同一个类上，两者共用同一个实例才能证明「同一份实现」。
     * 包级可见性在这里不是问题——{@code Table1Service} 本身是 {@code public}。
     */
    private static final class Table1Access {
        private final com.ccr.web.stats.Table1Service delegate;

        Table1Access(com.ccr.db.DataSourceRegistry registry,
                     com.ccr.config.DataSourceProperties props) {
            this.delegate = new com.ccr.web.stats.Table1Service(registry, props);
        }

        long total(com.ccr.web.cohort.CohortFilter f) {
            try {
                return delegate.total(f);
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("total 读库失败", e);
            }
        }

        java.util.Map<String, Object> build(com.ccr.web.cohort.CohortFilter f, String groupKey) {
            return delegate.build(f, groupKey);
        }
    }

    private static boolean hasResearchUrl() {
        String url = System.getenv("CCR_RESEARCH_URL");
        return url != null && !url.isBlank();
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }

    // ---------------------------------------------------------------- 工具

    private static String src() throws IOException {
        return Files.readString(Path.of(SRC), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** 去掉注释，避免注释里的示例代码被当成真实调用 */
    private static String sansComments() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String line : src().split("\n")) {
            String t = line.trim();
            if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    /**
     * 取某个方法的方法体（从签名行到括号配平）。
     *
     * <p>括号配平而不是「找下一个 private」：{@code total} 的方法体里有
     * {@code try (…) { … }}，按下一个方法名切会把体内的大括号算错。
     */
    private static String methodBody(String source, String name) {
        Matcher m = Pattern.compile("(?m)^\\s*(?:public|private|static|final|\\s)*\\s*"
                + "(?:String|long|List<\\w+>|Map<\\w+,\\s*\\w+>)\\s+" + name + "\\(")
                .matcher(source);
        assertTrue(m.find(), "源码里找不到方法 " + name);
        int i = source.indexOf('{', m.start());
        int depth = 0;
        for (int j = i; j < source.length(); j++) {
            char c = source.charAt(j);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(i, j + 1);
                }
            }
        }
        throw new AssertionError("方法 " + name + " 的括号未配平");
    }

    private static Method onlyMethodNamed(Class<?> type, String name) {
        List<Method> hit = new ArrayList<>();
        for (Method m : type.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                hit.add(m);
            }
        }
        assertEquals(1, hit.size(), "类里应当恰有一个名为 " + name + " 的方法，实际 " + hit.size());
        return hit.get(0);
    }

    private static int countOf(String haystack, String needle) {
        int n = 0;
        int i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}

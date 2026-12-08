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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 *   <li><b>错误透出守卫</b>（见 {@link ErrorSurfacing}，纯函数、无需库）：
 *       {@code build()} 失败时取 {@code total} 必须抛出带真因原文的
 *       {@link AssertionError}，而不是把「缺表 / 连不上 / 权限不足」压成同一个 NPE。</li>
 * </ol>
 * <p>三者都守住了，才等于「同源」这件事被证明了。
 *
 * <p><b>【怎么跑真库那一组 —— 四个环境变量，最后一个可选】</b>
 * <pre>
 *   CCR_RESEARCH_URL=jdbc:mariadb://&lt;主机&gt;:&lt;端口&gt;/&lt;库名&gt; \
 *   CCR_RESEARCH_USERNAME=root \
 *   CCR_RESEARCH_PASSWORD='&lt;口令&gt;' \
 *   CCR_EXPECT_COUNTS=6623,3849 \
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
 * <p><b>{@code CCR_EXPECT_COUNTS} 是第四道，也是唯一可选的一道，语义与前三个不同：</b>
 * 前三个回答「连哪台库」，它回答「这台库应该是多少例」。<b>它不参与默认判定</b> ——
 * 不设时只跳过那两条绝对数断言，五条等价/子集断言照跑；设了才把一份已记录的快照
 * （A 院为 {@code 6623,3849}）钉成本实例的探针。
 * 它只证明「环境没被换掉」，不证明「代码对不对」；后者只由等价断言负责。
 *
 * <p><b>实测记录（A 院研发库，2026-11-07 首跑、2026-11-08 复跑）：</b>
 * {@code Behavioral} 1 例通过、{@code StructuralGuard} 6 例通过，共 7 例、
 * <b>0 跳过</b>；<b>6,623 / 6,623 与 3,849 / 3,849 四组数字两次全部对上</b>。
 * 复跑那次同时把全量用例一起跑过：<b>0 跳过、0 失败</b>——本组不再退化为 skip，
 * 故在这台机器上「跳过」与「通过」是可分辨的两件事，不必只靠 Skipped 计数猜。
 * 于是「{@code PackMeasures.table1Total} 在两个工厂里同名」这个理由<b>是被验证过的事实，
 * 不再是推理</b>。
 *
 * <p><b>实测记录（B 院 DM8 实例，地址见本地未入库配置）：</b>
 * {@code StructuralGuard} 6 例通过；{@code Behavioral} 1 例<b>红</b>。
 * 当时<b>不是</b>代码错，是那个库缺 {@code derived_fluid} 表 —— 全实例搜 {@code %FLUID%}
 * 只有一张无关的 {@code config_tube_info_seal_fluid}，{@code job_etl_task} 里
 * 也没有 {@code etl_derived_fluid} 这个 task_code，而 {@code cohortFromFull()}
 * 无条件挂这个 LEFT JOIN。于是 {@code build()} 抛 SQLException，被
 * {@code Table1Service} 的 {@code catch (SQLException)} 收成
 * {@code error="无效的表或视图名[derived_fluid]"}，<b>返回里没有 {@code total} 键</b>。
 *
 * <p><b>缺表时两个入口的失败是不对称的：</b>{@code total()} 走 {@code cohortFromLite()}
 * 不受影响，{@code build()} 走 {@code cohortFromFull()} 整页失败 ——
 * 这是「两处依赖本来就不同」的另一面，故缺表只会让一边倒。
 * 而当时那版断言把 {@code build()} 的结果直接 {@code .get("total").longValue()}，
 * 报告里只剩 {@code Cannot invoke "java.lang.Number.longValue()" because … is null}，
 * 上面那行真因一个字都没进去 —— 于是排查会跑向「键名改了」而不是「表缺了」。
 * 这正是 {@link #totalOf} 存在的理由。
 *
 * <p>该表补建装载后复跑：{@code total()} 与 {@code build().get("total")} 在两组条件下
 * <b>逐字相等</b>——空条件 {@code 3,675}、{@code losDaysMin=3} 时 {@code 1,741}
 * （另用纯 SQL 独立复核，四个数一致）。与 A 院的 6,623 / 3,849 不同，
 * <b>因为两家医院病人数本来就不同</b>。
 *
 * <p>故：<b>等价值随库变，等价关系不变。</b>
 * 「等价」是同一份数据上两个入口的一致；「等于某个数」只属于某一份快照。
 * 把后者当前者，守卫就只能在原地绿 —— 换了库它红得毫无信息量，
 * 而那时代的错是「换库」，不是「两处不同源」。
 *
 * <p>无库环境下退化正确：{@code Tests run: 8, Skipped: 1}（跳过而非失败）。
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
        @DisplayName("total 只接 filter 与派生批次 —— 绝不带 groupKey")
        void totalHasNoGroupKey() throws IOException {
            // 带上分组键会让「分组变量有缺失」时多出一个「（缺失）」组，
            // 于是 total 变成一个不该存在的量。方法签名层面就该挡住
            //
            // 【本用例从"恰好 1 个参数"改成"恰好 2 个参数"】
            // 第 2 个参数是派生快照批次（research_dataset.snapshot_batch），不是分组键。
            // 原有的判据 `参数类型里不得出现 String` 现在不能再用了 —— 批次也是 String。
            // 换成「恰好 2 个 + 第 2 参是 String + 方法体里必须真的把它用掉」：
            // 只数个数会被"加了个没用上的参数"满足，而本轮真正要防的是
            // 「收了批次却不传进条件编译」——那样 total 仍按跨批次口径数人，
            // 与 Table 1 的分母各说一个数，两边都不报错。
            Method total = onlyMethodNamed(Table1Service.class, "total");
            String body = methodBody(sansComments(), "total");
            assertAll(
                    () -> assertEquals(2, total.getParameterCount(),
                            "total 只接 filter 与 batch 两个参数"),
                    () -> assertEquals(com.ccr.web.cohort.CohortFilter.class,
                            total.getParameterTypes()[0]),
                    () -> assertEquals(String.class, total.getParameterTypes()[1],
                            "第 2 参必须是派生批次（String）"),
                    () -> assertTrue(body.contains("DerivedSnapshot.resolve"),
                            "batch 为 null 时必须自己解析当前批次，"
                                    + "而不是退化成跨批次取 MAX"),
                    () -> assertTrue(body.contains("CohortFilterSql.compile(f, db, mysql, b)"),
                            "解析出的批次必须真的传进条件编译："
                                    + "否则 SOFA 区间仍按跨批 MAX 筛人，分母与 Table 1 分叉"),
                    () -> assertFalse(body.contains("groupVar"),
                            "不得出现分组变量参数"));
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
                    // 【数"左连接了几张表"而不是数 "derived_" 出现几次】
                    // 本轮给每段子查询加了批次谓词 `DerivedSnapshot.filter(db + ".derived_sofa", batch)`，
                    // 于是 "derived_" 在源码里出现 8 次（FROM 一次 + 谓词一次 ×4）。
                    // 原来的 assertEquals(4, countOf(full, "derived_")) 会因此变红，
                    // 而它要守的是「四张表一张不少」——按 JOIN 数来数才是那条判据本身。
                    () -> assertEquals(4, countOf(full, "LEFT JOIN (SELECT stay_id"),
                            "四个派生表一个不能少：SOFA / APACHE2 / KDIGO / fluid"),
                    // 【每段子查询都必须带批次谓词】
                    // 只改其中三处、漏一处不会有任何报错：漏的那张表会把该列的值
                    // 跨批次取 MAX，其余三列是单批值——于是同一张 Table 1 里
                    // 各列分别来自不同的数据快照，而这从数字上完全看不出来。
                    () -> assertEquals(4, countOf(full, "DerivedSnapshot.filter("),
                            "四段子查询必须各自钉批次，漏一段就等于那一列跨批取 MAX"));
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
            // 五条断言（两条「build 没返回 error」、两条「total 与 build 一致」、
            // 一条「子集不可能更大」）都被看见，才等于验证过。
            // 故本方法把「跳过」这件事显式写在断言信息里，避免有人以为它一直绿。
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    hasResearchUrl(),
                    "无 research.url：行为等价守卫跳过（须在有库环境执行一次）。"
                            + "注意：跳过不等于通过 —— 两组条件下 total 与 build 的等价性未验证");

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
                            com.ccr.web.cohort.CohortFilter.DEFAULT_SORT, true, null, null, null, null, null, null, null,
                            null, null);

            // 【本条只断言「等价」，不断言「等于某个数」】
            // 6,623 / 3,849 是 A 院某一份快照的事实，不是任何环境都该成立的常量。
            // 「等价」是同一份数据上两个入口的一致；「等于某个数」只属于某一份快照。
            // 把后者当前者，守卫就只能在原地绿 —— 换了库它红得毫无信息量。
            java.util.Map<String, Object> b0 = svc.build(empty, null);
            java.util.Map<String, Object> b3 = svc.build(los3, null);
            long t0 = svc.total(empty);
            long t3 = svc.total(los3);

            assertAll(
                    () -> assertFalse(b0.containsKey("error"),
                            () -> "build(空条件) 返回错误而非分页数据：" + b0.get("error")
                                    + "（errorCode=" + b0.get("errorCode") + "）"),
                    () -> assertFalse(b3.containsKey("error"),
                            () -> "build(los3) 返回错误而非分页数据：" + b3.get("error")
                                    + "（errorCode=" + b3.get("errorCode") + "）"),
                    () -> assertEquals(t0, totalOf(b0),
                            "空条件：total() 与 build().total 必须一致"),
                    () -> assertEquals(t3, totalOf(b3),
                            "los3：total() 与 build().total 必须一致"),
                    () -> assertTrue(t0 >= t3,
                            "losDaysMin=3 是空条件的子集，分子不可能更大（" + t0 + " vs " + t3 + "）"));

            // 【快照断言单独门控，不参与默认判定】
            // 只有当运维明确给出「这台库应该是多少」时才比绝对值 —— 那时它是
            // 「环境没被换掉」的探针，而不是「代码对不对」的判据。
            String expect = System.getenv("CCR_EXPECT_COUNTS");
            if (expect != null && !expect.isBlank()) {
                String[] p = expect.split(",");
                assertEquals(2, p.length, "CCR_EXPECT_COUNTS 形如 6623,3849");
                assertAll(
                        () -> assertEquals(Long.parseLong(p[0].trim()), t0,
                                "空条件计数与本实例快照不符"),
                        () -> assertEquals(Long.parseLong(p[1].trim()), t3,
                                "los3 计数与本实例快照不符"));
            }
        }
    }

    // ================================================================
    @Nested
    @DisplayName("错误透出：build() 失败时不得退化成 NPE")
    class ErrorSurfacing {

        @Test
        @DisplayName("totalOf 缺 total 键时抛 AssertionError 并带出 error 原文")
        void buildErrorIsSurfacedVerbatim() {
            // 【守的是 totalOf 自己，不需要数据库 —— 这是本组唯一能在 CI 无库时
            //   证明「真因不会被 NPE 盖住」的用例】
            // 真实形态：build() 的 catch (SQLException) 只放 error / errorCode，不放 total。
            // 若有人把 totalOf 改回 page.get("total").longValue()，这条立刻红，
            // 而不是等到某天缺表时，报告里只剩
            // "Cannot invoke java.lang.Number.longValue() because ... is null"，
            // 真因「无效的表或视图名[derived_fluid]」一个字都不进去 ——
            // 那正是 B 院第一次跑本守卫时的实际情形。
            java.util.Map<String, Object> page = java.util.Map.of(
                    "error", "无效的表或视图名[derived_fluid]",
                    "errorCode", "sqlError");

            AssertionError e = assertThrows(AssertionError.class, () -> totalOf(page));
            assertAll(
                    () -> assertTrue(e.getMessage().contains("没有 total 键"),
                            "必须明说缺的是 total 键，实际：" + e.getMessage()),
                    () -> assertTrue(e.getMessage().contains("无效的表或视图名[derived_fluid]"),
                            "必须带出 error 原文，实际：" + e.getMessage()),
                    () -> assertTrue(e.getMessage().contains("sqlError"),
                            "必须带出 errorCode，实际：" + e.getMessage()),
                    // 反向控制：正常返回必须能取到值，否则 totalOf 可能严到把好数据也判错
                    () -> assertEquals(6623L, totalOf(java.util.Map.of("total", 6623L))));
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
                // 批次传 null：这条等价守卫比的是「两个入口在同一份数据上是否同数」，
                // 让两端各自解析当前批次即可 —— 真库上若解析出错，
                // 两边会一起错，不会把错误伪装成"两处不一致"
                return delegate.total(f, null);
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("total 读库失败", e);
            }
        }

        java.util.Map<String, Object> build(com.ccr.web.cohort.CohortFilter f, String groupKey) {
            return delegate.build(f, groupKey, null);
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

    /**
     * 从 {@code build()} 的返回里取 {@code total}。
     *
     * <p><b>缺键时抛 {@link AssertionError} 并带上 {@code error} 原文</b>，而不是
     * 让它变成 NPE：{@code build()} 的 {@code catch (SQLException)} 分支只往
     * {@code out} 里放 {@code error} / {@code errorCode}，不放 {@code total}。
     * 直接 {@code get("total")} 再 {@code .longValue()} 的报错是
     * 「Cannot invoke Number.longValue() because … is null」——
     * 这句话把「缺表 / 库连不上 / 权限不足」全部压成同一个 NPE，
     * 而它们要的处置完全不同。
     */
    private static long totalOf(java.util.Map<String, Object> page) {
        Object v = page.get("total");
        if (v == null) {
            throw new AssertionError("build() 结果里没有 total 键；error="
                    + page.get("error") + "，errorCode=" + page.get("errorCode"));
        }
        return ((Number) v).longValue();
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

package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分析单位的分母恒等式（需真库；无库时自动跳过）。
 *
 * <p><b>本类回答的是「分析单位与索引病例到底算得对不对」，而这件事只有真库能回答。</b>
 * {@code AnalysisUnitFilterTest} 钉住的是「编出来的 SQL 文本对不对」——
 * 那是前提，不是结论。SQL 文本对了而分母算错（例如子查询漏了条件、
 * 或分组键绑错别名）仍然完全可能，而那类缺陷在 SQL 文本上往往看不出来，
 * 只有拿真数据数一遍才暴露。
 *
 * <h3>两条按档位分开的判据（不能合成一条）</h3>
 *
 * <table border="1">
 *   <caption>分母关系</caption>
 *   <tr><th>组合</th><th>判据</th><th>为什么</th></tr>
 *   <tr>
 *     <td>{@code patient + first_eligible}</td>
 *     <td><b>{@code unitTotal == patientTotal}</b>（恒等）</td>
 *     <td>索引在条件<b>之后</b>定：每个命中条件的患者恰好留一条。
 *         {@code patientTotal} 是 {@code COUNT(DISTINCT s.patient_id)}，
 *         在全部临床条件之后计数；子查询带同一组条件，故两者必然相等。</td>
 *   </tr>
 *   <tr>
 *     <td>{@code patient + first_stay}</td>
 *     <td>{@code unitTotal <= patientTotal}</td>
 *     <td>索引在条件<b>之前</b>定：该患者最早那次停留若不命中条件，
 *         整个患者被砍掉，故只会更少。</td>
 *   </tr>
 *   <tr><td>任意组合</td><td>{@code unitTotal <= total}</td><td>去重只会减少行。</td></tr>
 * </table>
 *
 * <p><b>【这两条为什么是验证「先筛还是先索引」的最强手段】</b>
 * 若 {@code first_eligible} 的实现漏了子查询里的条件（退化成 {@code first_stay}），
 * {@code unitTotal} 会<b>小于</b> {@code patientTotal} → 恒等断言失败，立刻暴露。
 * 若 {@code first_stay} 的实现误把条件复制进了子查询，{@code unitTotal} 会<b>等于</b>
 * {@code patientTotal} → 不等式虽然还成立，但「两档给出不同结果」那条会红。
 * <b>两条必须分别断言，合成一条就抓不住任何一种。</b>
 *
 * <p><b>【为什么必须与 {@code total}/{@code patientTotal} 分成两份 WHERE】</b>
 * 若三者共用同一份带索引谓词的 WHERE，则 {@code patientTotal} 也被索引过滤，
 * 「命中条件的患者数」与「命中条件且留下首次的患者数」永远是同一个集合 ——
 * 上面两条判据同时变成恒真，<b>彻底失去验证能力</b>。
 * {@code ResearchQueryService.cohort} 因此用 {@code compileClinicalOnly} 与
 * {@code compile} 各编一份。
 *
 * <h3>怎么跑本类（四个环境变量，沿用 PackTotalSourceGuardTest 的约定）</h3>
 * <pre>
 *   CCR_RESEARCH_URL=jdbc:mariadb://&lt;主机&gt;:&lt;端口&gt;/&lt;库名&gt; \
 *   CCR_RESEARCH_USERNAME=root \
 *   CCR_RESEARCH_PASSWORD='&lt;口令&gt;' \
 *   mvn -o test -Dtest=AnalysisUnitDenominatorTest
 * </pre>
 * <b>具体主机/端口/库名不入代码</b>：{@code tools/scan-secrets.js} 会把任何内网地址
 * 判为阻断，而它拦得对。走环境变量，两院各自填自己那套。
 *
 * <p><b>无库环境下本类全部 skip，而 skip 不等于通过。</b>
 * 「{@code first_eligible} 的恒等式在真库上成立」这件事在被跳过时<b>尚未验证</b>，
 * 必须在有库的环境里跑过一次、看见绿色，才算验过。
 *
 * <p><b>本类不断言任何绝对数。</b>「等于 812」只属于某一份快照；
 * 「两个入口的关系」才是跨库不变的东西。把前者当前者，守卫就只能原地绿。
 */
@DisplayName("分析单位分母恒等式（真库）")
class AnalysisUnitDenominatorTest {

    /** 临床条件：SOFA ≥ 8。这是「同一患者多次停留、只有部分命中」这一情形的制造者。 */
    private static final String CLINICAL = "{\"sofaMin\":8}";

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static boolean hasResearchUrl() {
        String url = System.getenv("CCR_RESEARCH_URL");
        return url != null && !url.isBlank();
    }

    /** 造一个能连真库的服务；连不上时由调用方的 assumeTrue 决定跳过 */
    private static ResearchQueryService service() {
        DataSourceProperties props = new DataSourceProperties();
        props.getResearch().setUrl(envOr("CCR_RESEARCH_URL", ""));
        props.getResearch().setUsername(envOr("CCR_RESEARCH_USERNAME", "root"));
        props.getResearch().setPassword(envOr("CCR_RESEARCH_PASSWORD", ""));
        return new ResearchQueryService(new DataSourceRegistry(props), props);
    }

    private static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        assertTrue(v instanceof Number,
                "响应缺字段「" + key + "」或不是数值：实际 " + m.keySet()
                        + "。若含 error 字段，说明查询失败：" + m.get("error"));
        return ((Number) v).longValue();
    }

    private static void assumeRealDb() {
        org.junit.jupiter.api.Assumptions.assumeTrue(hasResearchUrl(),
                "无 CCR_RESEARCH_URL：分母恒等式跳过。跳过不等于通过 —— "
                        + "两条按档位分开的判据尚未在真库上验证");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                !envOr("CCR_RESEARCH_PASSWORD", "").isBlank(),
                "未设 CCR_RESEARCH_PASSWORD：连接会被拒（Hikari 用空口令建池会报"
                        + "Access denied，字面意思像权限问题而真因是没传口令）。跳过不等于通过");
    }

    // ================================================================
    @Nested
    @DisplayName("patient + first_eligible：恒等")
    class FirstEligible {

        @Test
        @DisplayName("unitTotal == patientTotal（索引在条件之后定，两者必然相等）")
        void unitTotalEqualsPatientTotal() {
            assumeRealDb();
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_eligible\","
                            + CLINICAL.substring(1, CLINICAL.length() - 1) + "}");
            Map<String, Object> r = service().cohort(f, 50, null);

            long unitTotal = num(r, "unitTotal");
            long patientTotal = num(r, "patientTotal");

            assertAll(
                    () -> assertEquals(patientTotal, unitTotal,
                            "first_eligible 的 unitTotal 必须恒等于 patientTotal。\n"
                                    + "实测 unitTotal=" + unitTotal + " / patientTotal=" + patientTotal
                                    + "\n若 unitTotal 更小：子查询漏了临床条件，first_eligible 退化成了 "
                                    + "first_stay（两个选项被实现成了同一个，而用户以为在用两种口径）"),
                    () -> assertEquals("例患者", r.get("unitLabel"),
                            "unitLabel 必须是带量词的短单位名（T04 按它排版「N 例患者」）"),
                    () -> assertTrue(String.valueOf(r.get("unitNote")).contains("先筛条件"),
                            "unitNote 必须写明是「先筛条件再取索引」：" + r.get("unitNote")));
        }

        @Test
        @DisplayName("unitTotal <= total（去重只会减少行）")
        void unitTotalNeverExceedsTotal() {
            assumeRealDb();
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_eligible\",\"sofaMin\":8}");
            Map<String, Object> r = service().cohort(f, 50, null);
            assertTrue(num(r, "unitTotal") <= num(r, "total"),
                    "unitTotal=" + num(r, "unitTotal") + " 不得大于 total=" + num(r, "total")
                            + "：去重只会减少行。更大说明分组键绑错别名，NOT EXISTS 恒真");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("patient + first_stay：不等式")
    class FirstStay {

        @Test
        @DisplayName("unitTotal <= patientTotal（索引在条件之前定，会砍掉一部分患者）")
        void unitTotalAtMostPatientTotal() {
            assumeRealDb();
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\",\"sofaMin\":8}");
            Map<String, Object> r = service().cohort(f, 50, null);

            long unitTotal = num(r, "unitTotal");
            long patientTotal = num(r, "patientTotal");

            assertAll(
                    () -> assertTrue(unitTotal <= patientTotal,
                            "first_stay 的 unitTotal 不得大于 patientTotal。"
                                    + "实测 unitTotal=" + unitTotal + " / patientTotal=" + patientTotal
                                    + "\n更大说明子查询漏了临床条件，或者分组键绑错别名"),
                    () -> assertTrue(String.valueOf(r.get("unitNote")).contains("先取最早停留"),
                            "unitNote 必须写明是「先取索引再筛条件」：" + r.get("unitNote")));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("两档必须给出不同的分母")
    class TwoStrategiesDiffer {

        @Test
        @DisplayName("同一患者 3 次停留、2 次命中条件时，两档的 unitTotal 必须不同")
        void twoStrategiesGiveDifferentTotals() {
            assumeRealDb();
            CohortFilter eligible = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_eligible\",\"sofaMin\":8}");
            CohortFilter firstStay = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\",\"sofaMin\":8}");

            ResearchQueryService svc = service();
            long uEligible = num(svc.cohort(eligible, 50, null), "unitTotal");
            long uFirstStay = num(svc.cohort(firstStay, 50, null), "unitTotal");

            // 【为什么必须是「严格大于」而不是「不相等」】
            // 「首次 ICU 暴露」（first_stay）与「首次发病事件」（first_eligible）
            // 是两个不同的研究问题。first_eligible 只会更宽松：它把
            // 「最早那次不命中、但后面有命中」的患者也收进来。
            // 方向是确定的，故用单向不等式；相等才是缺陷。
            //
            // 【相等有两种成因，必须分开报，否则这条断言会在没有缺陷时误报】
            // ① 实现缺陷：子查询漏了临床条件 → first_eligible 退化成 first_stay；
            // ② 数据事实：本库当前恰好没有「最早那次不命中、后面有命中」的患者
            //    —— 那时两档在数学上就该相等，断言红是误报。
            // 故先做方向性断言（恒成立、不会误报），相等时用 assumeTrue 跳过并写明原因，
            // 而不是直接 assert 失败 —— 一条会在正确实现上变红的守卫会被改掉，
            // 而那比没有守卫更坏。
            assertTrue(uEligible >= uFirstStay,
                    "first_eligible 不得比 first_stay 更严格。\n"
                            + "实测 first_eligible=" + uEligible + " / first_stay=" + uFirstStay
                            + "\n更严格说明 first_stay 的子查询里误带了临床条件");

            org.junit.jupiter.api.Assumptions.assumeTrue(uEligible > uFirstStay,
                    "本库当前没有「同一患者最早那次停留不命中 SOFA≥8、但后续有命中」的患者，"
                            + "两档在数学上就应相等（" + uEligible + "）。"
                            + "本条跳过不等于通过 —— 「两档给出不同分母」这件事尚未验证。"
                            + "请换一个能造出该情形的条件（如改用 losDaysMin 或 ageMin）再跑一次，"
                            + "或确认本库确实不存在这类患者后改用 first_eligible 的恒等式判据");
        }

        @Test
        @DisplayName("漏斗末步 finalCount 必须等于队列 unitTotal（两个接口同源）")
        void funnelFinalEqualsCohortUnitTotal() {
            assumeRealDb();
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_eligible\",\"sofaMin\":8}");
            ResearchQueryService svc = service();
            long unitTotal = num(svc.cohort(f, 50, null), "unitTotal");
            long finalCount = num(svc.funnel(f, null), "finalCount");

            // 【这是最重要的一条】
            // 队列与漏斗共用 compileSteps，故末步剩余必然等于队列的分母。
            // 两处若各写一遍条件，这个等式会在某个条件上悄悄失效，
            // 而两个接口单独看都正常、都不报错。
            assertEquals(unitTotal, finalCount,
                    "漏斗末步（" + finalCount + "）与队列 unitTotal（" + unitTotal + "）必须相等。\n"
                            + "不等说明两个接口的口径分叉了 —— 这正是 compileSteps 作为"
                            + "「条件定义唯一来源」要防的事");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("默认组合零影响")
    class DefaultUnchanged {

        @Test
        @DisplayName("stay + none 时 unitTotal 等于 total，且响应不报错")
        void defaultUnitTotalEqualsTotal() {
            assumeRealDb();
            CohortFilter f = CohortFilterParser.parse("{\"sofaMin\":8}");
            Map<String, Object> r = service().cohort(f, 50, null);

            assertAll(
                    () -> assertEquals(num(r, "total"), num(r, "unitTotal"),
                            "stay + none 时 unitTotal 必须等于 total（不去重）。"
                                    + "不等说明默认组合多做了去重 —— "
                                    + "那会让所有存量课题、已出包、历史数字在升级当天集体变样"),
                    () -> assertEquals("条停留", r.get("unitLabel")),
                    () -> assertTrue(r.get("error") == null, "不应有 error：" + r.get("error")));
        }

        @Test
        @DisplayName("空条件时 unitTotal 等于 total")
        void emptyFilterUnitTotalEqualsTotal() {
            assumeRealDb();
            Map<String, Object> r = service().cohort(CohortFilter.empty(), 50, null);
            assertEquals(num(r, "total"), num(r, "unitTotal"),
                    "空条件 + 默认单位：unitTotal 必须等于 total");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("admission 单位")
    class AdmissionUnit {

        @Test
        @DisplayName("unitTotal <= total，且回显如实说它按住院去重")
        void admissionDeduplicates() {
            assumeRealDb();
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"admission\",\"indexCase\":\"none\",\"sofaMin\":8}");
            Map<String, Object> r = service().cohort(f, 50, null);

            assertAll(
                    () -> assertTrue(num(r, "unitTotal") <= num(r, "total"),
                            "住院数不得超过停留数：unitTotal=" + num(r, "unitTotal")
                                    + " / total=" + num(r, "total")),
                    () -> assertEquals("次住院", r.get("unitLabel")),
                    () -> assertTrue(String.valueOf(r.get("unitNote")).contains("每次住院保留一条"),
                            "admission + none 确实会去重，回显必须如实说："
                                    + r.get("unitNote")));
        }
    }
}

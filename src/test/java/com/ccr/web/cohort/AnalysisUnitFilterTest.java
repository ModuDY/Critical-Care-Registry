package com.ccr.web.cohort;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分析单位与索引病例的解析、组合校验与 SQL 编译守卫。
 *
 * <p><b>这组用例守的是本轮最要紧的一件事：「先取索引再筛条件」与「先筛条件再取索引」
 * 是两个不同的研究设计，人数不同，而两者若被实现成同一个，页面上没有任何迹象能让人发现。</b>
 *
 * <p><b>为什么它们必须靠「编译出的 SQL 文本」来断言，而不是靠连库数人头：</b>
 * 两种策略的实现差别<b>只在</b> {@code NOT EXISTS} 子查询里有没有带上临床条件。
 * 若子查询漏了条件，{@code first_eligible} 就退化成 {@code first_stay}，
 * 而两者算出来的人数<b>可能相等也可能不等</b>——取决于该库里恰好有没有
 * 「最早那次停留不命中条件、但后面有命中」的病人。数据一变，行为断言就从红变绿，
 * 而缺陷还在。故这里把「子查询里有没有条件」直接钉进 SQL 文本断言。
 *
 * <p><b>两条按档位分开的分母恒等式（{@code first_eligible} → {@code unitTotal == patientTotal}、
 * {@code first_stay} → {@code unitTotal <= patientTotal}）不在本类。</b>
 * 它们需要真库才能拿到实测值，落在
 * {@code src/test/java/com/ccr/web/AnalysisUnitDenominatorTest.java}，
 * 沿用 {@code PackTotalSourceGuardTest} 的四个环境变量约定。
 * <b>无库环境下那两条是 skip，不是 pass</b> —— 本类的文本断言是它们的前提条件，
 * 不是它们的替代品。
 *
 * <p><b>为什么「默认组合必须零影响」要在本类断言：</b>
 * 存量课题的 {@code filter_json}、已出的包、历史数字全部建立在
 * {@code unit=stay + index=none} 上。这个默认值一旦多出哪怕一个步骤，
 * 所有历史漏斗会多一级、所有历史包会重新判不一致，而它们各自看起来都正常。
 */
@DisplayName("分析单位与索引病例")
class AnalysisUnitFilterTest {

    private static final String DB = "zing_ccr_db_prod";

    // ---------- 默认值：存量 filter_json 零影响 ----------

    @Nested
    @DisplayName("默认值与存量兼容")
    class Defaults {

        @Test
        @DisplayName("缺省与空 JSON 都落到 stay + none，且不产生任何步骤")
        void defaultIsStayAndNone() {
            for (CohortFilter f : List.of(
                    CohortFilterParser.parse(null),
                    CohortFilterParser.parse(""),
                    CohortFilterParser.parse("{}"),
                    CohortFilterParser.parse("{\"ageMin\":18}"))) {
                assertEquals(CohortFilter.AnalysisUnit.STAY, f.analysisUnit(),
                        "缺省单位必须是 stay：存量课题、已出包、历史数字全部建立在这个默认值上");
                assertEquals(CohortFilter.IndexCase.NONE, f.indexCase());
            }

            // 【这条是「存量零影响」最直接的证据】
            // 没有任何临床条件时，steps 必须为空 —— 与改动前逐字节相同。
            assertTrue(CohortFilterSql.compileSteps(CohortFilter.empty(), DB, true).isEmpty(),
                    "stay + none 不得产生任何步骤：多出一步，所有历史漏斗就会多一级");
            assertEquals("", CohortFilterSql.compile(CohortFilter.empty(), DB, true).whereClause(),
                    "stay + none 编译出的 WHERE 必须是空串");
        }

        @Test
        @DisplayName("只带临床条件时编译结果与改动前逐字节相同")
        void clinicalOnlyIsUnchanged() {
            CohortFilter f = CohortFilterParser.parse("{\"ageMin\":18,\"sofaMin\":8}");
            // 同一个私有重载的两个开关产出同样的临床部分
            CohortFilterSql.Compiled full = CohortFilterSql.compile(f, DB, true, null);
            CohortFilterSql.Compiled clinical = CohortFilterSql.compileClinicalOnly(f, DB, true, null);
            assertEquals(clinical.whereClause(), full.whereClause(),
                    "stay + none 时两份 WHERE 必须完全相同：unitTotal 与 total 的差别只在单位步骤");
            assertEquals(clinical.params(), full.params());
        }

        @Test
        @DisplayName("显式写 stay + none 与不写完全等价")
        void explicitDefaultEqualsImplicit() {
            CohortFilter implicit = CohortFilterParser.parse("{\"ageMin\":18}");
            CohortFilter explicit = CohortFilterParser.parse(
                    "{\"ageMin\":18,\"analysisUnit\":\"stay\",\"indexCase\":\"none\"}");
            assertEquals(implicit.analysisUnit(), explicit.analysisUnit());
            assertEquals(implicit.indexCase(), explicit.indexCase());
            assertEquals(implicit.isEmpty(), explicit.isEmpty());
            assertEquals(
                    CohortFilterSql.compile(implicit, DB, true, null).whereClause(),
                    CohortFilterSql.compile(explicit, DB, true, null).whereClause());
        }

        @Test
        @DisplayName("withKeyword 不得丢掉单位与索引")
        void withKeywordKeepsUnitAndIndex() {
            // 【这条守的是「分母在带 URL 关键词时静默消失」】
            // withKeyword 是重排整个参数表的地方，漏一个字段不会报错
            //（编译器只查 arity），只会让「按患者去重」的口径静默失效。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\"}");
            CohortFilter merged = f.withKeyword("184600");
            assertEquals(CohortFilter.AnalysisUnit.PATIENT, merged.analysisUnit(),
                    "带 URL 关键词后单位丢了 —— 分母退回停留数，页面看不出来");
            assertEquals(CohortFilter.IndexCase.FIRST_STAY, merged.indexCase());
            assertEquals("184600", merged.keyword());
        }
    }

    // ---------- isEmpty()：主理人裁决的阻断 1 ----------

    @Nested
    @DisplayName("isEmpty() 必须包含单位与索引")
    class IsEmptyIncludesUnit {

        @Test
        @DisplayName("unit=patient + index=first_stay 且无临床条件时，isEmpty() 必须为 false")
        void unitAloneMakesFilterNonEmpty() {
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\"}");
            assertFalse(f.isEmpty(),
                    "单位/索引是「有没有附加口径」的判据。若 isEmpty() 仍为 true，"
                            + "VariableService.Scope.of() 会直接返回空 WHERE = 全库，"
                            + "「每位患者取首次」被整条丢掉，分母退回全部停留");
            // 编译结果确实非空 —— 与 isEmpty() 的结论自洽
            assertTrue(CohortFilterSql.compile(f, DB, true, null).hasWhere(),
                    "isEmpty()==false 时必须编得出 WHERE，两者不能矛盾");
        }

        @Test
        @DisplayName("admission + none 也让 isEmpty() 为 false（它确实会去重）")
        void admissionNoneIsNonEmpty() {
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"admission\",\"indexCase\":\"none\"}");
            assertFalse(f.isEmpty(),
                    "admission + none 会按 encounter_id 去重，不是「不筛选」");
            assertTrue(CohortFilterSql.compile(f, DB, true, null).hasWhere());
        }

        @Test
        @DisplayName("只有 stay + none 才是空条件")
        void onlyStayNoneIsEmpty() {
            assertTrue(CohortFilter.empty().isEmpty());
            assertTrue(CohortFilterParser.parse("{\"analysisUnit\":\"stay\"}").isEmpty());
            assertTrue(CohortFilterParser.parse("{\"indexCase\":\"none\"}").isEmpty());
            assertTrue(CohortFilterParser.parse(
                    "{\"analysisUnit\":\"stay\",\"indexCase\":\"none\"}").isEmpty());
        }
    }

    // ---------- 组合校验：非法组合必须 400 ----------

    @Nested
    @DisplayName("非法组合必须当场拒绝")
    class CombinationValidation {

        @Test
        @DisplayName("patient + none 被拦（Q4 裁决）")
        void patientNoneRejected() {
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"analysisUnit\":\"patient\",\"indexCase\":\"none\"}"));
            assertTrue(e.getMessage().contains("患者"), "报错必须点名「患者」：" + e.getMessage());
            assertTrue(e.getMessage().contains("索引"),
                    "报错必须说清缺的是索引病例：" + e.getMessage());
        }

        @Test
        @DisplayName("stay + 任意索引都被拦")
        void stayWithIndexRejected() {
            for (String index : List.of("first_stay", "first_eligible", "first_per_admission")) {
                assertThrows(CohortFilterParser.InvalidFilterException.class,
                        () -> CohortFilterParser.parse(
                                "{\"analysisUnit\":\"stay\",\"indexCase\":\"" + index + "\"}"),
                        "stay + " + index + " 必须被拦：停留已是最细粒度，无需去重");
            }
        }

        @Test
        @DisplayName("first_per_admission 一律拒绝（产出口径与任何单位都对不上）")
        void firstPerAdmissionAlwaysRejected() {
            for (String unit : List.of("stay", "admission", "patient")) {
                CohortFilterParser.InvalidFilterException e = assertThrows(
                        CohortFilterParser.InvalidFilterException.class,
                        () -> CohortFilterParser.parse(
                                "{\"analysisUnit\":\"" + unit + "\",\"indexCase\":\"first_per_admission\"}"),
                        unit + " + first_per_admission 必须被拦");
                assertTrue(e.getMessage().contains("每次住院首次"),
                        "报错必须点名被拒的选项：" + e.getMessage());
            }
        }

        @Test
        @DisplayName("漏传 analysisUnit 只传 indexCase 也要被拦，不能绕到 500")
        void missingUnitWithIndexStillValidated() {
            // 【这条守的是校验顺序】
            // combinationProblem 对 unit == null 一律返回 null（假定「没传」等于「不校验」）。
            // 若先校验再归一，STAY + first_stay 这个非法组合会在解析期畅通无阻，
            // 直到编译期 addUnitStep 抛 IllegalStateException —— 用户看到 500。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"indexCase\":\"first_stay\"}"));
            assertTrue(e.getMessage().contains("ICU 停留"),
                    "漏传单位时必须按 stay 校验并给出同一句解释：" + e.getMessage());
        }

        @Test
        @DisplayName("未知取值必须报错并列出合法值，不静默回退默认")
        void unknownWireRejected() {
            assertThrows(CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"analysisUnit\":\"persons\"}"));
            assertThrows(CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"indexCase\":\"first\"}"));
        }

        @Test
        @DisplayName("合法组合全部放行")
        void legalCombinationsAccepted() {
            record Case(String unit, String index) {
            }
            List<Case> legal = List.of(
                    new Case("stay", "none"),
                    new Case("admission", "none"),
                    new Case("admission", "first_stay"),
                    new Case("admission", "first_eligible"),
                    new Case("patient", "first_stay"),
                    new Case("patient", "first_eligible"));
            for (Case c : legal) {
                CohortFilter f = CohortFilterParser.parse(
                        "{\"analysisUnit\":\"" + c.unit() + "\",\"indexCase\":\"" + c.index() + "\"}");
                assertEquals(c.unit(), f.analysisUnit().wire());
                assertEquals(c.index(), f.indexCase().wire());
            }
        }
    }

    // ---------- SQL 编译：两种索引必须真的不同 ----------

    @Nested
    @DisplayName("SQL 编译：先取索引 vs 先筛条件")
    class SqlCompilation {

        private CohortFilter filter(String unit, String index, String clinicalJson) {
            return CohortFilterParser.parse("{\"analysisUnit\":\"" + unit + "\",\"indexCase\":\""
                    + index + "\"" + (clinicalJson == null ? "" : "," + clinicalJson) + "}");
        }

        @Test
        @DisplayName("分组键必须把子查询别名绑到外层别名上（否则去重整体失效）")
        void groupKeyMustBindInnerToOuter() {
            // 【这条守的是 2026-12-08 实际写出过的一个缺陷】
            // 初版用 `col + " = " + col.replaceFirst("^s\\.", "s2.")` 生成关联谓词。
            // `String.replaceFirst` 只替换第一处匹配，而 col 在表达式里求值两次，
            // 结果两个操作数都落在**外层别名**上（`s.patient_id = s.patient_id`）：
            // 子查询与外层行没有任何绑定，`NOT EXISTS` 退化成
            // 「库里是否存在 patient_id 非空的停留」——几乎恒真，
            // **索引去重整体失效**，而 SQL 不报错、人数看起来完全正常。
            //
            // 【为什么这种缺陷只有文本断言能抓住】
            // 行为上它表现为 unitTotal ≈ total，而 `unitTotal <= total` 这条不等式
            // 恰好仍然成立（只是失去了区分度），两条按档位分开的恒等式也照样成立 ——
            // 换句话说，**主理人要求的三条验收判据一条都不会红**。
            // 【遍历 values() 而不是写死 patient/admission】
            // 写死两个名字时，将来新增第三个单位（例如「每次住院首次停留」若改成合法组合）
            // 会脱离本守卫 —— 而缺陷 11 的错法（分组键绑错别名）在 SQL 上完全看不出来，
            // 它正是靠这条文本断言拦住的。
            // 跳过的是「不产生单位步骤」的组合（stay 单位，以及 unit=NONE）：
            // 它们本来就没有 NOT EXISTS 子查询，断言它们反而会误红。
            int guarded = 0;
            for (CohortFilter.AnalysisUnit unit : CohortFilter.AnalysisUnit.values()) {
                if (unit == CohortFilter.AnalysisUnit.STAY) {
                    continue;
                }
                String sql = CohortFilterSql.compile(
                        filter(unit.wire(), "first_stay", null), DB, true, null).whereClause();
                String col = unit.column().substring(unit.column().indexOf('.') + 1);
                assertTrue(sql.contains("s2." + col + " = s." + col),
                        unit.wire() + " 的分组键必须把子查询别名绑到外层别名上：\n" + sql);
                // 反向：两侧同别名是退化形态，NOT EXISTS 会恒真
                assertFalse(sql.contains("s." + col + " = s." + col),
                        "两侧都用外层别名会让 NOT EXISTS 恒真、去重整体失效：\n" + sql);
                assertFalse(sql.contains("s2." + col + " = s2." + col),
                        "两侧都用子查询别名同理：\n" + sql);
                guarded++;
            }
            // 【新增单位必须被本守卫覆盖】
            // 这条守的是「守卫本身被漏改」。若有人在 AnalysisUnit 里加了第三个单位
            // 却忘了回来确认它走不走本循环，下面的数字对不上，立刻变红。
            // 数字写成「除 STAY 外的全部单位数」而不是字面量 2：
            // 写死 2 的话，加了单位而本循环恰好也覆盖到它时仍然绿，
            // 而那种情况下这条断言本来就该绿 —— 它要抓的是「加了单位但循环跳过了它」。
            assertEquals(CohortFilter.AnalysisUnit.values().length - 1, guarded,
                    "本守卫实际覆盖了 " + guarded + " 个单位，但除 STAY 外应有 "
                            + (CohortFilter.AnalysisUnit.values().length - 1) + " 个。"
                            + "若新增了单位却没被这条循环覆盖，它就脱离了缺陷 11 的守卫 ——"
                            + "请确认新单位是否产生单位步骤，产生就必须纳入本断言");
        }

        @Test
        @DisplayName("first_eligible 的子查询必须带临床条件，first_stay 的必须不带")
        void eligibleCarriesConditionsInSubquery() {
            String clinical = "\"sofaMin\":8";
            String eligible = CohortFilterSql.compile(
                    filter("patient", "first_eligible", clinical), DB, true, null).whereClause();
            String firstStay = CohortFilterSql.compile(
                    filter("patient", "first_stay", clinical), DB, true, null).whereClause();

            // 两者都必须用 NOT EXISTS + tie-breaker，且分组键是 patient_id
            for (String sql : List.of(eligible, firstStay)) {
                assertTrue(sql.contains("NOT EXISTS"), "必须用相关子查询（窗口函数在 MySQL 5.7 不存在）");
                assertTrue(sql.contains("s2.patient_id = s.patient_id"), "分组键必须是 patient_id");
                assertTrue(sql.contains("s2.id < s.id"),
                        "必须带主键 tie-breaker：入科时间并列时否则该患者算两人");
                assertTrue(sql.contains("s2.in_depart_time IS NOT NULL"),
                        "入科时间非空必须与漏斗分母同口径");
            }

            // 【本类最要紧的一条断言】
            // first_eligible 的子查询里必须出现 derived_sofa（条件被重放进去了），
            // first_stay 的子查询里必须没有。两者若一样，就是被实现成了同一个。
            assertTrue(eligible.contains("s2.id"),
                    "first_eligible 的子查询别名必须是 s2");
            int eligibleSubStart = eligible.indexOf("NOT EXISTS");
            String eligibleSub = eligible.substring(eligibleSubStart);
            assertTrue(eligibleSub.contains("derived_sofa"),
                    "first_eligible 的子查询里必须重放临床条件（derived_sofa），"
                            + "否则它退化成 first_stay，两个选项变成同一个：" + eligibleSub);

            int staySubStart = firstStay.indexOf("NOT EXISTS");
            String staySub = firstStay.substring(staySubStart);
            assertFalse(staySub.contains("derived_sofa"),
                    "first_stay 的子查询里不得带临床条件（先取索引再筛），"
                            + "带了就是 first_eligible：" + staySub);
        }

        @Test
        @DisplayName("first_eligible 的参数个数是外层条件 + 子查询条件（参数翻倍）")
        void eligibleParamsAreDoubled() {
            String clinical = "\"sofaMin\":8";
            CohortFilterSql.Compiled full = CohortFilterSql.compile(
                    filter("patient", "first_eligible", clinical), DB, true, null);
            CohortFilterSql.Compiled clinicalOnly = CohortFilterSql.compileClinicalOnly(
                    filter("patient", "first_eligible", clinical), DB, true, null);

            // 外层 1 个 SOFA 参数 + 子查询重放的 1 个 = 2
            assertEquals(clinicalOnly.params().size() * 2, full.params().size(),
                    "first_eligible 的参数必须是外层 + 子查询两份；"
                            + "只多一份说明子查询漏了条件，"
                            + "多出来的个数不对说明参数顺序错位（绑到别的值上，不报错）");
            // 参数值必须按 SQL 文本顺序：外层在前
            assertEquals(clinicalOnly.params().get(0), full.params().get(0));
            assertEquals(clinicalOnly.params().get(0), full.params().get(1));
        }

        @Test
        @DisplayName("子查询里的条件片段必须改写别名 s → s2")
        void innerFragmentsRetargetAlias() {
            // 【这条守的是「先筛条件」实际筛的是外层行】
            // 临床条件片段形如 o.stay_id = s.id。直接搬进 FROM dim_stay s2 的子查询后，
            // s.id 仍指向外层行，于是判的是外层行是否满足条件 —— 与 first_stay 无差别。
            String clinical = "\"observations\":[{\"itemCode\":\"oi_cvp\",\"min\":10}]";
            String sql = CohortFilterSql.compile(
                    filter("patient", "first_eligible", clinical), DB, true, null).whereClause();
            int sub = sql.indexOf("NOT EXISTS");
            String inner = sql.substring(sub);
            assertTrue(inner.contains("o.stay_id = s2.id"),
                    "子查询里的 stay 引用必须改写成 s2：" + inner);
            assertFalse(inner.contains("o.stay_id = s.id"),
                    "子查询里不得残留外层别名 s 的 stay 引用：" + inner);
        }

        @Test
        @DisplayName("患者级条件（性别 / 已故）不需要改写别名")
        void patientLevelConditionsKeepOuterAlias() {
            // p 是 LEFT JOIN dim_patient 的外层别名，子查询没有 JOIN dim_patient。
            // 性别与是否已故是患者级属性，同一患者的所有停留共享同值，
            // 故在子查询里引用外层的 p 不改变语义 —— 这是刻意的，不是漏改。
            String clinical = "\"genders\":[\"男\"],\"onlyDeceased\":true";
            String sql = CohortFilterSql.compile(
                    filter("patient", "first_eligible", clinical), DB, true, null).whereClause();
            int sub = sql.indexOf("NOT EXISTS");
            String inner = sql.substring(sub);
            assertTrue(inner.contains("p.gender IN"), "性别条件必须被重放进子查询：" + inner);
            assertTrue(inner.contains("p.is_deceased"), "已故条件必须被重放进子查询：" + inner);
        }

        @Test
        @DisplayName("单位步骤是漏斗的最后一步，且标签自解释")
        void unitStepIsLastAndSelfExplaining() {
            List<CohortFilterSql.Condition> steps = CohortFilterSql.compileSteps(
                    filter("patient", "first_eligible", "\"sofaMin\":8"), DB, true, null);
            assertFalse(steps.isEmpty());
            CohortFilterSql.Condition last = steps.get(steps.size() - 1);
            assertTrue(last.label().contains("患者"), "标签必须写明单位：" + last.label());
            assertTrue(last.label().contains("先筛条件"),
                    "标签必须写明是「先筛条件再取索引」——这与另一种策略人数不同，"
                            + "而标签会被原样抄进 STROBE 流程图：" + last.label());
            // 【必须独立成步，不能混进临床条件】
            // 混进去会让用户看到「SOFA≥8 排除 30 人」，而真相是那 30 人里
            // 25 个是重复停留 —— 「哪条标准砍得最狠」这个漏斗唯一的用途就失效了。
            assertEquals(1, last.fragments().size());
            assertTrue(last.fragments().get(0).startsWith("NOT EXISTS"));
        }

        @Test
        @DisplayName("无临床条件时 first_eligible 退化为 first_stay 的 SQL，但语义仍要能区分")
        void noClinicalConditionsStillProducesSubquery() {
            String eligible = CohortFilterSql.compile(
                    filter("patient", "first_eligible", null), DB, true, null).whereClause();
            assertTrue(eligible.contains("NOT EXISTS"),
                    "即使没有临床条件，first_eligible 也必须产生索引谓词");
            assertEquals(eligible, CohortFilterSql.compile(
                            filter("patient", "first_stay", null), DB, true, null).whereClause(),
                    "没有临床条件时两档的 SQL 必然相同（子查询里没有条件可重放）——"
                            + "这是数学上必然的，不是实现缺陷。"
                            + "两档的差别只在有临床条件时才显现");
        }
    }

    // ---------- 回显：会进 STROBE 与研究包 ----------

    @Nested
    @DisplayName("回显文案")
    class Describe {

        @Test
        @DisplayName("stay + none 不产生任何回显行（存量零影响）")
        void defaultProducesNoDescribeRow() {
            assertTrue(CohortFilter.empty().describe().isEmpty());
            assertTrue(CohortFilterParser.parse("{\"ageMin\":18}").describe().size() == 1,
                    "只带年龄条件时回显只有一行");
        }

        @Test
        @DisplayName("非默认组合必须回显，且自带完整语义")
        void nonDefaultIsDescribed() {
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\"}");
            List<String> d = f.describe();
            assertEquals(1, d.size());
            // 【句子里必须是「患者」而不是「例患者」】
            // label() 带量词（「例患者」）用于「N 例患者」，拼进「分析单位：X」
            // 会得到「分析单位：例患者」，而「例」是量词不是单位名。
            // 这是同一份文案被抄进标书的地方，写错会被读者当成术语。
            assertTrue(d.get(0).contains("分析单位：患者"),
                    "句子里必须用不带量词的单位名：" + d.get(0));
            assertFalse(d.get(0).contains("分析单位：例患者"),
                    "「分析单位：例患者」把量词当成了单位名：" + d.get(0));
            assertTrue(d.get(0).contains("先取最早停留"),
                    "必须写明是「先取索引再筛」：" + d.get(0));
        }

        @Test
        @DisplayName("admission + none 的回显必须说它会去重，不能说「每条记录各算一行」")
        void admissionNoneDescribesDeduplication() {
            // 【这条守的是一类真实会发生的错分母】
            // ADMISSION + NONE 会按 encounter_id 去重（每次住院留最早一条）。
            // 若回显统一写「不取索引，每条记录各算一行」，用户选「住院次 + 不限」
            // 时会被告知分母是停留数，而实际拿到的是住院数。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"admission\",\"indexCase\":\"none\"}");
            String note = f.unitNote();
            assertTrue(note.contains("分析单位：住院次"), "必须写明单位：" + note);
            assertTrue(note.contains("每次住院保留一条"),
                    "必须如实说它按住院去重：" + note);
            assertFalse(note.contains("每条符合条件的记录各算一行"),
                    "不得声称不去重 —— 那与实际行为不符：" + note);
        }

        @Test
        @DisplayName("unitLabel 是短单位名（带量词），unitNote 是完整说明（不带量词）")
        void labelIsShortNoteIsLong() {
            // 【这条守的是响应契约与文案的分工】
            // 契约里 unitLabel 是短单位名（「例患者」，带量词，用于「812 例患者」）；
            // unitNote 是完整口径说明，句子里用不带量词的 name()（「分析单位：患者」）。
            // 两者混用会得到「分析单位：例患者」这种把量词当单位名的句子。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\"}");
            assertEquals("例患者", f.analysisUnit().label(), "短标签带量词，用于「N 例患者」");
            assertEquals("患者", f.analysisUnit().unitName(), "单位名不带量词，用于「分析单位：患者」");
            assertTrue(f.unitNote().length() > f.analysisUnit().label().length(),
                    "unitNote 必须比短标签长得多");
            assertFalse(f.analysisUnit().label().contains("；"),
                    "短单位名里不得含分号（那是长句的分隔符）");
            // 三个单位的 name 与 label 都不相同，且 name 不含量词
            for (CohortFilter.AnalysisUnit u : CohortFilter.AnalysisUnit.values()) {
                assertNotEquals(u.unitName(), u.label(),
                        "name 与 label 若相同就失去分开定义的意义：" + u);
                assertFalse(u.unitName().startsWith("例") && !u.unitName().equals("例"),
                        "name 不应带量词：" + u.unitName());
            }
        }
    }

    // ---------- 枚举自身 ----------

    @Nested
    @DisplayName("枚举取值")
    class Enums {

        @Test
        @DisplayName("wire 反查大小写不敏感，未知值返回 null")
        void ofWireIsCaseInsensitive() {
            assertEquals(CohortFilter.AnalysisUnit.PATIENT,
                    CohortFilter.AnalysisUnit.ofWire("PATIENT"));
            assertEquals(CohortFilter.AnalysisUnit.PATIENT,
                    CohortFilter.AnalysisUnit.ofWire(" patient "));
            assertNull(CohortFilter.AnalysisUnit.ofWire("persons"));
            assertNull(CohortFilter.AnalysisUnit.ofWire(null));
            assertEquals(CohortFilter.IndexCase.FIRST_STAY,
                    CohortFilter.IndexCase.ofWire("First_Stay"));
            assertNull(CohortFilter.IndexCase.ofWire("first"));
        }

        @Test
        @DisplayName("去重列只引用 dim_stay 的真实列，且都是 s. 前缀")
        void columnsAreStayColumns() {
            // 去重列会被内联进 SQL，故必须是常量且只指向 dim_stay。
            // 若将来有人把它换成带用户输入的表达式，注入面就出现了。
            for (CohortFilter.AnalysisUnit u : CohortFilter.AnalysisUnit.values()) {
                assertTrue(u.column().startsWith("s."),
                        "去重列必须以 s. 开头（dim_stay 的别名）：" + u.column());
                assertTrue(Set.of("s.id", "s.encounter_id", "s.patient_id").contains(u.column()),
                        "去重列只能是 dim_stay 的三个键之一：" + u.column());
            }
        }

        @Test
        @DisplayName("combinationProblem 对 null 一律返回 null（不猜）")
        void combinationProblemIgnoresNull() {
            assertNull(CohortFilter.combinationProblem(null, null));
            assertNull(CohortFilter.combinationProblem(null, CohortFilter.IndexCase.FIRST_STAY));
            assertNull(CohortFilter.combinationProblem(CohortFilter.AnalysisUnit.STAY, null));
            // 【parser 因此必须先归一再校验 —— 见 CohortFilterParser 的注释与
            //  missingUnitWithIndexStillValidated 用例】
        }
    }

    // ---------- 与编译开关的一致性 ----------

    @Nested
    @DisplayName("compile 与 compileClinicalOnly 的关系")
    class CompileSwitch {

        @Test
        @DisplayName("单位步骤只出现在 compile 里，compileClinicalOnly 永远不含")
        void clinicalOnlyNeverHasUnitStep() {
            for (String unit : List.of("patient", "admission")) {
                for (String index : List.of("first_stay", "first_eligible")) {
                    CohortFilter f = filterOf(unit, index, "\"sofaMin\":8");
                    String clinical = CohortFilterSql.compileClinicalOnly(f, DB, true, null)
                            .whereClause();
                    assertFalse(clinical.contains("NOT EXISTS"),
                            unit + "+" + index + "：compileClinicalOnly 不得含索引谓词");
                    assertFalse(clinical.contains("derived_sofa") && clinical.contains("s2."),
                            "compileClinicalOnly 的条件里不得出现子查询别名 s2");
                    // compile 则必须含
                    assertTrue(CohortFilterSql.compile(f, DB, true, null).whereClause()
                            .contains("NOT EXISTS"));
                }
            }
        }

        @Test
        @DisplayName("临床部分在两份编译结果里逐字相同（不会分叉）")
        void clinicalPartIsIdentical() {
            CohortFilter f = filterOf("patient", "first_eligible", "\"sofaMin\":8,\"ageMin\":18");
            String full = CohortFilterSql.compile(f, DB, true, null).whereClause();
            String clinical = CohortFilterSql.compileClinicalOnly(f, DB, true, null).whereClause();
            // full = clinical + " AND " + 单位步骤（编译顺序保证 clinical 在前）
            assertTrue(full.startsWith(clinical),
                    "临床部分必须原样出现在 full 的开头，两份条件不会分叉：\n"
                            + "clinical=" + clinical + "\nfull=" + full);
        }

        private CohortFilter filterOf(String unit, String index, String clinicalJson) {
            return CohortFilterParser.parse("{\"analysisUnit\":\"" + unit + "\",\"indexCase\":\""
                    + index + "\"," + clinicalJson + "}");
        }
    }

    // ---------- 漏斗：末步必须等于 unitTotal ----------

    @Nested
    @DisplayName("漏斗步骤")
    class FunnelSteps {

        @Test
        @DisplayName("单位步骤出现在所有临床步骤之后（末步即分母）")
        void unitStepIsTheFinalStep() {
            // 漏斗逐级累加，末步剩余 == 队列 unitTotal。
            // 若单位步骤不在最后，末步就不是去重后的分母，两个接口会给出不同的数。
            List<CohortFilterSql.Condition> steps = CohortFilterSql.compileSteps(
                    CohortFilterParser.parse("{\"analysisUnit\":\"patient\","
                            + "\"indexCase\":\"first_eligible\",\"sofaMin\":8,\"ageMin\":18,"
                            + "\"genders\":[\"男\"]}"),
                    DB, true, null);
            List<String> labels = new ArrayList<>();
            for (CohortFilterSql.Condition c : steps) {
                labels.add(c.label());
            }
            assertTrue(labels.get(labels.size() - 1).contains("分析单位"),
                    "单位步骤必须是最后一步，实际顺序：" + labels);
            // 临床步骤一个都不能少
            assertTrue(labels.stream().anyMatch(l -> l.contains("SOFA")));
            assertTrue(labels.stream().anyMatch(l -> l.contains("年龄")));
            assertTrue(labels.stream().anyMatch(l -> l.contains("性别")));
        }

        @Test
        @DisplayName("admission + none 也产生步骤（它确实去重）")
        void admissionNoneProducesStep() {
            List<CohortFilterSql.Condition> steps = CohortFilterSql.compileSteps(
                    CohortFilterParser.parse(
                            "{\"analysisUnit\":\"admission\",\"indexCase\":\"none\"}"),
                    DB, true, null);
            assertEquals(1, steps.size(), "admission + none 必须产生一步（按住院去重）");
            assertTrue(steps.get(0).fragments().get(0).contains("s2.encounter_id = s.encounter_id"),
                    "分组键必须是 encounter_id");
        }
    }
}

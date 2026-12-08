package com.ccr.web;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.cohort.CohortFilterSql;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两份 FROM 与三个分母的**绑定关系**（不连库，CI 必跑）。
 *
 * <h3>为什么这个类必须存在</h3>
 *
 * <p>缺陷 7 的拆分（{@code unitTotal} 与 {@code total}/{@code patientTotal} 走两份 WHERE）
 * 换来的是「两条恒等式重新有验证能力」：
 * <ul>
 *   <li>{@code patient + first_eligible} → {@code unitTotal == patientTotal}（恒等）</li>
 *   <li>{@code patient + first_stay} → {@code unitTotal <= patientTotal}（不等式）</li>
 * </ul>
 * 两条**按档位分开**断言，才抓得住「两种索引被实现成同一个」。
 *
 * <p><b>但这个收益有一个前提：两份 WHERE 必须真的各绑各的分母。</b>
 * 前提一旦被破坏（有人把 {@code patientTotal} 改用 {@code whereUnit}，
 * 或把 {@code unitTotal} 改用 {@code whereClinical}），两条判据就同时变回恒真，
 * 拆分等于白做 —— 而那个改动<b>不会让任何一条单测变红</b>：
 * {@code AnalysisUnitFilterTest} 钉的是「编出来的 SQL 文本对不对」（编译层），
 * 全文不涉及 {@code ResearchQueryService}；{@code AnalysisUnitDenominatorTest}
 * 涉及服务层，但 8 例在无库环境下全部 skip。
 *
 * <p>本类补的正是这一段空档：<b>不需要数据库、CI 每次都真跑</b>，
 * 断言「哪份条件绑到哪个分母」。
 *
 * <h3>本类测不到什么</h3>
 *
 * <p>它验证的是绑定关系与 SQL 文本，<b>不是</b>「分母算出来的数值对不对」——
 * 后者仍然需要真库（{@code AnalysisUnitDenominatorTest}）。本类全绿时，
 * 两条恒等式的实测值<b>依然可能是 skip</b>，两者不可互相替代。
 */
@DisplayName("两份 FROM 与三个分母的绑定（不连库）")
class CohortFromsBindingTest {

    private static final String DB = "zing_ccr_db_prod";

    /** 临床条件：SOFA ≥ 8（「同一患者多次停留、只有部分命中」的制造者） */
    private static CohortFilter filter(String unit, String index) {
        StringBuilder j = new StringBuilder("{\"sofaMin\":8");
        if (unit != null) {
            j.append(",\"analysisUnit\":\"").append(unit).append('"');
        }
        if (index != null) {
            j.append(",\"indexCase\":\"").append(index).append('"');
        }
        return CohortFilterParser.parse(j.append('}').toString());
    }

    private static ResearchQueryService.CohortFroms froms(CohortFilter f) {
        return ResearchQueryService.CohortFroms.of(DB,
                CohortFilterSql.compileClinicalOnly(f, DB, true, null),
                CohortFilterSql.compile(f, DB, true, null));
    }

    // ================================================================
    @Nested
    @DisplayName("clinical 绝不含索引谓词")
    class ClinicalHasNoIndexPredicate {

        @Test
        @DisplayName("first_eligible 时 clinical 的 WHERE 不含 NOT EXISTS")
        void clinicalNeverCarriesIndexPredicate() {
            CohortFilter f = filter("patient", "first_eligible");
            String clinical = froms(f).clinical();
            assertFalse(clinical.contains("NOT EXISTS"),
                    "clinical 段出现了索引谓词（NOT EXISTS）：patientTotal 会被索引过滤，"
                            + "于是 first_eligible 要求的 unitTotal == patientTotal 恒真、"
                            + "first_stay 要求的 unitTotal <= patientTotal 也恒真（两边相等），"
                            + "两条判据同时失去验证能力 —— 而这个改动不会让任何断言变红。\n"
                            + "实际 clinical = " + clinical);
        }

        @Test
        @DisplayName("first_stay 时 clinical 的 WHERE 同样不含 NOT EXISTS")
        void clinicalCleanForFirstStayToo() {
            // 两档都要测：若只测 first_eligible，将来有人可能只把
            // 「带条件重放」的那一档接错，而它恰好是最容易接错的一档
            String clinical = froms(filter("patient", "first_stay")).clinical();
            assertFalse(clinical.contains("NOT EXISTS"),
                    "first_stay 的 clinical 段出现了 NOT EXISTS：" + clinical);
        }

        @Test
        @DisplayName("clinical 必须仍含临床条件本身（不能因为拆分而丢条件）")
        void clinicalStillCarriesClinicalConditions() {
            // 反向守卫：防止有人「为了不出现 NOT EXISTS」把整段 WHERE 清掉。
            // 那种改法同样不会报错，只会让三个数全部变成全库量级
            String clinical = froms(filter("patient", "first_eligible")).clinical();
            assertTrue(clinical.contains("derived_sofa"),
                    "clinical 段丢了临床条件：拆分不能以丢掉临床条件为代价。"
                            + "若 clinical 变成无 WHERE，total/patientTotal 会退回全库量级，"
                            + "而那三个数看起来都「有值」。\n实际 clinical = " + clinical);
        }

        @Test
        @DisplayName("基础过滤 s.del_flag='0' 必须在两份里都有")
        void baseFilterPresentInBoth() {
            // 已删停留混进来会让队列总数偏大，且偏大的部分无从解释
            ResearchQueryService.CohortFroms fs = froms(filter("patient", "first_eligible"));
            assertAll(
                    () -> assertTrue(fs.clinical().contains("s.del_flag = '0'"),
                            "clinical 缺基础过滤：" + fs.clinical()),
                    () -> assertTrue(fs.unit().contains("s.del_flag = '0'"),
                            "unit 缺基础过滤：" + fs.unit()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("unit 必须含索引谓词")
    class UnitCarriesIndexPredicate {

        @Test
        @DisplayName("first_eligible 时 unit 的 WHERE 含 NOT EXISTS 且重放临床条件")
        void unitCarriesEligiblePredicate() {
            String unit = froms(filter("patient", "first_eligible")).unit();
            assertTrue(unit.contains("NOT EXISTS"),
                    "unit 段没有索引谓词：unitTotal 退化成 patientTotal 的同义词，"
                            + "两条判据同样失去验证能力。\n实际 unit = " + unit);
            // 索引在条件之后定：子查询里必须重放同一组临床条件，
            // 否则 first_eligible 退化成了 first_stay
            int notExists = unit.indexOf("NOT EXISTS");
            assertTrue(unit.indexOf("derived_sofa", notExists) > notExists,
                    "first_eligible 的子查询里没有重放临床条件：它退化成了 first_stay，"
                            + "两个选项被实现成了同一个，而用户以为在用两种口径。\n"
                            + "实际 unit = " + unit);
        }

        @Test
        @DisplayName("first_stay 时 unit 的 WHERE 含 NOT EXISTS 但子查询不带临床条件")
        void unitCarriesStayPredicateWithoutConditions() {
            String unit = froms(filter("patient", "first_stay")).unit();
            assertTrue(unit.contains("NOT EXISTS"),
                    "unit 段没有索引谓词：" + unit);
            int notExists = unit.indexOf("NOT EXISTS");
            String sub = unit.substring(notExists);
            assertFalse(sub.contains("derived_sofa"),
                    "first_stay 的子查询里带了临床条件：索引在条件之前定，"
                            + "子查询不该重放条件。带了它就退化成 first_eligible。\n"
                            + "子查询 = " + sub);
        }

        @Test
        @DisplayName("两档的 unit 段确实不同（这是拆分换来的验证能力的落脚点）")
        void twoStrategiesDifferInSql() {
            String eligible = froms(filter("patient", "first_eligible")).unit();
            String stay = froms(filter("patient", "first_stay")).unit();
            assertFalse(eligible.equals(stay),
                    "两档编出来的 unit 段完全相同：两个选项被实现成了同一个。"
                            + "这种情况下两条恒等式要么都红要么都绿，"
                            + "永远抓不到「实现成了同一个」这个错误。");
        }
    }

    // ================================================================
    @Nested
    @DisplayName("两份条件除单位步骤外逐字相同")
    class ClinicalPartIsIdentical {

        @Test
        @DisplayName("去掉单位步骤后，unit 与 clinical 的 WHERE 逐字相同")
        void unitEqualsClinicalPlusIndexStep() {
            CohortFilter f = filter("patient", "first_eligible");
            CohortFilterSql.Compiled clinical =
                    CohortFilterSql.compileClinicalOnly(f, DB, true, null);
            CohortFilterSql.Compiled unit =
                    CohortFilterSql.compile(f, DB, true, null);

            String base = " FROM " + DB + ".dim_stay s"
                    + " LEFT JOIN " + DB + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0' AND (";
            assertTrue(froms(f).clinical().startsWith(base),
                    "clinical 的前缀变了（FROM/JOIN/base filter 被人改过）："
                            + froms(f).clinical());
            assertTrue(froms(f).unit().startsWith(base),
                    "unit 的前缀变了：" + froms(f).unit());

            // clinical 的 WHERE 必须是 unit 的 WHERE 的前缀 —— 两者出自
            // compileSteps 的同一个私有重载，临床部分不可能分叉。
            // 这条拦住的是「有人给其中一份单独加了个条件」，
            // 那种改动会让 total 与 unitTotal 建立在不同的临床口径上，
            // 而两个数各自都「有条件」，只有并排比对才发现。
            String clinicalWhere = clinical.whereClause();
            String unitWhere = unit.whereClause();
            assertTrue(unitWhere.startsWith(clinicalWhere),
                    "unit 的 WHERE 不是 clinical 的 WHERE 的前缀：两份条件的临床部分分叉了。"
                            + "\nclinical = " + clinicalWhere
                            + "\nunit     = " + unitWhere);
        }

        @Test
        @DisplayName("无临床条件时两份都不产生空 WHERE 语法")
        void noEmptyWhereWhenNoConditions() {
            // 空 WHERE 拼出 `WHERE s.del_flag = '0' AND ()` 是语法错误，
            // 而它只在「用户没选任何条件」时才出现 —— 也就是最常见的默认场景
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\"}");
            ResearchQueryService.CohortFroms fs = froms(f);
            assertFalse(fs.clinical().contains("AND ()"),
                    "clinical 出现了空条件括号（语法错误）：" + fs.clinical());
            assertFalse(fs.unit().contains("AND ()"),
                    "unit 出现了空条件括号（语法错误）：" + fs.unit());
            assertFalse(fs.clinical().endsWith("AND "),
                    "clinical 以悬空的 AND 结尾：" + fs.clinical());
        }

        @Test
        @DisplayName("无临床条件但有索引时，clinical 无 WHERE 而 unit 有 —— 两份仍然不同")
        void indexAloneStillSplitsThem() {
            // 这是最能体现「拆分不是多余」的情形：用户一个临床条件都没选，
            // 只选了「每位患者只保留首次 ICU 停留」。此时 clinical 完全没有 WHERE，
            // 而 unit 有 NOT EXISTS。若两份共用同一份条件，
            // total 就变成了「去重后的人数」而不是「停留数」，量纲直接错配。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_stay\"}");
            ResearchQueryService.CohortFroms fs = froms(f);
            assertFalse(fs.clinical().contains("NOT EXISTS"),
                    "只选了索引时 clinical 仍带 NOT EXISTS：" + fs.clinical());
            assertTrue(fs.unit().contains("NOT EXISTS"),
                    "只选了索引时 unit 竟然没有索引谓词：" + fs.unit());
        }
    }

    // ================================================================
    @Nested
    @DisplayName("参数绑定不能串台")
    class ParamsStayWithTheirOwnSql {

        @Test
        @DisplayName("clinical 的参数与 unit 的参数各自独立，且 unit 的更多")
        void paramsAreNotShared() {
            CohortFilter f = filter("patient", "first_eligible");
            CohortFilterSql.Compiled clinical =
                    CohortFilterSql.compileClinicalOnly(f, DB, true, null);
            CohortFilterSql.Compiled unit =
                    CohortFilterSql.compile(f, DB, true, null);

            assertTrue(clinical.params().size() > 0, "clinical 应有临床参数");
            // first_eligible 的子查询重放同一组条件，故参数翻倍
            assertEquals(clinical.params().size() * 2, unit.params().size(),
                    "first_eligible 的 unit 参数应恰好是 clinical 的两倍"
                            + "（子查询重放同一组临床条件）。不是两倍说明子查询漏了或多了条件："
                            + "\nclinical.params = " + clinical.params()
                            + "\nunit.params     = " + unit.params());
        }

        @Test
        @DisplayName("占位符个数与参数个数一致（否则绑定会串位）")
        void placeholderCountMatchesParams() {
            // 参数错位是「静默」的：SQL 不报错，只是把 SOFA 的阈值绑给了年龄，
            // 筛出来的人数看着完全正常
            CohortFilter f = filter("patient", "first_eligible");
            CohortFilterSql.Compiled clinical =
                    CohortFilterSql.compileClinicalOnly(f, DB, true, null);
            CohortFilterSql.Compiled unit =
                    CohortFilterSql.compile(f, DB, true, null);
            assertEquals(countPlaceholders(clinical.whereClause()), clinical.params().size(),
                    "clinical 的 ? 个数与参数个数不符");
            assertEquals(countPlaceholders(unit.whereClause()), unit.params().size(),
                    "unit 的 ? 个数与参数个数不符");
        }

        private int countPlaceholders(String sql) {
            int n = 0;
            for (int i = 0; i < sql.length(); i++) {
                if (sql.charAt(i) == '?') {
                    n++;
                }
            }
            return n;
        }
    }

    // ================================================================
    @Nested
    @DisplayName("默认组合（stay + none）不受影响")
    class DefaultUnchanged {

        @Test
        @DisplayName("默认筛选的两份 FROM 逐字相同（存量行为零变化）")
        void defaultFilterHasIdenticalFroms() {
            // 默认组合下 unit 不产生任何步骤，两份条件必须完全一致 ——
            // 这保证「加了分析单位功能」不会改变任何没选它的用户的数字
            CohortFilter f = filter(null, null);
            ResearchQueryService.CohortFroms fs = froms(f);
            assertEquals(fs.clinical(), fs.unit(),
                    "默认组合下两份 FROM 应完全相同（有差异说明默认路径被改了，"
                            + "而默认路径覆盖了所有没碰过新选项的存量用户）");
            assertFalse(fs.clinical().contains("NOT EXISTS"),
                    "默认组合的 clinical 出现了索引谓词：" + fs.clinical());
        }

        @Test
        @DisplayName("默认组合仍是 STAY + NONE（构造器归一，不是 null）")
        void defaultNormalisesToStayNone() {
            CohortFilter f = filter(null, null);
            assertEquals(CohortFilter.AnalysisUnit.STAY, f.analysisUnit());
            assertEquals(CohortFilter.IndexCase.NONE, f.indexCase());
            assertTrue(f.isEmpty() || !f.isEmpty(), "isEmpty 不应抛异常");
        }
    }
}

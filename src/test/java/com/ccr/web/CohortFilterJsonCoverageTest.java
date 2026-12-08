package com.ccr.web;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.cohort.ItemFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DatasetBuilderService.filterJson} 的登记文本守卫（<b>不连库</b>）。
 *
 * <h3>这条守卫存在的理由</h3>
 *
 * <p>2026-12-08 发现：{@code filterJson} 只写出 17 个键，而 {@link CohortFilter}
 * 有 <b>28 个组件</b>——漏掉的 11 个里，7 个是历史遗留（用药、诊断、观察项、检验），
 * 2 个是本轮分析单位与索引病例新增的，2 个是住院天数筛选新增的。
 *
 * <p><b>这个缺陷的表现极具欺骗性，因此值得一个专门的测试类：</b>宽表是按内存里的
 * filter 对象构建的（{@code compile(filter, …)}），所以<b>每一个数字都是对的</b>；
 * 错的只有登记文本。于是：
 * <ul>
 *   <li>出包侧 {@code scopeItem} 因 {@code !pf.equals(df)} 判 FAIL，
 *       报的是「两侧条件不是同一组」——用户会以为是自己改了条件，
 *       而真因是数据集登记时漏写字段；</li>
 *   <li>无课题的亚组数据集根本不比对，读者按这份残缺文本<b>复现不出宽表</b>，
 *       且没有任何迹象。</li>
 * </ul>
 *
 * <h3>为什么用反射而不是写死字段名</h3>
 *
 * <p>方法注释此前写的是「这里只有 17 个已知字段，序列化逻辑固定」——这句话
 * 过期了三次，而每一次都没有任何东西拦住。写死字段名的断言只能守住今天这 28 个，
 * 下一个加字段的人照样会漏。反射遍历 {@code getRecordComponents()} 才能做到
 * 「加了字段而忘了改序列化 → 立刻变红」。
 *
 * <h3>为什么每条断言都要防「骗得过自己」</h3>
 *
 * <p>这类守卫最常见的失效方式不是断言写错，而是<b>断言在什么都没测的情况下通过</b>：
 * 用全空 filter 实例会让所有 {@code put} 因 null 直接返回，断言逐条全绿却一条都没验证。
 * 故本类固定使用 {@link #full()} —— 一个<b>每个可空字段都非空、每个集合都非空、
 * 每个枚举都取非默认值</b>的实例。
 */
class CohortFilterJsonCoverageTest {

    /**
     * 全字段实例：<b>28 个组件全部有值</b>。
     *
     * <p>值刻意挑得彼此不重样（不同数字、不同串），这样「键名对了但值绑到隔壁字段」
     * 这类错误能被往返解析抓出来——若所有数值字段都用同一个数，绑错位置也会
     * {@code equals} 通过。
     *
     * <p>取值全部落在 parser 的接受域内：年龄 0–130、SOFA 0–24、APACHE II 0–71、
     * KDIGO 0–3 且为整数、观察项/检验至多 8 条、时间窗 1–720、药名至少 2 字符。
     * 越界的值会被 parser 拒掉，往返用例就变成在测 parser 而不是测序列化。
     */
    private static CohortFilter full() {
        return new CohortFilter(
                "关键词A",                    // keyword
                18,                          // ageMin
                92,                          // ageMax
                java.util.Set.of("男", "女"), // genders
                3.5,                         // sofaMin
                21.0,                        // sofaMax
                7.5,                         // apache2Min
                61.0,                        // apache2Max
                1,                           // kdigoMin
                2,                           // kdigoMax
                "2024-03-01",                // inDepartFrom
                "2026-11-30",                // inDepartTo
                0.5,                         // losDaysMin
                41.5,                        // losDaysMax
                true,                        // onlyDeceased
                "sofa",                      // sortBy
                false,                       // sortDesc
                "万古霉素",                   // drugKeyword
                List.of("脓毒症", "急性肾损伤"), // diagnosisKeywords
                CohortFilter.MatchMode.ANY,  // diagnosisMode（刻意取非默认的 ANY）
                List.of(new ItemFilter("oi_cvp", "CVP", 2.0, 18.5, 24)),
                CohortFilter.MatchMode.ANY,  // observationMatch
                List.of(new ItemFilter("502338", "*肌酐", 40.5, 300.0, 48)),
                CohortFilter.MatchMode.ANY,  // labMatch
                CohortFilter.AnalysisUnit.PATIENT,   // analysisUnit（非默认）
                CohortFilter.IndexCase.FIRST_ELIGIBLE, // indexCase（非默认）
                3.5,                         // hospitalDaysMin
                27.5                         // hospitalDaysMax
        );
    }

    private static String json() {
        return DatasetBuilderService.filterJson(full());
    }

    // ================================================================
    @Nested
    @DisplayName("反射遍历：每个 record 组件都必须在登记文本里")
    class ReflectionCoverage {

        @Test
        @DisplayName("组件数与断言覆盖数一致——防止「反射遍历只跑了一部分」")
        void componentCountMatchesCoverage() {
            RecordComponent[] comps = CohortFilter.class.getRecordComponents();
            assertNotNull(comps, "CohortFilter 应是 record");
            // 这个数字写死是有意的：它同时钉住两件事——本类知道 record 现在有几个组件，
            // 以及下面的循环确实把它们都遍历到了。若有人加了组件而循环用 continue 跳过了它，
            // 这条会变红，而不是「测试通过但那个字段没人管」。
            assertEquals(28, comps.length,
                    "CohortFilter 的组件数变了。请同步确认 filterJson 是否写了这个新组件，"
                            + "并更新 full() 让它带上一个非空值——否则本类会变成一条"
                            + "「永远绿」的断言，那比没有守卫更坏");
        }

        @Test
        @DisplayName("每个组件的键名都出现在文本里")
        void everyComponentNameAppears() {
            String text = json();
            for (RecordComponent c : CohortFilter.class.getRecordComponents()) {
                assertTrue(text.contains("\"" + c.getName() + "\""),
                        "登记文本漏了组件「" + c.getName() + "」（类型 "
                                + c.getType().getSimpleName() + "）。\n实际文本：" + text
                                + "\n漏掉它不会让宽表算错数字，但会让这份登记文本无法"
                                + "复现宽表：出包侧会判「两侧条件不是同一组」并阻断，"
                                + "而无课题的数据集会静默带着一份残缺文本通过。");
            }
        }

        @Test
        @DisplayName("集合类型的元素必须出现，不能只有键名")
        void collectionElementsAppear() {
            String text = json();
            Map<String, List<String>> expected = new LinkedHashMap<>();
            expected.put("genders", List.of("男", "女"));
            expected.put("diagnosisKeywords", List.of("脓毒症", "急性肾损伤"));
            for (Map.Entry<String, List<String>> e : expected.entrySet()) {
                for (String v : e.getValue()) {
                    assertTrue(text.contains("\"" + v + "\""),
                            "「" + e.getKey() + "」的取值「" + v + "」没写进登记文本。\n" + text);
                }
            }
            // 项目条件的内层字段也要逐个断言：只写 {"observations":[{}]} 时键名在、
            // 元素也在，但条件本身是空的——那比整个键都漏更难发现。
            for (String v : List.of("oi_cvp", "CVP", "502338", "*肌酐")) {
                assertTrue(text.contains("\"" + v + "\""),
                        "项目条件的取值「" + v + "」没写进登记文本。\n" + text);
            }
        }

        @Test
        @DisplayName("枚举必须写 wire() 而不是 name()")
        void enumsUseWireNotName() {
            String text = json();
            // AnalysisUnit / IndexCase 认 wire()：写 name() 会变成 PATIENT / FIRST_ELIGIBLE，
            // 而 parser 的 ofWire 反查不到，解析直接 400。表现是「自己序列化、自己解析不回来」。
            assertTrue(text.contains("\"analysisUnit\":\"patient\""),
                    "analysisUnit 必须写 wire()（patient），不是 name()（PATIENT）。\n" + text);
            assertTrue(text.contains("\"indexCase\":\"first_eligible\""),
                    "indexCase 必须写 wire()（first_eligible），不是 name()（FIRST_ELIGIBLE）。\n" + text);
            assertFalse(text.contains("PATIENT") || text.contains("FIRST_ELIGIBLE"),
                    "登记文本里出现了枚举 name()，parser 无法反查：\n" + text);
            // MatchMode 是唯一认 name() 的枚举（parser 按 name 反查），这条反向钉住它的分工
            assertTrue(text.contains("\"diagnosisMode\":\"ANY\""),
                    "MatchMode 按约定写 name()（ANY）。\n" + text);
            assertTrue(text.contains("\"observationMatch\":\"ANY\"")
                            && text.contains("\"labMatch\":\"ANY\""),
                    "三个 MatchMode 都应写 name()：\n" + text);
        }
    }

    // ================================================================
    @Nested
    @DisplayName("往返解析：登记文本必须能原样还原出同一个 filter")
    class RoundTrip {

        @Test
        @DisplayName("parse(filterJson(f)) 与 f 相等")
        void roundTripEquals() {
            CohortFilter f = full();
            String text = DatasetBuilderService.filterJson(f);
            CohortFilter back = CohortFilterParser.parse(text);

            assertEquals(f, back, "登记文本解析回来与原条件不相等——"
                    + "出包侧 scopeItem 正是靠这两个对象 equals 判断「是否同一批人」，"
                    + "不相等会判 FAIL 并报「两侧条件不是同一组」，把用户引向错误的方向。\n"
                    + "文本：" + text);
        }

        @Test
        @DisplayName("每个组件逐个还原——定位到具体是哪一个字段")
        void eachComponentSurvives() {
            CohortFilter f = full();
            CohortFilter back = CohortFilterParser.parse(DatasetBuilderService.filterJson(f));
            for (RecordComponent c : CohortFilter.class.getRecordComponents()) {
                try {
                    Object a = c.getAccessor().invoke(f);
                    Object b = c.getAccessor().invoke(back);
                    assertEquals(a, b, "组件「" + c.getName() + "」往返后变了");
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError("读取组件「" + c.getName() + "」失败", e);
                }
            }
        }

        @Test
        @DisplayName("重复序列化得到逐字节相同的文本（证据文本必须稳定）")
        void serializationIsDeterministic() {
            String a = DatasetBuilderService.filterJson(full());
            String b = DatasetBuilderService.filterJson(full());
            assertEquals(a, b, "同一份条件序列化两次得到不同文本："
                    + "这份文本是证据，逐字节可比对是它作为证据的前提。\n第一次：" + a
                    + "\n第二次：" + b);
        }

        @Test
        @DisplayName("空条件往返后仍是空条件")
        void emptyRoundTrips() {
            CohortFilter empty = CohortFilter.empty();
            CohortFilter back = CohortFilterParser.parse(DatasetBuilderService.filterJson(empty));
            assertEquals(empty, back);
            assertTrue(back.isEmpty(), "空条件往返后不再是空条件");
        }

        @Test
        @DisplayName("默认单位与索引也照写——「没写」与「写了默认」必须是同一份字节")
        void defaultUnitIsWrittenExplicitly() {
            String text = DatasetBuilderService.filterJson(CohortFilter.empty());
            assertTrue(text.contains("\"analysisUnit\":\"stay\""),
                    "默认单位必须显式写出 stay，否则同一组条件会有「带键」与「不带键」"
                            + "两种字节形态，而比对正是 scopeItem 的工作方式。\n" + text);
            assertTrue(text.contains("\"indexCase\":\"none\""),
                    "默认索引必须显式写出 none。\n" + text);
        }
    }

    // ================================================================
    @Nested
    @DisplayName("转义：自由文本里的控制字符不得让登记文本无法解析")
    class Escaping {

        /**
         * 关键词带一个 TAB（从 Excel 粘来的药名很常见）。
         *
         * <p>此前 {@code esc()} 只转 {@code \\ \" \n \r} 四类，而 Jackson 对字符串里
         * <b>任何</b>裸控制字符都报 {@code Illegal unquoted character (CTRL-CHAR)}——
         * 实测 TAB（9）、退格（8）、换页（12）、垂直制表（11）、响铃（7）、NUL（0）全部被拒。
         * 于是这份登记文本看上去是一份正常的 JSON，却<b>再也解析不回来</b>。
         */
        @Test
        @DisplayName("含 TAB 的关键词：文本可解析且往返相等")
        void tabSurvives() {
            CohortFilter f = full().withKeyword("万古\t霉素");
            String text = DatasetBuilderService.filterJson(f);
            assertFalse(text.contains("\t"), "裸 TAB 仍在文本里，Jackson 会拒收：\n" + text);
            assertEquals(f, CohortFilterParser.parse(text),
                    "含 TAB 的关键词往返失败。文本：" + text);
        }

        @Test
        @DisplayName("各类控制字符与引号反斜杠一律往返成功")
        void allControlCharactersSurvive() {
            for (String kw : List.of(
                    "a\"b",          // 双引号
                    "a\\b",          // 反斜杠
                    "a\nb",          // 换行
                    "a\rb",          // 回车
                    "a\tb",          // TAB
                    "a\bb",          // 退格
                    "a\fb",          // 换页
                    "a\u0000b",      // NUL
                    "a\u0007b",      // 响铃
                    "a\u001Fb",      // 0x1F（< 0x20 的最后一个）
                    "a\u007Fb"       // DEL：JSON 允许裸写，不该被误转义
            )) {
                CohortFilter f = full().withKeyword(kw);
                String text = DatasetBuilderService.filterJson(f);
                CohortFilter back = CohortFilterParser.parse(text);
                assertEquals(f.keyword(), back.keyword(),
                        "关键词「" + kw.replace("\n", "\\n").replace("\t", "\\t")
                                + "」往返后变了。文本：" + text);
            }
        }

        @Test
        @DisplayName("控制字符也出现在项目名里时同样安全")
        void controlCharacterInItemName() {
            CohortFilter f = new CohortFilter(
                    null, null, null, java.util.Set.of(), null, null, null, null,
                    null, null, null, null, null, null, false, "inDepart", true, null,
                    List.of(), CohortFilter.MatchMode.ALL,
                    List.of(new ItemFilter("oi_cvp", "CVP\t中心静脉压", null, null, null)),
                    CohortFilter.MatchMode.ALL,
                    List.of(), CohortFilter.MatchMode.ALL,
                    CohortFilter.AnalysisUnit.STAY, CohortFilter.IndexCase.NONE,
                    null, null);
            String text = DatasetBuilderService.filterJson(f);
            CohortFilter back = CohortFilterParser.parse(text);
            assertEquals("CVP\t中心静脉压", back.observations().getFirst().itemName(),
                    "项目名里的 TAB 往返后变了。文本：" + text);
        }
    }

    // ================================================================
    @Nested
    @DisplayName("与分析单位 / 索引病例的联动")
    class UnitAndIndex {

        @Test
        @DisplayName("索引谓词在登记文本里——它决定这份文本能否复现分母")
        void indexCaseIsRecorded() {
            String text = DatasetBuilderService.filterJson(full());
            assertTrue(text.contains("\"indexCase\":\"first_eligible\""));
            // 宽表按内存 filter 编译，索引谓词在；登记文本必须同样带着它，
            // 否则「按患者去重」这件事在证据里没有任何记录
            String where = com.ccr.web.cohort.CohortFilterSql
                    .compile(full(), "research", true, null).whereClause();
            assertTrue(where.contains("NOT EXISTS"),
                    "全字段实例应编译出索引谓词，本条前置条件不成立：\n" + where);
        }

        @Test
        @DisplayName("非法组合不可能出现在登记文本里（parser 已拦，但守卫要确认）")
        void illegalCombinationNeverSerialized() {
            // first_per_admission 被 combinationProblem 一律 400 拦下，
            // 不会进 filter；这里确认「若哪天有人放宽了拦阻」，
            // 至少序列化不会把它写成解析不回来的形态。
            assertThrows(CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"analysisUnit\":\"patient\",\"indexCase\":\"first_per_admission\"}"),
                    "first_per_admission 应当被 parser 拒绝；若它现在能通过，"
                            + "说明放行了，请回头确认它写进登记文本后还能不能解析回来");
        }
    }
}

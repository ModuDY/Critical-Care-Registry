package com.ccr.web;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.cohort.ItemFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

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
 *
 * <h3>本类的标准：每条断言都经过变异验证，删掉对应实现会红</h3>
 *
 * <p><b>一条在结构上不可能变红的断言，比没有断言更危险</b>——它让下一个人以为
 * 那件事有人守着，而实际上没有任何东西在守。2026-12-08 本类与相邻工作里一共
 * 抓到三处同一形态的问题，共同特征是「断言看起来在守某件事，但守的是一个
 * 不可能变假的条件」：
 * <ul>
 *   <li>本类原有的一条 {@code serializationIsDeterministic}：比较同一个
 *       {@code full()} 实例的两次序列化，而 {@code Set.copyOf} 与 {@code HashSet}
 *       在<b>单进程内顺序恒定</b>（哈希表只在 rehash 时变，而那取决于插入历史，
 *       同一构造路径可复现）。它守的「同输入同输出」在单进程内<b>没有任何现实来源</b>，
 *       已删除——留一条恒真断言会让下一个人以为「文本稳定性」有人守。</li>
 *   <li>本类的 {@code gendersOrderIndependent}：若用 {@code LinkedHashSet} 构造
 *       两个 filter，{@code Set.copyOf} 会把它们重洗到同一顺序，断言<b>恒真</b>。
 *       必须钉死 {@code Set.of(...)} 才成立（见该方法的注释）。</li>
 *   <li>相邻的标签写权限守卫：{@code contains("return true;")} 被 ADMIN 短路分支
 *       骗过，写侧改回缺陷形态也不红。</li>
 * </ul>
 *
 * <p><b>因此新增断言的门槛是：先注入对应的缺陷形态，确认它真的变红，再还原。</b>
 * 只跑绿灯不构成证据——变异没注入成功时跑出来的绿，是原始态的绿。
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
                27.5,                        // hospitalDaysMax
                List.of("排除甲", "排除乙"),
                CohortFilterParser.parse("""
                        {"logicGroup":{"mode":"ANY","rules":[{"ageMax":40},{"sofaMin":5}]}}
                        """).logicGroup()
        );
    }

    private static String json() {
        return DatasetBuilderService.filterJson(full());
    }

    /**
     * 换掉 {@code genders}、其余字段与 {@link #full()} 相同。
     *
     * <p><b>必须与 {@link #full()} 逐位对齐</b>：{@code CohortFilter} 靠位置构造，
     * 28 个参数少传一个不会编译报错（末尾有兼容重载），只会让后面全体错位 ——
     * 本方法第一版漏了 {@code onlyDeceased}，结果 {@code analysisUnit} 被
     * {@code MatchMode} 顶掉，7 条断言同时红。若今后 {@code CohortFilter}
     * 再加组件，本方法与 {@code full()} 必须一起改。
     */
    private static CohortFilter withGenders(java.util.Set<String> genders) {
        return new CohortFilter(
                "关键词A", 18, 92, genders,
                3.5, 21.0, 7.5, 61.0, 1, 2,
                "2024-03-01", "2026-11-30", 0.5, 41.5,
                true,               // onlyDeceased —— 漏了它，后面全体错位
                "sofa", false,      // sortBy / sortDesc
                "万古霉素", List.of("脓毒症", "急性肾损伤"), CohortFilter.MatchMode.ANY,
                List.of(new ItemFilter("oi_cvp", "CVP", 2.0, 18.5, 24)),
                CohortFilter.MatchMode.ANY,
                List.of(new ItemFilter("502338", "*肌酐", 40.5, 300.0, 48)),
                CohortFilter.MatchMode.ANY,
                CohortFilter.AnalysisUnit.PATIENT, CohortFilter.IndexCase.FIRST_ELIGIBLE,
                3.5, 27.5);
    }

    /**
     * 换一个 {@code keyword}、其余字段与 {@link #full()} 相同。
     *
     * <p><b>为什么不能用 {@code full().withKeyword(kw)}</b>：{@code withKeyword} 在
     * {@code keyword != null} 时直接 {@code return this}（{@code CohortFilter:517}），
     * 而 {@link #full()} 的 keyword 是 {@code "关键词A"}，所以那个写法<b>根本不换关键词</b>。
     * 实测：{@code full().withKeyword("万古\t霉素").keyword()} 仍是 {@code "关键词A"}。
     *
     * <p>后果是本类原有的 {@code tabSurvives} 与 {@code allControlCharactersSurvive}
     * <b>在什么都没测的情况下通过</b> —— 删掉 {@code esc()} 的反斜杠转义那类缺陷，
     * 这两条断言照样绿。而守卫 javadoc 自己写着「这类守卫最常见的失效方式不是断言写错，
     * 而是断言在什么都没测的情况下通过」，它们正是这个病。
     *
     * <p>故本方法用裸构造器直接指定 keyword，并要求调用方<b>必须</b>加前置断言
     * {@code assertEquals(kw, f.keyword(), …)} —— 让「静默测不到」变成「立刻红」。
     *
     * <p><b>必须与 {@link #full()} 逐位对齐</b>：{@code CohortFilter} 靠位置构造，
     * 28 个参数少传一个不会编译报错（末尾有兼容重载），只会让后面全体错位。
     */
    private static CohortFilter withKeywordForced(String keyword) {
        return new CohortFilter(
                keyword, 18, 92, java.util.Set.of("男", "女"),
                3.5, 21.0, 7.5, 61.0, 1, 2,
                "2024-03-01", "2026-11-30", 0.5, 41.5,
                true,               // onlyDeceased —— 漏了它，后面全体错位
                "sofa", false,      // sortBy / sortDesc
                "万古霉素", List.of("脓毒症", "急性肾损伤"), CohortFilter.MatchMode.ANY,
                List.of(new ItemFilter("oi_cvp", "CVP", 2.0, 18.5, 24)),
                CohortFilter.MatchMode.ANY,
                List.of(new ItemFilter("502338", "*肌酐", 40.5, 300.0, 48)),
                CohortFilter.MatchMode.ANY,
                CohortFilter.AnalysisUnit.PATIENT, CohortFilter.IndexCase.FIRST_ELIGIBLE,
                3.5, 27.5);
    }

    /**
     * 从登记文本里截出 {@code genders} 的数组段（含方括号）。
     *
     * <p><b>为什么只比这一段而不是整份文本：</b>整份文本里还有 27 个其它字段，
     * 将来任何一个变动都会连带让「顺序无关」这条断言误红，而那与它要守的东西无关。
     * 把它收窄到被测的那一段，红了就是这一段的问题。
     */
    private static String gendersSegment(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"genders\"\\s*:\\s*(\\[[^\\]]*])")
                .matcher(text);
        assertTrue(m.find(), "登记文本里没有 genders 段：\n" + text);
        return m.group(1);
    }

    // ================================================================
    @Nested
    @DisplayName("反射遍历：每个 record 组件都必须在登记文本里")
    class ReflectionCoverage {

        /**
         * {@link CohortFilter} 当前的组件清单（28 个）。
         *
         * <p><b>为什么对清单而不是数个数</b>：早先这里写死 {@code assertEquals(28, comps.length)}，
         * 加第 29 个组件时它会红，但失败信息只能说「组件数变了」——<b>没说是哪个、
         * 也没说是多了还是少了</b>，而「新增」与「移除」的处置完全相反：
         * 新增要在 {@code filterJson} 里补 {@code put} 并给 {@link #full()} 一个非空值；
         * 移除则是 {@code full()} 的实参会编译不过或整体错位。
         *
         * <p>故改为逐名比对，失败信息里直接列出新增与移除的具体组件。
         * 清单与 {@code getRecordComponents()} 的顺序一致，便于对照。
         */
        private static final Set<String> KNOWN_COMPONENTS = new LinkedHashSet<>(List.of(
                "keyword", "ageMin", "ageMax", "genders",
                "sofaMin", "sofaMax", "apache2Min", "apache2Max",
                "kdigoMin", "kdigoMax", "inDepartFrom", "inDepartTo",
                "losDaysMin", "losDaysMax", "onlyDeceased", "sortBy", "sortDesc",
                "drugKeyword", "diagnosisKeywords", "diagnosisMode",
                "observations", "observationMatch", "labs", "labMatch",
                "analysisUnit", "indexCase", "hospitalDaysMin", "hospitalDaysMax", "excludedDiagnosisKeywords", "logicGroup"));

        @Test
        @DisplayName("组件清单与 KNOWN 一致——新增或移除组件都必须同步本类与 filterJson")
        void componentCountMatchesCoverage() {
            RecordComponent[] comps = CohortFilter.class.getRecordComponents();
            assertNotNull(comps, "CohortFilter 应是 record");
            List<String> actual = Arrays.stream(comps).map(RecordComponent::getName).toList();

            Set<String> added = actual.stream()
                    .filter(n -> !KNOWN_COMPONENTS.contains(n))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            Set<String> removed = KNOWN_COMPONENTS.stream()
                    .filter(n -> !actual.contains(n))
                    .collect(Collectors.toCollection(LinkedHashSet::new));

            // 这条断言同时钉住两件事：本类知道 record 现在有哪些组件，
            // 以及下面的循环确实把它们都遍历到了。若有人加了组件而循环用 continue 跳过了它，
            // everyComponentNameAppears 会漏掉它，而这条会红——而不是「测试通过但那个字段没人管」。
            assertTrue(added.isEmpty() && removed.isEmpty(), () -> {
                StringBuilder sb = new StringBuilder();
                sb.append("CohortFilter 的组件清单变了，本类与 filterJson 都需要同步。\n");
                if (!added.isEmpty()) {
                    sb.append("  新增组件（filterJson 可能漏写）：").append(added).append('\n');
                }
                if (!removed.isEmpty()) {
                    sb.append("  已移除组件（full() 的实参会编译不过或整体错位）：")
                      .append(removed).append('\n');
                }
                sb.append("  组件总数：期望 ").append(KNOWN_COMPONENTS.size())
                  .append("，实际 ").append(actual.size()).append('\n');
                sb.append("  必做三件事：① 在 filterJson 里 put 这个新组件；")
                  .append("② 在 full() 里给它一个非空且与其它字段不重样的值（值重样会让")
                  .append("「绑错位置」的缺陷通过 equals）；③ 确认它能通过 CohortFilterParser 往返。\n");
                sb.append("  只改 full() 不改 filterJson → 登记文本仍漏字段，读者复现不出宽表；\n");
                sb.append("  只改 filterJson 不改 full() → 本类变成一条永远绿的断言。\n");
                sb.append("  同步后请更新 KNOWN_COMPONENTS。");
                return sb.toString();
            });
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
            expected.put("excludedDiagnosisKeywords", List.of("排除甲", "排除乙"));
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

        // 【serializationIsDeterministic 已删除（2026-12-08）—— 留在这里只会误导】
        //
        // 它原先断言「同一份条件序列化两次得到逐字节相同的文本」。实测证明这条是
        // 恒真的：它比较的是同一个 full() 实例的两次序列化，而 Set.copyOf 与
        // HashSet 在单进程内顺序恒定（哈希表只在 rehash 时变，而那取决于插入历史，
        // 同一构造路径可复现）。它守的「同输入同输出」在单进程内没有任何现实来源。
        //
        // 留一条恒真断言比删掉更坏：它让下一个人以为「文本稳定性」有人守，
        // 而实际上没有任何东西在守。排序缺失由下面的 gendersOrderIndependent 守，
        // 它是唯一能跨过「单进程恒定」这道墙的写法。

        @Test
        @DisplayName("genders 的输出与输入顺序无关（排序不能删）")
        void gendersOrderIndependent() {
            // 【必须用 Set.of，不能用 LinkedHashSet —— 这不是风格选择，是本断言成立的前提】
            //
            // 实测（8 次独立 JVM，两种构造各跑一次）：
            //   Set.of("男","女") / Set.of("女","男")
            //     → 紧凑构造器的 Set.copyOf 短路返回原对象（identity=true），输入顺序保留
            //     → ab 与 ba 迭代顺序不同 → 删掉 .sorted() 本断言变红 ✅
            //   Set.copyOf(new LinkedHashSet<>(...)) / 对应的 ba
            //     → copyOf 重洗成 Set12，ab 与 ba 落到同一顺序
            //     → 删掉 .sorted() 本断言仍然绿 ❌ 恒真
            //
            // 生产路径（CohortFilterParser.genders :657）是 LinkedHashSet → copyOf，
            // 也就是「恒真」那一行。所以本断言守的是**实现约束**（别把防御性冗余删掉），
            // **不是生产行为**（生产上删掉排序输出不变）。区别见方法末尾的说明。
            //
            // 【本断言覆盖不到的：排序仍在但方向反了 —— 而那不是缺陷，不必补】
            //
            // 若把 .sorted() 改成 .sorted(Comparator.reverseOrder())，本断言仍会绿：
            // 它只断言「ab 与 ba 产出相同」，而反向排序下 ab 与 ba 都得到同一个反向序列，
            // 相等依然成立（QA 实测：方案 C 绿）。
            //
            // 这**不是**守卫缺口，理由三条：
            //   ① 文本仍然稳定 —— 同一组条件在两次构建里仍给出逐字节相同的文本，
            //      而「逐字节可比对」正是这份登记文本作为证据的前提；
            //   ② 仍是合法 JSON、仍能往返解析回同一个 filter；
            //   ③ 全仓库无人依赖 genders 的字典序 —— 它是集合语义
            //      （CohortFilterParser.genders 用 LinkedHashSet 收，
            //       CohortFilterSql:237 只遍历不依赖顺序）。
            //
            // 反过来说：**不要为了让本断言「更严」而去加一条字典序断言**。
            // QA 实测过那条路（断言写出的是字典序）：缺陷态下跨 JVM 20 次里只有 8 次变红，
            // 12 次漏 —— 因为 Set.copyOf 恰好给出字典序时断言就绿了。它仍在赌
            // 「顺序是否碰巧不稳定」，而那不归我们控制。同理也不要加「源码里必须有
            // .stream().sorted()」的形状守卫：QA 实测它对
            // sorted(Comparator.naturalOrder()) 与 toList()+Collections.sort 两种
            // 语义等价改写都会误红，而误红的守卫会被删掉或放宽。
            CohortFilter ab = withGenders(java.util.Set.of("男", "女"));
            CohortFilter ba = withGenders(java.util.Set.of("女", "男"));

            String segAB = gendersSegment(DatasetBuilderService.filterJson(ab));
            String segBA = gendersSegment(DatasetBuilderService.filterJson(ba));

            assertEquals(segAB, segBA,
                    "同一组性别、输入顺序不同，产出的证据文本必须相同。\n"
                            + "ab=" + segAB + " / ba=" + segBA + "\n"
                            + "【可验证方向】若这里红，请先确认 filterJson 的 .sorted() 是否被删。\n"
                            + "【但红不等于生产出了 bug】生产路径经 LinkedHashSet → Set.copyOf "
                            + "已把顺序归一，排序在那里是防御性冗余（防将来 copyOf 行为变化"
                            + "或有人改紧凑构造器）。本断言守的是「别把这段冗余删掉」。\n"
                            + "【本断言必须钉死 Set.of】改用 LinkedHashSet 构造会让它变成恒真，"
                            + "实测 8/8 次两种构造都落到同一顺序。");
        }

        @Test
        @DisplayName("对照组：LinkedHashSet 构造下顺序已归一（本断言不能改用这种构造）")
        void linkedHashSetPathIsAlreadyNormalized() {
            // 对照实验，钉住上面那条注释里的事实：不是靠「我记得」，
            // 而是让「为什么必须用 Set.of」这个判断本身可被复核。
            CohortFilter ab = withGenders(
                    java.util.Set.copyOf(new java.util.LinkedHashSet<>(List.of("男", "女"))));
            CohortFilter ba = withGenders(
                    java.util.Set.copyOf(new java.util.LinkedHashSet<>(List.of("女", "男"))));

            assertEquals(gendersSegment(DatasetBuilderService.filterJson(ab)),
                    gendersSegment(DatasetBuilderService.filterJson(ba)),
                    "LinkedHashSet 路径经 Set.copyOf 已归一，本对照组的相等是预期行为。"
                            + "若这里红，说明 copyOf 的行为变了 —— "
                            + "那正好说明上面那条 gendersOrderIndependent 守的冗余有了现实价值。");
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
         *
         * <p><b>前置断言不能省</b>：本用例原先写作 {@code full().withKeyword("万古\t霉素")}，
         * 而 {@code withKeyword} 在 keyword 非空时直接返回 this，关键词<b>根本没换</b>。
         * 实测该写法下 {@code f.keyword()} 仍是 {@code "关键词A"}，而断言照样绿。
         */
        @Test
        @DisplayName("含 TAB 的关键词：文本可解析且往返相等")
        void tabSurvives() {
            String kw = "万古\t霉素";
            CohortFilter f = withKeywordForced(kw);
            // 前置断言：确认待测值真的进去了。没有它，本用例会在「什么都没测」的情况下通过
            assertEquals(kw, f.keyword(),
                    "前置条件不成立：关键词没换成待测值，本用例等于什么都没测");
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
                CohortFilter f = withKeywordForced(kw);
                assertEquals(kw, f.keyword(),
                        "前置条件不成立：关键词没换成待测值，本用例等于什么都没测");
                String text = DatasetBuilderService.filterJson(f);
                CohortFilter back = CohortFilterParser.parse(text);
                assertEquals(f.keyword(), back.keyword(),
                        "关键词「" + kw.replace("\n", "\\n").replace("\t", "\\t")
                                + "」往返后变了。文本：" + text);
            }
        }

        @Test
        @DisplayName("反斜杠的各种位置都往返无损")
        void backslashSurvivesRoundTrip() {
            // 单列反斜杠：esc 少转它时，"a\b" 会被 Jackson 当成退格符静默变成 "a"，
            // 文本看上去完全正常、解析也成功，但关键词丢了一个字符 —— 证据失效且无迹象
            for (String kw : List.of(
                    "a\\b",          // 中间：漏转义会静默变成 "a"
                    "阿司匹林\\",    // 末尾：漏转义会让文本无法解析
                    "\\阿司匹林",    // 开头：同上
                    "a\\\\b",        // 两个：漏转义会变成一个
                    "a\\\"b"         // 反斜杠+引号：漏转义会提前结束字符串
            )) {
                CohortFilter f = withKeywordForced(kw);
                assertEquals(kw, f.keyword(),
                        "前置条件不成立：关键词没换成待测值，本用例等于什么都没测");
                String text = DatasetBuilderService.filterJson(f);
                CohortFilter back = CohortFilterParser.parse(text);
                assertEquals(kw, back.keyword(),
                        "关键词「" + kw + "」往返后变了。文本：" + text);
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

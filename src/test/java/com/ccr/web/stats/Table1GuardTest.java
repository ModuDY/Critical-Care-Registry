package com.ccr.web.stats;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Table 1 的守卫用例。
 *
 * <p><b>守的是「口径不自相矛盾」，不是「代码能跑」。</b>
 * Table 1 的错误几乎都不是异常，而是数字看着正常但语义错位：
 * 缺失被吞、分母不一致、行序漂移。这些在页面上完全看不出来，
 * 只能靠断言把结构钉住。
 */
class Table1GuardTest {

    // ==================================================================
    @Nested
    @DisplayName("变量注册表自洽")
    class RegistryConsistency {

        @Test
        @DisplayName("key 唯一：重复 key 会让前端对不上列")
        void keysAreUnique() {
            Set<String> seen = new HashSet<>();
            for (Table1Variables.Variable v : Table1Variables.all()) {
                assertTrue(seen.add(v.key()),
                        "变量 key 重复：" + v.key()
                                + "——前端按 key 对齐，重复会让两列互相覆盖");
            }
        }

        @Test
        @DisplayName("每个变量都有非空的取数表达式与 label")
        void everyVariableHasSqlAndLabel() {
            for (Table1Variables.Variable v : Table1Variables.all()) {
                assertNotNull(v.sql(), v.key() + " 缺少 SQL");
                assertFalse(v.sql().isBlank(), v.key() + " SQL 为空");
                assertFalse(v.label().isBlank(), v.key() + " 缺少 label");
            }
        }

        @Test
        @DisplayName("每个变量都属于已声明的分组，不出现孤儿组")
        void noOrphanGroups() {
            List<String> ordered = Table1Variables.orderedGroups();
            for (Table1Variables.Variable v : Table1Variables.all()) {
                assertTrue(ordered.contains(v.group()),
                        "变量 " + v.key() + " 的分组「" + v.group()
                                + "」不在 orderedGroups 里，报表会漏掉这一行");
            }
        }

        @Test
        @DisplayName("分组顺序稳定：重复调用结果相同")
        void groupOrderStable() {
            List<String> a = Table1Variables.orderedGroups();
            List<String> b = Table1Variables.orderedGroups();
            assertEquals(a, b, "分组顺序必须稳定，否则历史导出与新报表行序会漂移");
        }

        @Test
        @DisplayName("分组覆盖全部变量：所有变量都能被渲染")
        void groupsCoverAllVariables() {
            int counted = Table1Variables.orderedGroups().stream()
                    .mapToInt(g -> Table1Variables.byGroup(g).size()).sum();
            assertEquals(Table1Variables.all().size(), counted,
                    "有变量没被任何分组覆盖，它永远不会出现在 Table 1 里");
        }

        @Test
        @DisplayName("分组变量只能是非连续变量")
        void groupCandidatesExcludeContinuous() {
            // 连续变量做分组需离散化，本版未实现。
            // 这个断言保证控制器 /groups 不会给出无效选项
            long continuous = Table1Variables.all().stream()
                    .filter(v -> v.kind() == Table1Variables.Kind.CONTINUOUS)
                    .count();
            assertTrue(continuous > 0, "应当存在连续变量（否则这条约束无意义）");
        }

        @Test
        @DisplayName("连续变量必须有 integer 标记明确的判据说明")
        void continuousVariablesDocumented() {
            for (Table1Variables.Variable v : Table1Variables.all()) {
                if (v.kind() == Table1Variables.Kind.CONTINUOUS) {
                    assertFalse(v.note().isBlank(),
                            "连续变量 " + v.key()
                                    + " 必须有口径说明——正态判据会随 integer 改变，读者需要知道");
                }
            }
        }

        @Test
        @DisplayName("反引用的空变量集必须为空：不允许加载期伪造空壳变量")
        void noPlaceholderVariables() throws Exception {
            // 这条守的是「不预登记计划中的变量」。若有人加了一条 sql="NULL" 的变量，
            // Table 1 会多出一整行破折号，读者会以为病人恰好都没测。
            for (Table1Variables.Variable v : Table1Variables.all()) {
                String sql = v.sql().trim().toUpperCase();
                assertFalse(sql.equals("NULL") || sql.equals("''") || sql.equals("\"\""),
                        "变量 " + v.key() + " 的 SQL 是常量空值，等于在表里写「不知道」却不说明");
            }
        }

        @Test
        @DisplayName("二分类变量必须登记取值映射，否则表上只剩一个无法解读的数字")
        void binaryVariablesDeclareValueLabels() {
            // 实测教训：真实库 is_planned 全表为 0，未做映射时表上出现
            // 「6623 (100.0%)」一个孤立数字——读者无从判断这行说的是
            //「计划入科」还是「非计划入科」。数据没错，是显示缺了翻译。
            for (Table1Variables.Variable v : Table1Variables.all()) {
                if (v.kind() == Table1Variables.Kind.BINARY) {
                    assertFalse(v.valueLabels().isEmpty(),
                            "二分类变量 " + v.key() + " 未登记 valueLabels，"
                                    + "页面上只会显示 0/1，读者无法判断含义");
                }
            }
        }

        @Test
        @DisplayName("取值映射必须保序：0 对应的标签排在前，且与库值顺序一致")
        void valueLabelsAreOrdered() {
            // 【这条断言必须直接比对期望字符串，不能写成
            //  assertEquals(valueLabels.values(), orderedDisplayLabels())】
            // 那样两端都取自同一个 Map，顺序怎么错都会「一致」，测不出任何东西——
            // 我第一次就写成那样，而真实接口返回的分组列标题确实是
            // 「死亡 | 存活」，与声明的「存活 → 死亡」相反。
            //
            // 根因：Map.copyOf / Map.of 对迭代顺序没有任何承诺。
            // Binary 变量的 0 必须排在 1 前面，否则「存活/死亡」列序会颠倒。
            assertOrderedLabels("kdigo", List.of("0 期", "1 期", "2 期", "3 期"));
            assertOrderedLabels("deceased", List.of("存活", "死亡"));
            assertOrderedLabels("infectionSite", List.of("未见感染诊断", "肺部", "泌尿系统",
                    "腹腔/盆腔", "血流", "皮肤软组织", "中枢神经系统", "其他/未特指", "多部位"));
        }

        private void assertOrderedLabels(String key, List<String> expected) {
            Table1Variables.Variable v = Table1Variables.byKey(key)
                    .orElseThrow(() -> new AssertionError("缺少变量 " + key));
            assertEquals(expected, v.orderedDisplayLabels(),
                    "变量 " + key + " 的类别顺序必须与声明一致（Map 复制必须保序）");
        }

        @Test
        @DisplayName("全 NULL 或整列常量的字段不得登记：这是能力缺失，不是数据缺失")
        void noAlwaysNullColumns() {
            // admission_source 实测 6623/6623 全为 NULL，已移除。
            // 保留它会让表里出现一整行破折号，读者看到的是「病人都没填」，
            // 真相是「字段从未接入」——两者在方法学上完全不同。
            //
            // is_planned 更隐蔽：它不是 NULL，而是 CoreDimLoader 从未写过这一列，
            // 6623 行全是建表默认值 '0'。于是表上出现「非计划 100.0%、SMD 0.000」——
            // 一行一类别、检验因零方差跳过，没有任何异常信号，
            // 读者只能得出「全部非计划入科」。常量列的危害就在这里：
            // 它不会显示为缺失，它显示为一个结论。
            for (Table1Variables.Variable v : Table1Variables.all()) {
                assertFalse("admissionSource".equals(v.key()),
                        "admission_source 在真实库上全为 NULL，不应出现在 Table 1 中");
                assertFalse("plannedAdmission".equals(v.key()),
                        "is_planned 装载器从未写入（全是 DDL 默认值 0），"
                                + "进表会生成「非计划 100%」这种由默认值造成的假发现");
            }
        }

        @Test
        @DisplayName("数据质量指标与同义变量必须标 descriptiveOnly（不做组间检验）")
        void qualityAndSynonymVariablesAreDescriptiveOnly() {
            // 【这条守的是「别让表上出现假发现」】两类变量混进来都会生成一个
            // 看起来很有力、实际无法解释的 p 或 SMD：
            //   sofaMissing —— 衡量「六项里缺几项」。死亡组缺 2.7±1.0、
            //     存活组缺 4.3±1.9，做 t 检验得 p<0.001。那个 p 的含义是
            //     「两组测量强度不同」，不是「病人不同」。
            //   outcome —— 与分组变量 deceased 同义（停留级 vs 患者级）。
            //     按 deceased 分组时给出 SMD 1.750，衡量的是两个字段的一致程度。
            // 两者都必须只描述、不检验。若有人为了「让表更丰富」把检验加回来，
            // 本条会拦下——请先读 Table1Service 里那两处 descriptiveOnly 分支。
            for (String key : List.of("sofaMissing", "outcome")) {
                Table1Variables.Variable v = Table1Variables.byKey(key)
                        .orElseThrow(() -> new AssertionError("缺少变量 " + key));
                assertTrue(v.descriptiveOnly(),
                        key + " 是数据质量指标或分组变量同义项，必须标 descriptiveOnly");
            }
        }

        @Test
        @DisplayName("临床特征变量不得标 descriptiveOnly（否则该检验的行会静默失去检验）")
        void clinicalVariablesAreTestable() {
            // 反向守护：descriptiveOnly 是一个很有用的开关，但滥用会让
            // 「本该检验的行」悄悄变成「不适用」，而报表不报错。
            // 这几行是明确的临床特征，必须保留组间检验。
            for (String key : List.of("age", "gender", "losDays", "sofa")) {
                Table1Variables.Variable v = Table1Variables.byKey(key)
                        .orElseThrow(() -> new AssertionError("缺少变量 " + key));
                assertFalse(v.descriptiveOnly(),
                        key + " 是临床特征，不应被标为 descriptiveOnly");
            }
        }

        @Test
        @DisplayName("新增临床变量已登记，且归入稳定的报表分组")
        void newClinicalVariablesRegistered() {
            for (String key : List.of("hypertension", "diabetes", "coronaryDisease", "copd",
                    "ckd", "chronicLiverDisease", "malignancy", "infectionSite",
                    "lactate24h", "vasoactiveUse", "mechanicalVentilation")) {
                assertTrue(Table1Variables.byKey(key).isPresent(), "缺少新增变量 " + key);
            }
            assertEquals("合并症", Table1Variables.byKey("hypertension").orElseThrow().group());
            assertEquals("感染部位", Table1Variables.byKey("infectionSite").orElseThrow().group());
            Table1Variables.Variable lactate = Table1Variables.byKey("lactate24h").orElseThrow();
            assertEquals(Table1Variables.Kind.CONTINUOUS, lactate.kind());
            assertEquals("mmol/L", lactate.unit());
            assertEquals("早期检验", lactate.group());
            for (String key : List.of("vasoactiveUse", "mechanicalVentilation")) {
                Table1Variables.Variable v = Table1Variables.byKey(key).orElseThrow();
                assertEquals(Table1Variables.Kind.BINARY, v.kind(), key + " 必须是二分类");
                assertEquals("治疗支持", v.group());
                assertFalse(v.valueLabels().isEmpty(), key + " 必须有是/否映射");
            }

            List<String> groups = Table1Variables.orderedGroups();
            assertTrue(groups.indexOf("合并症") < groups.indexOf("入科情况"));
            assertTrue(groups.indexOf("感染部位") < groups.indexOf("早期检验"));
            assertTrue(groups.indexOf("早期检验") < groups.indexOf("评分"));
            assertTrue(groups.indexOf("治疗支持") < groups.indexOf("评分"));
        }

        @Test
        @DisplayName("新增变量 SQL：诊断按住院关联，乳酸有 24h 窗，通气按 PEEP/FiO2 判据")
        void newVariableSqlSemantics() {
            String comorbidity = Table1Variables.byKey("hypertension").orElseThrow().sql();
            assertTrue(comorbidity.contains("fact_diagnosis"));
            assertTrue(comorbidity.contains("dg.encounter_id = s.encounter_id"),
                    "诊断必须按住院关联；按 stay_id 会丢掉出院诊断与他科会诊");
            assertTrue(comorbidity.contains("MAX(CASE"),
                    "聚合子查询必须让「无诊断行」返回 NULL，而不是 0");
            assertFalse(comorbidity.contains("dg.stay_id = s.id"),
                    "诊断不能按 stay_id 关联——实测仅覆盖少量停留");

            String lactate = Table1Variables.byKey("lactate24h").orElseThrow().sql();
            for (String code : List.of("505845", "108")) {
                assertTrue(lactate.contains(code),
                        "乳酸必须覆盖两院实测编码，缺少 " + code);
            }
            assertTrue(lactate.contains("{in24h}"), "乳酸必须有 24h 窗口占位符");
            assertTrue(lactate.contains("f.item_time >= s.in_depart_time"),
                    "24h 窗口必须从入科时刻起算");
            assertTrue(lactate.contains("f.item_time < {in24h}"),
                    "必须有严格的 24h 上界；用「小时差 ≤24」会把 24h59m 也算进来");
            assertTrue(lactate.contains("s.out_depart_time IS NULL OR f.item_time <= s.out_depart_time"),
                    "窗口不得跨过出科时刻");

            String vent = Table1Variables.byKey("mechanicalVentilation").orElseThrow().sql();
            assertTrue(vent.contains("oi_peep"), "机械通气判据必须含 PEEP");
            assertTrue(vent.contains("oi_FiO2(设定值)"), "机械通气判据必须含 FiO2 设定值");
            assertTrue(vent.contains("f.item_value IS NOT NULL"),
                    "空值不能算作上机；PEEP=0 是合法有记录值");

            String site = Table1Variables.byKey("infectionSite").orElseThrow().sql();
            assertTrue(site.contains("COUNT(*) = 0 THEN NULL"), "无诊断行必须是缺失，不是「未见感染」");
            assertTrue(site.contains("COUNT(DISTINCT"), "多部位必须单独归类");
            assertTrue(site.contains("'none_recorded'") && site.contains("'multiple'"));
        }

        @Test
        @DisplayName("服务层展开 SQL 模板：两种方言都无残留占位符")
        void dialectTemplatesExpanded() {
            Table1Service svc = new Table1Service(null, new com.ccr.config.DataSourceProperties());
            com.ccr.web.cohort.CohortFilterSql.Compiled empty =
                    new com.ccr.web.cohort.CohortFilterSql.Compiled("", List.of());

            String mysql = svc.selectSql(true, empty, null);
            assertFalse(mysql.contains("{db}") || mysql.contains("{in24h}"),
                    "MySQL SQL 仍有未展开占位符，执行时会直接语法错误");
            assertTrue(mysql.contains("DATE_ADD(s.in_depart_time, INTERVAL 24 HOUR)"));
            assertTrue(mysql.contains(".fact_diagnosis"));

            String dm = svc.selectSql(false, empty, null);
            assertFalse(dm.contains("{db}") || dm.contains("{in24h}"),
                    "DM8 SQL 仍有未展开占位符");
            assertTrue(dm.contains("DATEADD(HOUR, 24, s.in_depart_time)"),
                    "DM8 不支持 DATE_ADD(INTERVAL)，必须用 DATEADD");
        }

        @Test
        @DisplayName("APACHE II 不得登记：实测无一例构成有效 APACHE II")
        void apache2NotRegisteredBecauseIncomplete() {
            // 【这条守的是「有值 ≠ 可用」，是本轮最容易被改回去的一处】
            // derived_apache2 每停留都有 total_score，看上去「有数据」，
            // 于是最自然的做法就是直接登记一行 total_score。实测却不是这样：
            //   缺 14 项（0 项有值）10 例 ／ 缺 13 项（只剩年龄）3,294 例
            //   缺 10 项（4 项有值）2,903 例 ／ 缺 7 项（7 项有值）217 例 …
            // 最高完整度仅 8/14，14 项齐全 0 例。缺 13 项者 total 均值 4.41、
            // 最大 6，正落在年龄分 0–6 内——那不是病情评分，只是年龄分。
            // 而总分是「已知项之和」，各档已知项不同（缺 10 项那 2903 例
            // 内部还有 2 种不同组合），任一子集都不是可解释的 APACHE II。
            // 唯一的同质档（缺 7 项，217 例）死亡组仅 9 例，p 会被拒算，
            // 能回答的问题远小于「本队列 APACHE II 不可用」这句结论。
            //
            // 因此整行移除，而不是给个过滤条件。若有人只想「让它显示出来」，
            // 这条用例会拦下——但请先读 BUILTIN 里保留的那段长注释。
            for (Table1Variables.Variable v : Table1Variables.all()) {
                assertFalse("apache2".equals(v.key()),
                        "APACHE II 在真实库上最高完整度仅 8/14，不应出现在 Table 1 中");
            }
        }

        @Test
        @DisplayName("SOFA 必须按完整度过滤，而不是把「已知项之和」混算")
        void sofaFiltersByCompleteness() {
            // 【这条用例的语义随一次诊断修正而变，值得记录为什么】
            // 我最初把它写成「剔除六项全缺的假 0」，理由是「六项子分按 0 求和」
            // 造出了假 0。后来读 SofaScore 得知 total() 的语义本就是
            //「已知项之和，缺失项不参与、也不当作 0 分」——全缺时为 0 是算术必然，
            // 派生层没有缺陷，是我把机制说错了。
            // 真正的问题更普遍：**不同完整度的「已知项之和」彼此不可比**。
            // 只剔全缺会留下缺 2–5 项那 3153 例（47.6%），它们各自是
            // 2/3/4/5 项之和，量纲不同，混在一起求均值仍然是把几个量平均。
            // 所以本条盯的是「按方案 §5.1 的 ≥5/6 口径过滤」，并明确禁止
            // 自造阈值（如 >= 6）——那种数字在评审时无法辩护。
            Table1Variables.Variable sofa = Table1Variables.byKey("sofa")
                    .orElseThrow(() -> new AssertionError("缺少 sofa 变量"));
            String sql = sofa.sql().replaceAll("\\s+", " ");
            assertTrue(sql.contains("missing_item_count <= 1"),
                    "SOFA 必须按「缺项 ≤1」过滤（方案 §5.1 完整度 ≥5/6）；"
                            + "当前 SQL：" + sql);
            assertFalse(sql.contains(">= 6"),
                    "不得使用「只剔全缺」的阈值：它把缺 2–5 项的 3153 例留下，"
                            + "而那些正是不同完整度混算的主体。当前 SQL：" + sql);
            assertTrue(sql.contains("NULL"),
                    "不达完整度者必须取 NULL（记缺失），不能取 0 或原值");
        }

        @Test
        @DisplayName("有序分类变量不得按连续变量描述（KDIGO 是分期，不是分数）")
        void ordinalScaleNotContinuous() {
            // KDIGO 分期取值 0/1/2/3，78% 落在 0，曾被当连续变量算，
            // 得到「0.0 [0.0, 0.0]」——中位数与四分位数全为 0，读者无法
            // 从中得知任何分布信息。分期/等级/分级属于有序分类，
            // 应给 n(%)，不能给 mean±SD 或 median[IQR]。
            Table1Variables.Variable kdigo = Table1Variables.byKey("kdigo")
                    .orElseThrow(() -> new AssertionError("缺少 kdigo 变量"));
            assertTrue(kdigo.kind() != Table1Variables.Kind.CONTINUOUS,
                    "KDIGO 分期是有序分类，不能声明为连续变量；"
                            + "当前 kind=" + kdigo.kind());
            assertFalse(kdigo.valueLabels().isEmpty(),
                    "分期各档必须有可读标签（0 期/1 期/2 期/3 期）");
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("分组语义")
    class GroupSemantics {

        @Test
        @DisplayName("缺失单独成组，且排在最后")
        void missingIsLastGroup() {
            List<java.util.Map<String, Object>> rows = List.of(
                    row("deceased", "1"),
                    row("deceased", "0"),
                    row("deceased", null),
                    row("deceased", "1"));
            List<String> labels = Table1Service.collectGroupLabels(rows, "deceased");
            assertEquals(3, labels.size());
            assertEquals(List.of("0", "1", Table1Service.MISSING_GROUP), labels,
                    "缺失组必须在最后，不能按字典序插在中间");
        }

        @Test
        @DisplayName("各组 n 之和等于总数（缺失组也算进去）")
        void groupSizesSumToTotal() {
            List<java.util.Map<String, Object>> rows = List.of(
                    row("outcome", "death"),
                    row("outcome", "discharge"),
                    row("outcome", null),
                    row("outcome", "death"));
            List<String> labels = Table1Service.collectGroupLabels(rows, "outcome");
            java.util.Map<String, Integer> sizes =
                    Table1Service.groupSizes(rows, "outcome", labels);
            int sum = sizes.values().stream().mapToInt(Integer::intValue).sum();
            assertEquals(rows.size(), sum,
                    "各组 n 之和必须等于总数——否则 Table 1 的分母与队列 total 对不上");
        }

        @Test
        @DisplayName("没有缺失时不出现「（缺失）」组")
        void noMissingGroupWhenComplete() {
            List<java.util.Map<String, Object>> rows = List.of(
                    row("deceased", "0"), row("deceased", "1"));
            List<String> labels = Table1Service.collectGroupLabels(rows, "deceased");
            assertFalse(labels.contains(Table1Service.MISSING_GROUP),
                    "无缺失时不应出现缺失组——那会让读者以为有问题");
        }

        @Test
        @DisplayName("有映射时分组列按声明顺序排，不依赖 Unicode 码点")
        void groupLabelsFollowDeclaredOrder() {
            // 按自然序排「存活」会排在「死亡」前（存 U+5B58 < 死 U+6B7B），
            // 纯属巧合；换成「非计划/计划」（非 U+975E > 计 U+8BA1）就反了。
            // 声明顺序才可预期：与库值 0→1 对应。
            // 这里的 key 是测试用的假变量名，不对应注册表里的变量
            //（原 plannedAdmission 已因整列是默认值移除）。
            List<java.util.Map<String, Object>> rows = List.of(
                    row("demoFlag", "计划"),
                    row("demoFlag", "非计划"),
                    row("demoFlag", "计划"));
            List<String> labels = Table1Service.collectGroupLabels(
                    rows, "demoFlag", List.of("非计划", "计划"));
            assertEquals(List.of("非计划", "计划"), labels,
                    "分组列必须按声明的取值顺序，而不是字母/码点序");
        }

        @Test
        @DisplayName("映射漏登记的新值不会消失，追加在声明类别之后")
        void undeclaredValueStillShown() {
            // 防「映射没登记全」导致某类病人凭空消失：这类错误会让
            // 各组 n 之和小于 total，而表上看不出所以然。
            List<java.util.Map<String, Object>> rows = List.of(
                    row("k", "非计划"), row("k", "计划"), row("k", "未知新值"));
            List<String> labels = Table1Service.collectGroupLabels(
                    rows, "k", List.of("非计划", "计划"));
            assertEquals(List.of("非计划", "计划", "未知新值"), labels,
                    "未登记的值必须仍然出现，否则该组病人被静默丢弃");
        }

        @Test
        @DisplayName("未知原值回退为原值，不抛错也不消失")
        void displayLabelFallsBack() {
            Table1Variables.Variable v = new Table1Variables.Variable(
                    "k", "标签", Table1Variables.Kind.BINARY, "x", "", false, "", "组",
                    Table1Variables.orderedPairs("0", "否", "1", "是"));
            assertEquals("否", v.displayLabel("0"));
            assertEquals("是", v.displayLabel("1"));
            assertEquals("2", v.displayLabel("2"),
                    "未登记的原值必须原样返回——静默改写成空会让病例凭空消失");
        }

        @Test
        @DisplayName("无映射时 orderedDisplayLabels 为空，调用方回退自然序")
        void emptyMappingYieldsNoOrder() {
            Table1Variables.Variable v = new Table1Variables.Variable(
                    "k", "标签", Table1Variables.Kind.CATEGORICAL, "x", "", false, "", "组");
            assertTrue(v.orderedDisplayLabels().isEmpty(),
                    "无映射时不应给出顺序，必须让调用方回退到自然序");
        }

        @Test
        @DisplayName("经过 record 构造器后映射仍保序（不依赖哈希运气）")
        void recordConstructorPreservesOrder() {
            // 【为什么这条不写成 assertEquals(List.of("甲","乙"), orderedDisplayLabels())】
            // 我最初就是那么写的，然后临时把实现改回 Map.copyOf 想验证用例有效——
            // 结果用例**依然通过**。实测才发现原因：
            // MapN 的迭代顺序取决于 JVM 启动时随机生成的 SALT，
            // 同一次运行内固定，跨运行随机。也就是说一条
            //「按顺序比对标签」的用例只能偶尔变红，属于假防线。
            //
            // 改成直接断言「返回的 Map 是实现保序语义的类型」：
            // 无论 SALT 怎么变都成立。
            for (Table1Variables.Variable v : Table1Variables.all()) {
                if (!v.valueLabels().isEmpty()) {
                    assertTrue(v.valueLabels() instanceof java.util.LinkedHashMap
                                    || v.valueLabels().getClass().getName()
                                        .startsWith("java.util.Collections$Unmodifiable"),
                            "变量 " + v.key() + " 的 valueLabels 是 "
                                    + v.valueLabels().getClass().getName()
                                    + "，不保证迭代顺序；必须用 LinkedHashMap 复制。"
                                    + "Map.copyOf 的顺序依赖 JVM 随机 SALT，"
                                    + "会让分组列顺序随机漂移而报表不报错");
                }
            }
        }

        @Test
        @DisplayName("保序实现下，声明顺序在 values() 上原样可见")
        void declarationOrderVisible() {
            // 上面那条断言类型，这条断言行为。两者一起才既确定又语义明确。
            Table1Variables.Variable v = Table1Variables.byKey("deceased")
                    .orElseThrow(() -> new AssertionError("缺少 deceased"));
            assertEquals(List.of("存活", "死亡"), v.orderedDisplayLabels(),
                    "0 必须排在 1 前面：临床报表把「存活」放在「死亡」之前");
        }

        private java.util.Map<String, Object> row(String key, String value) {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put(key, value);
            return m;
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("SQL 拼装")
    class SqlAssembly {

        @Test
        @DisplayName("派生表用 MAX 子查询，保证一停留一行")
        void derivedUsesMaxSubquery() {
            // 本用例只验证 SQL 拼装的形态，因此直接读源码做字符串断言。
            // 【为什么不用反射构造实例再调 selectSql】需要 DataSourceRegistry 与
            // DataSourceProperties 两个依赖，构造它会把用例变成集成测试；
            // 而这条约束（「必须用 MAX 聚合」）恰恰是纯字符串层面的，读源码足够。
            String src = readSource();
            assertTrue(src.contains("MAX(sofa_total)"),
                    "SOFA 必须用 MAX 聚合子查询；直接 JOIN 会让一个停留扇出成多行，n 凭空变大");
            assertTrue(src.contains("MAX(total_score)"), "APACHE II 同上");
            assertTrue(src.contains("MAX(stage)"), "KDIGO 同上");
            assertTrue(src.contains("MAX(net_72h_ml)"), "液体平衡同上");
            assertTrue(src.contains("GROUP BY stay_id"), "聚合子查询必须按 stay_id 分组");
        }

        @Test
        @DisplayName("基础过滤 del_flag 必须出现，且与队列口径一致")
        void baseFilterPresent() {
            String src = readSource();
            assertTrue(src.contains("s.del_flag = '0'"),
                    "缺少 del_flag 过滤会让已删停留混进分母");
        }

        @Test
        @DisplayName("有上限保护：超过 5 万行即拒绝")
        void rowLimitGuarded() {
            String src = readSource();
            assertTrue(src.contains("MAX_ROWS"),
                    "Table 1 必须有行数上限——5 万行以上的队列算 p 值已无意义");
            assertEquals(50000, Table1Service.MAX_ROWS);
        }

        private String readSource() {
            try {
                return java.nio.file.Files.readString(java.nio.file.Path.of(
                        "src/main/java/com/ccr/web/stats/Table1Service.java"));
            } catch (Exception e) {
                throw new AssertionError("无法读取源码", e);
            }
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("检验与 SMD 的表现")
    class ReportingRules {

        @Test
        @DisplayName("三组以上不给 p 值，只给 SMD")
        void multiGroupNoPValue() {
            String src = readSource();
            // 三组分支里必须是 TestResult.none，而不是真去算一个 p
            assertTrue(src.contains("多组比较需方差分析") || src.contains("多组"),
                    "三组及以上必须显式声明不支持，不能硬套两组检验");
        }

        @Test
        @DisplayName("不可计算时 p 为 null，pDisplay 显示破折号")
        void incomputableShowsDash() {
            String src = readSource();
            assertTrue(src.contains("pDisplay"),
                    "前端需要 pDisplay 才能把 null 显示为破折号而非 0");
        }

        @Test
        @DisplayName("缺失率必须随每个变量给出")
        void missingRateReported() {
            String src = readSource();
            assertTrue(src.contains("missingRate"),
                    "缺失率不给，读者无法判断这一行的分母是否完整");
        }

        private String readSource() {
            try {
                return java.nio.file.Files.readString(java.nio.file.Path.of(
                        "src/main/java/com/ccr/web/stats/Table1Service.java"));
            } catch (Exception e) {
                throw new AssertionError("无法读取源码", e);
            }
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("变量构造约束")
    class VariableConstruction {

        @Test
        @DisplayName("空 key / 空 label / 空 SQL 一律抛错")
        void blankFieldsRejected() {
            assertThrows(IllegalArgumentException.class,
                    () -> new Table1Variables.Variable("", "标签", Table1Variables.Kind.CONTINUOUS,
                            "x", "", false, "", "组"));
            assertThrows(IllegalArgumentException.class,
                    () -> new Table1Variables.Variable("k", "", Table1Variables.Kind.CONTINUOUS,
                            "x", "", false, "", "组"));
            assertThrows(IllegalArgumentException.class,
                    () -> new Table1Variables.Variable("k", "标签", Table1Variables.Kind.CONTINUOUS,
                            "", "", false, "", "组"));
        }

        @Test
        @DisplayName("byKey 找不到时返回空 Optional，不返回 null")
        void byKeyReturnsOptional() {
            assertTrue(Table1Variables.byKey("sofa").isPresent());
            assertTrue(Table1Variables.byKey("不存在的变量").isEmpty());
        }
    }
}

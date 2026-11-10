package com.ccr.web.cohort;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 队列筛选条件的解析与 SQL 编译守护（T5.2）。
 *
 * <p><b>这组用例守的是「静默丢失」和「注入」两类问题，两者都不会报错：</b>
 * <ul>
 *   <li><b>静默丢失</b>：用户填了 6 个条件，系统悄悄只用 4 个。
 *       查询照样返回结果，用户看不出少了什么——所有队列结论都不可信，
 *       且没有任何迹象可追。</li>
 *   <li><b>注入</b>：某个值被拼进 SQL 字符串。它可能一直不触发，
 *       直到某天有人传了一个带引号的关键词。</li>
 * </ul>
 *
 * <p><b>为什么逐条测而不跑数据库：</b>这两类问题的表现都是「SQL 执行成功、
 * 结果略少」或「一直正常，直到某个输入」。连库抽查几行完全看不出来，
 * 只能把生成结果钉死在断言里。
 */
class CohortFilterTest {

    // ---------- 解析：合法输入 ----------

    @Test
    @DisplayName("空输入等于不筛选，而不是筛出 0 条")
    void emptyMeansNoFilter() {
        assertTrue(CohortFilterParser.parse(null).isEmpty());
        assertTrue(CohortFilterParser.parse("").isEmpty());
        assertTrue(CohortFilterParser.parse("   ").isEmpty());
        assertTrue(CohortFilterParser.parse("{}").isEmpty());
        assertTrue(CohortFilterParser.parse("null").isEmpty());

        // 这条是关键：空条件若被当成「条件为假」，用户会看到「没有匹配记录」，
        // 而实际是全库都在。两者在界面上长得一模一样。
        assertEquals("inDepart", CohortFilterParser.parse(null).sortBy());
        assertTrue(CohortFilterParser.parse(null).sortDesc());
    }

    @Test
    @DisplayName("完整条件应逐项解析，一项都不能丢")
    void parsesAllFields() {
        CohortFilter f = CohortFilterParser.parse("""
                {"keyword":"184600","ageMin":18,"ageMax":65,
                 "genders":["男","2"],
                 "sofaMin":2,"sofaMax":12,
                 "apache2Min":10,"apache2Max":40,
                 "kdigoMin":1,"kdigoMax":3,
                 "inDepartFrom":"2026-01-01","inDepartTo":"2026-06-30",
                 "losDaysMin":1.5,"losDaysMax":30,
                 "onlyDeceased":true,"sortBy":"sofa","sortDesc":false}
                """);
        assertEquals("184600", f.keyword());
        assertEquals(18, f.ageMin());
        assertEquals(65, f.ageMax());
        // 性别归一化：2 应变成「女」，且不能重复计入
        assertEquals(java.util.Set.of("男", "女"), f.genders());
        assertEquals(2.0, f.sofaMin());
        assertEquals(12.0, f.sofaMax());
        assertEquals(10.0, f.apache2Min());
        assertEquals(40.0, f.apache2Max());
        assertEquals(1, f.kdigoMin());
        assertEquals(3, f.kdigoMax());
        assertEquals("2026-01-01", f.inDepartFrom());
        assertEquals("2026-06-30", f.inDepartTo());
        assertEquals(1.5, f.losDaysMin());
        assertEquals(30.0, f.losDaysMax());
        assertTrue(f.onlyDeceased());
        assertEquals("sofa", f.sortBy());
        assertFalse(f.sortDesc());
        assertFalse(f.isEmpty());
    }

    @Test
    @DisplayName("字符串形态的数字应被接受——表单控件天然给字符串")
    void acceptsNumericStrings() {
        CohortFilter f = CohortFilterParser.parse(
                "{\"ageMin\":\"18\",\"sofaMin\":\"2.5\"}");
        assertEquals(18, f.ageMin());
        assertEquals(2.5, f.sofaMin());
    }

    @Test
    @DisplayName("回显必须列出每个生效条件，缺一项用户就发现不了条件被吃掉")
    void describeCoversEachCondition() {
        CohortFilter f = CohortFilterParser.parse(
                "{\"ageMin\":18,\"genders\":[\"女\"],\"sofaMin\":2,\"onlyDeceased\":true}");
        List<String> d = f.describe();
        assertEquals(4, d.size(), "四条条件应各回显一行，实际：" + d);
        assertTrue(d.stream().anyMatch(s -> s.contains("18")));
        assertTrue(d.stream().anyMatch(s -> s.contains("女")));
        assertTrue(d.stream().anyMatch(s -> s.contains("SOFA")));
        assertTrue(d.stream().anyMatch(s -> s.contains("已故")));
    }

    @Test
    @DisplayName("回显只填下限时不得出现「且 ≤不限」")
    void describeSingleSidedDoesNotInventBound() {
        // 回显的意义是让用户核对「系统到底筛了什么」。
        // 只填了下限却回显「≥2 且 ≤不限」，等于多告诉用户一个约束条件，
        // 而这个条件根本没有生效——比少说更危险。
        CohortFilter f = CohortFilterParser.parse("{\"sofaMin\":2,\"losDaysMin\":1}");
        List<String> d = f.describe();

        assertTrue(d.stream().noneMatch(s -> s.contains("不限") && s.contains("且")),
                "单侧条件不应出现「且 … 不限」，实际：" + d);
        assertTrue(d.stream().anyMatch(s -> s.contains("SOFA") && s.contains("≥2")),
                "SOFA 下限应显示为 ≥2，实际：" + d);
    }

    @Test
    @DisplayName("回显数字不得带多余小数位（JSON 数字解析成 Double 会显示 2.0）")
    void describeNumbersHaveNoSpuriousDecimal() {
        // 这些回显会被原样抄进标书与 STROBE 流程图
        CohortFilter f = CohortFilterParser.parse(
                "{\"ageMin\":18,\"sofaMax\":10,\"kdigoMin\":2}");
        List<String> d = f.describe();
        String joined = String.join(" | ", d);

        assertTrue(!joined.contains(".0"), "整数不应显示 .0，实际：" + joined);
        assertTrue(joined.contains("18"), "年龄下限应保留，实际：" + joined);
    }

    @Test
    @DisplayName("回显两侧都有值时仍是完整区间")
    void describeTwoSidedKeepsBothBounds() {
        CohortFilter f = CohortFilterParser.parse("{\"ageMin\":18,\"ageMax\":80}");
        List<String> d = f.describe();
        assertTrue(d.stream().anyMatch(s -> s.contains("18") && s.contains("80")),
                "双边界限必须两个都显示，实际：" + d);
    }

    // ---------- 解析：非法输入必须报错，不得静默忽略 ----------

    @Test
    @DisplayName("未知字段必须报错——否则前端改名后后端会「成功」返回未筛选结果")
    void rejectsUnknownField() {
        var e = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"ageMinimum\":18}"));
        assertTrue(e.getMessage().contains("ageMinimum"), "必须点名是哪个字段");
        assertTrue(e.getMessage().contains("ageMin"), "并应列出可用字段名");
    }

    @Test
    @DisplayName("类型错误必须报错并指出实际值")
    void rejectsWrongType() {
        var e = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"ageMin\":\"abc\"}"));
        assertTrue(e.getMessage().contains("ageMin"));
        assertTrue(e.getMessage().contains("abc"));
    }

    @Test
    @DisplayName("取值越界必须报错——超范围的值查出来必然为空，不如直说")
    void rejectsOutOfRange() {
        // 年龄
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"ageMin\":-1}"));
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"ageMax\":200}"));
        // SOFA 满分 24
        var sofa = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"sofaMin\":30}"));
        assertTrue(sofa.getMessage().contains("24"), "应告知满分是 24");
        // KDIGO 只有 0–3
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"kdigoMax\":5}"));
        // APACHE II 满分 71
        var ap = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"apache2Max\":100}"));
        assertTrue(ap.getMessage().contains("71"));
    }

    @Test
    @DisplayName("上下限颠倒必须报错，不能替用户交换")
    void rejectsInvertedRange() {
        var e = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"ageMin\":65,\"ageMax\":18}"));
        assertTrue(e.getMessage().contains("大于上限"),
                "静默交换等于替用户改条件，实际：" + e.getMessage());
    }

    @Test
    @DisplayName("不支持的排序字段必须报错，不得回退到默认排序")
    void rejectsUnknownSort() {
        var e = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"sortBy\":\"patientName\"}"));
        assertTrue(e.getMessage().contains("patientName"));
        assertTrue(e.getMessage().contains("sofa"), "应列出可用排序字段");
    }

    @Test
    @DisplayName("非法性别必须报错，不能当成「其他」放行")
    void rejectsUnknownGender() {
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"genders\":[\"未知\"]}"));
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"genders\":\"男\"}"), "应为数组");
    }

    @Test
    @DisplayName("非法日期必须报错，包括 2 月 30 日这种「格式对但不存在」的值")
    void rejectsInvalidDate() {
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"inDepartFrom\":\"2026/01/01\"}"));
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"inDepartFrom\":\"2026-02-30\"}"));
    }

    @Test
    @DisplayName("日期区间颠倒必须报错")
    void rejectsInvertedDateRange() {
        var e = assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse(
                        "{\"inDepartFrom\":\"2026-06-30\",\"inDepartTo\":\"2026-01-01\"}"));
        assertTrue(e.getMessage().contains("晚于"));
    }

    @Test
    @DisplayName("NaN / Infinity 必须在解析层拒绝，不能留到驱动层")
    void rejectsNonFinite() {
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"sofaMin\":\"NaN\"}"));
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("{\"sofaMin\":\"Infinity\"}"));
    }

    @Test
    @DisplayName("非对象 JSON 必须报错")
    void rejectsNonObject() {
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("[1,2,3]"));
        assertThrows(CohortFilterParser.InvalidFilterException.class,
                () -> CohortFilterParser.parse("not json"));
    }

    // ---------- SQL 编译 ----------

    @Test
    @DisplayName("空条件不产生任何 WHERE 片段")
    void emptyFilterCompilesToNothing() {
        CohortFilterSql.Compiled c = CohortFilterSql.compile(
                CohortFilter.empty(), "zing_ccr_db_prod", true);
        assertFalse(c.hasWhere());
        assertTrue(c.params().isEmpty());
    }

    @Test
    @DisplayName("所有用户输入都必须进参数列表，SQL 文本里不得出现值")
    void valuesNeverAppearInSql() {
        CohortFilter f = CohortFilterParser.parse("""
                {"keyword":"O'Reilly","ageMin":18,"ageMax":65,
                 "genders":["男"],"sofaMin":2,"losDaysMin":1}
                """);
        CohortFilterSql.Compiled c = CohortFilterSql.compile(f, "zing_ccr_db_prod", true);

        // 关键词带单引号：注入攻击最经典的入口
        assertFalse(c.whereClause().contains("O'Reilly"),
                "关键词被拼进了 SQL，注入面存在：" + c.whereClause());
        assertFalse(c.whereClause().contains("18"),
                "年龄被拼进了 SQL：" + c.whereClause());
        assertFalse(c.whereClause().contains("65"));
        // 但参数里必须有它们
        assertTrue(c.params().contains("%O'Reilly%"),
                "关键词应以参数形式绑定，实际参数：" + c.params());
        assertTrue(c.params().contains(18));
        assertTrue(c.params().contains(65));
        assertTrue(c.params().contains(2.0));
        assertTrue(c.params().contains(1.0));
    }

    @Test
    @DisplayName("关键词必须能匹配住院号——医生手上只有这个号")
    void keywordMatchesInHospitalNo() {
        // 这条守的是一个已经发生过的功能性缺陷：搜索框只比对
        // s.patient_id / s.encounter_id，那是本平台的自增代理键，
        // 医生手上既没有、界面上也从未显示。他把住院号打进去永远查不到人，
        // 而页面看起来「有搜索功能」——比没有搜索框更误导。
        CohortFilter f = CohortFilterParser.parse("{\"keyword\":\"300268404\"}");
        CohortFilterSql.Compiled c = CohortFilterSql.compile(f, "zing_ccr_db_prod", true);
        String sql = c.whereClause();

        assertAll(
                () -> assertTrue(sql.contains("dim_encounter"),
                        "关键词条件必须查 dim_encounter，否则医生手里的住院号无处可比：" + sql),
                () -> assertTrue(sql.contains("in_hospital_no"),
                        "必须比对病案号列：" + sql),
                () -> assertTrue(sql.contains("in_hospital_serial_no"),
                        "必须比对住院流水号列（部分院区只用这一列）：" + sql),
                () -> assertTrue(sql.contains("EXISTS"),
                        "必须用 EXISTS 而非 JOIN：dim_encounter 一旦出现重复行，"
                                + "JOIN 会放大结果集，使「共 N 条」与列表条数对不上"),
                () -> assertFalse(sql.contains("300268404"),
                        "住院号不得拼进 SQL：" + sql),
                () -> assertEquals(4, c.params().stream()
                                .filter("%300268404%"::equals).count(),
                        "住院号要参与两列比较，加上原有的两处代理键，共 4 个同值参数；"
                                + "少一个就有一列永远不比，实际：" + c.params()));
    }

    @Test
    @DisplayName("占位符个数必须与参数个数完全一致——错位会让条件绑到别的列上")
    void placeholderCountMatchesParams() {
        CohortFilter f = CohortFilterParser.parse("""
                {"keyword":"x","ageMin":18,"ageMax":65,"sofaMin":2,"sofaMax":12,
                 "inDepartFrom":"2026-01-01","inDepartTo":"2026-06-30",
                 "losDaysMin":1,"losDaysMax":30}
                """);
        CohortFilterSql.Compiled c = CohortFilterSql.compile(f, "zing_ccr_db_prod", true);
        long q = c.whereClause().chars().filter(ch -> ch == '?').count();
        assertEquals(q, c.params().size(),
                "占位符 " + q + " 个但参数 " + c.params().size() + " 个，"
                        + "错位会把条件绑到别的列上，且不报错：" + c.whereClause());
    }

    @Test
    @DisplayName("评分条件用子查询取最值，不能 JOIN——JOIN 会让一个停留扇出成多行")
    void scoresUseSubqueryNotJoin() {
        CohortFilter f = CohortFilterParser.parse("{\"sofaMin\":10}");
        CohortFilterSql.Compiled c = CohortFilterSql.compile(f, "zing_ccr_db_prod", true);
        assertTrue(c.whereClause().contains("SELECT MAX(d.sofa_total)"),
                "应取该停留最重的一次，实际：" + c.whereClause());
        assertTrue(c.whereClause().contains("d.stay_id = s.id"));
        assertFalse(c.whereClause().toUpperCase().contains("JOIN"),
                "派生表条件不得用 JOIN，否则行数翻倍：" + c.whereClause());
    }

    @Test
    @DisplayName("性别条件的常量值必须覆盖源侧两种写法")
    void genderCoversBothRawForms() {
        CohortFilter f = CohortFilterParser.parse("{\"genders\":[\"男\"]}");
        String sql = CohortFilterSql.compile(f, "zing_ccr_db_prod", true).whereClause();
        assertTrue(sql.contains("'1'") && sql.contains("'M'"),
                "源侧性别有 1/2 与 M/F 两套写法，只写一种会漏人：" + sql);
        assertFalse(sql.contains("'2'") || sql.contains("'F'"),
                "选了男就不该把女的原始值也带上：" + sql);
    }

    @Test
    @DisplayName("结束日期用「次日 00:00」做开区间，避免漏掉 23:59:59.5")
    void endDateUsesExclusiveNextDay() {
        CohortFilter f = CohortFilterParser.parse("{\"inDepartTo\":\"2026-06-30\"}");
        String my = CohortFilterSql.compile(f, "zing_ccr_db_prod", true).whereClause();
        assertTrue(my.contains("DATE_ADD(?, INTERVAL 1 DAY)"), my);
        assertTrue(my.contains("<"), "必须是开区间：" + my);

        // DM 侧用 DATEADD，DM8 不支持 MySQL 的 DATE_ADD 写法
        String dm = CohortFilterSql.compile(f, "zing_ccr_db_prod", false).whereClause();
        assertTrue(dm.contains("DATEADD(DAY, 1, ?)"), dm);
    }

    @Test
    @DisplayName("排序必须带确定性 tie-breaker，否则同分时分页结果会漂移")
    void orderByHasTieBreaker() {
        CohortFilter f = CohortFilterParser.parse("{\"sortBy\":\"sofa\",\"sortDesc\":true}");
        String order = CohortFilterSql.orderBy(f, "zing_ccr_db_prod", true);
        assertTrue(order.contains("sofa_total"), order);
        assertTrue(order.contains("s.id ASC"),
                "按评分排序时大量患者同分，没有 tie-breaker 两次查询顺序会变：" + order);
    }

    @Test
    @DisplayName("排序方向应按条件生效")
    void orderDirectionFollowsFilter() {
        CohortFilter asc = CohortFilterParser.parse("{\"sortBy\":\"age\",\"sortDesc\":false}");
        assertTrue(CohortFilterSql.orderBy(asc, "db", true).contains(" ASC"));
        CohortFilter desc = CohortFilterParser.parse("{\"sortBy\":\"age\",\"sortDesc\":true}");
        assertTrue(CohortFilterSql.orderBy(desc, "db", true).contains(" DESC"));
    }

    @Test
    @DisplayName("方言分支都要生成合法函数名，不能只有一侧可用")
    void dialectFunctionsCoverBothSides() {
        // 停留天数：MySQL 用 TIMESTAMPDIFF，DM 用 DATEDIFF
        assertTrue(CohortFilterSql.losDaysExpr(true).contains("TIMESTAMPDIFF"));
        assertTrue(CohortFilterSql.losDaysExpr(false).contains("DATEDIFF(HOUR"));
    }

    // ================================================================
    @Nested
    @DisplayName("用药维度")
    class DrugFilter {

        @Test
        @DisplayName("药名条件必须用 EXISTS，不能用 JOIN——JOIN 会按给药次数放大队列")
        void drugUsesExistsNotJoin() {
            // 一个停留会有多次给药：用万古霉素 12 次，JOIN 就让这个病人出现 12 行，
            // 「共 N 条」变成「共 N 次给药」，队列人数直接失真。
            // EXISTS 只判存在性，一行都不多。
            CohortFilter f = CohortFilterParser.parse("{\"drugKeyword\":\"万古霉素\"}");
            CohortFilterSql.Compiled c =
                    CohortFilterSql.compile(f, "zing_ccr_db_prod", true);
            String sql = c.whereClause();

            assertAll(
                    () -> assertTrue(sql.contains("EXISTS"),
                            "药名条件必须用 EXISTS：" + sql),
                    () -> assertFalse(sql.contains("JOIN"),
                            "不得 JOIN fact_medication：会把队列按给药次数膨胀：" + sql),
                    () -> assertTrue(sql.contains("fact_medication"),
                            "必须查用药事实表：" + sql),
                    () -> assertTrue(sql.contains("m.stay_id = s.id"),
                            "必须按停留关联，否则筛出的是「某医生开过这个药」"
                                    + "而非「这个病人用过」：" + sql),
                    () -> assertFalse(sql.contains("万古霉素"),
                            "药名不得拼进 SQL（注入面）：" + sql),
                    () -> assertTrue(c.params().contains("%万古霉素%"),
                            "药名应以参数形式模糊匹配，实际参数：" + c.params()));
        }

        @Test
        @DisplayName("单个字符的药名关键词必须拒绝——「素」能匹配近千种药")
        void singleCharDrugKeywordRejected() {
            // 查出来的队列等于没筛，而用户会以为筛过了。
            // 这类「看起来生效、实际无效」的条件比报错更危险。
            assertThrows(CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"drugKeyword\":\"素\"}"),
                    "单字符药名关键词应被拒绝");
        }

        @Test
        @DisplayName("只看药名的条件不得被 isEmpty() 判成「没筛选」")
        void drugOnlyFilterIsNotEmpty() {
            // isEmpty() 为真时，某些按空条件短路取全量的路径会绕开这个条件，
            // 结果是「筛了药却返回全部病人」——而且页面看不出异常。
            CohortFilter f = CohortFilterParser.parse("{\"drugKeyword\":\"万古霉素\"}");
            assertFalse(f.isEmpty(), "只有药名条件时 isEmpty() 必须为 false");
        }

        @Test
        @DisplayName("药名与关键词是两个独立条件，可以同时生效")
        void drugAndKeywordCoexist() {
            // 「找用过万古霉素的那个人」需要两个条件并存。
            // 若合并成一个框，这个查询无法表达。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"keyword\":\"300268404\",\"drugKeyword\":\"万古霉素\"}");
            assertEquals("300268404", f.keyword());
            assertEquals("万古霉素", f.drugKeyword());
            CohortFilterSql.Compiled c =
                    CohortFilterSql.compile(f, "zing_ccr_db_prod", true);
            assertAll(
                    () -> assertTrue(c.whereClause().contains("dim_encounter"),
                            "关键词条件应仍在（住院号）"),
                    () -> assertTrue(c.whereClause().contains("fact_medication"),
                            "药物条件应同时生效"),
                    () -> assertEquals(5, c.params().size(),
                            "4 个住院号参数 + 1 个药名参数，实际：" + c.params()));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("派生批次必须下推进评分条件的相关子查询")
    class BatchPinning {

        private static final String DB = "zing_ccr_db_prod";

        /**
         * <p><b>这条守的是本轮最容易被"顺手优化"掉的一处。</b>
         * 评分条件编译出来的是
         * {@code (SELECT MAX(d.sofa_total) FROM db.derived_sofa d
         *   WHERE d.stay_id = s.id AND d.del_flag='0')}，
         * 而派生表按批次累积（装载器只删本批）——实测某院同表 3 批、
         * 每批 6,623 行、每个 stay 三批都有行。
         *
         * <p>那个 {@code MAX} 的本意是防扇出，多批共存后它实际在
         * 「跨三次装载取最大」。于是「按 SOFA≥8 筛」筛的不是任何一次真实快照，
         * 而是三批的包络：把只在某一批里出现过的高分也算了进来。
         * 数字看起来完全正常，患者名单却谁也没定义过。
         */
        @Test
        @DisplayName("带批次时，SOFA 子查询必须带 load_batch 谓词")
        void scoreSubqueryCarriesBatch() {
            CohortFilter f = CohortFilterParser.parse("{\"sofaMin\":8}");
            String sql = CohortFilterSql.compile(f, DB, true, "20261109").whereClause();
            assertAll(
                    () -> assertTrue(sql.contains("d.load_batch = '20261109'"),
                            "评分条件的子查询必须钉批次，实际：" + sql),
                    () -> assertTrue(sql.contains("MAX(d.sofa_total)"),
                            "MAX 仍要保留：同一批次内仍可能因算法版本多行，"
                                    + "它是防扇出的正确手段，本轮只是把「取哪一批」前置"),
                    () -> assertTrue(sql.contains("d.stay_id = s.id")));
        }

        @Test
        @DisplayName("三个派生指标都要钉批次，漏一个就等于那一项跨批取 MAX")
        void allMetricsPinned() {
            // 只给 SOFA 加批次、漏掉 APACHE II 的后果：同一份 Table 1 里
            // 两列分别来自三批包络与单批值，读者无从判断哪一列是可信的
            String sql = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"sofaMin\":2,\"apache2Min\":10,\"kdigoMin\":1}"), DB, true, "B1")
                    .whereClause();
            long pinned = java.util.regex.Pattern
                    .compile("load_batch = 'B1'").matcher(sql).results().count();
            assertEquals(3, pinned,
                    "三个派生指标应各带一次批次谓词，实际 " + pinned + " 次：" + sql);
        }

        @Test
        @DisplayName("批次谓词内联字面量，绝不新增占位符——否则参数会整体错位")
        void batchPredicateAddsNoPlaceholder() {
            // 【这条是整个改动里最危险的一处】
            // 条件编译的结果靠"参数按出现顺序绑定"（见 CohortFilterSql 类注释）。
            // 若批次也走 `?`，调用方必须精确知道它插在第几个 —— 而 bindAll 是按
            // 列表顺序绑的，任何一处漏绑都不会报错，只会让后续条件绑到别的列上。
            // 症状是「筛选条件莫名不生效」，且只在含评分条件时出现。
            CohortFilter f = CohortFilterParser.parse("{\"sofaMin\":2,\"ageMin\":18}");
            CohortFilterSql.Compiled with = CohortFilterSql.compile(f, DB, true, "B1");
            CohortFilterSql.Compiled without = CohortFilterSql.compile(f, DB, true);
            long q = with.whereClause().chars().filter(ch -> ch == '?').count();
            assertAll(
                    () -> assertEquals(without.whereClause().chars()
                                    .filter(ch -> ch == '?').count(), q,
                            "加了批次谓词后占位符个数不得变化"),
                    () -> assertEquals(q, with.params().size(),
                            "占位符与参数个数必须仍然一致"));
        }

        @Test
        @DisplayName("不带批次时不加谓词——这条退化路径必须显式留痕，不能悄悄成为默认")
        void noBatchMeansNoPin() {
            // 保留 3 参 compile 是给"没有连接、拿不到批次"的纯字符串单测用的。
            // 它产出的是跨批口径，任何生产路径调它就是错的 —— 故这里把它的行为
            // 钉成"确实不加谓词"，让"某处误用 3 参版本"至少能被本用例指出来的行为差异发现
            String sql = CohortFilterSql.compile(
                    CohortFilterParser.parse("{\"sofaMin\":8}"), DB, true).whereClause();
            assertFalse(sql.contains("load_batch"), "不带批次时不应出现批次谓词：" + sql);
        }

        @Test
        @DisplayName("按评分排序同样要钉批次，否则顺序与显示值对不上")
        void orderByPinsBatch() {
            // 排序用的是同一个 scoreSub。若筛选按 A 批、排序按跨批 MAX，
            // 用户会看到「按 SOFA 降序」的列表里排第一的那位显示 SOFA=6，
            // 而真正 6 分的排在第 20 位——两边都不报错。
            String order = CohortFilterSql.orderBy(
                    CohortFilterParser.parse("{\"sortBy\":\"sofa\",\"sortDesc\":true}"),
                    DB, true, "B1");
            assertTrue(order.contains("load_batch = 'B1'"),
                    "按评分排序时子查询必须带批次，实际：" + order);
        }
    }

    // ================================================================
    /**
     * 诊断维度。
     *
     * <p><b>这组守的是三件「改坏也不会报错」的事：</b>
     * <ol>
     *   <li>条件被 isEmpty() 吞掉 → 只按诊断筛的查询返回全部病人；</li>
     *   <li>关键词被拼进 SQL → 注入面；</li>
     *   <li>关联键从 encounter_id 被「顺手统一」成 stay_id → 覆盖率从 24.5% 掉到 9.3%，
     *       而队列人数看起来完全正常。这一条尤其容易被后来的重构改坏，
     *       因为 {@code dim_stay} 的主键就叫 {@code id}，看上去更自然。</li>
     * </ol>
     */
    @Nested
    @DisplayName("诊断维度")
    class DiagnosisFilter {

        private static final String DB = "zing_ccr_db_prod";

        @Test
        @DisplayName("诊断名关键词应被解析出来")
        void parsesDiagnosisKeyword() {
            CohortFilter f = CohortFilterParser.parse("{\"diagnosisKeyword\":\"脓毒症\"}");
            assertEquals(List.of("脓毒症"), f.diagnosisKeywords(),
                    "旧写法 diagnosisKeyword 必须继续被接受：research_dataset 里存着老数据集，"
                            + "重建时会原样再过一次 parser，不认它等于老数据集从此打不开");
        }

        @Test
        @DisplayName("单字诊断「癌」必须被接受——诊断名不像药名，单字是有意义的检索")
        void singleCharDiagnosisAccepted() {
            // drugKeyword 拒绝单字符，是因为「素」「酸」「钠」能匹配近千种药；
            // 诊断名不同：用户输入「癌」是想找肿瘤病人，这是合法查询。
            // 若照抄 drugKeyword 的 length() < 2 下限，这条会被 400 拒掉，
            // 而用户拿到的是一句「关键词太短」，他无从知道该补什么字。
            CohortFilter f = CohortFilterParser.parse("{\"diagnosisKeyword\":\"癌\"}");
            assertEquals(List.of("癌"), f.diagnosisKeywords(),
                    "单字诊断关键词必须原样保留，不能被拒绝或被丢弃");
        }

        @Test
        @DisplayName("只看诊断的条件不得被 isEmpty() 判成「没筛选」")
        void diagnosisOnlyFilterIsNotEmpty() {
            // isEmpty() 为真时，按空条件短路取全量的路径会绕开这个条件，
            // 结果是「筛了诊断却返回全部病人」——页面看不出任何异常。
            CohortFilter f = CohortFilterParser.parse("{\"diagnosisKeyword\":\"脓毒症\"}");
            assertFalse(f.isEmpty(), "只有诊断条件时 isEmpty() 必须为 false");
        }

        @Test
        @DisplayName("诊断条件必须按 encounter_id 关联且用 EXISTS，关键词不得进 SQL")
        void diagnosisUsesExistsOnEncounter() {
            // 【三条断言各守一个已定稿的口径，改坏任何一条都不会报错】
            // ① 关联 encounter_id：诊断是住院级概念。实测源侧 69,974 条诊断里
            //    只有 16,880 条（24.5%）落在该次 ICU 停留的时间窗内；按 stay_id
            //    关联只剩 9.3% 的停留，那不是「更严谨的子集」，是把 91% 的诊断扔掉。
            // ② EXISTS 而不是 JOIN：一次住院多个诊断（「其它诊断」56,002 条），
            //    JOIN 会让队列按诊断条数膨胀，「共 N 条」与列表条数对不上。
            // ③ 关键词必须走参数：LIKE 的值拼进字符串就是一个注入面。
            CohortFilter f = CohortFilterParser.parse("{\"diagnosisKeyword\":\"脓毒症\"}");
            CohortFilterSql.Compiled c = CohortFilterSql.compile(f, DB, true);
            String sql = c.whereClause();

            assertAll(
                    () -> assertTrue(sql.contains("fact_diagnosis"),
                            "必须查诊断事实表：" + sql),
                    () -> assertTrue(sql.contains("dg.encounter_id = s.encounter_id"),
                            "必须按住院（encounter_id）关联。改成 s.id / stay_id 会把"
                                    + "75.5% 的诊断（出院诊断、他科会诊、门诊诊断）整段丢掉：" + sql),
                    () -> assertFalse(sql.contains("dg.stay_id"),
                            "不得按停留关联：" + sql),
                    () -> assertTrue(sql.contains("EXISTS"),
                            "必须用 EXISTS：一次住院多个诊断，JOIN 会让队列按诊断条数膨胀：" + sql),
                    () -> assertFalse(sql.contains("JOIN"),
                            "不得 JOIN fact_diagnosis：" + sql),
                    () -> assertFalse(sql.contains("脓毒症"),
                            "诊断名不得拼进 SQL（注入面）：" + sql),
                    () -> assertTrue(c.params().contains("%脓毒症%"),
                            "诊断名应以参数形式模糊匹配，实际参数：" + c.params()));
        }

        @Test
        @DisplayName("占位符个数必须与参数个数一致，参数值是两侧加 % 的形态")
        void diagnosisPlaceholderMatchesParams() {
            CohortFilter f = CohortFilterParser.parse(
                    "{\"diagnosisKeyword\":\"脓毒症\",\"ageMin\":18}");
            CohortFilterSql.Compiled c = CohortFilterSql.compile(f, DB, true);
            long q = c.whereClause().chars().filter(ch -> ch == '?').count();
            assertAll(
                    () -> assertEquals(q, c.params().size(),
                            "占位符 " + q + " 个但参数 " + c.params().size() + " 个，"
                                    + "错位会把条件绑到别的列上且不报错：" + c.whereClause()),
                    () -> assertTrue(c.params().contains("%脓毒症%"),
                            "LIKE 的通配符应加在参数值上，而不是写进 SQL 文本："
                                    + c.params()));
        }

        @Test
        @DisplayName("describe() 必须同时回显「诊断」与「用药」——两处都是曾经的漏项")
        void describeEchoesDiagnosisAndDrug() {
            // 「按药筛过」此前在回显里完全看不见：条件编进了 WHERE，回显里一行没有。
            // 用户看到「系统认为我筛了什么」少一条，唯一合理的解释就是系统没筛它——
            // 于是他会重填一遍，或认为这个筛选坏了。诊断字段落地时同属这一类，
            // 故两条一起钉死。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"drugKeyword\":\"万古霉素\",\"diagnosisKeyword\":\"脓毒症\"}");
            List<String> d = f.describe();
            String joined = String.join(" | ", d);

            assertAll(
                    () -> assertTrue(joined.contains("用药：万古霉素"),
                            "用药条件必须回显，否则用户以为没筛：" + joined),
                    () -> assertTrue(joined.contains("诊断：脓毒症"),
                            "诊断条件必须回显：" + joined));
        }

        // ---------------------------------------------------------------- 多诊断组合

        @Test
        @DisplayName("「且」必须生成 N 个独立 EXISTS——合成一个会恒假，而且不报错")
        void allModeUsesSeparateExistsPerKeyword() {
            // 【这是本功能最容易写错的一处，也是唯一「写错了不报错」的一处】
            // 一行诊断只有一个 diag_name。若把「且」实现成同一个 EXISTS 里
            // 两个 LIKE 相 AND：
            //     EXISTS (… AND diag_name LIKE '%脓毒症%' AND diag_name LIKE '%急性肾损伤%')
            // 这个条件**恒假**——没有任何一行的 diag_name 能同时是两个不同的病名。
            // 于是「脓毒症合并急性肾损伤」这个队列永远查出 0 人，而页面显示「共 0 条」；
            // 研究者的第一反应会是「我们院没有这样的病人」，而不是「查询写错了」。
            // 下面数的是「出现几次 fact_diagnosis」——它等于子查询个数，
            // 是「每个诊断各自命中一行」这件事唯一能在字符串层面被断言的证据。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\"]}");
            String sql = CohortFilterSql.compile(f, DB, true).whereClause();

            assertAll(
                    () -> assertEquals(CohortFilter.MatchMode.ALL, f.diagnosisMode(),
                            "缺省连接方式必须是「且」：本页其余条件都是「加一条就更窄」，"
                                    + "若默认「或」，用户填第二个诊断却发现人数变多，"
                                    + "第一反应会是「筛选坏了」"),
                    () -> assertEquals(2, count(sql, "fact_diagnosis"),
                            "两个诊断必须各自开一个子查询，实际只有 "
                                    + count(sql, "fact_diagnosis") + " 个：" + sql),
                    () -> assertEquals(2, count(sql, "dg.diag_name LIKE ?"),
                            "两个诊断各需一条 LIKE：" + sql),
                    () -> assertFalse(sql.contains(" OR "),
                            "「且」的 SQL 里不得出现 OR：" + sql));
        }

        @Test
        @DisplayName("「或」只需一个 EXISTS，内部用 OR 连——语义等价且少扫一遍")
        void anyModeUsesSingleExistsWithOr() {
            // ANY 若也写成 N 个 EXISTS 再用 OR 连，语义上对（同一批人），
            // 但数据库要跑 N 次子查询。合成一个带 OR 的 EXISTS 一次扫描即可判定。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\"],\"diagnosisMode\":\"ANY\"}");
            String sql = CohortFilterSql.compile(f, DB, true).whereClause();

            assertAll(
                    () -> assertEquals(CohortFilter.MatchMode.ANY, f.diagnosisMode()),
                    () -> assertEquals(1, count(sql, "fact_diagnosis"),
                            "「或」应合成一个子查询：" + sql),
                    () -> assertEquals(2, count(sql, "dg.diag_name LIKE ?"),
                            "两个关键词仍各需一条 LIKE：" + sql),
                    () -> assertTrue(sql.contains(" OR "),
                            "「或」必须用 OR 连接两个 LIKE：" + sql));
        }

        @Test
        @DisplayName("占位符与参数个数必须一致（两种模式都是）")
        void bothModesKeepPlaceholdersAligned() {
            // 参数错位不会抛异常，只会把条件绑到别的列上——查出来的人数不对，
            // 而且没有任何报错可循。
            for (String mode : new String[]{"ALL", "ANY"}) {
                CohortFilter f = CohortFilterParser.parse(
                        "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\",\"脓毒性休克\"],"
                                + "\"diagnosisMode\":\"" + mode + "\"}");
                CohortFilterSql.Compiled c = CohortFilterSql.compile(f, DB, true);
                long q = c.whereClause().chars().filter(ch -> ch == '?').count();
                assertEquals(3, q, mode + " 模式下应恰好 3 个占位符：" + c.whereClause());
                assertEquals(q, c.params().size(),
                        mode + " 模式占位符 " + q + " 个但参数 " + c.params().size() + " 个");
                assertEquals(List.of("%脓毒症%", "%急性肾损伤%", "%脓毒性休克%"), c.params(),
                        mode + " 模式参数顺序必须与关键词顺序一致，否则条件会绑到别的诊断上");
            }
        }

        @Test
        @DisplayName("空项丢弃、重复项去重（保序）——重复项会让回显出现「脓毒症 且 脓毒症」")
        void normalizesBlankAndDuplicate() {
            // 用户把「脓毒症」粘两遍是常事。不去重时 describe() 会写出
            // 「脓毒症 且 脓毒症」，物理上等价于一个条件，但读的人会以为漏了逻辑；
            // 更麻烦的是研究包里的 filter 回显会与别人的同一队列不一致——
            // 两份包看起来筛的不一样，实际一样。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\" 脓毒症 \",\"\",\"   \",\"脓毒症\",\"急性肾损伤\"]}");
            assertEquals(List.of("脓毒症", "急性肾损伤"), f.diagnosisKeywords(),
                    "空项应丢弃、重复项应去重，且保留首次出现的顺序");
        }

        @Test
        @DisplayName("顺序只取决于用户输入，不取决于哈希")
        void orderFollowsUserInput() {
            // describe() 的输出会进研究包的 filterEcho 与 manifest（PackBuilder），
            // 即进产物字节。顺序若来自 HashSet 的迭代顺序，同一份条件在不同 JVM 上
            // 会产出字节不同的包——而「同一快照重建出相同的包」正是本模块存在的理由。
            String a = CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"乙\",\"甲\",\"丙\"]}").describe().toString();
            String b = CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"丙\",\"乙\",\"甲\"]}").describe().toString();
            assertTrue(a.contains("乙 且 甲 且 丙"), "应按输入顺序回显，实际：" + a);
            assertTrue(b.contains("丙 且 乙 且 甲"), "应按输入顺序回显，实际：" + b);
        }

        @Test
        @DisplayName("describe() 三种文案：单项不带连接词，多项带且/或")
        void describeTextForOneAndMany() {
            // 单项不写连接词：只有一个诊断时，「诊断：脓毒症 且 …」里那个连接词
            // 后面什么都没有，读起来像漏了一项；而单项本来也不存在连接方式。
            String one = String.join(" | ", CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"脓毒症\"]}").describe());
            String all = String.join(" | ", CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\"]}").describe());
            String any = String.join(" | ", CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\"],"
                            + "\"diagnosisMode\":\"ANY\"}").describe());

            assertAll(
                    () -> assertEquals("诊断：脓毒症", one, "单项不应出现连接词：" + one),
                    () -> assertEquals("诊断：脓毒症 且 急性肾损伤", all, "「且」的回显：" + all),
                    () -> assertEquals("诊断：脓毒症 或 急性肾损伤", any, "「或」的回显：" + any));
        }

        @Test
        @DisplayName("漏斗步骤名带连接方式——「诊断 2 项」看不出是且还是或")
        void stepLabelCarriesMode() {
            // 且/或的人数一增一减，正是研究者最需要当场核对的地方；
            // 标签若只写「诊断」两个字，漏斗图上没有任何线索说明用的是哪一种。
            List<String> all = CohortFilterSql.compileSteps(CohortFilterParser.parse(
                            "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\"]}"), DB, true)
                    .stream().map(CohortFilterSql.Condition::label).toList();
            List<String> any = CohortFilterSql.compileSteps(CohortFilterParser.parse(
                            "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\"],"
                                    + "\"diagnosisMode\":\"ANY\"}"), DB, true)
                    .stream().map(CohortFilterSql.Condition::label).toList();

            assertAll(
                    () -> assertTrue(all.contains("诊断「脓毒症」且「急性肾损伤」"),
                            "「且」的步骤名：" + all),
                    () -> assertTrue(any.contains("诊断「脓毒症」或「急性肾损伤」"),
                            "「或」的步骤名：" + any));
        }

        @Test
        @DisplayName("N 个 EXISTS 必须仍算作同一个漏斗步骤")
        void allModeIsOneFunnelStep() {
            // 一个条件可能编译成多个片段（年龄区间是两条）。若把 3 个诊断的
            // 3 个 EXISTS 各算一步，漏斗图上会出现「脓毒症排除 800 人 →
            // 急性肾损伤又排除 300 人」这类无意义的中转数字，
            // 而纳排流程图要的是「加了这条合并症条件一共排除多少人」。
            long diagSteps = CohortFilterSql.compileSteps(CohortFilterParser.parse(
                            "{\"diagnosisKeywords\":[\"脓毒症\",\"急性肾损伤\",\"脓毒性休克\"]}"),
                    DB, true).stream().filter(c -> c.label().startsWith("诊断")).count();
            assertEquals(1, diagSteps, "三个诊断的「且」只能是漏斗上的一步");
        }

        @Test
        @DisplayName("超过 8 个诊断必须被拒，且报文要说清「最多 8 个」")
        void rejectsMoreThanEight() {
            StringBuilder sb = new StringBuilder("{\"diagnosisKeywords\":[");
            for (int i = 0; i < 9; i++) {
                sb.append(i == 0 ? "" : ",").append("\"病").append(i).append("\"");
            }
            sb.append("]}");
            String json = sb.toString();

            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(json),
                    "9 个诊断必须被拒：每个诊断一个 EXISTS，几十个叠上去不会报错、只会变慢，"
                            + "而「变慢」在页面上表现为超时，排查方向会跑到数据库负载上");
            assertTrue(e.getMessage().contains("最多 8 个"),
                    "报文必须说清上限是多少，只说「参数错误」用户不知道该删几个：" + e.getMessage());
            assertTrue(e.getMessage().contains("9"),
                    "报文应给出实际个数，让用户知道要删几个：" + e.getMessage());
        }

        @Test
        @DisplayName("恰好 8 个必须通过——上限是「最多 8」不是「少于 8」")
        void acceptsExactlyEight() {
            StringBuilder sb = new StringBuilder("{\"diagnosisKeywords\":[");
            for (int i = 0; i < 8; i++) {
                sb.append(i == 0 ? "" : ",").append("\"病").append(i).append("\"");
            }
            sb.append("]}");
            assertEquals(8, CohortFilterParser.parse(sb.toString()).diagnosisKeywords().size());
        }

        @Test
        @DisplayName("新旧字段同时出现必须报错，不能替用户选一个")
        void rejectsBothOldAndNewField() {
            // 旧客户端只发单数、新客户端只发复数；两个一起发意味着某处客户端有 bug。
            // 静默取其一的结果是「筛出来的队列」看起来完全正常，
            // 而用户并不知道系统选了哪个条件——这正是本类开篇第一条要消灭的东西。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"diagnosisKeyword\":\"脓毒症\",\"diagnosisKeywords\":[\"急性肾损伤\"]}"));
            assertTrue(e.getMessage().contains("不能同时出现"), "报文：" + e.getMessage());
        }

        @Test
        @DisplayName("diagnosisMode 只认 ALL/ANY（大小写不敏感），其余报错并说明二者含义")
        void rejectsUnknownMode() {
            assertEquals(CohortFilter.MatchMode.ANY, CohortFilterParser.parse(
                    "{\"diagnosisKeywords\":[\"a\"],\"diagnosisMode\":\"any\"}").diagnosisMode(),
                    "小写 any 应被接受，否则前端改个大小写就静默退回「且」");

            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"diagnosisKeywords\":[\"a\"],\"diagnosisMode\":\"OR\"}"));
            // 「且」与「或」的人数一增一减，报错时必须把两者的含义一并给出，
            // 否则用户不知道正确的取值该写什么
            assertAll(
                    () -> assertTrue(e.getMessage().contains("ALL"), "报文：" + e.getMessage()),
                    () -> assertTrue(e.getMessage().contains("ANY"), "报文：" + e.getMessage()));
        }

        @Test
        @DisplayName("diagnosisKeywords 不是数组时报错，并给出单元素写法")
        void rejectsNonArray() {
            // 只说「应为数组」会让只筛一个诊断的人反复试错——他手里就是「脓毒症」
            // 四个字，不知道要包成 [""]。给出示例才叫说清了。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"diagnosisKeywords\":\"脓毒症\"}"));
            assertTrue(e.getMessage().contains("[\"脓毒症\"]"),
                    "报文应给出单诊断的数组写法：" + e.getMessage());
        }

        @Test
        @DisplayName("数组元素不是字符串时报错，并指出实际类型")
        void rejectsNonTextElement() {
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse("{\"diagnosisKeywords\":[\"脓毒症\",42]}"));
            assertTrue(e.getMessage().contains("42") || e.getMessage().contains("NUMBER"),
                    "报文应指出是哪个元素、什么类型：" + e.getMessage());
        }

        /** 子串出现次数，用于数「有几个子查询 / 几个占位符」 */
        private static int count(String hay, String needle) {
            int n = 0;
            for (int i = hay.indexOf(needle); i >= 0; i = hay.indexOf(needle, i + needle.length())) {
                n++;
            }
            return n;
        }
    }

    /**
     * 观察项与检验项目筛选。
     *
     * <p>这两块与诊断/用药最大的不同：事实表里存的是 {@code item_id}
     * （字典自增代理键），不是可读名称。于是条件必须携带 {@code item_code}，
     * 由 SQL 里的子查询解析成代理键——<b>存 id 会在字典重装后静默指向另一个项目</b>。
     */
    @Nested
    @DisplayName("观察项与检验项目")
    class ItemConditions {

        private static final String DB = "zing_ccr_db_prod";

        // ---------------------------------------------------------------- 关联粒度

        @Test
        @DisplayName("观察项必须按 stay_id 关联，检验必须按 encounter_id 关联")
        void grainsAreOpposite() {
            // 【这是两张表唯一的、也是最容易抄错的差别】
            // fact_observation 有 stay_id；实测 2,652,361 行全部落在
            // [in_depart_time, out_depart_time] 内，按 stay 关联一条不丢。
            // fact_lab 根本没有 stay_id——把入科前的基线检验强行摊到某个停留上，
            // 会让基线肌酐归属错人，而基线肌酐正是 KDIGO 分期最敏感的一步。
            //
            // 「照抄诊断的接法」在这里是错的：诊断只有 24.5% 落在 ICU 窗内，
            // 必须按 encounter_id；观察项 100% 落在窗内，按 encounter 关联会
            // 把同一次住院里另一次 ICU 停留的数据也算进来。
            String obs = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"min\":10}]}"), DB, true)
                    .whereClause();
            String lab = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"502338\",\"min\":200}]}"), DB, true)
                    .whereClause();

            assertAll(
                    () -> assertTrue(obs.contains("o.stay_id = s.id"),
                            "观察项必须按停留关联：" + obs),
                    () -> assertFalse(obs.contains("o.encounter_id = s.encounter_id"),
                            "观察项不得按住院关联——同一次住院可能有多次 ICU 停留：" + obs),
                    () -> assertTrue(lab.contains("l.encounter_id = s.encounter_id"),
                            "检验必须按住院关联（该表没有 stay_id）：" + lab),
                    () -> assertFalse(lab.contains("l.stay_id"),
                            "fact_lab 根本没有 stay_id 列，写上去会直接报 1054：" + lab));
        }

        @Test
        @DisplayName("项目一律用 item_code 解析，SQL 里不得出现 item_id 字面量")
        void resolvesByItemCodeNotId() {
            // item_id 是字典的自增代理键，而字典同步是重装式的。实测
            // dim_item 的 MAX(id) - COUNT(*) 已达 6,891，说明自增号被大量消耗过——
            // 同一个项目每重装一次就换一个 id。若条件里存 id，
            // 字典重建后同一份 filter_json 会静默指向另一个项目：
            // 队列换了一种病，界面上一个字都不会变。
            CohortFilterSql.Compiled c = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"min\":10}]}"), DB, true);

            assertAll(
                    () -> assertTrue(c.whereClause().contains("di.item_code = ?"),
                            "必须按编码解析代理键：" + c.whereClause()),
                    () -> assertTrue(c.whereClause().contains("di.source_module = ?"),
                            "必须限定模块——同一 item_code 在不同模块下是不同项目："
                                    + c.whereClause()),
                    () -> assertTrue(c.params().contains("oi_cvp"),
                            "编码应作为参数绑定，实际参数：" + c.params()),
                    () -> assertTrue(c.params().contains("observe"),
                            "模块应作为参数绑定，实际参数：" + c.params()),
                    () -> assertFalse(c.whereClause().contains("oi_cvp"),
                            "编码不得拼进 SQL 文本（注入面）：" + c.whereClause()));
        }

        // ---------------------------------------------------------------- 且 / 或

        @Test
        @DisplayName("「且」必须是 N 个独立 EXISTS——合成一个会恒假")
        void allModeUsesSeparateExists() {
            // 一个停留有成千上万条观察项，一行只有一个 item_id 与一个 item_value。
            // 若把「心率 <50 且 收缩压 <90」写成同一个 EXISTS 里相 AND，
            // 那就成了「要求同一条测量记录里两个项目同时异常」——
            // 而监护仪不会把两个项目写在同一行。结果恒假，且不报错。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_xl\",\"max\":50},"
                            + "{\"itemCode\":\"oi_wcssy\",\"max\":90}]}");
            String sql = CohortFilterSql.compile(f, DB, true).whereClause();

            assertAll(
                    () -> assertEquals(CohortFilter.MatchMode.ALL, f.observationMatch(),
                            "缺省连接方式必须是「且」"),
                    () -> assertEquals(2, count(sql, "fact_observation"),
                            "两个观察项必须各自开一个子查询：" + sql),
                    () -> assertFalse(sql.contains(" OR "), "「且」不得出现 OR：" + sql));
        }

        @Test
        @DisplayName("「或」只需一个 EXISTS，内部用 OR 连")
        void anyModeUsesSingleExists() {
            String sql = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_xl\",\"max\":50},"
                            + "{\"itemCode\":\"oi_wcssy\",\"max\":90}],"
                            + "\"observationMatch\":\"ANY\"}"), DB, true).whereClause();

            assertAll(
                    () -> assertEquals(1, count(sql, "fact_observation"),
                            "「或」应合成一个子查询：" + sql),
                    () -> assertTrue(sql.contains(" OR "), "「或」必须用 OR：" + sql));
        }

        @Test
        @DisplayName("观察项与检验的且/或互不影响")
        void modesAreIndependent() {
            // 一个字段管一组的连接方式。若共用一个 mode，
            // 「观察项要且、检验要或」这种真实需求就无法表达，
            // 而用户会看到两组条件按同一种方式连接——人数不对且无从解释。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_xl\",\"max\":50}],"
                            + "\"observationMatch\":\"ANY\","
                            + "\"labs\":[{\"itemCode\":\"502338\",\"min\":200}],"
                            + "\"labMatch\":\"ALL\"}");
            assertAll(
                    () -> assertEquals(CohortFilter.MatchMode.ANY, f.observationMatch()),
                    () -> assertEquals(CohortFilter.MatchMode.ALL, f.labMatch()));
        }

        // ---------------------------------------------------------------- 只判「做过」

        @Test
        @DisplayName("不填数值 = 只判「做过这个项目」，SQL 不得带任何数值谓词")
        void existenceOnlyHasNoValuePredicate() {
            // 「做了什么项目的检验患者」这个问题的答案就是这个形态。
            // 若在这里补一个恒真谓词（如 item_value >= 0），人数虽然对，
            // 但回显会写成「肌酐 ≥0」——复核的人会以为系统真按 0 筛过，
            // 而「≥0」在生理上等于没有条件。
            CohortFilterSql.Compiled c = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"502338\"}]}"), DB, true);

            assertAll(
                    () -> assertTrue(c.whereClause().contains("fact_lab"),
                            "仍要判定存在性：" + c.whereClause()),
                    () -> assertFalse(c.whereClause().contains("item_value"),
                            "不得出现任何数值谓词：" + c.whereClause()),
                    () -> assertEquals(2, c.params().size(),
                            "只应有模块 + 编码两个参数，实际：" + c.params()));
        }

        @Test
        @DisplayName("只填下限 / 只填上限时，不得凭空补另一侧")
        void singleBoundDoesNotInventTheOther() {
            // 补一个 0 会把「≥200」变成「≥200 且 ≥0」，看着等价，
            // 但患者数为 0 时无从判断是被哪一侧挡掉的。
            CohortFilterSql.Compiled c = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"502338\",\"min\":200}]}"), DB, true);
            assertAll(
                    () -> assertTrue(c.whereClause().contains("l.item_value >= ?"),
                            "下限应在：" + c.whereClause()),
                    () -> assertFalse(c.whereClause().contains("l.item_value <= ?"),
                            "不得凭空补上限：" + c.whereClause()));
        }

        // ---------------------------------------------------------------- 时间窗

        @Test
        @DisplayName("填了时间窗才生成小时差谓词，且双方言各用各的函数")
        void windowUsesDialectFunction() {
            // MySQL/MariaDB 用 TIMESTAMPDIFF，DM8 用 DATEDIFF——
            // 写成 MySQL 那套在 DM8 上直接报错，而报错发生在查询时，
            // 不是编译时，所以只测一种方言等于没测。
            String my = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_Lac(mmol/L)\",\"min\":2,"
                            + "\"withinHours\":6}]}"), DB, true).whereClause();
            String dm = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_Lac(mmol/L)\",\"min\":2,"
                            + "\"withinHours\":6}]}"), DB, false).whereClause();

            assertAll(
                    () -> assertTrue(my.contains("TIMESTAMPDIFF(HOUR, s.in_depart_time, o.item_time)"),
                            "MySQL 侧应用 TIMESTAMPDIFF：" + my),
                    () -> assertTrue(dm.contains("DATEDIFF(HOUR, s.in_depart_time, o.item_time)"),
                            "DM8 侧应用 DATEDIFF：" + dm),
                    () -> assertFalse(dm.contains("TIMESTAMPDIFF"),
                            "DM8 侧不得出现 MySQL 专有函数：" + dm),
                    // >= 0 是「入科之后」这一侧。缺了它，「入科前 6 小时」也会命中，
                    // 而那条记录属于本次住院但不在 ICU 停留里。
                    () -> assertTrue(my.contains(">= 0"), "必须有「入科之后」这一侧：" + my));
        }

        @Test
        @DisplayName("不填时间窗时不生成任何小时差谓词")
        void noWindowNoPredicate() {
            String sql = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"min\":10}]}"), DB, true)
                    .whereClause();
            assertFalse(sql.contains("TIMESTAMPDIFF"),
                    "留空 = 整个停留，不该出现时间谓词：" + sql);
        }

        @Test
        @DisplayName("检验的时间窗也按停留入科时间算，而不是按住院首次时间")
        void labWindowAnchorsOnStay() {
            // fact_lab 没有 stay_id，所以「入科 N 小时内」必须借用外层停留的
            // in_depart_time 来锚定。若锚到住院开始时间，同一次住院的第二次
            // ICU 停留会算错窗口，而结果看起来是一批正常的人。
            String sql = CohortFilterSql.compile(CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"502338\",\"min\":200,\"withinHours\":24}]}"),
                    DB, true).whereClause();
            assertTrue(sql.contains("TIMESTAMPDIFF(HOUR, s.in_depart_time, l.check_time)"),
                    "检验窗口应锚在 s.in_depart_time 上：" + sql);
        }

        // ---------------------------------------------------------------- 校验

        @Test
        @DisplayName("下限大于上限必须报错，不得静默交换")
        void rejectsInvertedRange() {
            // 静默交换等于替用户改条件；而上下限填反的查询结果恒为 0，
            // 用户会以为「没有病人同时满足」，实际是他填反了。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"labs\":[{\"itemCode\":\"502338\",\"itemName\":\"*肌酐\","
                                    + "\"min\":300,\"max\":100}]}"));
            assertAll(
                    () -> assertTrue(e.getMessage().contains("300"), "报文应给出实际值：" + e.getMessage()),
                    () -> assertTrue(e.getMessage().contains("上限"), "报文应说清哪一侧更大：" + e.getMessage()));
        }

        @Test
        @DisplayName("时间窗填 0 必须报错，并告诉他「要整个期间请留空」")
        void rejectsZeroWindow() {
            // 0 会被理解成「入科那一刻」，而那个瞬间几乎不可能有检验结果。
            // 用户真正想要的「整个停留」应该留空。只报「参数不合法」帮不上忙。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"withinHours\":0}]}"));
            assertTrue(e.getMessage().contains("留空"),
                    "报文必须指出正确做法：" + e.getMessage());
        }

        @Test
        @DisplayName("缺 itemCode 的条件必须被拒，不能静默丢掉")
        void rejectsMissingItemCode() {
            // 若放过去，CohortFilter 会把它丢掉，于是「填了一条观察项条件」
            // 而系统一条都没加——返回 6,623 条，人数看起来还很大，正好「合理」。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"observations\":[{\"itemName\":\"CVP\",\"min\":10}]}"));
            assertTrue(e.getMessage().contains("itemCode"), "报文：" + e.getMessage());
        }

        @Test
        @DisplayName("条件对象里的未知键必须报错")
        void rejectsUnknownKeyInsideItem() {
            // 前端把 itemCode 拼成 itemcode 时若静默跳过，用户会得到一个
            // 「没有任何项目条件、却返回全部病人」的队列，而页面显示「共 6,623 条」。
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(
                            "{\"observations\":[{\"itemcode\":\"oi_cvp\",\"min\":10}]}"));
            assertTrue(e.getMessage().contains("itemcode"), "报文应点名那个键：" + e.getMessage());
        }

        @Test
        @DisplayName("超过 8 条项目条件必须被拒")
        void rejectsTooManyItems() {
            StringBuilder sb = new StringBuilder("{\"labs\":[");
            for (int i = 0; i < 9; i++) {
                sb.append(i == 0 ? "" : ",").append("{\"itemCode\":\"x").append(i).append("\"}");
            }
            sb.append("]}");
            String json = sb.toString();
            CohortFilterParser.InvalidFilterException e = assertThrows(
                    CohortFilterParser.InvalidFilterException.class,
                    () -> CohortFilterParser.parse(json));
            assertTrue(e.getMessage().contains("最多 8 条"), "报文：" + e.getMessage());
        }

        // ---------------------------------------------------------------- 归一与回显

        @Test
        @DisplayName("只按检验筛时 isEmpty() 必须为 false")
        void itemOnlyFilterIsNotEmpty() {
            // isEmpty() 为真时，按空条件短路取全量的路径会绕开这个条件，
            // 结果是「筛了检验却返回全部病人」——页面看不出任何异常。
            assertFalse(CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"502338\"}]}").isEmpty(),
                    "只有检验条件时 isEmpty() 必须为 false");
        }

        @Test
        @DisplayName("编码两侧空白被 trim，名称超长被截断而不是报错")
        void normalizesCodeAndName() {
            // 编码带空白会让子查询一条都匹配不上，而 SQL 不报错、只返回 0 行——
            // 「共 0 条」看起来像「这个项目没人做过」。
            StringBuilder longName = new StringBuilder();
            for (int i = 0; i < 200; i++) {
                longName.append('名');
            }
            CohortFilter f = CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"  502338  \",\"itemName\":\"" + longName + "\"}]}");
            ItemFilter it = f.labs().get(0);
            assertAll(
                    () -> assertEquals("502338", it.itemCode(), "编码必须 trim"),
                    () -> assertEquals(128, it.itemName().length(),
                            "名称是回显标签，按字典列宽截断即可，不该为一个标签拒掉整个查询"));
        }

        @Test
        @DisplayName("回显必须写清时间口径，且两者的「全程」不是同一个词")
        void describeCarriesScope() {
            // 同一个数值配不同的时间窗就是不同的队列。回显只写「乳酸 >2」时，
            // 复核的人无法判断当初用的是哪一个，按它重跑很可能得到另一个队列，
            // 而两份记录看起来一字不差。
            //
            // 观察项按 stay_id 关联（停留全程），检验按 encounter_id 关联
            // （住院全程，含入 ICU 之前）。共用一个词会让回显说一件它没做的事。
            String obs = String.join(" | ", CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"itemName\":\"CVP\",\"min\":10},"
                            + "{\"itemCode\":\"oi_xl\",\"itemName\":\"心率\",\"max\":50,"
                            + "\"withinHours\":6}]}").describe());
            String lab = String.join(" | ", CohortFilterParser.parse(
                    "{\"labs\":[{\"itemCode\":\"502338\",\"itemName\":\"*肌酐\",\"min\":200}]}")
                    .describe());

            assertAll(
                    () -> assertEquals("观察项：CVP ≥10（停留全程） 且 心率 ≤50（入科 6h 内）", obs,
                            "观察项回显，实际：" + obs),
                    () -> assertEquals("检验：*肌酐 ≥200（住院全程）", lab,
                            "检验回显，实际：" + lab));
        }

        @Test
        @DisplayName("漏斗步骤名带上时间口径——「观察项 2 项」看不出是全程还是入科 6 小时")
        void stepLabelCarriesScope() {
            // 漏斗标签会被原样抄进标书与 STROBE 流程图。
            List<String> labels = CohortFilterSql.compileSteps(CohortFilterParser.parse(
                            "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"itemName\":\"CVP\","
                                    + "\"min\":10},{\"itemCode\":\"oi_xl\",\"itemName\":\"心率\","
                                    + "\"max\":50,\"withinHours\":6}]}"), DB, true)
                    .stream().map(CohortFilterSql.Condition::label).toList();
            assertTrue(labels.contains("观察项「CVP ≥10（停留全程）」且「心率 ≤50（入科 6h 内）」"),
                    "步骤名：" + labels);
        }

        @Test
        @DisplayName("N 个观察项仍算漏斗上的一步")
        void allItemsAreOneStep() {
            long steps = CohortFilterSql.compileSteps(CohortFilterParser.parse(
                            "{\"observations\":[{\"itemCode\":\"a\"},{\"itemCode\":\"b\"},"
                                    + "{\"itemCode\":\"c\"}]}"), DB, true)
                    .stream().filter(c -> c.label().startsWith("观察项")).count();
            assertEquals(1, steps, "三个观察项的「且」是漏斗上的一步，不是三步");
        }

        @Test
        @DisplayName("同名项目写两条条件必须都保留——两条是「既出现过高值也出现过低值」")
        void keepsDuplicateItemCodes() {
            // 去重会让后一条被静默丢掉，队列人数变大而无人知晓。
            // 在 EXISTS 语义下，同一个项目写两条是**有意义**的：
            // 「CVP ≥10 且 CVP ≤3」表示「这个病人两个方向都出现过」。
            CohortFilter f = CohortFilterParser.parse(
                    "{\"observations\":[{\"itemCode\":\"oi_cvp\",\"min\":10},"
                            + "{\"itemCode\":\"oi_cvp\",\"max\":3}]}");
            assertEquals(2, f.observations().size(), "不得按编码去重");
        }

        /** 子串出现次数 */
        private static int count(String hay, String needle) {
            int n = 0;
            for (int i = hay.indexOf(needle); i >= 0; i = hay.indexOf(needle, i + needle.length())) {
                n++;
            }
            return n;
        }
    }
}

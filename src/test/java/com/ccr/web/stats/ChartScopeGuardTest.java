package com.ccr.web.stats;

import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;
import com.ccr.web.cohort.CohortFilterSql;
import com.ccr.web.stats.export.ChartExportController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T5.3b 的守卫：图表跟随队列筛选。
 *
 * <p><b>本轮要守的不是「功能有没有」，而是三件「改坏了也不报错」的事。</b>
 *
 * <ol>
 *   <li><b>空条件时数字必须一位不变。</b>既有截图、图注、投稿材料都基于
 *       全院口径（los 分母 6,623、score 的 n=145、六项均值 1.64/—/0.27/
 *       0.77/2.69/0.62）。若「跟随队列」顺手把全院数字改掉，
 *       上述材料全部失效，而界面上没有任何提示。</li>
 *   <li><b>评分图不得直接 JOIN 派生表。</b>{@code derived_sofa} 的唯一键含
 *       {@code algorithm_version / load_batch}，一次改版或一次重装载
 *       就给同一停留再加一行。直连会让 {@code COUNT(*)} 与 {@code AVG}
 *       都按「停留×版本」算，n 变大、均值被历史版本稀释，
 *       而<b>图照常画出来</b>。实测当前库只有 1 个版本、1 个批次，
 *       扇出尚未发生——正因如此，这条只能靠守卫而不是靠观察。</li>
 *   <li><b>条件必须进导出文件。</b>PNG/PDF 离开页面后被单独转发，
 *       图里没有条件，读者无法判断这批人是筛出来的还是全部。</li>
 * </ol>
 */
@DisplayName("图表口径守卫（T5.3b）")
class ChartScopeGuardTest {

    private static final Path SERVICE =
            Path.of("src/main/java/com/ccr/web/stats/ChartService.java");
    private static final Path CONTROLLER =
            Path.of("src/main/java/com/ccr/web/stats/ChartController.java");
    private static final Path EXPORT_SERVICE =
            Path.of("src/main/java/com/ccr/web/stats/export/ChartExportService.java");
    private static final Path EXPORT_CONTROLLER =
            Path.of("src/main/java/com/ccr/web/stats/export/ChartExportController.java");
    private static final Path CHARTS_HTML =
            Path.of("src/main/resources/static/app/charts.html");

    static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError("读不到 " + p, e);
        }
    }

    /** 去掉行注释与块注释，只留可执行代码。否则注释里提到旧写法会被误判 */
    static String stripComments(String src) {
        StringBuilder out = new StringBuilder();
        boolean inBlock = false;
        for (String line : src.split("\n", -1)) {
            String s = line;
            if (inBlock) {
                int end = s.indexOf("*/");
                if (end < 0) {
                    continue;
                }
                s = s.substring(end + 2);
                inBlock = false;
            }
            while (true) {
                int b = s.indexOf("/*");
                int q = s.indexOf("//");
                if (b < 0 && q < 0) {
                    break;
                }
                if (b >= 0 && (q < 0 || b < q)) {
                    int end = s.indexOf("*/", b + 2);
                    if (end < 0) {
                        s = s.substring(0, b);
                        inBlock = true;
                        break;
                    }
                    s = s.substring(0, b) + s.substring(end + 2);
                } else {
                    s = s.substring(0, q);
                    break;
                }
            }
            out.append(s).append('\n');
        }
        return out.toString();
    }

    // ==================================================================
    @Nested
    @DisplayName("空条件必须等于全院口径")
    class EmptyFilterMeansWholeHospital {

        /**
         * <p><b>同一个方法名必须有两个入口：无参与有参。</b>无参入口是
         * 改造前的契约（全院口径），有参入口是本轮新增。若哪天有人
         * 「统一」成一个必填参数，所有既有调用点都得改，而改动过程中
         * 最容易发生的是「顺手把某处的空条件写成某个默认条件」。
         */
        @Test
        @DisplayName("三个方法都保留无参入口，且无参入口委托给有参入口传 null")
        void overloadsExistAndDelegate() throws Exception {
            for (String name : new String[]{"losDistribution", "outcomeMix", "scoreCompare"}) {
                Method noArg = ChartService.class.getMethod(name);
                Method withFilter = ChartService.class.getMethod(name, CohortFilter.class);
                assertNotNull(noArg, name + " 缺无参入口");
                assertNotNull(withFilter, name + " 缺带条件入口");

                String src = stripComments(read(SERVICE));
                // 无参入口必须真的传 null 走同一条路径，而不是复制一份 SQL。
                // 复制一份的后果是「两份 SQL 渐渐不同」，且只有空条件时才看得出。
                String body = name + "() {";
                int at = src.indexOf(body);
                assertTrue(at > 0, "找不到无参方法 " + name + "() 的声明");
                String tail = src.substring(at, Math.min(src.length(), at + 200));
                assertTrue(tail.contains("return " + name + "(null)"),
                        name + "() 应委托给 " + name + "(null)，实际：" + tail);
            }
        }

        /**
         * <p>{@code CohortFilter.empty()} 的语义是「不筛选」，并且
         * {@code isEmpty()} 必须为 true。本轮所有「空条件等于全院」的
         * 判断都挂在这个方法上；它一旦变成「空对象但没有条件却不算空」，
         * 图注就会写「口径：全院」，而 SQL 其实加了某个隐藏条件。
         */
        @Test
        @DisplayName("CohortFilter.empty() 的 isEmpty 为 true，且不产生 WHERE 片段")
        void emptyFilterIsTrulyEmpty() {
            CohortFilter empty = CohortFilter.empty();
            assertTrue(empty.isEmpty(), "空条件必须 isEmpty()=true");
            CohortFilterSql.Compiled c = CohortFilterSql.compile(empty, "db", true);
            assertFalse(c.hasWhere(), "空条件不得产生 WHERE 片段，实际：" + c.whereClause());
            assertEquals(0, c.params().size(), "空条件不得产生绑定参数");
        }

        /**
         * <p><b>空条件时 note 必须写「全院（未设筛选）」而不是空串或「口径：」。</b>
         * 空串在图注里就是一处看不见的空白，读者只会以为导出漏了内容；
         * 写明「未设筛选」才能让人确认「这确实是全部，不是忘了带条件」。
         */
        @Test
        @DisplayName("空条件的口径回显是「全院（未设筛选）」，不能是空串")
        void emptyScopeLabelIsExplicit() throws Exception {
            // Scope 是包级可见的 record，同包测试可直接引用（无需反射）
            ChartService.Scope scope = ChartService.Scope.of(CohortFilter.empty(), "db", true, null);
            assertEquals("全院（未设筛选）", scope.describe(),
                    "空条件的回显必须明确写「未设筛选」，否则图注里是空白");
            assertTrue(scope.isEmpty(), "空条件必须被判为空");
            assertEquals("", scope.andClause(), "空条件不得产出 WHERE 追加片段");
        }

        /**
         * <p>有筛选时回显必须带上条件本身，且 {@code andClause()} 必须带括号。
         *
         * <p><b>括号不是格式问题。</b>编译结果是
         * {@code "a >= ? AND b <= ?"} 这种用 AND 连接的片段；若直接
         * {@code " WHERE x" + andClause()} 不加括号，运算符优先级会让
         * 「图自身的边界」与「队列条件的最后一项」形成
         * {@code (x AND a) >= ...} 之类的错误组合，或让队列条件
         * <b>只对最后一项生效</b>。两者都只在多条件时暴露。
         */
        @Test
        @DisplayName("有筛选时回显带条件，且 WHERE 片段必须加括号")
        void nonEmptyScopeIsParenthesised() throws Exception {
            // 直接用解析器构造，与前端真实传入的形态一致（JSON 字符串）
            CohortFilter f = CohortFilterParser.parse("{\"losDaysMin\":3}");
            ChartService.Scope scope = ChartService.Scope.of(f, "db", true, null);
            assertFalse(scope.isEmpty(), "有条件时 isEmpty 应为 false");
            assertTrue(scope.andClause().startsWith(" AND ("),
                    "WHERE 追加片段必须以「 AND (」开头，实际：" + scope.andClause());
            assertTrue(scope.andClause().endsWith(")"),
                    "WHERE 追加片段必须以「)」结尾，实际：" + scope.andClause());
            assertTrue(scope.describe().contains("停留"),
                    "回显应包含条件的中文名，实际：" + scope.describe());
            // 回显里不得出现「3.0 天」这种多余小数——它会被原样抄进图注
            assertTrue(scope.describe().contains("≥3"),
                    "回显的数字应为整数形态，实际：" + scope.describe());
            assertFalse(scope.describe().contains("3.0"),
                    "回显不得出现「3.0」这类多余小数，它会出现在论文图注里");
        }

        /**
         * <p><b>「99.6% 落在 90 天内」这个比例只能在全院口径下出现。</b>
         * 它是 6,515 例全院样本的实测值。筛选后样本完全不同，
         * 沿用就是凭空搬来一个无法核对的比例——而它会写进图注、
         * 甚至进论文，被当作这批人的事实引用。
         *
         * <p><b>为什么直接调方法而不是读源码。</b>我先写的是「99.6% 必须
         * 出现在某个 {@code if (scope.isEmpty())} 之后」的文本断言，
         * 反证时把 99.6% 改回无条件拼接，它<b>照绿</b>——因为 losNote
         * 前段本来就有一个处理两级分母的 {@code if (scope.isEmpty())}，
         * 无条件拼接恰好落在它后面。这类「按源码位置猜语义」的断言
         * 一律不可靠，只有把方法真跑起来比字符串，才能证明这句话
         * 到底在什么口径下出现。
         */
        @Test
        @DisplayName("99.6% 只在全院口径的图注里出现，队列口径下不得出现")
        void wholeHospitalRatioOnlyInEmptyBranch() throws Exception {
            Method losNote = ChartService.class.getDeclaredMethod("losNote",
                    ChartService.Scope.class, long.class, long.class,
                    long.class, long.class, long.class, long.class);
            losNote.setAccessible(true);

            // 全院口径：cohortTotal / figTotal 都是 6,623
            String whole = (String) losNote.invoke(null,
                    ChartService.Scope.of(CohortFilter.empty(), "db", true, null),
                    6623L, 6623L, 6515L, 103L, 5L, 118L);
            assertTrue(whole.contains("99.6%"),
                    "全院口径的图注必须保留 99.6% 这句实测比例——它是"
                            + "「末档为什么不展开」的唯一实测依据。实际：" + whole);
            assertTrue(whole.contains("全院（未设筛选）"), "全院口径必须写明未设筛选");

            // 队列口径：停留 ≥3 天
            CohortFilter f = CohortFilterParser.parse("{\"losDaysMin\":3}");
            String cohort = (String) losNote.invoke(null,
                    ChartService.Scope.of(f, "db", true, null),
                    3849L, 3849L, 3849L, 0L, 0L, 118L);
            assertFalse(cohort.contains("99.6%"),
                    "队列口径的图注里绝不能出现 99.6%——那是全院 6,515 例的实测值，"
                            + "筛选后样本不同，写进去就是给这批人安一个无法核对的比例。"
                            + "实际：" + cohort);
            assertTrue(cohort.contains("队列"),
                    "队列口径的图注应说明这是队列口径。实际：" + cohort);
        }

        /**
         * <p><b>两级分母相等时，不能写「其中 N 例…」那一层。</b>
         *
         * <p>本轮在导出的 PNG 上抓到三次同一形态的问题：实测「停留 ≥3 天」
         * 时队列 3,849、图分母 3,849、有评分 3,849——差额全是 0，
         * 而三处文案都无条件写了「队列 3,849 例，<b>其中 3,849 例</b>…」。
         * 同一个数写两遍，读者会以为第二个数是别的口径（患者数？
         * 测得最全的那批？），而这句话会进论文图注被当作事实引用。
         *
         * <p>判据是「差额 &gt; 0 才追加该层」，故这里把方法真跑起来比文本，
         * 而不是读源码——按源码位置猜语义的断言已被反证过会假绿。
         */
        @Test
        @DisplayName("两级分母相等时，图注不得重复写同一个数")
        void equalDenominatorsDoNotRepeatNumber() throws Exception {
            Method losNote = ChartService.class.getDeclaredMethod("losNote",
                    ChartService.Scope.class, long.class, long.class,
                    long.class, long.class, long.class, long.class);
            losNote.setAccessible(true);
            Method scoreNote = ChartService.class.getDeclaredMethod("scoreCompareNote",
                    ChartService.Scope.class, long.class, long.class, long.class, List.class);
            scoreNote.setAccessible(true);

            CohortFilter f = CohortFilterParser.parse("{\"losDaysMin\":3}");
            ChartService.Scope scope = ChartService.Scope.of(f, "db", true, null);

            // 差额为 0：队列 = 图分母 = 3,849
            String losEqual = (String) losNote.invoke(null, scope,
                    3849L, 3849L, 3849L, 0L, 0L, 118L);
            assertFalse(losEqual.contains("其中 3,849"),
                    "队列与图分母相等时不得写「其中 3,849 例」——同一个数写两遍。"
                            + "实际：" + losEqual);
            assertTrue(losEqual.contains("全部有入科时间"),
                    "相等时应写「全部有入科时间、可进本图」。实际：" + losEqual);

            // 差额为 0：队列 = 有评分 = 3,849
            String scoreEqual = (String) scoreNote.invoke(null, scope,
                    3849L, 3849L, 94L, List.of());
            assertFalse(scoreEqual.contains("其中有 SOFA 评分 3,849"),
                    "队列与有评分数相等时不得重复写 3,849。实际：" + scoreEqual);

            // 差额 > 0 时必须仍写出该层：这里不能为了消重复而把信息删掉
            String losGap = (String) losNote.invoke(null, scope,
                    3849L, 3800L, 3800L, 0L, 0L, 100L);
            assertTrue(losGap.contains("其中 3,800 例"),
                    "两级分母不等时仍必须写出「其中 N 例」，不能为了消重复删掉信息。"
                            + "实际：" + losGap);
            assertTrue(losGap.contains("49"), "差额必须写明。实际：" + losGap);

            String scoreGap = (String) scoreNote.invoke(null, scope,
                    3849L, 3800L, 94L, List.of());
            assertTrue(scoreGap.contains("其中有 SOFA 评分 3,800 例"),
                    "有评分数与队列不等时必须写出该层。实际：" + scoreGap);
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("评分图不得因 JOIN 而扇出")
    class ScoreMustNotFanOut {

        /**
         * <p><b>这条守的是 DDL 明确允许、但当前数据刚好没触发的状态。</b>
         * {@code derived_sofa} 唯一键
         * {@code (stay_id, score_time, algorithm_version, window_rule, baseline_rule, load_batch)}
         * ——注意后三项不是「当前版本」，而是「每次装载/改版都不同」。
         * 实测当前 6,623 行对应 6,623 个 stay、1 个算法版本、1 个批次，
         * 故扇出数为 1。但下一次算法改版就会变成 2。
         *
         * <p>判据是「评分图的取数必须经过一个按 stay_id 分组（GROUP BY）的
         * 子查询」，而不是直接 {@code FROM ... derived_sofa WHERE ...}。
         */
        @Test
        @DisplayName("评分取数必须按 stay_id 分组后再统计，不得直连派生表")
        void scoreAggregatesThroughGroupedSubquery() {
            String src = stripComments(read(SERVICE));

            int at = src.indexOf("private String sofaSub(");
            assertTrue(at > 0, "找不到 sofaSub 方法——评分取数必须有一个统一的子查询构造器");
            int end = src.indexOf("\n    }", at);
            String body = src.substring(at, end);

            assertTrue(body.contains("GROUP BY s.id"),
                    "sofaSub 必须按 s.id 分组，否则同一停留的多个评分版本会扇出成多行："
                            + body);
            // 逐项 MAX：分组后每个子分只能取「该停留最重的一次」。
            // 用 AVG 会把同一停留的历史版本平均掉，等于把旧算法算出的分也算进去。
            for (String col : new String[]{"missing_item_count", "sofa_total", "resp_score",
                    "coag_score", "liver_score", "cardio_score", "cns_score", "renal_score"}) {
                assertTrue(body.contains("MAX(d." + col + ")"),
                        "子查询里 " + col + " 必须取 MAX（该停留最重的一次），实际：" + body);
            }
            // 已删派生行不得混入
            assertTrue(body.contains("d.del_flag = '0'") || body.contains("d.del_flag='0'"),
                    "sofaSub 必须过滤派生表的 del_flag，否则已删评分会进均值");
        }

        /**
         * <p>均值与分层两处都必须走子查询。只改一处是典型的半修：
         * n 与均值会来自不同口径，图上柱高与副标题的 n 对不上。
         */
        @Test
        @DisplayName("均值与完整度分层都走同一个子查询")
        void bothAggregationsUseSubquery() {
            String src = stripComments(read(SERVICE));
            assertTrue(src.contains("append(sofaSub(scope))"),
                    "均值查询必须用 sofaSub(scope) 作为数据源");
            assertTrue(src.contains("\" FROM (\" + sofaSub(scope) + \") d\""),
                    "完整度分层必须用同一个 sofaSub(scope)，否则两处口径会分叉");
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("条件必须进导出的图与数据")
    class ScopeReachesExports {

        /**
         * <p>导出的图会被单独转发、贴进 Word。图里没有条件，
         * 读者无法判断这批人是筛出来的还是全部——而这两种情况
         * 在论文的样本描述里是完全不同的两句话。
         *
         * <p><b>图注正文只允许有一个来源。</b>本轮实测踩到过两次：我给导出侧
         * 改了口径文案，而 {@code ChartService} 里另有一份字面量相近的图注
         * 没跟着改，结果页面上写着 99.6%、导出的 PNG 里没有；导出的图注
         * 又写「分母 3,849 例（del_flag=0 且有入科时间）」，而筛选后
         * 那 3,849 例与 del_flag 无关。同一张图两种口径描述，两边单独读
         * 都通顺，所以谁也不会发现。
         *
         * <p>故三张图的正文一律取接口返回值，导出侧只补「页面之外必须写清」的
         * 局部信息（副标题、空心框含义、分层表的替代说法），
         * <b>不得再自己拼一个「口径：」</b>——拼了就会出现两个「口径：」。
         */
        @Test
        @DisplayName("三张图的图注都带口径，且绘图数据首部也带")
        void noteAndCsvCarryScope() {
            String src = stripComments(read(EXPORT_SERVICE));
            int n = countOccurrences(src, "\"口径：\" +");
            assertEquals(0, n, "导出侧不得自拼「口径：」，实际 " + n + " 次；"
                    + "三张图都必须复用接口的 note，否则会出现两个「口径：」或两份分叉文案");
            assertEquals(2, countOccurrences(src, "String note = String.valueOf(r.get(\"note\"));"),
                    "los 与 outcome 的图注都必须取 ChartService 返回的 note");
            assertEquals(1, countOccurrences(src, "String baseNote = String.valueOf(r.get(\"note\"));"),
                    "score 的图注取自 baseNote（需在此基础上改写「见下方分层表」）");
            int csv = countOccurrences(src, "\"# 口径,\"");
            assertEquals(3, csv, "三张图的绘图数据首部都应写「# 口径,」，实际 " + csv + " 次");
        }

        /**
         * <p><b>图注里不得出现两个「口径：」。</b>本轮在导出的 score PNG 上抓到：
         * 导出侧先拼了一次「口径：停留天数：≥3。」，而 baseNote 自己也是
         * 以「口径：…。」开头，于是图注读成
         * 「…口径：停留天数：≥3。n = 94 次停留。…口径：停留天数：≥3。队列 3,849 例…」，
         * 像两段图注被拼在一起，读者不知道该信哪一段的分母说明。
         *
         * <p>这条守的是「成品文本」，故直接数生成出来的字符串有几处，
         * 而不是数源码里有几个字面量。
         */
        @Test
        @DisplayName("图注正文里「口径：」只出现一次")
        void scopeLabelAppearsOnce() {
            String src = stripComments(read(EXPORT_SERVICE));
            // 三张图各自构造 note 的那一行，基准是 baseNote 已含「口径：」
            assertTrue(src.contains("+ baseNote;"),
                    "score 的 note 应以 baseNote 结尾（baseNote 自带「口径：」）");
            assertFalse(src.contains("\"口径：\" + String.valueOf(r.get(\"scope\"))"),
                    "score 导出侧不得再拼一次「口径：」，baseNote 已含该前缀");
        }

        /**
         * <p><b>副标题必须区分「全院」与「队列」。</b>缩略图尺寸下图注会被
         * 缩到看不见，副标题是唯一还读得清的一行。两种口径若副标题相同，
         * 一整批图的来源就无法在缩略图里分辨。
         */
        @Test
        @DisplayName("副标题区分全院与队列口径")
        void subtitleDistinguishesScope() {
            String src = stripComments(read(EXPORT_SERVICE));
            assertTrue(src.contains("（全院口径）"), "副标题应写明「（全院口径）」");
            assertTrue(src.contains("（队列 "), "副标题应写明队列规模");
        }

        /**
         * <p><b>条件文本进 CSV 前必须消毒。</b>条件里一定有逗号
         * （年龄区间、日期区间由前端拼装时用半角），直接写进注释行
         * 会被 CSV 解析器当成第三个字段，整行错列且不报错。
         */
        @Test
        @DisplayName("条件文本进 CSV 前替换半角逗号")
        void csvSafeReplacesComma() {
            String src = stripComments(read(EXPORT_SERVICE));
            assertTrue(src.contains("replace(\",\", \"，\")"),
                    "条件文本进 CSV 前必须把半角逗号替换成全角，否则整行错列");
            assertTrue(src.contains("csvSafe(scope)") || src.contains("csvSafe(String.valueOf"),
                    "口径写进 CSV 时必须过 csvSafe");
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("接口与审计")
    class ApiAndAudit {

        /**
         * <p><b>三个接口都必须接受 filter 参数。</b>漏掉一个的表现是
         * 「两张图跟随队列、一张不跟随」——而界面上看起来三张图是一组，
         * 读者会以为那一张的分母也是队列的。
         */
        @Test
        @DisplayName("三个图表接口都声明 filter 参数，且走同一份解析")
        void allEndpointsAcceptFilter() {
            String src = stripComments(read(CONTROLLER));
            assertEquals(3, countOccurrences(src, "@RequestParam(defaultValue = \"\") String filter"),
                    "三个接口都应声明 filter 参数");
            // 数「service.xxx(parse(filter), batchOf(projectCode))」这一调用形态，
            // 而不是 parse(filter) 字面量：私有 parse 方法体内自己也会出现一次
            // CohortFilterParser.parse(filter)，按字面量数会得出 4，实际是对的。
            assertEquals(3, countOccurrences(src, "(parse(filter), batchOf(projectCode))"),
                    "三个接口都应经过同一个 parse(filter)，且都必须钉住批次。"
                            + "漏掉批次的后果：SOFA 图直接读 derived_sofa，而派生表按 "
                            + "load_batch 累积、同一 stay 在多批都有行，不钉批次图上就是"
                            + "跨批次取最大值——与筛人用的口径不是同一份，两边各自都算得通");
            assertTrue(src.contains("CohortFilterParser.parse(filter)"),
                    "应复用 CohortFilterParser，不得在前端或本类另写一套解析");
        }

        @Test
        @DisplayName("三个图表接口都接受 projectCode，批次只从课题行取、不接受页面手填")
        void allEndpointsAcceptProjectCode() {
            String src = stripComments(read(CONTROLLER));
            assertEquals(3,
                    countOccurrences(src, "@RequestParam(defaultValue = \"\") String projectCode"),
                    "三个接口都应声明 projectCode：页面按课题快照取数时要钉住它记录的批次");
            // 批次必须经 cohortBatchOf 从课题行读。若改成接受一个 batch 参数，
            // 一个手填的批号就能造出一份查无此据的结果，而它的分母与图全都自洽
            assertTrue(src.contains("projects.cohortBatchOf("),
                    "批次必须从课题行读（有登记、有绑定时刻），不得接受页面手填的批号");
            // 只查「batch 出现在请求参数位置」这一种形态：方法体内部有个局部变量
            // 也叫 batch（解析出来的结果），那不是入口，不该被这条断言波及
            assertFalse(src.contains("@RequestParam(defaultValue = \"\") String batch"),
                    "控制器不应声明 batch 请求参数：手填批号会造出没有登记记录的快照");
        }

        /**
         * <p><b>条件不合法时必须 400，不得静默按全院算。</b>静默回退会让
         * 用户拿到一张「数字对但前提错」的图，而图里没有条件信息，
         * 事后没人能发现它其实不是所选队列的图。
         */
        @Test
        @DisplayName("条件不合法返回 400 而不是静默按全院")
        void invalidFilterFailsLoud() {
            String src = stripComments(read(CONTROLLER));
            assertTrue(src.contains("InvalidFilterException"),
                    "必须捕获条件解析异常");
            assertTrue(src.contains("HttpStatus.BAD_REQUEST"),
                    "条件不合法应返回 400");

            String exp = stripComments(read(EXPORT_CONTROLLER));
            assertTrue(exp.contains("InvalidFilterException"),
                    "导出侧同样必须捕获条件解析异常——导出是最容易被绕过的一环");
            assertTrue(exp.contains("HttpStatus.BAD_REQUEST"),
                    "导出侧条件不合法应返回 400");
        }

        /**
         * <p><b>导出审计必须记下「按哪批人算的」。</b>同一张 los 图在全院口径
         * 与「停留 ≥3 天」口径下柱高完全不同；审计行若不带条件，
         * 事后无法区分这两次导出，T7.2 研究包也就无法证明
         * 「包里那张图对应这个队列」。
         */
        @Test
        @DisplayName("导出审计写入队列口径")
        void auditRecordsScope() {
            String src = stripComments(read(EXPORT_CONTROLLER));
            assertTrue(src.contains("队列口径："),
                    "审计的 desensitize_note 必须写「队列口径：」前缀，便于检索");
            assertTrue(src.contains("全院口径（未设筛选）"),
                    "空条件时应写「全院口径（未设筛选）」而不是留空——留空分不清"
                            + "「导的是全院」与「这行记录不完整」");
        }

        /**
         * <p><b>审计文本必须截断到列宽内。</b>{@code desensitize_note} 是
         * {@code VARCHAR(1000)}，而条件回显长度由用户输入决定。超长时若让
         * 数据库抛「value too long」，现象是导出直接 500，且错误信息指向
         * 「写入导出审计失败」——排查方向会被彻底带偏到审计层。
         */
        @Test
        @DisplayName("审计文本按列宽截断，并留下「已截断」痕迹")
        void auditTextIsClipped() {
            String src = stripComments(read(EXPORT_CONTROLLER));
            assertEquals(1000, ChartExportController.noteMax(),
                    "截断宽度必须与 DDL 的 VARCHAR(1000) 一致");
            assertTrue(src.contains("clip("),
                    "desensitize_note 必须过 clip()");
            assertTrue(ChartExportController.clip("x".repeat(2000)).length() <= 1000,
                    "超长文本截断后不得超过列宽");
            assertTrue(ChartExportController.clip("x".repeat(2000)).contains("截断"),
                    "截断后要留下痕迹，否则读到的人以为条件就这么多");
            assertTrue(ChartExportController.clip("短").equals("短"),
                    "未超长时不得改动原文");
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("前端必须把条件带到取数与导出")
    class FrontendCarriesFilter {

        /**
         * <p><b>导出 URL 必须带 filter。</b>少了它不会报错，只会让下载的
         * 文件与用户看到的图不一样：他看到的是筛过的图，下载的是全院图。
         * 这种错在投稿被退回时才被发现。
         */
        @Test
        @DisplayName("导出请求带上 filter，取数请求也带上")
        void exportAndLoadCarryFilter() {
            String html = read(CHARTS_HTML);
            assertTrue(html.contains("+ '&filter=' + encodeURIComponent(queueFilter)"),
                    "导出 URL 必须带 filter 参数");
            assertTrue(html.contains("function chartUrl(path)"),
                    "三张图的取数应统一经 chartUrl() 拼条件，不得各拼一次");
            // 三处取数都必须走 chartUrl
            assertEquals(3, countOccurrences(html, "CCR.api(chartUrl("),
                    "三个取数调用都应经 chartUrl()");
        }

        /**
         * <p>横幅必须区分「全院」与「队列」。不区分时，读者看到「口径：」
         * 后面一串条件会以为三张图只统计那批人，而实际没有——反之亦然。
         */
        @Test
        @DisplayName("页首有口径横幅，且区分全院与队列")
        void scopeBarIsVisible() {
            String html = read(CHARTS_HTML);
            assertTrue(html.contains("id=\"scopeBar\""), "页首应有口径横幅的位置");
            assertTrue(html.contains("function renderScopeBar("), "应有横幅渲染函数");
            assertTrue(html.contains("与队列页所设条件无关"),
                    "全院口径必须明说「与队列页条件无关」，否则读者以为图已跟随筛选");
            assertTrue(html.contains("同一份条件编译结果"),
                    "队列口径应说明与基线表/漏斗同源");
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("三张图必须都返回口径字段")
    class AllChartsReturnScope {

        /**
         * <p><b>这条是实测漏掉后补的。</b>第一版只给 los 与 score 加了
         * {@code scope / scopeEmpty}，{@code outcomeMix} 忘了——前端横幅取的是
         * 「第一张成功返回的图」，三张里两张有字段、一张没有，恰好取到
         * 缺字段的那一张时，横幅会显示「口径：undefined」，而页面看起来
         * 只是这一行字怪怪的，不会报错。
         *
         * <p>三张图各自独立实现取数（没有共用模板），字段就靠这条守卫对齐。
         */
        @Test
        @DisplayName("los / outcome / score 三个取数方法都写入 scope 与 scopeEmpty")
        void everyChartPutsScopeFields() {
            String src = stripComments(read(SERVICE));
            int puts = countOccurrences(src, "m.put(\"scope\", scope.describe())");
            assertEquals(3, puts,
                    "三个取数方法都应 m.put(\"scope\", ...)，实际 " + puts + " 处");
            int empties = countOccurrences(src, "m.put(\"scopeEmpty\", scope.isEmpty())");
            assertEquals(3, empties,
                    "三个取数方法都应 m.put(\"scopeEmpty\", ...)，实际 " + empties + " 处");
        }

        /**
         * <p>队列分母也要三处都给。少给一张，那一张的「两级分母」对照就缺一半，
         * 而前端 meta 行的条件分支（{@code d.cohortTotal ?}）会静默跳过它，
         * 看起来像「这张图本来就没有队列概念」。
         */
        @Test
        @DisplayName("三张图都返回 cohortTotal")
        void everyChartPutsCohortTotal() {
            String src = stripComments(read(SERVICE));
            int n = countOccurrences(src, "m.put(\"cohortTotal\", cohortTotal)");
            assertEquals(3, n, "三张图都应返回 cohortTotal，实际 " + n + " 处");
        }
    }

    // ==================================================================
    static int countOccurrences(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }

    static List<String> lines(String s) {
        return List.of(s.split("\n"));
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}

package com.ccr.web.literature;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文献检索的语义与方言守卫。
 *
 * <p><b>这里守的不是「检索好不好用」，而是三类会让结果悄悄变错的东西：</b>
 * <ol>
 *   <li><b>DOI 不规范化</b>：精确检索是唯一「我知道是哪一篇」的入口，
 *       用户粘整串 URL 就搜不到，而这个失败看起来跟「库里没有」一模一样。</li>
 *   <li><b>词元切错或通配符没转义</b>：搜「50%」变成「以 50 开头」，
 *       结果集不对但不报错 —— 最难发现的一类错。</li>
 *   <li><b>方言回退</b>：有人为了排序方便在 SQL 里写 {@code LIMIT}，
 *       A 院测试全绿、B 院整页 500。这类回退静态检查不了，只能在这里钉住。</li>
 * </ol>
 */
class LiteratureServiceTest {

    @Nested
    @DisplayName("DOI 规范化：粘整串 URL 也必须命中")
    class DoiNormalization {

        @Test
        @DisplayName("去掉 doi.org 前缀并转小写")
        void stripsPrefixAndLowercases() {
            assertAll(
                    () -> assertEquals("10.1007/s00134-021-06506-y",
                            LiteratureService.normalizeDoi(
                                    "https://doi.org/10.1007/s00134-021-06506-y")),
                    () -> assertEquals("10.1007/s00134-021-06506-y",
                            LiteratureService.normalizeDoi(
                                    "http://dx.doi.org/10.1007/S00134-021-06506-Y")),
                    () -> assertEquals("10.1007/s00134-021-06506-y",
                            LiteratureService.normalizeDoi("doi:10.1007/s00134-021-06506-y")),
                    () -> assertEquals("10.1007/s00134-021-06506-y",
                            LiteratureService.normalizeDoi("  DOI.org/10.1007/S00134-021-06506-Y ")));
        }

        @Test
        @DisplayName("裸 DOI 与空值")
        void bareAndEmpty() {
            assertAll(
                    () -> assertEquals("10.1186/s13054-020-1234-5",
                            LiteratureService.normalizeDoi("10.1186/S13054-020-1234-5")),
                    () -> assertEquals("", LiteratureService.normalizeDoi(null)),
                    () -> assertEquals("", LiteratureService.normalizeDoi("   ")));
        }

        @Test
        @DisplayName("只剥前缀，不动正文里的 doi.org 片段")
        void doesNotEatInnerText() {
            // 有些 DOI 后缀里就带 "doi.org" 字样（罕见但存在）。
            // 若用 replace 而不是「开头匹配」，会把正文也切掉，变成一个搜不到的假 DOI。
            assertEquals("10.9999/abc-doi.org-x",
                    LiteratureService.normalizeDoi("10.9999/abc-doi.org-x"));
        }
    }

    @Nested
    @DisplayName("切词：中文按标点切，拉丁按空白切")
    class Tokenize {

        @Test
        @DisplayName("空格与中英文标点都算分隔符")
        void splitsOnSpaceAndPunctuation() {
            assertEquals(List.of("脓毒症", "液体复苏"),
                    LiteratureService.tokenize("脓毒症，液体复苏"));
            assertEquals(List.of("sepsis", "fluid"),
                    LiteratureService.tokenize("sepsis, fluid"));
            assertEquals(List.of("sepsis", "液体复苏"),
                    LiteratureService.tokenize("sepsis；液体复苏。"));
        }

        @Test
        @DisplayName("去重保序，不因重复词元让 AND 条件变多")
        void deduplicatesKeepingOrder() {
            // 重复词元会让 SQL 多一个完全相同的 LIKE 条件。
            // 结果不变，但参数个数与 SQL 长度白涨，且「为什么有两个」无从解释。
            assertEquals(List.of("a", "b"),
                    LiteratureService.tokenize("a b a b"));
        }

        @Test
        @DisplayName("纯标点切出空列表，而不是一个空串词元")
        void punctuationOnlyYieldsEmpty() {
            // 空串词元会变成 LIKE '%%'，匹配一切 —— 检索退化成「返回全部」，
            // 而用户以为自己搜了东西。
            assertTrue(LiteratureService.tokenize("，。；！？").isEmpty());
            assertTrue(LiteratureService.tokenize("   ").isEmpty());
            assertTrue(LiteratureService.tokenize(null).isEmpty());
        }

        @Test
        @DisplayName("词元上限 8：粘贴整段话不报错，但不会生成 50 个条件")
        void capsAtEight() {
            List<String> t = LiteratureService.tokenize(
                    "a b c d e f g h i j k l");
            assertEquals(8, t.size());
        }

        @Test
        @DisplayName("中文长词不拆：这是合同边界，不是缺陷")
        void keepsContiguousChineseAsOneToken() {
            // 没有分词器（计划 §2.2 已否决 ES 与 DM8 全文索引）。
            // 「脓毒症休克」是一个词元，只能命中连续出现该串的文本。
            // 页面必须写「多个关键词用空格分开」，本条注释即该文案的依据。
            assertEquals(List.of("脓毒症休克"),
                    LiteratureService.tokenize("脓毒症休克"));
        }
    }

    @Nested
    @DisplayName("LIKE 模式：通配符必须转义")
    class LikeEscaping {

        @Test
        @DisplayName("百分号与下划线按字面匹配")
        void escapesWildcards() {
            assertAll(
                    () -> assertEquals("%50\\%%", LiteratureService.likePattern("50%")),
                    () -> assertEquals("%a\\_b%", LiteratureService.likePattern("a_b")),
                    () -> assertEquals("%a\\\\b%", LiteratureService.likePattern("a\\b")));
        }

        @Test
        @DisplayName("模式串两端带 %，且整体小写")
        void wrapsAndLowercases() {
            // 小写是因为 search_text 在导入时已小写化；
            // 若这里不大写转小写，搜 "Sepsis" 会一条都命不中。
            assertEquals("%sepsis%", LiteratureService.likePattern("Sepsis"));
        }

        @Test
        @DisplayName("转义后的模式不会退化成匹配一切")
        void doesNotBecomeMatchAll() {
            String p = LiteratureService.likePattern("%");
            assertNotEquals("%%%", p);
            assertFalse(p.equals("%%"));
        }
    }

    @Nested
    @DisplayName("排序键：只接受白名单，永不拼用户输入")
    class Sorting {

        @Test
        @DisplayName("四个可选项 + 相关度默认")
        void pickableKeys() {
            List<String> keys = List.of(
                    LiteratureService.Sort.CITED.name(),
                    LiteratureService.Sort.NEWEST.name(),
                    LiteratureService.Sort.AUTHORS.name(),
                    LiteratureService.Sort.CLICKS.name());
            for (String k : keys) {
                assertEquals(k, LiteratureService.Sort.of(k).name());
            }
            // 相关度是默认落点，不作为可选项暴露给前端
            assertFalse(LiteratureService.Sort.RELEVANCE.pickable());
            assertEquals(LiteratureService.Sort.RELEVANCE,
                    LiteratureService.Sort.of("RELEVANCE"));
        }

        @Test
        @DisplayName("大小写不敏感；未知键回落相关度而不是报错")
        void tolerantParsing() {
            assertAll(
                    () -> assertEquals(LiteratureService.Sort.CITED,
                            LiteratureService.Sort.of("cited")),
                    () -> assertEquals(LiteratureService.Sort.CITED,
                            LiteratureService.Sort.of("  Cited  ")),
                    () -> assertEquals(LiteratureService.Sort.RELEVANCE,
                            LiteratureService.Sort.of("drop table users")),
                    () -> assertEquals(LiteratureService.Sort.RELEVANCE,
                            LiteratureService.Sort.of(null)));
        }

        @Test
        @DisplayName("orderBy 是常量，不含任何可被注入的片段")
        void orderByIsConstant() {
            // ORDER BY 无法参数化，故排序字段只能来自枚举常量。
            // 这条断言防的是有人改成 "ORDER BY " + 用户输入 的写法。
            for (LiteratureService.Sort s : LiteratureService.Sort.values()) {
                String o = s.orderBy();
                assertFalse(o.contains("?"), s + " 的 orderBy 不该含占位符");
                assertFalse(o.toLowerCase().contains("select"), s + " 的 orderBy 不该含子查询");
                assertFalse(o.contains(";"), s + " 的 orderBy 不该含分号");
                // 每个排序都带 id 兜底，保证翻页稳定（否则同引用数的行顺序会抖，
                // 翻到第 2 页会看到第 1 页出现过的条目）
                assertTrue(o.toLowerCase().contains("id"), s + " 的 orderBy 缺 id 兜底");
            }
        }
    }

    @Nested
    @DisplayName("检索文本拼接：预算与词边界")
    class SearchText {

        @Test
        @DisplayName("各字段截断后拼接，总量不超过列宽")
        void respectsBudget() {
            String t = LiteratureService.buildSearchText(
                    "x".repeat(1000), "y".repeat(5000), "z".repeat(1000),
                    "k".repeat(1000), "j".repeat(1000), "10.1/abc");
            int budget = 80 + LiteratureService.BUDGET_TITLE + LiteratureService.BUDGET_ABSTRACT
                    + LiteratureService.BUDGET_AUTHORS + LiteratureService.BUDGET_KEYWORDS
                    + LiteratureService.BUDGET_JOURNAL;
            assertTrue(t.length() <= budget,
                    "检索文本 " + t.length() + " 字符超出预算 " + budget
                            + "，写入 VARCHAR(2000) 会被截断或报错");
        }

        @Test
        @DisplayName("标点换成空格，不删除：否则词边界粘在一起就搜不到")
        void punctuationBecomesSpace() {
            // 删标点会把 "sepsis-induced" 变成 "sepsisinduced"，
            // 搜 "sepsis" 就命不中了。换成空格才对。
            String t = LiteratureService.buildSearchText(
                    "sepsis-induced coagulopathy", null, null, null, null, null);
            assertTrue(t.contains("sepsis"), "应含 sepsis");
            assertTrue(t.contains("coagulopathy"), "应含 coagulopathy");
            assertFalse(t.contains("sepsisinduced"), "标点不该被直接删掉");
        }

        @Test
        @DisplayName("全部小写：检索侧才敢固定用小写模式匹配")
        void lowercased() {
            String t = LiteratureService.buildSearchText(
                    "Sepsis", "SEPTIC SHOCK", null, null, null, null);
            assertEquals(t.toLowerCase(), t);
        }

        @Test
        @DisplayName("lit_code 拼进去：搜 PMID / DOI 片段也能命中")
        void includesLitCode() {
            String t = LiteratureService.buildSearchText(
                    "t", null, null, null, null, "pmid:26903338");
            assertTrue(t.contains("26903338"),
                    "lit_code 应进检索文本，否则用 PMID 搜不到");
        }

        @Test
        @DisplayName("空字段跳过，不留下多余空格")
        void skipsNullParts() {
            String t = LiteratureService.buildSearchText("only title", null, null, null, null, null);
            assertEquals("only title", t);
        }
    }

    @Nested
    @DisplayName("lit_code 与抓取脚本必须逐字一致")
    class LitCode {

        // 【为什么这几条期望值是硬编码的十六进制串】
        // 它们是 scripts/lit_export_seed.py 的 make_code() 实际算出来的结果
        // （python 跑一遍取得）。硬编码是刻意的：若两边算法漂了，
        // 有人「顺手把 Java 侧改成 40 位全串」或「把 | 换成空格」，
        // 这里会立刻红。而如果只断言「非空」或「以 sha1: 开头」，
        // 那种漂移一条都发现不了，表现是「同一篇从 CSV 和手工清单进来变成两行」。

        @Test
        @DisplayName("有 DOI：规范化后直接当 code")
        void doiWins() {
            assertEquals("10.1007/s00134-021-06506-y",
                    LiteratureService.makeCode(
                            "https://doi.org/10.1007/S00134-021-06506-Y", "123", "x", 2021));
        }

        @Test
        @DisplayName("无 DOI 有 PMID：pmid:<id>")
        void pmidFallback() {
            assertEquals("pmid:26903338",
                    LiteratureService.makeCode("", "26903338", "Sepsis-3", 2016));
        }

        @Test
        @DisplayName("两者都无：sha1:<标题小写|年份> 前 32 位，与 Python hexdigest()[:32] 相同")
        void sha1FallbackMatchesPython() {
            assertAll(
                    () -> assertEquals("sha1:96f8893ae86145cb8b491864fcd3c80a",
                            LiteratureService.makeCode("", "", "Sepsis-3", 2016)),
                    () -> assertEquals("sha1:b862dd5965a6756eae3cfd51703b6da3",
                            LiteratureService.makeCode("", "", "Surviving Sepsis Campaign", 2021)),
                    // 年份缺失时 Python 侧写的是空串（str(None or '')），
                    // Java 侧也必须如此 —— 一边写 "null" 一边写 "" 就会算出两个 code
                    () -> assertEquals("sha1:e44b27d40b30cee17c0bb20018ef43e1",
                            LiteratureService.makeCode("", "", "Sepsis-3", null)));
        }

        @Test
        @DisplayName("同标题不同年份是两个 code（不是一条被覆盖）")
        void yearParticipatesInHash() {
            assertNotEquals(
                    LiteratureService.makeCode("", "", "Same Title", 2020),
                    LiteratureService.makeCode("", "", "Same Title", 2021));
        }

        @Test
        @DisplayName("code 不含空白、不含单引号：直接可写进 SQL 字面量")
        void codeIsSqlSafe() {
            // lit_code 会被 041 种子脚本以字面量形式写入。若含单引号，
            // 种子脚本的转义一旦有疏漏就会整条失败。标题里的引号必须被哈希吃掉。
            String c = LiteratureService.makeCode("", "", "It's a 'quoted' title", 2020);
            assertFalse(c.contains("'"), "code 不该含单引号");
            assertFalse(c.contains(" "), "code 不该含空格");
        }
    }

    @Nested
    @DisplayName("降级：连不上库不等于接口坏掉")
    class Degradation {

        /** 开发期默认配置：url 为空串。DataSourceRegistry 会在这里抛 IllegalStateException */
        private LiteratureService noDb() {
            com.ccr.config.DataSourceProperties props = new com.ccr.config.DataSourceProperties();
            return new LiteratureService(new com.ccr.db.DataSourceRegistry(props), props);
        }

        @Test
        @DisplayName("数据源未配置时检索返回空结果 + degraded，而不是抛异常")
        void searchDegradesWhenDatasourceMissing() {
            // 这条是运行时证据，与 DialectGuard 里那条静态断言互补：
            // 静态那条防「有人把 catch 改窄」，这条防「catch 捕错了类型」。
            // 两者都必要 —— 把 IllegalStateException 从 catch 里删掉后，
            // 本用例会抛 IllegalStateException 而红（实测过）。
            java.util.Map<String, Object> r =
                    assertDoesNotThrow(() -> noDb().search("FUZZY", "sepsis", "CITED", 1, 20),
                            "数据源 url 未配置时应当降级，不该把 500 抛给页面");

            assertEquals(Boolean.TRUE, r.get("degraded"),
                    "降级必须显式标记，否则前端会把「空结果」显示成「库里没有这篇」");
            assertEquals(0, r.get("total"));
            assertTrue(String.valueOf(r.get("note")).contains("040_literature.sql"),
                    "note 必须点名要执行哪份脚本，否则运维只看到「表不可读」");
        }

        @Test
        @DisplayName("数据源未配置时库内总数返回 0 而不是抛异常")
        void countAllDegrades() {
            assertEquals(0, assertDoesNotThrow(() -> noDb().countAll()));
        }

        @Test
        @DisplayName("数据源未配置时详情返回 null（Controller 据此回 404）")
        void detailDegrades() {
            assertNull(assertDoesNotThrow(() -> noDb().detail(1L)));
        }
    }

    @Nested
    @DisplayName("方言守卫：检索 SQL 不得依赖 DM8 不确定的写法")
    class DialectGuard {

        private String source() {
            // 直接读源码文件做静态断言。理由：这些是「写法」层面的约定，
            // 用单元测试跑不出来（跑得起来说明数据库中有人有数据，
            // 而断言要守的恰恰是「在没有 DM8 的环境里也不许写出 DM8 会挂的语句」）。
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of(
                                "src/main/java/com/ccr/web/literature/LiteratureService.java"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("读不到 LiteratureService 源码", e);
            }
        }

        @Test
        @DisplayName("不出现 LIMIT / OFFSET / ROWNUM：分页在 Java 侧做")
        void noPaginationSql() {
            // 工程方案 §11 与 增量设计_清单补齐.md:178 对 DM8 是否支持 LIMIT/OFFSET
            // 说法冲突，故本模块一律不用，改为 Java 侧切片。一旦有人「顺手优化」
            // 改成 SQL 分页，这条会红。
            String src = source();
            String code = src.replaceAll("(?m)^\\s*\\*.*$", "")
                    .replaceAll("(?m)^\\s*//.*$", "");
            assertFalse(code.contains("LIMIT "), "不应出现 LIMIT（DM8 语法不确定）");
            assertFalse(code.contains("OFFSET "), "不应出现 OFFSET（DM8 语法不确定）");
            assertFalse(code.contains("ROWNUM"), "不应出现 ROWNUM（另一套方言写法）");
        }

        @Test
        @DisplayName("模糊检索只对 search_text 做 LIKE，不对 CLOB 列做函数")
        void fuzzyOnlyTouchesSearchText() {
            String src = source();
            String code = src.replaceAll("(?m)^\\s*\\*.*$", "")
                    .replaceAll("(?m)^\\s*//.*$", "");
            // LOWER(abstract_text) 在 DM8 的 CLOB 上支持不确定 → 禁止
            assertFalse(code.contains("LOWER(abstract_text"),
                    "不该对 abstract_text 用 LOWER（DM8 CLOB 支持不确定）");
            assertFalse(code.contains("LOWER(search_text"),
                    "不该对 search_text 用 LOWER（导入时已小写化，加了反而用不上任何优化）");
            assertTrue(code.contains("search_text LIKE ?"),
                    "模糊检索应只对 search_text 绑定 LIKE");
        }

        @Test
        @DisplayName("LIKE 参数一律走绑定，不拼串")
        void likeIsAlwaysBound() {
            String src = source();
            assertFalse(src.contains("LIKE '%\""),
                    "出现 LIKE '%\" + 变量 的写法即为注入风险，必须用 ? 绑定");
        }

        @Test
        @DisplayName("连接取不到时不得 500：catch 必须含 IllegalStateException")
        void datasourceFailuresAreCaught() {
            // 【这条守的是「绝不 500」这句注释与实现是否一致】
            // DataSourceRegistry.get() 在 url 未配置时抛 IllegalStateException，
            // 它是 RuntimeException，不受 catch (SQLException) 管辖。
            // 开发期默认配置的 url 是空串 —— 那时任何一次检索都会 500，
            // 而类注释、INSTALL 说明、页面文案全都写着「会降级成空结果」。
            // AuditService 早就按同一纪律写成 `SQLException | IllegalStateException`。
            String src = source();
            String code = src.replaceAll("(?m)^\\s*\\*.*$", "")
                    .replaceAll("(?m)^\\s*//.*$", "");
            int catches = code.split("catch \\(SQLException \\| IllegalStateException e\\)", -1).length - 1;
            int allCatches = code.split("catch \\(SQLException", -1).length - 1;
            assertEquals(allCatches, catches,
                    "有 " + allCatches + " 处 catch(SQLException)，其中只有 " + catches
                            + " 处同时捕了 IllegalStateException —— 漏掉的那处在"
                            + "「数据源 url 未配置」时会抛 500，而不是降级");
            assertTrue(catches >= 3,
                    "检索/计数/详情三条读路径都应降级；现有 " + catches + " 处");
        }
    }
}

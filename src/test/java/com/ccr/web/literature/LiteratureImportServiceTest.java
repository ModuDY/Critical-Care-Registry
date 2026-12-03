package com.ccr.web.literature;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 导入解析段的判据（不连数据库）。
 *
 * <p>这一层决定「一份文件里哪些行能进库、进库时字段长什么样」。
 * 它出错的方式几乎全是<b>静默的</b>：
 * <ul>
 *   <li>lit_code 没重新规范化 → 同一篇 DOI 大小写不同就进两行；</li>
 *   <li>search_text 没拼摘要 → 数据都在，但模糊检索搜不到，看起来像「库里没有」；</li>
 *   <li>编码不是 UTF-8 时宽容解码 → DOI 变形 → 唯一键算错。</li>
 * </ul>
 * 三条都不会报错，只会让检索结果在某天变得不对。
 */
class LiteratureImportServiceTest {

    private static com.ccr.config.DataSourceProperties schemas() {
        var props = new com.ccr.config.DataSourceProperties();
        props.getResearch().getSchemas().setCore("zing_ccr_db_prod");
        return props;
    }

    private static final String HEAD =
            "lit_code,title,abstract_text,journal_name,pub_year,pub_date,volume,issue,pages,"
                    + "doi,pmid,cited_by_count,author_count,institution_count,first_author,"
                    + "authors_text,keywords,language,source_name,snapshot_date";

    /**
     * 只用来提供 parse：DB 相关的入口在这几条用例里不会被调用。
     *
     * <p>构造器会从 {@link com.ccr.config.DataSourceProperties} 取 schema，
     * 所以不能传 null —— 那会在构造期 NPE，而报错信息是
     * 「测试初始化失败」，与真正被测的解析逻辑毫无关系。
     */
    private static final LiteratureImportService SVC = new LiteratureImportService(
            null, schemas());

    private static LiteratureImportService.Parsed parse(String body) {
        return SVC.parse((HEAD + "\n" + body).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 一条完整的 20 列记录。
     *
     * <p>{@code year} 同时写进 {@code pub_year} 与 {@code pub_date} 的年份部分 ——
     * 两处不一致的数据是存在的（源库把年份与日期分开填），但在测试里
     * 让它们不一致只会让断言难以解释。需要刻意制造差异时，调用方自己 replace。
     */
    private static String row(String code, String title, String doi, String pmid, String year) {
        String y = (year == null || year.isBlank()) ? "2021" : year;
        return code + "," + title + ",,," + y + "," + y + "-07-01,47,7,1181-1192,"
                + doi + "," + pmid + ",3878,42,9,Evans L,\"Evans L, Rhodes A\",sepsis;guideline,eng,epmc,2026-12";
    }

    @Nested
    @DisplayName("唯一键")
    class Codes {

        @Test
        @DisplayName("DOI 的大小写与 https://doi.org/ 前缀被规范化掉")
        void doiNormalized() {
            var p = parse(row("HTTPS://DOI.ORG/10.1007/S00134-021-06506-Y", "A", "", "", "2021"));
            assertEquals(1, p.pending().size(), "errors=" + p.errors().items()
                    + " read=" + p.read());
            assertEquals("10.1007/s00134-021-06506-y", p.pending().get(0).litCode(),
                    "不规范化的话，同一篇从不同网页复制进来的 DOI 会进两行，"
                            + "而两行的引用数还不一样");
        }

        @Test
        @DisplayName("文件里没有 lit_code 时按 DOI → pmid → sha1 的顺序算")
        void codeComputedWhenMissing() {
            var byDoi = parse(row("", "A", "10.1000/x", "12345", "2021"));
            assertEquals("10.1000/x", byDoi.pending().get(0).litCode());

            var byPmid = parse(row("", "A", "", "12345", "2021"));
            assertEquals("pmid:12345", byPmid.pending().get(0).litCode(),
                    "无 DOI 时退到 pmid，否则这类文献每次导入都会新增一行");

            var byHash = parse(row("", "A Study", "", "", "2021"));
            assertTrue(byHash.pending().get(0).litCode().startsWith("sha1:"),
                    "两者都没有时用标题+年份的哈希，且算法必须与抓取脚本一致");
        }

        @Test
        @DisplayName("同一份文件内重复的 lit_code 只留第一条，计入 skipped")
        void inFileDuplicates() {
            // 真实场景：有人从两个检索式各导一份再拼起来。
            // 若两条都写，后一条覆盖前一条，而「跳过多少」是管理员发现
            // 「我给的文件重复了」的唯一线索。
            var p = parse(row("10.1/a", "First", "", "", "2021") + "\n"
                    + row("10.1/a", "Second", "", "", "2021"));
            assertEquals(1, p.pending().size());
            assertEquals("First", p.pending().get(0).title(), "应保留第一条");
            assertEquals(1, p.duplicatesInFile());
        }

        @Test
        @DisplayName("同标题不同年份是两条文献，不能被合并")
        void sameTitleDifferentYear() {
            // 【注意】row() 的第三个参数是 pub_year，但 pub_date 里也藏着一个年份。
            // 哈希只用 pub_year（标题+年份），所以这里必须让两行的 pub_year 真的不同，
            // 否则这条用例验的其实是「两行完全一样」——那本来就该合并成一条。
            var p = parse(row("", "Annual Report", "", "", "2021") + "\n"
                    + row("", "Annual Report", "", "", "2022").replace("2021-07-01", "2022-07-01"));
            assertEquals(2, p.pending().size(),
                    "年份参与哈希正是为了这一条：同名的年度报告是不同文献");
        }
    }

    @Nested
    @DisplayName("校验与错误行号")
    class Validation {

        @Test
        @DisplayName("标题为空的行被拒绝，且报的行号能在 Excel 里对上")
        void emptyTitleReportedWithLine() {
            // 表头是第 1 行，所以第一条数据是第 2 行。
            var p = parse(row("10.1/a", "", "", "", "2021") + "\n"
                    + row("10.1/b", "Good", "", "", "2021"));
            assertEquals(1, p.pending().size(), "坏行不该阻断好行");
            assertEquals(1, p.errors().total());
            assertEquals(2, p.errors().items().get(0).get("line"),
                    "报第 2 行而不是第 1 行：管理员要拿这个数字去 Excel 里跳");
        }

        @Test
        @DisplayName("年份不是整数时报错而不是静默当空")
        void badYearReported() {
            // 静默当空会让「最新」排序把它排到最后，看起来像排序坏了。
            var p = parse(row("10.1/a", "A", "", "", "2021年").replace(",,2021年,", ",,2021年,"));
            assertEquals(0, p.pending().size());
            assertTrue(String.valueOf(p.errors().items().get(0).get("reason")).contains("pub_year"));
        }

        @Test
        @DisplayName("日期只认 yyyy-MM-dd 与 yyyy，其它形态报错而不是猜")
        void badDateReported() {
            String bad = row("10.1/a", "A", "", "", "2021").replace(",2021-07-01,", ",07/2021,");
            var p = parse(bad);
            assertEquals(0, p.pending().size(),
                    "猜着解会静默变成某个别的日期，而排序依赖它");
            assertTrue(String.valueOf(p.errors().items().get(0).get("reason")).contains("日期"));
        }

        @Test
        @DisplayName("只有年份的日期回填 01-01")
        void yearOnlyFilledToJan1() {
            String r = row("10.1/a", "A", "", "", "2021").replace(",2021-07-01,", ",2021,");
            var p = parse(r);
            assertEquals("2021-01-01", p.pending().get(0).pubDate());
        }

        @Test
        @DisplayName("引号数带千分位的被正确读成整数")
        void thousandsSeparator() {
            String r = row("10.1/a", "A", "", "", "2021").replace(",3878,", ",\"1,234\",");
            var p = parse(r);
            assertEquals(1234, p.pending().get(0).citedByCount(),
                    "Excel 导出的数字带千分位，读成 0 会让排序看起来完全随机");
        }

        @Test
        @DisplayName("缺 title 列整份拒收，而不是逐行报 500 次")
        void missingTitleColumnRejectsFile() {
            var e = assertThrows(LiteratureCsv.CsvFormatException.class,
                    () -> SVC.parse("doi,pub_year\n10.1/a,2021\n".getBytes(StandardCharsets.UTF_8)));
            assertTrue(e.getMessage().contains("title"),
                    "错误必须点名缺的是哪一列，并回显当前表头——"
                            + "否则管理员不知道自己那份文件的表头到底出了什么问题");
        }

        @Test
        @DisplayName("错误明细最多回 100 条，但总数照实报")
        void errorsTruncatedButCounted() {
            // 一个坏脚本导出的文件可能有几千行坏行。全量回传会让响应体上兆，
            // 而只回前几条又不报总数，会让管理员以为「就这几条」。
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 150; i++) {
                sb.append(row("10.1/" + i, "", "", "", "2021")).append('\n');
            }
            var p = parse(sb.toString());
            assertEquals(150, p.errors().total());
            assertEquals(LiteratureImportService.MAX_ERRORS, p.errors().items().size());
        }
    }

    @Nested
    @DisplayName("字段规范化")
    class Fields {

        @Test
        @DisplayName("search_text 必须含摘要——否则模糊检索搜不到正文")
        void searchTextIncludesAbstract() {
            // 【这条守的是本模块最隐蔽的一类失败】
            // 数据全都进库了、列表页也能看到标题，但用户搜摘要里的词永远 0 条，
            // 于是他认为「我们院没有这方面的文献」。
            var p = parse(row("10.1/a", "Title here", "", "", "2021")
                    .replace(",,,2021", ",\"Sepsis induced cardiomyopathy\",,2021"));
            String st = p.pending().get(0).searchText();
            assertTrue(st.contains("sepsis induced cardiomyopathy"),
                    "搜索结果里没有任何摘要词：库里明明有这篇，搜正文却搜不到");
            assertTrue(st.contains("title here"));
        }

        @Test
        @DisplayName("超长摘要按字符截断，不切坏汉字")
        void abstractTruncatedByChars() {
            String longAbs = "脓毒症".repeat(800);   // 2400 字
            var p = parse(row("10.1/a", "Title", "", "", "2021")
                    .replace(",,,2021", ",\"" + longAbs + "\",,2021"));
            String abs = p.pending().get(0).abstractText();
            assertEquals(LiteratureImportService.MAX_ABSTRACT, abs.length(),
                    "截断必须按字符数：按字节切会把一个汉字切成半个，入库即乱码");
            // 2000 不是 3 的整数倍，所以截断点落在「症|脓」之间 ——
            // 那正是最容易切坏的位置。断言「结果就是原文的前 2000 个字符」，
            // 既证明没切坏汉字，也证明没有多截。
            assertEquals(longAbs.substring(0, LiteratureImportService.MAX_ABSTRACT), abs);
        }

        @Test
        @DisplayName("snapshot_date 缺失时回落到今天，而不是留空")
        void snapshotDefaultsToToday() {
            String r = row("10.1/a", "A", "", "", "2021").replace(",2026-12", ",");
            var p = parse(r);
            assertNotNull(p.pending().get(0).snapshotDate(),
                    "留空会让页面显示「引用 3878（截至 —）」，比不显示更可疑——"
                            + "读者会以为是系统坏了，而不是数据没带日期");
        }

        @Test
        @DisplayName("空字符串字段入库为 NULL，不是空串")
        void blanksBecomeNull() {
            // 空串与 NULL 在页面上都是「—」，但在 SQL 里不同：
            // 空串会让「LOWER(doi) = ?」这类判断多一个坑，也会让
            // 「这一列有多少缺失」的统计算错。
            var p = parse(row("10.1/a", "A", "", "", "2021"));
            assertNull(p.pending().get(0).doi(), "空 DOI 必须是 NULL");
            assertNull(p.pending().get(0).journalName());
        }
    }

    @Nested
    @DisplayName("写库 SQL 的硬约束")
    class SqlGuards {

        private static String source() {
            try {
                return java.nio.file.Files.readString(java.nio.file.Path.of(
                        "src/main/java/com/ccr/web/literature/LiteratureImportService.java"),
                        StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Test
        @DisplayName("UPDATE 语句绝不碰 click_count")
        void updateNeverTouchesClickCount() {
            // 【这条不是风格检查，是数据正确性检查】
            // click_count 是站内自产的「这篇被谁关注过」。若导入时把它一起更新
            // （或者更糟，一起清零），每导一次库，页面上的点击量就重置一次，
            // 而没有任何地方会报错 —— 只是那个数字某天开始变得不可信。
            String src = source();
            int update = src.indexOf("UPDATE " + "\" + db");
            assertTrue(update > 0, "找不到 UPDATE 语句，本守卫需要同步更新");
            String tail = src.substring(update, Math.min(update + 1200, src.length()));
            String setClause = tail.substring(0, tail.indexOf(" WHERE id = ?"));
            assertFalse(setClause.contains("click_count"),
                    "UPDATE 的 SET 里出现了 click_count：一次导入会覆盖站内点击量，"
                            + "且没有任何日志会显示这件事发生过");
        }

        /** 去掉注释行之后的源码：判据只看代码，不看说明文字 */
        private static String codeOnly() {
            StringBuilder sb = new StringBuilder();
            for (String ln : source().split("\n")) {
                String t = ln.trim();
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) {
                    continue;
                }
                sb.append(ln).append('\n');
            }
            return sb.toString();
        }

        @Test
        @DisplayName("不用 MySQL 专有的 upsert 语法，也不用 DM 上不可靠的 MERGE")
        void noDialectSpecificUpsert() {
            // 前者 DM8 报 -2007；后者在 DM 上对 IDENTITY 列有限制
            // （DimItemDictionaryLoader / EtlCheckpoint 都记录过）。
            //
            // 【判据必须先剥注释】
            // 本类注释里写着「为什么不用 INSERT ... ON DUPLICATE KEY UPDATE」，
            // 若直接在全文里搜关键词，守卫会被这句说明文字触发。
            // 误报比漏报更糟：下一个人会去删掉那段解释，而不是去改 SQL。
            String code = codeOnly();
            assertFalse(code.matches("(?s).*ON\\s+DUPLICATE\\s+KEY\\s+UPDATE\\s+\\S.*"),
                    "代码里出现了 MySQL 专有的 upsert 语法，B 院（DM8）会直接报错");
            assertFalse(code.matches("(?s).*MERGE\\s+INTO\\s+\\S.*"),
                    "MERGE 在 DM8 的 IDENTITY 表上不可靠，本仓库既定纪律是先 UPDATE 再 INSERT");
        }

        @Test
        @DisplayName("所有用户数据都走 ? 绑定，没有拼串")
        void allValuesBound() {
            // 导入的值全部来自 CSV，也就是「用户提供的文本」。
            // 拼进 SQL 就是注入 —— 而这条路径的入口只有管理员，
            // 所以更危险：它不需要绕过鉴权。
            String src = source();
            assertFalse(src.contains("VALUES ('\" +"),
                    "出现 VALUES 拼串即为注入风险");
            assertTrue(src.contains("ps.setString") && src.contains("ps.addBatch"),
                    "预期用 PreparedStatement + addBatch");
        }
    }
}

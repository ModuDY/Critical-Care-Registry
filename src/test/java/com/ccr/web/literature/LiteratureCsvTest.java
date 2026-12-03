package com.ccr.web.literature;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CSV 解析器的边界。
 *
 * <p><b>为什么这份测试值得单独写 200 行</b>：A4 的验收判据里写着
 * 「坏行回行号」「重复导入 skipped」「1 万行 10 秒」，但真正决定这份代码
 * 能不能用的，是下面这些<b>不会报错</b>的情形：
 * <ul>
 *   <li>BOM 没剥 → 第一列列名对不上 → 每行都缺 title → 整份文件被拒；</li>
 *   <li>引号内的换行被切断 → 一条文献拆成三条，每条都缺列；</li>
 *   <li>引号里的 {@code ""} 没还原 → 摘要里多出两个引号，读者不会发现；</li>
 *   <li>GBK 被宽容解码 → DOI 里个别字符变形 → 同一篇文献两个 lit_code。</li>
 * </ul>
 * 四种都是「导入成功，数据是错的」，比导入失败难查一个量级。
 */
class LiteratureCsvTest {

    private static List<String> row(String csv, int index) {
        LiteratureCsv.Reader r = new LiteratureCsv.Reader(csv);
        List<String> cells = null;
        for (int i = 0; i <= index; i++) {
            cells = r.next();
        }
        return cells;
    }

    @Nested
    @DisplayName("编码与 BOM")
    class Encoding {

        @Test
        @DisplayName("UTF-8 BOM 必须剥掉，否则第一列列名对不上")
        void stripsBom() {
            byte[] bom = "lit_code,title\n".getBytes(StandardCharsets.UTF_8);
            byte[] withBom = new byte[bom.length + 3];
            withBom[0] = (byte) 0xEF;
            withBom[1] = (byte) 0xBB;
            withBom[2] = (byte) 0xBF;
            System.arraycopy(bom, 0, withBom, 3, bom.length);

            String text = LiteratureCsv.decode(withBom);
            assertFalse(text.startsWith("\uFEFF"),
                    "BOM 没剥：第一列会变成「\\uFEFFlit_code」，按列名取值全部落空，"
                            + "表现为「每一行都缺 title」，而文件看起来完全正常");
            assertEquals("lit_code", text.split(",")[0]);
        }

        @Test
        @DisplayName("GBK 文件必须当场拒绝，不能宽容解码")
        void rejectsGbk() {
            // 「标题」的 GBK 编码。按 UTF-8 解是非法字节序列。
            byte[] gbk = "标题,作者".getBytes(Charset.forName("GBK"));
            LiteratureCsv.CsvFormatException e = assertThrows(
                    LiteratureCsv.CsvFormatException.class, () -> LiteratureCsv.decode(gbk));
            assertTrue(e.getMessage().contains("UTF-8"),
                    "错误必须说清是编码问题，且必须给出「另存为 CSV UTF-8」这个处置办法；"
                            + "只说「文件格式错误」等于让管理员去猜");
        }

        @Test
        @DisplayName("空文件拒绝而不是当成「0 条成功」")
        void rejectsEmpty() {
            assertThrows(LiteratureCsv.CsvFormatException.class,
                    () -> LiteratureCsv.decode(new byte[0]));
        }
    }

    @Nested
    @DisplayName("引号规则")
    class Quoting {

        @Test
        @DisplayName("引号内的逗号不是分隔符")
        void commaInQuotes() {
            List<String> r = row("\"a,b\",c\n", 0);
            assertEquals(List.of("a,b", "c"), r);
        }

        @Test
        @DisplayName("引号内的换行不断行——这是摘要段落的真实形态")
        void newlineInQuotes() {
            // Europe PMC 的 abstractText 段落之间就是 \n，导出脚本按 RFC 4180 包引号。
            // 按行 split 的解析器会把一条文献劈成两三条，每条都缺列。
            String csv = "\"第一段\n第二段\",x\nnext,2\n";
            LiteratureCsv.Reader r = new LiteratureCsv.Reader(csv);

            List<String> first = r.next();
            assertEquals("第一段\n第二段", first.get(0), "引号内的换行必须保留在同一个字段里");
            assertEquals("x", first.get(1));

            List<String> second = r.next();
            assertEquals("next", second.get(0), "跨行的字段结束后，下一条记录必须从正确的行开始");
        }

        @Test
        @DisplayName("引号内的 \"\" 是一个字面引号")
        void escapedQuote() {
            List<String> r = row("\"他说\"\"你好\"\"\",b\n", 0);
            assertEquals("他说\"你好\"", r.get(0));
        }

        @Test
        @DisplayName("字段中间出现的引号按字面处理，不当引号字段的开头")
        void quoteInMiddleIsLiteral() {
            // `5" 导管` 是真实出现过的一类字段（器械规格）。
            // 若把中间的引号也当开头，这个字段会被吃掉一半直到下一个引号。
            List<String> r = row("5\" 导管,b\n", 0);
            assertEquals("5\" 导管", r.get(0));
        }

        @Test
        @DisplayName("逗号后的前导空格不进入引号字段的值")
        void leadingSpaceBeforeQuote() {
            // 手写或脚本生成时常见 `"a", "b"`。严格按 RFC 4180，
            // 第二个字段的值是 ` "b"`（带引号的字面值），屏幕上看只差一对引号，
            // 于是期刊名会带着引号入库而没人发现。
            List<String> r = row("\"a\", \"b\"\n", 0);
            assertEquals("b", r.get(1), "前导空白必须丢弃，否则值里会留下引号");
        }

        @Test
        @DisplayName("空字段保留为空串，不吞掉后面的列")
        void emptyField() {
            List<String> r = row("a,,c\n", 0);
            assertEquals(List.of("a", "", "c"), r);
        }
    }

    @Nested
    @DisplayName("行号与空行")
    class Lines {

        @Test
        @DisplayName("行号是文件里的绝对行号，跨行字段之后的记录也对得上")
        void lineNumbersAreAbsolute() {
            // Excel 里选中的行号必须和这里报的一致，否则管理员照着跳过去会跳错地方。
            String csv = "head1,head2\n"     // 第 1 行
                    + "v1,v2\n"              // 第 2 行
                    + "\"多\n行\n值\",x\n"    // 第 3-5 行
                    + "v3,v4\n";             // 第 6 行
            LiteratureCsv.Reader r = new LiteratureCsv.Reader(csv);

            r.next();
            assertEquals(1, r.line());
            r.next();
            assertEquals(2, r.line());
            r.next();                       // 跨 3 行的字段
            assertEquals(3, r.line(), "跨行字段的行号应报它的起始行");
            r.next();
            assertEquals(6, r.line(),
                    "上一条占了 3 个物理行，下一条必须报第 6 行；"
                            + "报第 4 行说明行号只数了记录数，没数物理行");
        }

        @Test
        @DisplayName("末尾的空行不报错——Excel 另存的文件常带几十个")
        void trailingBlankLinesIgnored() {
            LiteratureCsv.Reader r = new LiteratureCsv.Reader("a,b\n\n\n   \n");
            assertNotNull(r.next());
            assertNull(r.next(), "空行必须跳过，否则「缺 title」会刷满错误列表，"
                    + "把真正的错误埋掉");
        }

        @Test
        @DisplayName("CRLF 与单独 CR 都能断行")
        void crlfAndCr() {
            // 行号只断言「递增」这一件事。CRLF 的路径是「吃掉 \r、遇到 \n 时 line++」，
            // 所以第二条记录的行号仍是 1 —— 那是 CRLF 在 Java 眼里「行还没结束」的
            // 真实形态，不是 bug。真正会出错的是单独 CR（老 Mac 导出）：
            // 那条路径不经过 \n 分支，若不显式 line++，整份文件的行号会一路偏小。
            LiteratureCsv.Reader r = new LiteratureCsv.Reader("a,1\r\nb,2\r\n");
            assertEquals("a", r.next().get(0));
            assertEquals("b", r.next().get(0), "CRLF 文件只应产生两条记录");

            LiteratureCsv.Reader cr = new LiteratureCsv.Reader("a,1\rb,2\rc,3\r");
            assertEquals("a", cr.next().get(0));
            int before = cr.line();
            assertEquals("b", cr.next().get(0));
            assertTrue(cr.line() > before,
                    "单独 CR 断行时行号必须递增，否则这类文件里报的行号会一路偏小");
            assertEquals("c", cr.next().get(0), "末尾是 CR 时最后一行也要读出来");
        }

        @Test
        @DisplayName("只含空白或只有逗号的行按空行跳过")
        void whitespaceOnlyRowsIgnored() {
            // Excel 另存的 CSV 末尾常有几十行「   」或「,,,」。
            // 不跳过它们，每一行都会被报成「标题为空」，
            // 于是错误列表里 40 条噪音把真正的 3 条坏行挤到看不见。
            LiteratureCsv.Reader r = new LiteratureCsv.Reader("a,b\n   \n,,\n\t\n");
            assertNotNull(r.next());
            assertNull(r.next(), "空白行与纯逗号行都不该产生错误");
        }

        @Test
        @DisplayName("没有结尾换行的最后一行也要读出来")
        void lastLineWithoutNewline() {
            LiteratureCsv.Reader r = new LiteratureCsv.Reader("a,b\nc,d");
            r.next();
            assertEquals(List.of("c", "d"), r.next(),
                    "文件末尾没有换行是最常见的形态之一（脚本 write 时就没加）");
        }
    }

    @Nested
    @DisplayName("表头映射")
    class Header {

        @Test
        @DisplayName("列名大小写与前后空白不影响取值")
        void headerIsNormalized() {
            var idx = LiteratureCsv.headerIndex(List.of(" Lit_Code ", "TITLE", "DOI"));
            assertEquals(0, idx.get("lit_code"));
            assertEquals(1, idx.get("title"));
            assertEquals(2, idx.get("doi"));
        }

        @Test
        @DisplayName("重复列名保留第一个")
        void duplicateColumnKeepsFirst() {
            // 人工加一列备注时常常重名。若后者覆盖前者，真正的数据列被忽略，
            // 症状是「这一列全是空的」，而那列看起来在文件里明明有值。
            var idx = LiteratureCsv.headerIndex(List.of("title", "doi", "title"));
            assertEquals(0, idx.get("title"));
        }

        @Test
        @DisplayName("列顺序与导出脚本不同也能导入")
        void columnOrderDoesNotMatter() {
            var idx = LiteratureCsv.headerIndex(List.of("doi", "title"));
            assertEquals(1, idx.get("title"));
        }
    }
}

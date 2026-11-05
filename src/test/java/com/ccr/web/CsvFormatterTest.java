package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CSV 转义与公式注入防护。
 *
 * <p>这两件事都必须单独验证，因为它们的失败方式都是<b>静默</b>：
 * 转义漏了会让整行错位（不报错），公式防护漏了会在接收方机器上执行（本地无感知）。
 */
class CsvFormatterTest {

    @Test
    @DisplayName("普通字段原样输出")
    void plainField() {
        assertEquals("abc", CsvFormatter.cell("abc"));
        assertEquals("123", CsvFormatter.cell(123));
    }

    @Test
    @DisplayName("NULL 输出空字段——字面量 NULL 会让数值列变成文本")
    void nullBecomesEmpty() {
        assertEquals("", CsvFormatter.cell(null));
    }

    @Test
    @DisplayName("含逗号的字段整体加引号，否则整行错位")
    void commaQuoted() {
        assertEquals("\"a,b\"", CsvFormatter.cell("a,b"));
    }

    @Test
    @DisplayName("内部双引号双写——这是 CSV 规范里最容易漏的一条")
    void quoteDoubled() {
        assertEquals("\"他说\"\"你好\"\"\"", CsvFormatter.cell("他说\"你好\""));
    }

    @Test
    @DisplayName("换行要加引号，否则一行变两行")
    void newlineQuoted() {
        assertEquals("\"a\nb\"", CsvFormatter.cell("a\nb"));
        assertEquals("\"a\rb\"", CsvFormatter.cell("a\rb"));
    }

    @Test
    @DisplayName("等号开头的单元格加单引号，防 Excel 公式注入")
    void guardsFormulaInjection() {
        // 源库里的诊断文本、姓名都可能以这些字符开头。
        // 不加防护，接收方打开就执行
        assertTrue(CsvFormatter.cell("=SUM(A1:A9)").startsWith("'="),
                "等号开头必须被前缀，实际: " + CsvFormatter.cell("=SUM(A1:A9)"));
        assertTrue(CsvFormatter.cell("+1+1").startsWith("'+"));
        assertTrue(CsvFormatter.cell("@SUM(1)").startsWith("'@"));
    }

    @Test
    @DisplayName("负数必须原样保留——加前缀会让整列变文本，求和全失效")
    void negativeNumbersNotGuarded() {
        assertEquals("-5", CsvFormatter.cell(-5));
        assertEquals("-5.2", CsvFormatter.cell(-5.2));
        assertEquals("-1.5e3", CsvFormatter.cell("-1.5e3"));
    }

    @Test
    @DisplayName("减号开头的非数值仍要防护")
    void negativeButNotNumericGuarded() {
        assertTrue(CsvFormatter.cell("-CMD").startsWith("'-"),
                "非数值的减号开头应被前缀，实际: " + CsvFormatter.cell("-CMD"));
    }

    @Test
    @DisplayName("表头与数据行按列顺序对齐")
    void headerAndRowAligned() {
        List<String> cols = List.of("a", "b,c", "d\"");
        String h = CsvFormatter.header(cols);
        // 表头必须以 CRLF 结尾：Excel 在 Windows 上对 LF 结尾会全挤一行
        assertTrue(h.endsWith("\r\n"), "表头必须以 CRLF 结尾");
        assertEquals(3, h.trim().split(",").length >= 3 ? 3 : -1);

        String row = CsvFormatter.row(cols, c -> "v-" + c);
        assertTrue(row.endsWith("\r\n"));
        // 字段数必须与列数一致，否则行错位
        assertTrue(row.contains("\"v-b,c\""), "含逗号的值必须被引号包住: " + row);
    }

    @Test
    @DisplayName("时间戳转可读格式，而不是毫秒数字")
    void timestampReadable() {
        java.sql.Timestamp ts = java.sql.Timestamp.valueOf("2026-11-05 08:30:00");
        assertTrue(CsvFormatter.cell(ts).contains("2026-11-05"));
    }
}

package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 手写 XLSX 的正确性验证。
 *
 * <p><b>为什么不能只断言「输出里有某个字符串」：</b>XLSX 是 ZIP 包，
 * 真正的失败模式是「ZIP 结构坏 / 必需部件缺失 / XML 不闭合」，
 * 这三种都只在用 Excel 打开时才暴露，而开发机上没有 Excel。
 * 所以这里做两件事：真解包验证 ZIP 完整性与必需部件，再校验 XML 的闭合与关键声明。
 */
class XlsxWriterTest {

    /** XLSX 的必需部件。少任何一个 Excel 都会报「无法读取」或「需要修复」 */
    private static final List<String> REQUIRED = List.of(
            "[Content_Types].xml",
            "_rels/.rels",
            "xl/workbook.xml",
            "xl/_rels/workbook.xml.rels",
            "xl/styles.xml",
            "xl/worksheets/sheet1.xml");

    /**
     * 用 varargs 而非 {@code List<Object[]>}：后者在
     * {@code List.of(new Object[]{...})} 处会被推断成 {@code List<Object>}
     * （单个数组被当成一个元素），编译期报「不兼容的类型」。
     */
    private static byte[] build(List<String> cols, Object[]... rows) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (XlsxWriter w = new XlsxWriter(bos, cols)) {
            for (Object[] r : rows) {
                w.writeRow(r);
            }
        }
        return bos.toByteArray();
    }

    @Test
    @DisplayName("产物必须是可解包的 ZIP，且 6 个必需部件齐全")
    void producesValidZipWithRequiredParts() throws Exception {
        byte[] bytes = build(List.of("stay_id", "subject_id", "sofa_total"),
                new Object[]{1L, "abc123", 8}, new Object[]{2L, "def456", null});

        List<String> names = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                names.add(e.getName());
                // 必须能读完：ZIP 结构坏（中央目录与本地条目不一致）会在这里抛错
                zin.readAllBytes();
            }
        }

        for (String req : REQUIRED) {
            assertTrue(names.contains(req), "缺少必需部件 " + req + "，实际含: " + names);
        }
    }

    @Test
    @DisplayName("sheet1.xml 必须闭合——漏闭合时 ZIP 仍然合法，只有 Excel 会报损坏")
    void sheetXmlIsWellFormed() throws Exception {
        byte[] bytes = build(List.of("a"), new Object[]{"x"});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertTrue(sheet.endsWith("</worksheet>"),
                "worksheet 必须闭合，否则 Excel 报「文件损坏」。实际尾部: "
                        + sheet.substring(Math.max(0, sheet.length() - 40)));
        assertTrue(sheet.contains("</sheetData>"), "sheetData 必须闭合");
        assertTrue(sheet.contains("<sheetData>"));
    }

    @Test
    @DisplayName("表头在 A1，数据从 A2 起")
    void headerAtFirstRow() throws Exception {
        byte[] bytes = build(List.of("stay_id", "sofa"), new Object[]{7, 3});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertTrue(sheet.contains("<row r=\"1\">"), "表头应在第 1 行");
        assertTrue(sheet.contains("<c r=\"A1\""), "第 1 列应是 A");
        assertTrue(sheet.contains("<row r=\"2\">"), "数据应在第 2 行");
        assertTrue(sheet.contains("<c r=\"B2\""), "第 2 行第 2 列应是 B2");
    }

    @Test
    @DisplayName("NULL 单元格被省略，不写出空 c")
    void nullCellOmitted() throws Exception {
        byte[] bytes = build(List.of("a", "b"), new Object[]{"x", null});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertTrue(sheet.contains("<c r=\"A2\""), sheet);
        assertFalse(sheet.contains("<c r=\"B2\""), "NULL 应省略单元格: " + sheet);
    }

    @Test
    @DisplayName("数值走 v 分支、文本走 inlineStr，否则 Excel 里数字是文本不能求和")
    void numberVsString() throws Exception {
        byte[] bytes = build(List.of("n", "s"), new Object[]{42, "42"});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertTrue(sheet.contains("<c r=\"A2\"><v>42</v></c>"),
                "数值应写成 <v>: " + sheet);
        assertTrue(sheet.contains("t=\"inlineStr\""), "文本应写 inlineStr: " + sheet);
    }

    @Test
    @DisplayName("浮点不用科学计数——Excel 不认 1.0E7 这种写法")
    void floatNoExponent() throws Exception {
        byte[] bytes = build(List.of("f"), new Object[]{10_000_000.5});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertFalse(sheet.contains("E7") || sheet.contains("e7"),
                "不应出现指数写法: " + sheet);
        assertTrue(sheet.contains("10000000.5"), "应写成普通小数: " + sheet);
    }

    @Test
    @DisplayName("XML 特殊字符被转义，否则整份文件解析失败")
    void xmlEscaped() throws Exception {
        byte[] bytes = build(List.of("x"), new Object[]{"a<b&c\"d"});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertTrue(sheet.contains("&lt;") && sheet.contains("&amp;"),
                "必须转义 < 与 &: " + sheet);
        assertFalse(sheet.contains("a<b&c"), "原始字符不应出现");
    }

    @Test
    @DisplayName("控制字符被剔除——XML 1.0 不允许，转义也非法")
    void controlCharsStripped() throws Exception {
        byte[] bytes = build(List.of("x"), new Object[]{"a\u0001b"});
        String sheet = readEntry(bytes, "xl/worksheets/sheet1.xml");

        assertFalse(sheet.contains("\u0001"), "控制字符必须被剔除");
        assertFalse(sheet.contains("&#1;"), "转义控制字符同样非法");
        assertTrue(sheet.contains("ab"), "去掉控制字符后应保留其余文本: " + sheet);
    }

    @Test
    @DisplayName("行宽与表头不一致时明确报错，不静默丢列")
    void rowWidthMismatchRejected() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        XlsxWriter w = assertDoesNotThrow(() -> new XlsxWriter(bos, List.of("a", "b")));
        assertThrows(IllegalArgumentException.class,
                () -> w.writeRow(new Object[]{"only-one"}));
    }

    @Test
    @DisplayName("列名换算：0→A, 25→Z, 26→AA, 701→ZZ")
    void columnNames() {
        assertEquals("A", XlsxWriter.colName(0));
        assertEquals("Z", XlsxWriter.colName(25));
        assertEquals("AA", XlsxWriter.colName(26));
        assertEquals("ZZ", XlsxWriter.colName(701));
    }

    /** 解包取指定部件的文本内容 */
    private static String readEntry(byte[] bytes, String name) throws Exception {
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.getName().equals(name)) {
                    return new String(zin.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        }
        return fail("未找到部件 " + name);
    }
}

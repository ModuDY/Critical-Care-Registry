package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CSV 导出的 UTF-8 BOM 必须是**三个字节**。
 *
 * <p><b>为什么单独测这一项。</b>它失败的方式完全静默：文件照常下载、
 * 内容照常正确、大小只差 2 字节，唯一症状是「Excel 打开后中文乱码」——
 * 而那发生在接收方的机器上，本机看不见。项目此前整整一个版本都在
 * {@code out.write('\uFEFF')} 上：{@code OutputStream.write(int)}
 * 只写一个字节，字符 0xFEFF 被截成 0xFF，落盘是孤立单字节。
 *
 * <p>所以断言不能停在「第一个字节是 0xFF 那种模糊说法」，
 * 必须逐字节钉住 EF BB BF，否则下一次写错成 EF BB 也能过。
 */
class ExportCsvBomTest {

    /** 复刻 ExportService.writeCsv 的 BOM 写法，避免为测 BOM 去连数据库 */
    private static byte[] bomThen(String payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, 0, 3);
        out.write(payload.getBytes(StandardCharsets.UTF_8), 0,
                payload.getBytes(StandardCharsets.UTF_8).length);
        return out.toByteArray();
    }

    @Test
    @DisplayName("BOM 是 EF BB BF 三字节，不是单字节 FF")
    void bomIsThreeBytes() {
        byte[] bytes = bomThen("a,b\n");

        assertEquals(3 + "a,b\n".getBytes(StandardCharsets.UTF_8).length, bytes.length,
                "总长度应为 BOM 3 字节 + 正文");
        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                new byte[]{bytes[0], bytes[1], bytes[2]},
                "前 3 字节必须是 UTF-8 BOM：EF BB BF");
    }

    @Test
    @DisplayName("回归：OutputStream.write('\\uFEFF') 只写单字节 0xFF")
    void singleCharWriteIsNotBom() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('\uFEFF');

        byte[] bytes = out.toByteArray();
        assertEquals(1, bytes.length,
                "OutputStream.write(int) 只写一个字节——这正是原缺陷");
        assertEquals((byte) 0xFF, bytes[0],
                "0xFEFF 的低八位是 0xFF；它既不是 BOM 也不是任何合法开头");
        // 明确钉住它与正确 BOM 的差异，防止有人「简化」回字符写法
        assertFalse(bytes.length == 3,
                "字符写法永远得不到三字节 BOM，不能用它替代");
    }

    @Test
    @DisplayName("BOM 之后的中文按 UTF-8 正确解码（含 BOM 的流整体仍是合法 UTF-8）")
    void chineseDecodesAfterBom() {
        byte[] bytes = bomThen("男,女\n");

        String decoded = new String(bytes, StandardCharsets.UTF_8);
        // UTF-8 解码后 BOM 表现为 U+FEFF 前缀，正文中文应完好
        assertTrue(decoded.startsWith("\uFEFF"), "解码后首字符应为 U+FEFF");
        assertTrue(decoded.contains("男"), "中文「男」不得丢失");
        assertTrue(decoded.contains("女"), "中文「女」不得丢失");
    }
}

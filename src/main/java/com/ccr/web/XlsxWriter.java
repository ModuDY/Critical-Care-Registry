package com.ccr.web;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 极简 XLSX 写入器：手写 OOXML + ZIP，零第三方依赖。
 *
 * <p><b>为什么不用 Apache POI：</b>本项目的构建走离线模式（{@code mvn -o}），
 * 现场医院内网也无法拉取 Maven 依赖。为导出 Excel 引入 POI（连带
 * {@code poi-ooxml} + {@code xmlbeans} + {@code commons-compress}，
 * 合计十余 MB）会让「能不能构建」变成「今天能不能连上仓库」。
 * XLSX 的必需部分只有 5 个 XML 文件，规范足够小，自己写可控。
 *
 * <p><b>采用 streaming 写法，不构建内存模型：</b>数据集 6,600 行 × 18 列
 * 尚可全放内存，但 {@code fact_*} 级别的表是百万行 —— 那时一次性
 * 组装 DOM 会直接 OOM。这里边算边写 {@code sheet1.xml}，
 * 内存占用只跟单行宽度有关。
 *
 * <p><b>只用 inlineStr，不用 sharedStrings：</b>共享字符串表要求
 * 先收集全部文本、去重、再回填索引，等于两次遍历且必须缓存所有不同字符串。
 * inlineStr 让每个单元格自带文本，文件略大但流程线性。
 * 这也是「几千行报表」的常规选择。
 *
 * <p><b>硬性上限必须显式检查：</b>Excel 单表上限 1,048,576 行、16,384 列。
 * 超过上限写出来的文件 Excel 会报「文件已损坏」，且这个报错完全不指向
 * 「行数超限」—— 用户只会以为系统导出坏了。故超限时主动抛错，
 * 并提示改用 CSV（CSV 没有行数上限）。
 */
public final class XlsxWriter implements AutoCloseable {

    /** Excel 单表最大行数（含表头）。超出则文件损坏 */
    private static final int MAX_ROWS = 1_048_576;
    /** Excel 单表最大列数（XFD） */
    private static final int MAX_COLS = 16_384;

    private final ZipOutputStream zip;
    private final List<String> columns;
    private int rowIndex = 0;
    private boolean finished = false;

    public XlsxWriter(OutputStream out, List<String> columns) throws IOException {
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("列不能为空");
        }
        if (columns.size() > MAX_COLS) {
            throw new IllegalArgumentException("列数 " + columns.size()
                    + " 超过 Excel 上限 " + MAX_COLS + "，请改用 CSV");
        }
        this.columns = List.copyOf(columns);
        this.zip = new ZipOutputStream(out);
        this.zip.setLevel(6);
        writePackageSkeleton();
        writeHeaderRow();
    }

    /**
     * 写一行数据。值按 {@code columns} 顺序传入（长度必须一致）。
     *
     * <p>行数从 1 开始计数：Excel 的 A1 是表头，数据从 A2 起。
     */
    public void writeRow(Object[] values) throws IOException {
        if (values == null || values.length != columns.size()) {
            throw new IllegalArgumentException("行宽与表头不一致：期望 "
                    + columns.size() + "，实际 " + (values == null ? 0 : values.length));
        }
        if (rowIndex + 1 > MAX_ROWS) {
            throw new IllegalStateException("数据超过 Excel 上限 " + MAX_ROWS
                    + " 行，请改用 CSV 导出（CSV 无行数上限）");
        }
        rowIndex++;
        StringBuilder sb = new StringBuilder(256);
        sb.append("<row r=\"").append(rowIndex + 1).append("\">");
        for (int i = 0; i < values.length; i++) {
            appendCell(sb, i, values[i]);
        }
        sb.append("</row>");
        zip.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void appendCell(StringBuilder sb, int colIdx, Object v) {
        String ref = colName(colIdx) + (rowIndex + 1);
        if (v == null) {
            // 空单元格直接省略：不写 <c> 比写空 <c> 更省体积，
            // 且 Excel 对缺失单元格与空字符串单元格的显示一致
            return;
        }
        if (v instanceof Number n) {
            sb.append("<c r=\"").append(ref).append("\"><v>")
                    .append(numberText(n)).append("</v></c>");
            return;
        }
        // 布尔按 Excel 的 t="b" 写 1/0，这样接收方看到的是 TRUE/FALSE 而非文本
        if (v instanceof Boolean b) {
            sb.append("<c r=\"").append(ref).append("\" t=\"b\"><v>")
                    .append(b ? 1 : 0).append("</v></c>");
            return;
        }
        String s = v instanceof java.sql.Timestamp ts ? ts.toString() : String.valueOf(v);
        if (s.isEmpty()) {
            return;
        }
        sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                .append(xmlEscape(s)).append("</t></is></c>");
    }

    /**
     * 数值文本。
     *
     * <p>不用 {@code String.valueOf(double)}：它会输出 {@code 1.0E7} 这类
     * Excel 不认的指数写法（Excel 要求 {@code 1.0E+07}）。
     * 这里统一转 BigDecimal 再 {@code toPlainString}，
     * 既避免指数，也避免 {@code 0.1+0.2} 那种浮点噪声进入报表。
     */
    private static String numberText(Number n) {
        if (n instanceof Integer || n instanceof Long || n instanceof Short
                || n instanceof Byte) {
            return n.toString();
        }
        java.math.BigDecimal bd = n instanceof java.math.BigDecimal d
                ? d : new java.math.BigDecimal(n.toString());
        return bd.toPlainString();
    }

    /**
     * XML 文本转义 + 剔除 XML 1.0 非法控制字符。
     *
     * <p><b>控制字符必须剔除，否则 Excel 拒绝打开整个文件。</b>
     * 源库里的诊断文本、姓名备注可能带 {@code \u0000}–{@code \u001F}
     * （例如从旧系统导出的乱码残留）。XML 1.0 不允许其中除
     * {@code \t \n \r} 之外的任何字符出现，哪怕转义成实体也非法。
     * 而错误提示是「文件已损坏」，完全不指向「某个单元格有控制字符」。
     */
    static String xmlEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                case '\t', '\n', '\r' -> sb.append(c);
                default -> {
                    if (c < 0x20 || c == 0x7F) {
                        // 非法控制字符：丢弃而不是转义。转义也非法
                        continue;
                    }
                    sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /** 列序号转 Excel 列名：0→A, 25→Z, 26→AA */
    static String colName(int idx) {
        StringBuilder sb = new StringBuilder();
        int n = idx + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.insert(0, (char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.toString();
    }

    private void writeHeaderRow() throws IOException {
        StringBuilder sb = new StringBuilder("<row r=\"1\">");
        for (int i = 0; i < columns.size(); i++) {
            sb.append("<c r=\"").append(colName(i)).append("1\" t=\"inlineStr\">")
                    .append("<is><t xml:space=\"preserve\">")
                    .append(xmlEscape(columns.get(i))).append("</t></is></c>");
        }
        sb.append("</row>");
        zip.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 写入 XLSX 的固定骨架：内容类型声明、关系文件、工作簿、样式。
     *
     * <p>这 4 个文件是 Excel 认可的<b>最小集合</b>。少任何一个，
     * Excel 会报「无法读取」或「需要修复」。其中 {@code styles.xml}
     * 即使不用样式也必须存在 —— 工作簿 XML 里引用了它。
     * 而且 {@code styles.xml} 至少要声明一个 {@code cellXfs}，
     * 内容为空都会被 Excel 判为损坏。
     */
    private void writePackageSkeleton() throws IOException {
        entry("[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
                </Types>
                """);

        entry("_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>
                """);

        entry("xl/workbook.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets><sheet name="数据" sheetId="1" r:id="rId1"/></sheets>
                </workbook>
                """);

        entry("xl/_rels/workbook.xml.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
                </Relationships>
                """);

        // cellXfs 至少一条。xfId=0 指向 fonts/fills/borders 的第 0 项，
        // 这三组也各需至少一个 — 空数组会让 Excel 判损坏
        entry("xl/styles.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
                  <fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>
                  <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
                  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
                  <cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/></cellXfs>
                </styleSheet>
                """);

        // sheet1.xml 的头部在这里打开，数据行持续追加，close() 时收尾
        ZipEntry sheet = new ZipEntry("xl/worksheets/sheet1.xml");
        zip.putNextEntry(sheet);
        zip.write("""
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                """.getBytes(StandardCharsets.UTF_8));
    }

    private void entry(String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /**
     * 收尾。
     *
     * <p>必须显式调用：{@code sheetData} 与 {@code worksheet} 的闭合标签
     * 只有到这里才写。漏掉会让整个文件不可读 —— 而流式 ZIP 的
     * {@code finish()} 仍会正常结束，不会报任何错。
     * 这是本类唯一一个「忘了就静默产生坏文件」的地方，故用 {@code finished} 防重入。
     */
    @Override
    public void close() throws IOException {
        if (finished) {
            return;
        }
        finished = true;
        try {
            zip.write("</sheetData></worksheet>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.finish();
        } finally {
            zip.close();
        }
    }
}

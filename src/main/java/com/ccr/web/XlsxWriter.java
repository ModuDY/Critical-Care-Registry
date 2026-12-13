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
    private List<String> columns;
    private final List<String> sheetNames;
    private int sheetIndex;
    private String merges = "";
    /**
     * 「数据说明」sheet 的内容：每行是 {标签, 值}。
     *
     * <p><b>为什么证据要放进同一个文件，而不是附一个单独的 txt：</b>
     * 数据一旦导出，文件会被转发、改名、丢进共享盘。附带的说明文件几乎必然
     * 与数据分离，半年后没人知道手里这份 xlsx 对应哪一版算法。
     * 把证据写进同一个工作簿，是唯一能保证「数据与自证材料不分离」的做法。
     *
     * <p>为空时不生成该 sheet，保持与旧调用兼容（旧调用只要一张数据表）。
     */
    private final List<String[]> notes;
    private int rowIndex = 0;
    private boolean finished = false;

    public XlsxWriter(OutputStream out, List<String> columns) throws IOException {
        this(out, columns, List.of());
    }

    public XlsxWriter(OutputStream out, List<String> columns, List<String[]> notes)
            throws IOException {
        this(out, columns, notes, List.of("数据"), null);
    }

    XlsxWriter(OutputStream out, List<String> columns, List<String[]> notes, List<String> names, String heading)
            throws IOException {
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("列不能为空");
        }
        if (columns.size() > MAX_COLS) {
            throw new IllegalArgumentException("列数 " + columns.size()
                    + " 超过 Excel 上限 " + MAX_COLS + "，请改用 CSV");
        }
        this.sheetNames = List.copyOf(names);
        this.notes = notes == null ? List.of() : List.copyOf(notes);
        this.zip = new ZipOutputStream(out);
        this.zip.setLevel(6);
        writePackageSkeleton();
        openSheet(columns, heading);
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
        if (rowIndex + 2 > MAX_ROWS) {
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
        StringBuilder sb = new StringBuilder("<row r=\"" + (rowIndex + 1) + "\">");
        for (int i = 0; i < columns.size(); i++) {
            sb.append("<c r=\"").append(colName(i)).append(rowIndex + 1).append("\" t=\"inlineStr\">")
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
        var names = new java.util.ArrayList<>(sheetNames);
        if (!notes.isEmpty()) names.add("数据说明");
        var types = new StringBuilder();
        var sheets = new StringBuilder();
        var relationships = new StringBuilder();
        for (int i = 1; i <= names.size(); i++) {
            String rid = "rId" + (i == 1 ? 1 : i + 1);
            String path = "worksheets/sheet" + i + ".xml";
            types.append("<Override PartName=\"/xl/").append(path)
                    .append("\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
            sheets.append("<sheet name=\"").append(xmlEscape(names.get(i - 1))).append("\" sheetId=\"")
                    .append(i).append("\" r:id=\"").append(rid).append("\"/>");
            relationships.append("<Relationship Id=\"").append(rid)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"")
                    .append(path).append("\"/>");
        }
        entry("[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                """ + types + """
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
                  <sheets>
                """ + sheets + """
                  </sheets>
                </workbook>
                """);

        entry("xl/_rels/workbook.xml.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
                """ + relationships + """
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

    }

    void nextSheet(List<String> headers, String heading) throws IOException {
        finishSheet();
        openSheet(headers, heading);
    }

    private void openSheet(List<String> headers, String heading) throws IOException {
        if (++sheetIndex > sheetNames.size() || headers.isEmpty() || headers.size() > MAX_COLS) {
            throw new IllegalArgumentException("工作表数量或列数无效");
        }
        columns = List.copyOf(headers);
        rowIndex = 0;
        merges = "";
        zip.putNextEntry(new ZipEntry("xl/worksheets/sheet" + sheetIndex + ".xml"));
        zip.write(("""
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                """ + "<cols><col min=\"1\" max=\"" + columns.size()
                + "\" width=\"22\" customWidth=\"1\"/></cols><sheetData>").getBytes(StandardCharsets.UTF_8));
        if (heading != null) {
            var title = new Object[headers.size()];
            title[0] = heading;
            writeRow(title);
            if (headers.size() > 1) {
                merges = "<mergeCells count=\"1\"><mergeCell ref=\"A1:" + colName(headers.size() - 1) + "1\"/></mergeCells>";
            }
        }
        writeHeaderRow();
    }

    private void finishSheet() throws IOException {
        zip.write(("</sheetData>" + merges + "</worksheet>").getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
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
            finishSheet();
            // 说明 sheet 必须在 sheet1 关闭之后写：ZIP 是顺序流，
            // 先关 sheet1 再开 sheet2 才能保证条目顺序与内容类型声明一致
            if (!notes.isEmpty()) {
                writeNotesSheet();
            }
            zip.finish();
        } finally {
            zip.close();
        }
    }

    /**
     * 写「数据说明」sheet：两列，标签 + 值。
     *
     * <p>只放纯文本，不放公式、不做合并单元格 —— 这个 sheet 的目的是
     * 让人在拿到文件的第一时间读到「这份数据是哪一版」，
     * 任何需要点击/计算的呈现方式都会削弱这一点。
     */
    private void writeNotesSheet() throws IOException {
        ZipEntry sheet2 = new ZipEntry("xl/worksheets/sheet" + (sheetNames.size() + 1) + ".xml");
        zip.putNextEntry(sheet2);
        StringBuilder sb = new StringBuilder();
        sb.append("""
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <cols><col min="1" max="1" width="26" customWidth="1"/><col min="2" max="2" width="90" customWidth="1"/></cols>
                  <sheetData>
                """);
        // 首行做列标题，让「标签/值」这种朴素结构也能被一眼读懂
        sb.append("<row r=\"1\">")
                .append("<c r=\"A1\" t=\"inlineStr\"><is><t>项目</t></is></c>")
                .append("<c r=\"B1\" t=\"inlineStr\"><is><t>值</t></is></c>")
                .append("</row>");
        int r = 2;
        for (String[] kv : notes) {
            String k = kv.length > 0 && kv[0] != null ? kv[0] : "";
            String v = kv.length > 1 && kv[1] != null ? kv[1] : "";
            sb.append("<row r=\"").append(r).append("\">")
                    .append("<c r=\"A").append(r).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                    .append(xmlEscape(k)).append("</t></is></c>")
                    // 值全部按文本写：哈希、批次号、算法版本都不是数值，
                    // 让 Excel 猜类型会把 20261105 变成 2.0261105E7
                    .append("<c r=\"B").append(r).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                    .append(xmlEscape(v)).append("</t></is></c>")
                    .append("</row>");
            r++;
        }
        sb.append("</sheetData></worksheet>");
        zip.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}

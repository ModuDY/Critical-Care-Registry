package com.ccr.web.literature;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * CSV 解析。只做一件事：把上传上来的字节，逐行变成单元格数组。
 *
 * <p><b>【为什么自己写，不引 commons-csv】</b>
 * 本仓库没有 CSV 依赖，为一份二十列的导入格式引一个库，等于给两个院的部署包
 * 多加一个版本要跟的 jar。而这里真正需要的只有三条规则：
 * 引号包裹、引号内 {@code ""} 转义、引号内允许换行。三十行状态机足够，
 * 写在这里还能把「出错时报第几行」一起做到——库通常做不到这一点。
 *
 * <p><b>【为什么必须处理引号内的换行】</b>
 * 这不是理论边界：摘要字段里带换行的文献很常见（在 Europe PMC 返回的
 * {@code abstractText} 里，段落之间就是 {@code \n}），而导出脚本按 RFC 4180
 * 把它包进引号。按行 {@code split('\n')} 的解析器会把一条文献劈成两三条，
 * 且每条都缺列——症状是「导入成功 480 条，但标题全是半截」，
 * 比直接报错难查得多。
 *
 * <p><b>【为什么严格按 UTF-8 解码，不做 GBK 兜底】</b>
 * 现场最常见的失误是用 Excel「另存为 CSV」，Excel 在中文 Windows 上默认写 GBK。
 * 若这里宽容地按 GBK 再解一次，那些文件会「看起来导进去了」——但 DOI 与
 * 作者名里的个别字符悄悄变形，而 {@code lit_code} 正是从 DOI 算出来的，
 * 于是同一篇文献会以两个 code 入库。宁可当场拒绝，并告诉用户另存为 UTF-8。
 * 拒绝的成本是一次重传，猜错的成本是一库没法对账的数据。
 */
final class LiteratureCsv {

    /** 单行字符数上限。超长几乎必然是文件损坏或分隔符错了，不是真实数据 */
    static final int MAX_ROW_CHARS = 100_000;

    private LiteratureCsv() {
    }

    /**
     * 把字节解成字符串。剥 BOM；不是合法 UTF-8 时抛 {@link CsvFormatException}。
     *
     * <p>用 {@code CodingErrorAction.REPORT} 而不是默认的 REPLACE：
     * 默认行为把非法字节换成 {@code U+FFFD}，于是 GBK 文件能「解开」，
     * 只是所有汉字都变成问号方块。那种数据入库后无法修复，只能整表重灌。
     */
    static String decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new CsvFormatException(0, "文件是空的");
        }
        int off = 0;
        // UTF-8 BOM：Excel 另存为「CSV UTF-8」时写在最前面。
        // 不剥掉的话，第一个表头会变成 "\uFEFFlit_code"，按列名取值全部落空 ——
        // 症状是「每一行都缺 title」，而文件看起来完全正常。
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            off = 3;
        }
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return dec.decode(ByteBuffer.wrap(bytes, off, bytes.length - off)).toString();
        } catch (CharacterCodingException e) {
            throw new CsvFormatException(0,
                    "文件不是 UTF-8 编码（用 Excel 直接「另存为 CSV」得到的是 GBK）。"
                            + "请在 Excel 里选「CSV UTF-8（逗号分隔）」另存后重传。");
        }
    }

    /** 表头 → 列下标。列名去空白、转小写，允许表头列顺序与导出脚本不同 */
    static Map<String, Integer> headerIndex(List<String> header) {
        Map<String, Integer> idx = new LinkedHashMap<>();
        for (int i = 0; i < header.size(); i++) {
            String k = header.get(i) == null ? "" : header.get(i).trim().toLowerCase(Locale.ROOT);
            // 同一列名出现两次时保留第一个：后者多半是人工加的一列备注，
            // 覆盖前者会让真正的数据列被忽略，而症状是「这一列全是空的」。
            if (!k.isEmpty() && !idx.containsKey(k)) {
                idx.put(k, i);
            }
        }
        return idx;
    }

    /**
     * 逐行读取器。用法：
     * <pre>
     *   Reader r = new Reader(text);
     *   List&lt;String&gt; head = r.next();
     *   List&lt;String&gt; cells;
     *   while ((cells = r.next()) != null) { ... r.line() ... }
     * </pre>
     *
     * <p>{@link #line()} 返回的是一行数据的<b>起始</b>行号（1 起）。
     * 若某个字段内嵌了换行，这一行会跨多个物理行，此时报「第 12 行」
     * 指的是这片数据从第 12 行开始——这也是 Excel 里选中该行时显示的行号。
     */
    static final class Reader {

        private final String text;
        private int pos;
        private int line = 1;
        private int rowLine = 1;

        Reader(String text) {
            this.text = text == null ? "" : text;
        }

        /** 当前行的起始行号（上一次 {@link #next()} 读到的那个） */
        int line() {
            return rowLine;
        }

        /** 字段是否只含空白（引号字段判定用） */
        private static boolean isBlank(StringBuilder sb) {
            for (int i = 0; i < sb.length(); i++) {
                if (!Character.isWhitespace(sb.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        /**
         * 读下一行。
         *
         * @return 单元格列表；到文件末尾返回 {@code null}。
         *         完全空的行（只有一个空单元格）被跳过，不返回。
         */
        List<String> next() {
            while (pos < text.length()) {
                int startLine = line;
                List<String> cells = new ArrayList<>();
                StringBuilder field = new StringBuilder();
                boolean inQuotes = false;

                while (pos < text.length()) {
                    char c = text.charAt(pos);

                    if (inQuotes) {
                        if (c == '"') {
                            // 引号内的 "" 是一个字面引号，不是结束符
                            if (pos + 1 < text.length() && text.charAt(pos + 1) == '"') {
                                field.append('"');
                                pos += 2;
                                continue;
                            }
                            inQuotes = false;
                            pos++;
                            continue;
                        }
                        if (c == '\n') {
                            line++;
                        }
                        if (field.length() >= MAX_ROW_CHARS) {
                            throw new CsvFormatException(startLine,
                                    "单行超过 " + MAX_ROW_CHARS + " 字符，文件可能已损坏");
                        }
                        field.append(c);
                        pos++;
                        continue;
                    }

                    if (c == '"' && isBlank(field)) {
                        // 只有「字段开头（允许前导空白）就是引号」才算引号字段。
                        // 若写成 `abc"def` 也当引号处理，`5" 导管` 这种真实值会被吃掉半个。
                        //
                        // 【为什么允许前导空白】手写或脚本生成的 CSV 常写成 `"a", "b"`，
                        // 逗号后多一个空格。严格按 RFC 4180 那第二个字段的值是 ` "b"`
                        // ——带引号的字面值。地面上的后果是期刊名变成 `"Intensive Care Med"`，
                        // 而没人会发现，因为屏幕上看着只差一对引号。前导空白一律丢弃。
                        field.setLength(0);
                        inQuotes = true;
                        pos++;
                        continue;
                    }
                    if (c == ',') {
                        cells.add(field.toString());
                        field.setLength(0);
                        pos++;
                        continue;
                    }
                    if (c == '\r') {
                        // CRLF 的 \r 直接丢掉，交给 \n 断行；单独 CR（老 Mac）也当断行
                        pos++;
                        if (pos >= text.length() || text.charAt(pos) != '\n') {
                            // 单独 CR 断行时行号也要加，否则这种文件里报的行号
                            // 会一路偏小 —— 而报行号的全部意义就是让人能跳过去。
                            line++;
                            break;
                        }
                        continue;
                    }
                    if (c == '\n') {
                        pos++;
                        line++;
                        break;
                    }
                    if (field.length() >= MAX_ROW_CHARS) {
                        throw new CsvFormatException(startLine,
                                "单行超过 " + MAX_ROW_CHARS + " 字符，文件可能已损坏");
                    }
                    field.append(c);
                    pos++;
                }

                cells.add(field.toString());
                rowLine = startLine;
                // 空行：Excel 在末尾常常留下几十个空行，逐行报「缺 title」
                // 会让真正的错误被埋掉。
                //
                // 【判据是「所有单元格都是空白」，不是「一个字符都没读到」】
                // 只判后者时，一行「   」或「,,,」会被当成一条数据：
                // 前者在 field 里留下了三个空格，后者产生了三个空单元格。
                // 两种都会进到解析层，然后被报成「标题为空」——
                // 于是末尾 40 个空格行会变成 40 条错误，把真正的那 3 条坏行挤到看不见。
                if (cells.stream().allMatch(v -> v == null || v.isBlank())) {
                    continue;
                }
                return cells;
            }
            return null;
        }
    }

    /** 解析层错误。带行号，直接回给管理员 */
    static class CsvFormatException extends RuntimeException {
        private final int line;

        CsvFormatException(int line, String message) {
            super(message);
            this.line = line;
        }

        int line() {
            return line;
        }
    }
}

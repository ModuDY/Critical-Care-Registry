package com.ccr.web;

import java.util.List;

/**
 * CSV 单元格格式化。纯函数、无 IO，便于单测。
 *
 * <p><b>为什么单独成类：</b>CSV 的转义规则看着简单，但有两个必须分开处理的问题：
 * <ol>
 *   <li><b>结构转义</b>：字段含逗号、双引号、换行时必须整体加引号，内部引号双写。
 *       漏掉任何一条，整行会错位 —— 而错位不会报错，只会让第 3 列的值跑到第 5 列，
 *       研究者拿去 SPSS 才发现「体重列里是性别」。</li>
 *   <li><b>公式注入</b>：Excel 会把以 {@code = + - @} 开头的单元格当公式执行。
 *       一个从源库带进来的 {@code =SUM(...)} 或 {@code =HYPERLINK(...)} 在
 *       接收方机器上打开即执行。这是数据外发场景里的真实风险，
 *       不是理论问题 —— 源系统里患者姓名、诊断文本都可能以这些字符开头。</li>
 * </ol>
 *
 * <p><b>为什么不用现成 CSV 库：</b>本项目的构建是离线模式（{@code mvn -o}），
 * 且现场医院内网无法拉取 Maven 依赖。为了几十行转义逻辑引入一个库，
 * 会让「能不能构建」取决于网络。CSV 规范足够小，自己实现反而可控。
 *
 * <p><b>不做的事：</b>不决定分隔符（固定逗号）、不决定换行（固定 CRLF，
 * 因为 Excel 对 LF 结尾的 CSV 在 Windows 上会全挤在一行）。
 */
public final class CsvFormatter {

    /** Excel 在 Windows 下换行必须 CRLF，否则整份文件会被显示成一行 */
    private static final String CRLF = "\r\n";

    private CsvFormatter() {
    }

    /** 表头行。列名同样要转义：物理列名理论上是安全的，但别假定 */
    public static String header(List<String> columns) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(cell(columns.get(i)));
        }
        return sb.append(CRLF).toString();
    }

    /** 一行数据。按 {@code columns} 的顺序取值，保证与表头对齐 */
    public static String row(List<String> columns, java.util.function.Function<String, Object> getter) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(cell(getter.apply(columns.get(i))));
        }
        return sb.append(CRLF).toString();
    }

    /**
     * 单个单元格。
     *
     * <p>NULL 输出空字符串而不是 {@code "NULL"}：
     * 空字段在 SPSS/R 里读成缺失值，字面量 {@code NULL} 会被读成字符串类别，
     * 让一列数值变成文本，且不会报错。
     */
    public static String cell(Object value) {
        if (value == null) {
            return "";
        }
        String s = value instanceof java.sql.Timestamp ts
                ? ts.toString()
                : String.valueOf(value);
        return quote(guardFormula(s));
    }

    /**
     * 防公式注入。
     *
     * <p>规则：以 {@code = + @}、制表符、回车开头的一律加单引号前缀。
     * {@code -} 开头则要再判断：负数（{@code -5}、{@code -5.2}）必须原样保留，
     * 否则整列数值变成文本，求和全部失效 —— 而研究者只会看到「Excel 算不出总数」。
     *
     * <p>前缀用单引号 {@code '}：这是 Excel 约定的「按文本处理」记号，
     * 打开时不可见、不参与计算。用空格或别的字符会真的改掉数据内容。
     */
    static String guardFormula(String s) {
        if (s.isEmpty()) {
            return s;
        }
        char c = s.charAt(0);
        if (c == '=' || c == '+' || c == '@' || c == '\t' || c == '\r') {
            return "'" + s;
        }
        if (c == '-') {
            return isNumeric(s) ? s : "'" + s;
        }
        return s;
    }

    /** 是否纯数值（含正负号、小数、科学计数）。用于区分「-5」与「-CMD」 */
    static boolean isNumeric(String s) {
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 结构转义。
     *
     * <p>含逗号 / 双引号 / CR / LF 的字段整体加引号，内部双引号双写。
     * 判据里 CR 与 LF 单列，而不是只判 {@code \n}：
     * 源库里的 Windows 换行是 {@code \r\n}，只判 {@code \n} 也会命中，
     * 但仅含 {@code \r} 的老式 Mac 换行会漏，那种字段照样会把行拆断。
     */
    static String quote(String s) {
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0
                && s.indexOf('\r') < 0 && s.indexOf('\n') < 0) {
            return s;
        }
        return '"' + s.replace("\"", "\"\"") + '"';
    }
}

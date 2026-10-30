package com.ccr.dialect;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一条已解析的 SQL 模板。
 * <p>
 * {@code source} 记录它来自哪个文件，出问题时能直接定位到模板而不是翻 Java 代码。
 *
 * <p>两类占位符必须严格区分：
 * <ul>
 *   <li><b>结构占位符</b>（表名、列名、列清单）——走 {@link #render}，
 *       只接受标识符形态，出现引号/分号/注释符一律拒绝。</li>
 *   <li><b>文本占位符</b>（注释文本等）——走 {@link #renderText}，会转义单引号。</li>
 * </ul>
 * 混用会造成注入：一个撇号就能提前闭合 SQL 里的字符串字面量。
 *
 * @param name    逻辑名（不含扩展名），如 {@code aggregate_concat}
 * @param dialect 提供该模板的方言
 * @param body    模板正文
 * @param source  来源路径，如 {@code dialect/dm/aggregate_concat.sql}
 */
public record SqlTemplate(String name, Dialect dialect, String body, String source) {

    /** 结构占位符：标识符或逗号分隔的标识符清单，允许带 schema 前缀 */
    private static final Pattern SAFE_IDENTIFIER =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?"
                    + "|[A-Za-z_][A-Za-z0-9_.]*([, ]+[A-Za-z_][A-Za-z0-9_.]*)*");

    /** 纯整数（{days} 这类参与语法的数值） */
    private static final Pattern SAFE_INTEGER = Pattern.compile("-?\\d{1,4}");

    private static final Pattern PLACEHOLDER =
            Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /**
     * 需要以纯整数填充的占位符名。
     * <p>
     * 这些值参与<b>语法</b>（如 {@code DATE_SUB(... INTERVAL 6 HOUR)} 里的 6），
     * 不能走 JDBC 绑定变量，因此必须像结构占位符一样严格校验，
     * 否则 {@code {hours_before}} 填成 "6 HOUR) OR 1=1" 就能改写整条 SQL。
     */
    private static final java.util.Set<String> INTEGER_VARS = java.util.Set.of(
            "days", "hours", "hours_before", "hours_after", "tolerance_hours");

    /**
     * 以结构内容填充模板。
     *
     * @throws IllegalArgumentException 占位符缺失、值为空、或值不是安全的标识符形态
     */
    public String render(Map<String, String> vars) {
        Map<String, String> substituted = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : vars.entrySet()) {
            String value = e.getValue();
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                        "模板 " + name + " 的占位符 {" + e.getKey() + "} 为空");
            }
            String v = value.trim();
            boolean ok = INTEGER_VARS.contains(e.getKey())
                    ? SAFE_INTEGER.matcher(v).matches()
                    : SAFE_IDENTIFIER.matcher(v).matches();
            if (!ok) {
                throw new IllegalArgumentException(
                        "模板 " + name + " 的占位符 {" + e.getKey() + "} 只能填"
                                + (INTEGER_VARS.contains(e.getKey()) ? "整数" : "表名/列名")
                                + "，不得含引号、分号或注释符号，实际值: " + value);
            }
            substituted.put(e.getKey(), v);
        }
        String out = substitute(substituted);
        assertNoUnresolved(out);
        return out;
    }

    /**
     * 以文本内容填充模板并转义单引号。
     * <p>
     * 用于 {@code COMMIT ON TABLE ... IS '...'} 这类必须携带自由文本的场景。
     * 双写单引号是 SQL 标准的转义方式，两个库都认；
     * 若该位置恰好是 JDBC 绑定变量，应优先用绑定变量而不是本方法。
     */
    public String renderText(Map<String, String> structuralVars, Map<String, String> textVars) {
        String out = body;
        // 结构部分：逐个按标识符规则校验后替换（不能复用 render，那会以 body 重新起算）
        for (Map.Entry<String, String> e : structuralVars.entrySet()) {
            String v = e.getValue() == null ? "" : e.getValue().trim();
            if (!SAFE_IDENTIFIER.matcher(v).matches()) {
                throw new IllegalArgumentException(
                        "模板 " + name + " 的结构占位符 {" + e.getKey() + "} 不合法: " + e.getValue());
            }
            out = out.replace("{" + e.getKey() + "}", v);
        }
        // 文本部分：转义单引号后替换
        for (Map.Entry<String, String> e : textVars.entrySet()) {
            String v = e.getValue() == null ? "" : e.getValue().replace("'", "''");
            out = out.replace("{" + e.getKey() + "}", v);
        }
        assertNoUnresolved(out);
        return out;
    }

    private String substitute(Map<String, String> vars) {
        String out = body;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", e.getValue());
        }
        return out;
    }

    private void assertNoUnresolved(String sql) {
        Matcher m = PLACEHOLDER.matcher(sql);
        if (m.find()) {
            // 漏填占位符会让带花括号的 SQL 发到数据库，
            // 报错信息完全不指向模板，排障成本极高
            throw new IllegalArgumentException(
                    "模板 " + name + " 存在未填充的占位符: {" + m.group(1) + "}（来源 " + source + "）");
        }
    }
}

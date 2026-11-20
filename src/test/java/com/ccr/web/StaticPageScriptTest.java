package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 静态页面内联脚本的括号配对检查。
 *
 * <p><b>为什么需要这条测试：</b>2026-11 写数据集页与 ETL 页时，
 * 两处都漏了 {@code appendChild(...)} 的右括号：
 * <pre>
 *   slot.appendChild(CCR.warnNotice('...' + (r.note || ''));
 *                                                          ↑ 少一个 )
 * </pre>
 * 这种错误<b>不会在编译期暴露</b>（JS 不参与 Java 编译），
 * 也不会在页面加载时暴露（整段脚本解析失败后直接不执行），
 * 表现为「页面一片空白、控制台一行 SyntaxError」。
 * 而它被写出来的概率很高——长字符串拼接 + 嵌套函数调用是最容易漏括号的形态。
 *
 * <p><b>本测试只查括号配对，不做完整语法分析。</b>
 * 完整的 JS 解析需要一个 JS 引擎；在漏洞库里引入一个就为了这个检查不值得。
 * 括号配对能拦住上面那类错误，而它正是实际发生过的那类。
 * 更强的检查由构建流程里的 {@code node --check} 承担（见 pack 校验）。
 *
 * <p>字符串与注释里的括号必须先剔除，否则
 * {@code '说明（含括号）'} 这样的中文文案会被误判。
 */
class StaticPageScriptTest {

    private static final Path APP_DIR = Path.of("src/main/resources/static/app");

    /** 提取所有 {@code <script>} 块，跳过 {@code <script src=...>} 外链 */
    private static final Pattern INLINE_SCRIPT =
            Pattern.compile("<script(?:\\s[^>]*)?>([^<]*(?:<(?!/script)[^<]*)*)</script>",
                    Pattern.CASE_INSENSITIVE);

    @Test
    @DisplayName("能抓到实际发生过的那类漏括号——否则这条测试等于没写")
    void detectsTheBugThatActuallyHappened() {
        // 原样复现 2026-11 datasets.html 与 etl.html 的写法：少一个右括号
        String broken = "slot.appendChild(CCR.warnNotice('说明：' + (r.note || '');";
        assertNotNull(bracketError(stripStringsAndComments(broken)),
                "漏一个右括号必须被检出");

        String fixed = "slot.appendChild(CCR.warnNotice('说明：' + (r.note || '')));";
        assertNull(bracketError(stripStringsAndComments(fixed)));
    }

    @Test
    @DisplayName("括号总数相同但顺序错乱也要能被检出")
    void detectsMismatchedTypes() {
        // ( [ ) ] 的总数完全一致，但解析必然失败。
        // 只比总数的实现在这里会放过
        assertNotNull(bracketError(stripStringsAndComments("f(a[0)]);")));
    }

    @Test
    @DisplayName("字符串与注释里的括号不参与配对——中文文案常含括号")
    void ignoresBracketsInStringsAndComments() {
        String ok = "// 说明（含括号\nvar s = '共（3）项'; var t = \"[见附录]\";";
        assertNull(bracketError(stripStringsAndComments(ok)),
                "文案里的全角/半角括号不该被当成代码括号");
    }

    @Test
    @DisplayName("所有页面内联脚本的括号必须配对")
    void allInlineScriptsHaveBalancedBrackets() throws IOException {
        List<String> errors = new ArrayList<>();

        try (var files = Files.list(APP_DIR)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".html")).toList()) {
                String html = Files.readString(p, StandardCharsets.UTF_8);
                Matcher m = INLINE_SCRIPT.matcher(html);
                int idx = 0;
                while (m.find()) {
                    String js = m.group(1);
                    if (js.isBlank() || !js.contains("function") && !js.contains("=>")) {
                        continue; // 明显不是脚本块
                    }
                    String clean = stripStringsAndComments(js);
                    idx++;
                    String why = bracketError(clean);
                    if (why != null) {
                        errors.add(p.getFileName() + " 第 " + idx + " 个脚本块：" + why);
                    }
                }
            }
        }

        assertTrue(errors.isEmpty(),
                "静态页内联脚本括号不配对（页面会整段不执行）：\n"
                        + String.join("\n", errors));
    }

    /**
     * 返回错误说明；配对正常返回 null。
     *
     * <p>同类括号必须按栈匹配，不能只比总数：
     * {@code ( [ ) ]} 的总数完全一致，但解析必然失败。
     */
    static String bracketError(String s) {
        java.util.Deque<Character> stack = new java.util.ArrayDeque<>();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '(', '[', '{' -> stack.push(c);
                case ')', ']', '}' -> {
                    if (stack.isEmpty()) {
                        return "多出右括号 " + c + "（位置 " + i + "）";
                    }
                    char open = stack.pop();
                    if (!matches(open, c)) {
                        return "括号类型不匹配：期望闭 " + close(open) + "，实际遇到 " + c
                                + "（位置 " + i + "）";
                    }
                }
                default -> {
                }
            }
        }
        if (stack.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("缺少右括号，未闭合：");
        while (!stack.isEmpty()) {
            sb.append(stack.pop());
        }
        return sb.toString();
    }

    private static boolean matches(char open, char close) {
        return (open == '(' && close == ')')
                || (open == '[' && close == ']')
                || (open == '{' && close == '}');
    }

    private static char close(char open) {
        return switch (open) {
            case '(' -> ')';
            case '[' -> ']';
            case '{' -> '}';
            default -> '?';
        };
    }

    /**
     * 剔除字符串字面量与注释。
     *
     * <p>只做「替换成空格」而不删除：保持下标不变，
     * 报错位置才能对上原文。<b>但同时要保留换行</b>，
     * 否则行号也会错位。
     *
     * <p>不处理正则字面量：为它写一个能区分「除号」与「正则开始」的状态机，
     * 复杂度远高于它能多拦住的风险。
     *
     * <p><b>由此得到一条页面脚本的书写约束</b>（2026-11 自助绘图页踩到）：
     * 正则字面量里<b>不要出现方括号、圆括号或引号</b>。两类误判各有各的形态：
     * <ul>
     *   <li>剥「前导空白 + 可选左括号」那条正则，字符类里同时含左方括号与左圆括号，
     *       守卫把它们当成代码括号入栈，紧随其后的右方括号弹出时类型不符，
     *       报「括号类型不匹配」。</li>
     *   <li>把单个双引号转义成两个双引号那条正则，正则里的引号会被当成字符串起点，
     *       把后面一大段代码整段吃掉，结果只是<b>碰巧仍然平衡</b>，
     *       改动一行就可能翻成不平衡。</li>
     * </ul>
     * 这两处已分别改写为 {@code trim()} 加 {@code charAt()} 与 {@code split()} 加
     * {@code join()}，效果等价。<b>宁可多写一行普通代码，也不要让这条守卫靠运气通过。</b>
     * <p>（本段刻意不写出完整正则字面量：javadoc 里出现「星号加斜杠」会提前闭合注释，
     * 上一次修改正是这样把测试源码写成编译不过的。）
     */
    static String stripStringsAndComments(String js) {
        StringBuilder out = new StringBuilder(js.length());
        int i = 0;
        while (i < js.length()) {
            char c = js.charAt(i);
            if (c == '/' && i + 1 < js.length() && js.charAt(i + 1) == '/') {
                while (i < js.length() && js.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
            } else if (c == '/' && i + 1 < js.length() && js.charAt(i + 1) == '*') {
                while (i < js.length()
                        && !(js.charAt(i) == '*' && i + 1 < js.length() && js.charAt(i + 1) == '/')) {
                    out.append(js.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                if (i < js.length() - 1) {
                    out.append("  ");
                    i += 2;
                }
            } else if (c == '"' || c == '\'' || c == '`') {
                char q = c;
                out.append(' ');
                i++;
                while (i < js.length()) {
                    char d = js.charAt(i);
                    if (d == '\\' && i + 1 < js.length()) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (d == q) {
                        out.append(' ');
                        i++;
                        break;
                    }
                    // 字符串里的换行要保留（模板字符串可以有换行）
                    out.append(d == '\n' ? '\n' : ' ');
                    i++;
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}

package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 研究流程步骤定义的<b>唯一性</b>守护（<b>不连库</b>）。
 *
 * <p><b>这个测试为什么必须存在：</b>步骤定义在五个地方各有一份副本——
 * <ol>
 *   <li>{@code ProjectService.STEP_KEYS}（后端落库校验的权威）</li>
 *   <li>{@code app.js} 的 {@code CCR.STEP_ORDER}（前端进度判据的权威）</li>
 *   <li>{@code workspace.html} 的 {@code STEPS[].key}（七步卡片的渲染源）</li>
 *   <li>{@code MilestoneScanner.STEP_NAMES}（里程碑通知的正文）</li>
 *   <li>{@code guide.html} 的 {@code ROUTE[].key}（路径页的九/七步说明）</li>
 * </ol>
 * 少改一处不会报错、不会白屏、不会抛异常——它只会让两个页面显示两个分母，
 * 或者让某一步的通知正文显示成英文键名。这类分叉在人工点测里极难发现：
 * 每一处单独看都「有依据」，只有并排比对才看得出矛盾。
 *
 * <p><b>为什么用正则读源码而不是让各处引用一个常量：</b>前端是静态资源、
 * 后端是 Java、通知在另一个包，三者之间没有共享常量的通路（能共享就得
 * 引入构建期代码生成，代价远大于收益）。既然只能靠副本，就必须有守卫
 * 把「副本之间不许分叉」变成可执行的断言。
 */
class StepCaliberConsistencyTest {

    private static final Path ROOT = Paths.get("").toAbsolutePath();

    private static String read(String rel) {
        Path p = ROOT.resolve(rel);
        assertTrue(Files.exists(p), "文件不存在：" + rel);
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("读取失败：" + rel, e);
        }
    }

    /** 从一段文本里按出现顺序抓出全部单引号或双引号包裹的键名。 */
    private static List<String> keys(String src, Pattern p, int group) {
        List<String> out = new ArrayList<>();
        Matcher m = p.matcher(src);
        while (m.find()) {
            out.add(m.group(group));
        }
        return out;
    }

    /** app.js 里 CCR.STEP_ORDER 的数组内容。 */
    private static List<String> appJsOrder() {
        String src = read("src/main/resources/static/js/app.js");
        Matcher m = Pattern.compile(
                "CCR\\.STEP_ORDER\\s*=\\s*\\[([^\\]]*)\\]").matcher(src);
        assertTrue(m.find(), "app.js 里找不到 CCR.STEP_ORDER 定义");
        return keys(m.group(1), Pattern.compile("'([a-z]+)'"), 1);
    }

    /** app.js 里 CCR.STEP_NAME 的键（对象的键不带引号，单独抓）。 */
    private static List<String> appJsNameKeys() {
        String src = read("src/main/resources/static/js/app.js");
        Matcher m = Pattern.compile(
                "CCR\\.STEP_NAME\\s*=\\s*\\{([\\s\\S]*?)\\}").matcher(src);
        assertTrue(m.find(), "app.js 里找不到 CCR.STEP_NAME 定义");
        return keys(m.group(1), Pattern.compile("(^|[,{])\\s*([a-z]+)\\s*:", Pattern.MULTILINE), 2);
    }

    /** workspace.html 里 STEPS 数组的 key，按出现顺序。 */
    private static List<String> workspaceKeys() {
        String src = read("src/main/resources/static/app/workspace.html");
        int from = src.indexOf("var STEPS = [");
        assertTrue(from > 0, "workspace.html 里找不到 STEPS 定义");
        int to = src.indexOf("];", from);
        assertTrue(to > from, "STEPS 数组没有闭合");
        return keys(src.substring(from, to), Pattern.compile("key:\\s*'([a-z]+)'"), 1);
    }

    /** guide.html 里 ROUTE 数组的 key，按出现顺序。 */
    private static List<String> guideKeys() {
        String src = read("src/main/resources/static/app/guide.html");
        int from = src.indexOf("var ROUTE = [");
        assertTrue(from > 0, "guide.html 里找不到 ROUTE 定义");
        int to = src.indexOf("];", from);
        assertTrue(to > from, "ROUTE 数组没有闭合");
        return keys(src.substring(from, to), Pattern.compile("key:\\s*'([a-z]+)'"), 1);
    }

    @Test
    @DisplayName("五处步骤键逐项一致：顺序与内容都不许分叉")
    void allStepDefinitionsAgree() {
        List<String> java = ProjectService.STEP_KEYS;
        assertEquals(java, appJsOrder(),
                "后端 STEP_KEYS 与 app.js 的 CCR.STEP_ORDER 不一致");
        assertEquals(java, workspaceKeys(),
                "工作台 STEPS 的键与后端不一致（分母会显示成两个数）");
        assertEquals(java, guideKeys(),
                "路径页 ROUTE 的键与后端不一致（说明与落库的步骤对不上）");

        // 中文名表：键集必须与顺序表一致，否则某一步会被叫成英文键名。
        assertEquals(java, appJsNameKeys(),
                "CCR.STEP_NAME 的键与 STEP_ORDER 不一致");
        assertEquals(java, List.copyOf(ProjectService.STEP_LABELS.keySet()),
                "后端 STEP_LABELS 的键与 STEP_KEYS 不一致");
        assertTrue(MilestoneScannerNames.keys().containsAll(java)
                        && java.containsAll(MilestoneScannerNames.keys()),
                "里程碑通知的步骤名表与 STEP_KEYS 不一致（通知正文会漏字或显示英文键名）");
    }

    @Test
    @DisplayName("分母为七步，且不含「统计分析」「写作」这两件系统内无落点的事")
    void denominatorIsSevenWithoutUnbackedSteps() {
        assertEquals(7, ProjectService.STEP_KEYS.size());
        assertEquals(7, appJsOrder().size());
        // 回归到五步会是功能退步：文献与出图会重新掉出流程，
        // 用户走完 n/n 仍然没有一张能进论文的图。
        assertTrue(ProjectService.STEP_KEYS.contains("literature"), "缺少「看文献」步");
        assertTrue(ProjectService.STEP_KEYS.contains("fig"), "缺少「出图」步");

        // 刻意不加的两步：系统里没有可核的落点（回归/生存分析要导出到 SPSS/R，
        // 写作不在平台内）。给一步「做了」却没有证据可查，就是造一个假进度格。
        assertFalse(ProjectService.STEP_KEYS.contains("stats"), "不应登记无落点的统计分析步");
        assertFalse(ProjectService.STEP_KEYS.contains("writing"), "不应登记无落点的写作步");
    }

    /**
     * 页面上不许写死步骤序号。
     *
     * <p>分母从五步改成七步时，所有写死的「第 3 步」都会错位一格：
     * 它会指到出表而不是定变量，而页面看起来仍然「有依据」——
     * 用户照着走会做错事，且没有任何报错能提示这一点。
     * 正确写法是 {@code CCR.stepNo(key)}。
     *
     * <p>范围只覆盖「面向用户的动作文案」：注释里出现「第 2 步」是叙述性的，
     * 改了无害；但 {@code textContent} / 字符串拼接里的数字必须算出来。
     * 故这里只抓「继续第 N 步」「保存第 N 步」这类会显示给用户的固定搭配。
     */
    @Test
    @DisplayName("页面不写死步骤序号：改分母时不会静默错位")
    void noHardcodedStepNumbersInUserFacingText() {
        List<String> files = List.of(
                "src/main/resources/static/app/workspace.html",
                "src/main/resources/static/app/cohort.html",
                "src/main/resources/static/app/variables.html",
                "src/main/resources/static/app/baseline.html",
                "src/main/resources/static/app/pack.html",
                "src/main/resources/static/app/projects.html",
                "src/main/resources/static/app/dashboard.html");
        // 会直接呈现在按钮/文案里的固定搭配。命中即失败。
        Pattern bad = Pattern.compile(
                "(继续第|保存第|去第|回工作台，继续第)\\s*\\d+\\s*步");
        List<String> hits = new ArrayList<>();
        for (String f : files) {
            String src = read(f);
            Matcher m = bad.matcher(src);
            while (m.find()) {
                hits.add(f + " → " + m.group());
            }
        }
        assertTrue(hits.isEmpty(),
                "以下位置把步骤序号写死了，应改成 CCR.stepNo(key)：" + hits);
    }

    /**
     * 分母不许再写成「/5」「/ 5」这类字面量。
     *
     * <p>分母的唯一来源是 {@code CCR.STEP_ORDER.length}。写死的后果与序号错位同类：
     * 七步时显示 2/5，用户会以为自己已经做到一半。
     */
    @Test
    @DisplayName("分母统一取 STEP_ORDER.length，不写死 /5")
    void denominatorsComeFromSingleSource() {
        List<String> files = List.of(
                "src/main/resources/static/js/app.js",
                "src/main/resources/static/app/workspace.html",
                "src/main/resources/static/app/guide.html",
                "src/main/resources/static/app/projects.html",
                "src/main/resources/static/app/dashboard.html");
        List<String> hits = new ArrayList<>();
        for (String f : files) {
            if (hasHardcodedDenominator(read(f))) {
                hits.add(f);
            }
        }
        assertTrue(hits.isEmpty(), "以下文件把分母写死成 /5：" + hits);
    }

    /**
     * 逐行扫，但<b>跟踪块注释状态</b>。
     *
     * <p>第一版只按「行首是 *」跳注释，结果被自己写的说明文字绊住：
     * 块注释里那行「…再拼 '/5 步'——」不以 * 开头，被判成产品代码。
     * 注释里提到旧值是必要的（它解释了为什么改），不能因为它含 `/5` 就报错；
     * 但也不能放宽到「只要在注释里就跳过」——那样把整段代码注释掉再写死分母
     * 就能绕过守卫。正确的判据是「这行是否处于块注释区间内」。
     */
    private static boolean hasHardcodedDenominator(String src) {
        boolean inBlock = false;
        for (String line : src.split("\n")) {
            String t = line.trim();
            boolean startedInBlock = inBlock;
            if (inBlock && t.contains("*/")) {
                inBlock = false;
                continue;                  // 注释收尾行，含注释内文本，跳过
            }
            if (!inBlock && t.contains("/*")) {
                // 同行闭合的块注释整行按注释处理；未闭合则进入块状态
                if (!t.contains("*/")) {
                    inBlock = true;
                }
                continue;
            }
            if (startedInBlock || t.startsWith("//")) {
                continue;
            }
            if (t.matches(".*'/5\\s*步'.*") || t.matches(".*\"/5\\s*步\".*")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 里程碑通知的步骤名表。{@code MilestoneScanner.STEP_NAMES} 是
     * {@code private static}，为了一句断言去放宽可见性会让「步骤键的真相源」
     * 扩散到两个包——用正则读源码是这里代价最小的做法。
     */
    private static final class MilestoneScannerNames {
        static Map<String, String> keysMap() {
            String src = read("src/main/java/com/ccr/schedule/MilestoneScanner.java");
            Map<String, String> m = new java.util.LinkedHashMap<>();
            Matcher mt = Pattern.compile(
                    "STEP_NAMES\\.put\\(\"([a-z]+)\",\\s*\"([^\"]*)\"\\)").matcher(src);
            while (mt.find()) {
                m.put(mt.group(1), mt.group(2));
            }
            return m;
        }

        static java.util.Set<String> keys() {
            return keysMap().keySet();
        }
    }
}

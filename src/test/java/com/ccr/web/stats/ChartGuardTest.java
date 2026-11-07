package com.ccr.web.stats;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图表口径的守卫用例。
 *
 * <p><b>守的是「图不会说谎」，不是「图能画出来」。</b>
 * 图表的错误几乎都不是异常，而是画得很整齐但读错：
 * 缺失被填成 0、分母悄悄变小、超限值把坐标轴撑坏。
 * 这些在页面上完全看不出来——正因为看不出来，才必须用断言钉住。
 */
class ChartGuardTest {

    // ==================================================================
    @Nested
    @DisplayName("分档表达式")
    class BucketSemantics {

        @Test
        @DisplayName("分档边界必须逐字正确——左闭右开，末档兜底")
        void bucketBoundariesAreExact() {
            String sql = ChartService.bucketCase();

            // 边界必须与注释里写的天数一致（小时 × 24），差一天就会让
            // 「3 天」这类本该落在前档的值落到后档，而图照样画得出来
            assertTrue(sql.contains("los_hours < 24 THEN '<1d'"), sql);
            assertTrue(sql.contains("los_hours < 72 THEN '1-3d'"), sql);
            assertTrue(sql.contains("los_hours < 168 THEN '3-7d'"), sql);
            assertTrue(sql.contains("los_hours < 336 THEN '7-14d'"), sql);
            assertTrue(sql.contains("los_hours < 720 THEN '14-30d'"), sql);
            assertTrue(sql.contains("los_hours < 2160 THEN '30-90d'"), sql);
            assertTrue(sql.endsWith("ELSE '>90d' END"), "末档必须兜底，否则超 90 天的行会落到 NULL 档");
        }

        @Test
        @DisplayName("分档表达式不得使用方言函数——两侧都只允许 CASE 与比较")
        void bucketCaseIsDialectNeutral() {
            String sql = ChartService.bucketCase();
            // 一旦有人为了「算得更准」改用 TIMESTAMPDIFF / DATEDIFF，
            // B 院 DM8 上这张图会直接 SQL 报错，而 A 院照常
            for (String bad : new String[]{"TIMESTAMPDIFF", "DATEDIFF", "DATE_FORMAT", "TO_CHAR", "ROWNUM", "LIMIT"}) {
                assertFalse(sql.toUpperCase().contains(bad),
                        "分档表达式出现方言函数 " + bad + "，另一侧数据库会直接报错：" + sql);
            }
        }

        @Test
        @DisplayName("每个分档取值都必须有中文标签，且标签互不相同")
        void everyBucketHasDistinctLabel() {
            Set<String> labels = new LinkedHashSet<>();
            for (String b : ChartService.BUCKET_ORDER) {
                String lb = ChartService.bucketLabel(b);
                assertNotEquals(b, lb, "分档 " + b + " 没有中文标签，界面上会显示英文代号");
                assertTrue(labels.add(lb), "标签重复：" + lb);
            }
            assertEquals(7, labels.size(), "分档数量与 BUCKET_ORDER 不一致");
        }

        @Test
        @DisplayName("BUCKET_ORDER 的顺序必须与 SQL 的边界顺序一致")
        void bucketOrderMatchesSql() {
            String sql = ChartService.bucketCase();
            int prev = -1;
            for (String b : ChartService.BUCKET_ORDER) {
                int at = sql.indexOf("'" + b + "'");
                assertTrue(at > 0, "BUCKET_ORDER 里的 " + b + " 在 SQL 中找不到");
                assertTrue(at > prev, "BUCKET_ORDER 顺序与 SQL 边界顺序不一致：" + b);
                prev = at;
            }
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("缺失不得伪装成 0 分")
    class MissingIsNotNull {

        /**
         * <p><b>这条守的是一处真实发生过的缺陷。</b>
         * {@code ChartService.scoreCompare()} 原先写：
         * <pre>
         *   double avg = rs.getDouble(col);
         *   long cnt = rs.getLong(col + "_cnt");
         *   o.put("value", rs.wasNull() ? null : avg);   // ← 检查的是 cnt
         * </pre>
         * {@code wasNull()} 报告的是「上一次 getXXX 是否为 NULL」。
         * 它被放在 {@code getLong} 之后，检查的其实是恒非空的分母列，
         * 于是凝血项明明 {@code n=0}（一个值都没有），却返回 {@code value=0.0}。
         * 页面会把「没测」画成「凝血 0 分、正常」，而这是本类注释里
         * 明确禁止的后果。
         *
         * <p><b>单测、编译、门禁全部照绿</b>，只有真库响应里能看出
         * {@code n=0} 与 {@code value=0.0} 并存这个矛盾。
         */
        @Test
        @DisplayName("wasNull 必须紧跟目标取值的下一行——漏掉一次读取就会把「没测」显示成 0 分")
        void wasNullFollowsImmediately() throws Exception {
            String raw = java.nio.file.Files.readString(
                    java.nio.file.Path.of("src/main/java/com/ccr/web/stats/ChartService.java"),
                    java.nio.charset.StandardCharsets.UTF_8);
            String[] lines = stripComments(raw).split("\n");

            int checked = 0;
            for (int i = 1; i < lines.length; i++) {
                if (!lines[i].contains("wasNull()")) {
                    continue;
                }
                checked++;
                String self = lines[i].trim();
                String prev = lines[i - 1].trim();

                // 判据一：本行不得再读取其它列，否则 NULL 标记归属不明
                assertEquals(0, countGets(self),
                        "wasNull() 与取值挤在同一句，NULL 标记归属不明确：" + self);

                // 判据二：上一行必须是对「被判空的那个值」的读取。
                // 这里用变量名与列表达式的一致性来判——只有真正紧接的那一行
                // 才会同时满足「上一行有取值」且「列表达式与本行判空对象同源」。
                assertTrue(countGets(prev) >= 1,
                        "wasNull() 的上一行不是取值语句，中间被插入了别的代码：" + prev);

                // 判据三（关键）：上一行的列参数必须与「更早一次读到同一变量的列」一致。
                // 用「本行判空的目标变量名」反查它的赋值行，要求那个赋值行就是上一行。
                //   boolean avgNull = rs.wasNull();   ← target = avgNull
                //   反查 target 去掉 Null 后缀得到被判空的变量 avg，
                //   再找「avg = ...」这一行，它必须正好在 i-1。
                String target = assignTarget(self);           // avgNull
                assertNotNull(target, "解析不出 wasNull 赋值目标：" + self);
                String watched = target.replace("Null", "");   // avg
                assertNotEquals(target, watched,
                        "wasNull 的赋值目标应以 Null 结尾（约定：判空结果变量名 = 被判空变量 + Null）："
                                + self);

                int assignLine = -1;
                for (int k = i - 1; k >= 0 && k >= i - 3; k--) {
                    String ln = lines[k].trim();
                    if (ln.matches(".*\\b" + java.util.regex.Pattern.quote(watched) + "\\s*=\\s*.*")
                            && countGets(ln) >= 1) {
                        assignLine = k;
                        break;
                    }
                }
                assertEquals(i - 1, assignLine,
                        "wasNull() 没有紧跟在「" + watched + "」的取值之后——"
                                + "中间隔着一次别的读取，NULL 标记属于那一列而不是 "
                                + watched + "。这正是把「没测」显示成 0 分的成因。"
                                + " 上一行：" + prev);
                assertEquals(1, countGets(lines[assignLine].trim()),
                        "「" + watched + "」的取值行读了多列，判空对象不明确："
                                + lines[assignLine].trim());
            }
            assertTrue(checked > 0, "源码里没有 wasNull()，本测试已失效（判空逻辑被删掉了？）");
        }

        /** 取 `xxx = rs.wasNull();` 里的 xxx */
        private static String assignTarget(String line) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(\\w+)\\s*=\\s*rs\\.wasNull\\(\\)").matcher(line);
            return m.find() ? m.group(1) : null;
        }

        private static int countGets(String line) {
            return occurrences(line, "getDouble") + occurrences(line, "getInt")
                    + occurrences(line, "getLong");
        }

        private static int occurrences(String s, String sub) {
            int n = 0, i = 0;
            while ((i = s.indexOf(sub, i)) >= 0) {
                n++;
                i += sub.length();
            }
            return n;
        }

        /** 剔除行注释与块注释，只留代码 */
        private static String stripComments(String s) {
            StringBuilder out = new StringBuilder(s.length());
            int i = 0;
            while (i < s.length()) {
                if (i + 1 < s.length() && s.charAt(i) == '/' && s.charAt(i + 1) == '/') {
                    while (i < s.length() && s.charAt(i) != '\n') {
                        out.append(' ');
                        i++;
                    }
                } else if (i + 1 < s.length() && s.charAt(i) == '/' && s.charAt(i + 1) == '*') {
                    while (i < s.length()
                            && !(s.charAt(i) == '*' && i + 1 < s.length() && s.charAt(i + 1) == '/')) {
                        out.append(s.charAt(i) == '\n' ? '\n' : ' ');
                        i++;
                    }
                    if (i < s.length() - 1) {
                        out.append("  ");
                        i += 2;
                    }
                } else {
                    out.append(s.charAt(i));
                    i++;
                }
            }
            return out.toString();
        }

        @Test
        @DisplayName("取不到均值的项，界面上必须能表达「无值」而不是 0")
        void nullValueIsRepresentable() {
            // 前端 charts.html 对 value===null 有单独分支（画浅色条 + tooltip 说明无值）。
            // 若某次重构把 null 改成 0，这条断言会失效。
            String html = readHtml();
            // 变量名是 it（items 的循环变量），断言只查分支语义而不钉死变量名
            assertTrue(html.contains(".value === null"),
                    "图表页缺少「无值」分支，缺测项会被画成 0 分");
            assertTrue(html.contains("无任何值"),
                    "缺测项的 tooltip 必须说明「无任何值」，否则读者会读成 0 分");
        }

        private String readHtml() {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/main/resources/static/app/charts.html"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new AssertionError("读不到 charts.html", e);
            }
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("分母与排除项必须显式")
    class DenominatorDisclosure {

        /**
         * <p><b>方案 §5.5 第 6 条：「不静默剔除异常值或缺失值。」</b>
         * 图上报 6,515 例，库里 6,623 例，差的那 108 例去哪了？
         * 若界面上不写，读者会以为 6,515 就是全部。
         * 差值来源有三类，每类都必须单独给出并附口径。
         */
        @Test
        @DisplayName("时长分布必须同时返回 total / counted / missing / nonPositive / overMax")
        void losReturnsAllDenominators() {
            // 这五个数由 Map.put 写入，改名不会被编译报错，
            // 但前端读不到就是静默少一格说明。故用源码扫描钉住字段名。
            Set<String> expected = Set.of("total", "counted", "missing", "nonPositive", "overMax");
            String src = readService();
            for (String k : expected) {
                assertTrue(src.contains("\"" + k + "\""),
                        "losDistribution 未返回字段 " + k + "，界面无法说明被排除的条数");
            }
        }

        @Test
        @DisplayName("说明文案必须点明三类排除，不能只说「已排除异常」")
        void losNoteNamesEachExclusion() {
            String src = readService();
            assertTrue(src.contains("时长缺失"), "未说明缺失时长如何处理");
            assertTrue(src.contains("出科早于入科"), "未说明非正时长如何处理");
            assertTrue(src.contains("落在末档"), "未说明超 90 天如何处理");
        }

        /**
         * <p><b>死亡率分母不等于总数，是本类唯一一处「分母不是全部」的地方。</b>
         * 未结算（unknown）的结局本就未知，含进分母会系统性低估死亡率。
         * 若界面上只显示「死亡率 x%」而不显示分母，读者无法判断它是
         * 168/6623 还是 168/6515。
         */
        @Test
        @DisplayName("结局构成必须返回 settled 与 death，让死亡率的分母可见")
        void outcomeExposesMortalityDenominator() {
            String src = readService();
            assertTrue(src.contains("m.put(\"settled\"") || src.contains("\"settled\""),
                    "未返回 settled，死亡率的分母不可见");
            assertTrue(src.contains("\"death\""), "未返回 death");
            assertTrue(src.contains("未结算"), "未说明 unknown 如何处理");
        }

        @Test
        @DisplayName("unknown 不得并入存活或死亡")
        void unknownIsNotMerged() {
            String src = readService();
            // 一旦有人写 CASE WHEN outcome IN ('discharge','unknown') 之类，
            // 死亡率会系统性偏低，而图上完全看不出来
            assertFalse(src.contains("discharge','unknown")
                            || src.contains("unknown','discharge"),
                    "unknown 被并入了存活组，死亡率会偏低");
        }

        private String readService() {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/main/java/com/ccr/web/stats/ChartService.java"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new AssertionError("读不到 ChartService.java", e);
            }
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("不画不能辩护的图")
    class RefusesUndefensibleCharts {

        /**
         * <p><b>这条守的是「克制」，而克制是最难自动检查的品质。</b>
         * 三个被拒绝的图各有实测依据：用药覆盖 7.3%、APACHE II 无有效完整度、
         * SOFA 按结局分组死亡组仅 5 例。若有人后来「顺手补上」其中一张，
         * 平台就会开始输出看起来专业但不成立的图。
         */
        @Test
        @DisplayName("APACHE II 与治疗区间不得出现在可用图清单里")
        void undefensibleChartsStayUnavailable() {
            String src = readController();
            assertTrue(src.contains("apache2"), "APACHE II 的拒绝记录被删了，理由也随之丢失");
            assertTrue(src.contains("interval"), "治疗区间的拒绝记录被删了");
            // 两者都必须 available=false
            for (String key : new String[]{"apache2", "interval"}) {
                int at = src.indexOf("chart(\"" + key + "\"");
                assertTrue(at > 0, "找不到 " + key + " 的登记");
                String seg = src.substring(at, Math.min(src.length(), at + 260));
                assertTrue(seg.contains("false"),
                        key + " 被标记为可用，但实测数据不足以支撑该图");
            }
        }

        @Test
        @DisplayName("每张不可用图都必须写明原因，不能只给一个 false")
        void unavailableChartsExplainWhy() {
            String src = readController();
            // 原因里必须出现可核对的数字（覆盖率、例数、完整度），
            // 只写「数据不足」等于没说
            assertTrue(src.contains("486/6,623"), "治疗区间未给出实测覆盖率");
            assertTrue(src.contains("8/14"), "APACHE II 未给出实测完整度");
            assertTrue(src.contains("5 例"), "SOFA 分组未给出最小分组例数");
        }

        private String readController() {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/main/java/com/ccr/web/stats/ChartController.java"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new AssertionError("读不到 ChartController.java", e);
            }
        }
    }

    // ==================================================================
    @Nested
    @DisplayName("评分完整度口径")
    class ScoreCompleteness {

        @Test
        @DisplayName("阈值必须与 SofaScore.researchUsable() 一致（缺项 ≤1）")
        void thresholdMatchesKernel() {
            assertEquals(1, ChartService.SOFA_USABLE_MISSING,
                    "图表用的完整度阈值与 SofaScore.researchUsable() 不一致，"
                            + "同一批病人会在两处被筛出不同数量");
        }

        @Test
        @DisplayName("必须返回完整度分层——否则「缺项 ≤1」会被读成「测得最全」")
        void layersAreReturned() {
            String src = readServiceForLayers();
            assertTrue(src.contains("layers"), "未返回完整度分层");
            assertTrue(src.contains("missing_item_codes"), "未带上缺项组合，读者看不到缺的是哪几项");
            assertTrue(src.contains("不等于「测得最全」") || src.contains("不等于"),
                    "说明文案未点明「缺项 ≤1」不等于「测得最全」");
        }

        private String readServiceForLayers() {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of("src/main/java/com/ccr/web/stats/ChartService.java"),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new AssertionError("读不到 ChartService.java", e);
            }
        }

        @Test
        @DisplayName("SOFA 六项的名称与满分必须齐备，缺一项图上就是一根空柱")
        void sixSofaItems() {
            assertEquals(6, ChartService.SOFA_ITEMS.size(), "SOFA 应为 6 项");
            for (String[] it : ChartService.SOFA_ITEMS) {
                assertEquals(3, it.length, "每项需 3 个字段：字段名 / 中文名 / 满分");
                assertEquals("4", it[2], "SOFA 各器官项满分固定为 4 分");
                assertTrue(it[0].endsWith("_score"), "字段名必须以 _score 结尾：" + it[0]);
            }
        }
    }
}

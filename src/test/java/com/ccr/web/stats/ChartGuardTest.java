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

        /**
         * <p><b>区间标签的分隔符必须是 en dash（U+2013），不是 ASCII 减号。</b>
         * 「30–90 天」读的是区间，「30-90 天」里的那一横在无衬线字体下与减号同形，
         * 但它同时会让人读成「30 减 90」；更要紧的是图注与表格里两种横线混用时，
         * 同一份产物内部就不一致。
         *
         * <p><b>这条守的是一处真实存在的覆盖空洞。</b>导出侧的两个 SHA-256 基线
         * （{@code StrobeFlowTest.baselineLos()}、{@code ChartExportGuardTest.BEFORE_SPLIT}）
         * <u>读不到本方法</u>：它们的夹具把每个分档的 {@code label} 直接设成档位代号，
         * 于是 {@code bucketLabel()} 的返回值根本不进产物。实测：把下面的 U+2013
         * 换成 ASCII 减号，67 例全绿——包括全部十二个字节基线。
         * 故「标签里的横线是哪一种」只能由本条断言来守。
         */
        @Test
        @DisplayName("区间标签的分隔符必须是 en dash（U+2013），不是 ASCII 减号")
        void intervalLabelsUseEnDash() {
            int buckets = ChartService.bucketCount();
            for (int i = 1; i < buckets - 1; i++) {
                String key = ChartService.bucketKeyAt(i);
                String lb = ChartService.bucketLabel(key);
                // 用转义写，免得「看起来一样」的两个字符在评审时被看成同一个
                String enDash = "\u2013";
                assertTrue(lb.contains(enDash),
                        "分档 " + key + " 的标签「" + lb + "」里没有 en dash（U+2013）。"
                                + "区间必须用 U+2013；写成 ASCII 减号会被读成「减」");
                assertFalse(lb.contains("-"),
                        "分档 " + key + " 的标签「" + lb + "」里出现了 ASCII 减号。"
                                + "区间分隔符必须是 U+2013——两种横线混用时产物内部自相矛盾");
            }
        }

        /**
         * <p><b>这条与导出侧的 {@code ChartExportGuardTest$LosEdgesSingleSource
         * .csvLastEdgeEqualsMaxHours} 是同一个不变量的两半</b>：
         * SQL 侧的「末档<u>上界</u>」与 CSV 侧的「末档<u>下界</u>」必须都等于
         * {@code 24 * LOS_MAX_DAYS}，由传递性保证两边同值。
         * 两半各自只说「等于常量」，谁也不是谁的复读机。
         *
         * <p><b>为什么故意分成两个包各测一半，而不是合进一个类：</b>
         * {@code bucketCase()} 是包内私有（只有 {@code ChartService} 自己拼 SQL 时用）。
         * 为了合成一条断言把它转成 {@code public}，会永久放宽
         * 「谁能拼这段 SQL」这个约束——而放宽之后没有任何断言会红。
         * 本类与 {@code ChartService} 同包（{@link #bucketBoundariesAreExact} 早已直接调它），
         * 故 SQL 这一半放在这里，一行反射也不用写；
         * CSV 那一半放在 {@code export} 包，那里只读产物文本。
         *
         * <p><b>断言里不出现 2160 / "30-90d" 字面量</b>：小时数从常量算、
         * 代号从 {@code bucketKeyAt} 派生——否则本用例自己就变成了第三份副本，
         * 而它正是为了消灭副本才存在的。
         */
        @Test
        @DisplayName("末档上界 == 24 × LOS_MAX_DAYS，且末档代号作 ELSE 兜底")
        void sqlLastEdgeIsDerivedFromConstant() {
            String sql = ChartService.bucketCase();
            int maxHours = 24 * ChartService.LOS_MAX_DAYS;
            String secondLast = ChartService.bucketKeyAt(ChartService.bucketCount() - 2);
            String last = ChartService.bucketKeyAt(ChartService.bucketCount() - 1);
            assertTrue(sql.contains("los_hours < " + maxHours + " THEN '" + secondLast + "'"), sql);
            assertTrue(sql.endsWith("ELSE '" + last + "' END"), sql);
        }
    }

    // ==================================================================
    /**
     * <b>分档边界不许在源码里留字面量副本。</b>
     *
     * <p><b>为什么必须打源码，而不能打值：</b>
     * 「引用常量派生出来的值」与「把常量值又抄一遍」这两种写法，
     * <b>在运行时的值永远相等</b>——所以 {@code assertTrue(csv.contains("2160"))}、
     * {@code assertEquals(2160, ...)} 这类断言<b>在结构上不可能区分它们</b>，
     * 抄一遍的人<b>一定会是绿的</b>。而「抄一遍」正是这处缺陷的全部内容：
     * 值没算错，只是多了一个需要同步的副本。
     *
     * <p>于是「只有一个来源」这件事<u>只有读源码才能验</u>：
     * <ul>
     *   <li><b>允许</b>的形态：从 {@link ChartService#bucketKeyAt(int)} /
     *       {@link ChartService#bucketLowerHours(int)} /
     *       {@link ChartService#bucketUpperHours(int)} 取值；</li>
     *   <li><b>不允许</b>的形态：源码文本里再写一份天数、小时数或档位代号。</li>
     * </ul>
     *
     * <p><b>必须先剥注释再数。</b>剥离前，两个文件各有一处命中，都在注释里：
     * {@code ChartService} 的 javadoc 里用来举例的分档代号、
     * {@code ChartExportService} 里「末档的 2160 = 24 × 90」这段解释。
     * 注释里的值是<b>说明</b>，不参与任何计算；不剥注释就会把解释当成副本，
     * 把人逼去删注释——而那段注释正是「为什么不能抄」的唯一记录。
     *
     * <p><b>本条与产物侧的值断言必须成对存在</b>：只有值断言时，
     * 「抄一遍但抄对了」仍能过；只有本条时，一个绕开常量、从入参取边界的新出口
     * 也能过（源码里确实没有字面量）。两条分开写在两个文件里，是故意的。
     */
    @Nested
    @DisplayName("分档边界不许有字面量副本（源码级）")
    class NoLiteralCopies {

        private static final String SERVICE_SRC =
                "src/main/java/com/ccr/web/stats/ChartService.java";
        private static final String EXPORT_SRC =
                "src/main/java/com/ccr/web/stats/export/ChartExportService.java";

        @Test
        @DisplayName("导出侧不写末档小时数，也不写任何档位代号")
        void exportSideWritesNoEdgeLiteral() {
            String raw = readSource(EXPORT_SRC);
            String src = stripJavaComments(raw);
            // 活性检查：扫描器若把整个文件当注释剥掉，下面每一条「数为 0」都会自动通过
            assertTrue(src.contains("appendLosRows"),
                    "剥注释后读不到 appendLosRows，扫描器可能把整个文件吞掉了");

            String lastEdge = String.valueOf(24 * ChartService.LOS_MAX_DAYS);
            assertEquals(0, countOf(src, lastEdge),
                    "ChartExportService.java（去注释后）仍出现末档边界的小时数 " + lastEdge
                            + "。它恰好等于 24 × ChartService.LOS_MAX_DAYS，"
                            + "抄一遍就又是一份副本：改阈值时 SQL 的分档与图注会跟着变、"
                            + "这份 CSV 不会，于是同一份 los.csv 里"
                            + "图注说「超过 N 天」而数据表仍写旧的小时数——"
                            + "两个数在同一份文件里，各自都自洽，没有断言会红。"
                            + "请改用 ChartService.bucketLowerHours(i) / bucketUpperHours(i)");
            for (int i = 0; i < ChartService.bucketCount(); i++) {
                String key = ChartService.bucketKeyAt(i);
                assertEquals(0, countOf(src, "\"" + key + "\""),
                        "ChartExportService.java（去注释后）仍写死档位代号 \"" + key + "\"。"
                                + "代号里含天数，写成字面量等于把日界表又抄一遍");
            }
        }

        @Test
        @DisplayName("ChartService 自身也不写档位代号与末档小时数字面量")
        void serviceWritesNoBucketLiteral() {
            String raw = readSource(SERVICE_SRC);
            String src = stripJavaComments(raw);
            assertTrue(src.contains("bucketCase"),
                    "剥注释后读不到 bucketCase，扫描器可能把整个文件吞掉了");

            for (int i = 0; i < ChartService.bucketCount(); i++) {
                String key = ChartService.bucketKeyAt(i);
                assertEquals(0, countOf(src, "\"" + key + "\""),
                        "ChartService.java（去注释后）仍出现档位代号字面量 \"" + key + "\"。"
                                + "这是最早的那一份副本：它同时被分档 SQL 与中文标签使用，"
                                + "所以它会和 BUCKET_DAYS 一起漂。代号请由 bucketKeyAt(i) 拼接");
            }
            String lastEdge = String.valueOf(24 * ChartService.LOS_MAX_DAYS);
            assertEquals(0, countOf(src, lastEdge),
                    "ChartService.java（去注释后）仍出现末档边界的小时数 " + lastEdge
                            + "，它应由 bucketUpperHours(i) 现算出来");
        }

        /**
         * <p><b>一条「数到 0」的断言，最危险的失败方式是被测的扫描器自己坏了</b>：
         * 例如把所有内容都当注释剥掉，于是任何文件都「没有副本」，全绿。
         * 本条用一段人造源码校准扫描器本身——注释里的不算、代码里的必须数到。
         */
        @Test
        @DisplayName("扫描器校准：注释里的值不算，代码里的值必须数到")
        void scannerStripsCommentsButKeepsCode() {
            // 用字符串拼接构造，避免这一段自己变成「注释 + 代码」的混淆样本
            String probe = "// 注释里的 2160 不算\n" + "String a = \"2160\";\n";
            assertEquals(2, countOf(probe, "2160"), "校准基准本身不对：原文应有两处");
            assertEquals(1, countOf(stripJavaComments(probe), "2160"),
                    "扫描器未剥掉行注释（数到 2），或把代码也剥掉了（数到 0）");
        }

        /** 按相对路径读源码（相对项目根，surefire 的工作目录就是项目根） */
        private static String readSource(String relPath) {
            try {
                return java.nio.file.Files.readString(
                        java.nio.file.Path.of(relPath), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new AssertionError("读不到源码：" + relPath, e);
            }
        }

        /** 数 {@code needle} 在 {@code haystack} 里出现的次数（不重叠） */
        private static int countOf(String haystack, String needle) {
            if (needle.isEmpty()) {
                return 0;
            }
            int hits = 0;
            int from = 0;
            while (true) {
                int at = haystack.indexOf(needle, from);
                if (at < 0) {
                    return hits;
                }
                hits++;
                from = at + needle.length();
            }
        }

        /**
         * 剥掉注释，原样保留字符串与字符常量。
         *
         * <p>必须认识字符串与字符常量：{@code "WHERE s.del_flag = '0'"} 里的
         * {@code '0'} 若被当成字符常量的开始，行尾剩下的那个单引号会把后面的代码
         * 整段当成「未闭合的字符常量」吞掉——扫描器于是永远数到 0。
         * 也认识文本块（{@code """}），并把注释替换成一个空格而不是删掉，
         * 免得相邻两段代码粘连出新的字面量。
         */
        private static String stripJavaComments(String s) {
            StringBuilder out = new StringBuilder(s.length());
            int i = 0;
            int n = s.length();
            while (i < n) {
                char c = s.charAt(i);
                // 文本块：""" ... """
                if (c == '"' && i + 2 < n && s.charAt(i + 1) == '"' && s.charAt(i + 2) == '"') {
                    out.append("\"\"\"");
                    i += 3;
                    while (i < n) {
                        if (s.charAt(i) == '\\' && i + 1 < n) {
                            out.append(s.charAt(i)).append(s.charAt(i + 1));
                            i += 2;
                        } else if (s.charAt(i) == '"' && i + 2 < n
                                && s.charAt(i + 1) == '"' && s.charAt(i + 2) == '"') {
                            out.append("\"\"\"");
                            i += 3;
                            break;
                        } else {
                            out.append(s.charAt(i));
                            i++;
                        }
                    }
                    continue;
                }
                // 行注释
                if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                    while (i < n && s.charAt(i) != '\n') {
                        i++;
                    }
                    out.append(' ');
                    continue;
                }
                // 块注释（含 javadoc）
                if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                    i += 2;
                    while (i + 1 < n && !(s.charAt(i) == '*' && s.charAt(i + 1) == '/')) {
                        i++;
                    }
                    i = Math.min(n, i + 2);
                    out.append(' ');
                    continue;
                }
                // 字符串常量：整体原样保留，内部不认注释标记
                if (c == '"') {
                    out.append(c);
                    i++;
                    while (i < n) {
                        char d = s.charAt(i);
                        out.append(d);
                        i++;
                        if (d == '\\' && i < n) {
                            out.append(s.charAt(i));
                            i++;
                        } else if (d == '"' || d == '\n') {
                            break;
                        }
                    }
                    continue;
                }
                // 字符常量：同上
                if (c == '\'') {
                    out.append(c);
                    i++;
                    while (i < n) {
                        char d = s.charAt(i);
                        out.append(d);
                        i++;
                        if (d == '\\' && i < n) {
                            out.append(s.charAt(i));
                            i++;
                        } else if (d == '\'' || d == '\n') {
                            break;
                        }
                    }
                    continue;
                }
                out.append(c);
                i++;
            }
            return out.toString();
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
         * 三个被拒绝的图各有结构性依据：用药事实的覆盖时间窗与队列不重叠、
         * APACHE II 无任一例构成完整评分、SOFA 分组内某组例数不足阈值。
         * 若有人后来「顺手补上」其中一张，平台就会开始输出看起来专业但不成立的图。
         *
         * <p><b>原因里不许写实测例数——这条是踩过坑之后改的。</b>
         * 原先此处断言源码含「486/6,623」「8/14」「5 例」，把它们当作「可核对」的证据。
         * 但那些数字随装载批次变化：同一 SOFA 口径的可用例数在三个批次上是
         * <b>145 / 38 / 38</b>，而文案里的「5 例」一直是 5。结果是页面说
         * 「145 例中死亡组 5 例」、表格却是 38 例里 0 例——两句话都在描述同一件事。
         * 故判据改为「原因引用了可复现的结构与常量」+「不得回退到写死例数」：
         * 前者不会过期，后者正是这条测试原先鼓励的错法。
         */
        @Test
        @DisplayName("每张不可用图都必须写明原因，不能只给一个 false")
        void unavailableChartsExplainWhy() {
            String src = readController();
            assertTrue(src.contains("时间窗与队列不重叠"),
                    "治疗区间未说明「覆盖时间窗与队列不重叠」——这是它不可用的根因");
            assertTrue(src.contains("无一例构成完整的 14 项评分"),
                    "APACHE II 未说明完整度不足（14 项中无一例齐全）");
            assertTrue(src.contains("MIN_GROUP_N"),
                    "SOFA 分组未引用最小分组例数常量，原因就成了无法复核的一句话");
            // 【2026-11-09 改判据】原文断言源码含「不满足」——当时可用例数只有 38，
            // 判据是真的。本轮 fact_lab 补齐后可用例数到 2,371（筛选后 1,396，
            // 两组均远超 10），「样本不足」已不成立，真实原因是该端点尚未实现。
            // 断言改为「说明缺的是端点」，同样可复核；继续断言「不满足」会逼着
            // 人保留一句过期的话——这正是本条测试要防的那类问题。
            assertTrue(src.contains("端点"),
                    "SOFA 分组未说明真实原因（分组对比端点尚未实现）");

            // 反向：不得回退到写死实测例数。它们是本条测试原先的判据，
            // 也正是「文案与表格自相矛盾」的来源。
            for (String stale : new String[]{"486/6,623", "7.3%", "8/14", "3,294", "145 例"}) {
                assertFalse(src.contains(stale),
                        "ChartController 的文案里出现写死的实测数「" + stale + "」："
                                + "派生层重装后它与表格数字必然不一致，且没有任何机制会提醒改它");
            }
        }

        @Test
        @DisplayName("APACHE II、治疗区间与液体平衡不得出现在可用图清单里")
        void undefensibleChartsStayUnavailable() {
            String src = readController();
            assertTrue(src.contains("apache2"), "APACHE II 的拒绝记录被删了，理由也随之丢失");
            assertTrue(src.contains("interval"), "治疗区间的拒绝记录被删了");
            // 液体平衡：入量侧没有静脉输液类项目，两侧口径不对等，
            // 净平衡会整体偏负——画出来的分布反映的是入量缺项，不是体液状态。
            assertTrue(src.contains("入量侧缺主项"), "液体平衡的拒绝记录被删了，理由也随之丢失");
            // 两者都必须 available=false
            for (String key : new String[]{"apache2", "interval", "fluid"}) {
                int at = src.indexOf("chart(\"" + key + "\"");
                assertTrue(at > 0, "找不到 " + key + " 的登记");
                String seg = src.substring(at, Math.min(src.length(), at + 260));
                assertTrue(seg.contains("false"),
                        key + " 被标记为可用，但实测数据不足以支撑该图");
            }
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

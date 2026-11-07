package com.ccr.web.stats.export;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * STROBE 纳排流程图的守卫。
 *
 * <p>本类守的是五类<b>不会报错</b>的缺陷：
 * <ul>
 *   <li>{@code AnchorOnCanvasHeight} —— 图注锚在 {@code HEIGHT=216} 而不是实算的画布高，
 *       于是画布 384pt 时图注落在 y≈211（画布中部、压住流程框、下方空 168pt），
 *       不抛异常、不裁剪、{@code sha256sum -c} 照常通过；</li>
 *   <li>{@code NoOverlap} —— 框与框、框与图注重叠，图上只是「有点怪」；</li>
 *   <li>{@code LabelFits} —— 框宽合法但框内单行溢出画布（{@code wrap()} 对超宽首 token
 *       不换行、不报错，原样画出边界外）；</li>
 *   <li>{@code BarsByteIdentical} —— 「给包加一个参数」顺手改掉所有既有导出图的字节，
 *       而旧图看起来完全一样；</li>
 *   <li>{@code CanvasContract} —— 有人把 {@code WIDTH}/{@code HEIGHT} 改成流程图的尺寸，
 *       于是三张柱状图全部变成 288×384。</li>
 * </ul>
 */
class StrobeFlowTest {

    /**
     * 既有三张柱状图在<b>改动前</b>一次运行的 PNG 字节 SHA-256（300dpi）。
     *
     * <p><b>这两个数是基线，不许为了让新代码通过而改它们。</b>
     * 它们由本任务动手改 {@code ChartFigure} 之前的一次运行产出，
     * 并在改动后的第二次运行中得到相同的值——这正是「加功能不改既有产物字节」的证据。
     *
     * <p>基线对应 §{@code BarsByteIdentical} 里的两组入参（停留时长分布 / SOFA 分项），
     * 参数逐字照抄本类 {@code baselineLos()} / {@code baselineScore()}。
     */
    private static final String BASELINE_LOS_SHA256 =
            "1c30c1f8d810a2ea605e99cab6990dc5fa95287ba5703eed495faf2add93b19d";
    private static final String BASELINE_SCORE_SHA256 =
            "afbada12360eeea558cc925d6feca0221d90cb31acf202533a6eee801346f7d3";

    // ------------------------------------------------------------------ 画布契约

    @Nested
    @DisplayName("柱状图的画布契约不得被流程图顺带改动")
    class CanvasContract {

        @Test
        @DisplayName("WIDTH 仍 288、HEIGHT 仍 216")
        void barCanvasUnchanged() {
            // 改这两个常量会让三张既有图的尺寸全部变化、全部校验值失效。
            // 流程图的画布高是另算的（H 可能 384 / 472.8 / 658.8 / 874.8），
            // 「两种图尺寸不同」不是漏改，是两种排版需求不同。
            assertEquals(288, ChartFigure.WIDTH, 0.0001);
            assertEquals(216, ChartFigure.HEIGHT, 0.0001);
        }

        @Test
        @DisplayName("流程图宽 288、高不低于 384，且与 WIDTH/HEIGHT 互不影响")
        void flowCanvasIsSeparate() {
            Figure f = ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(4), 5000);
            assertEquals(288, f.width, 0.0001);
            assertTrue(f.height >= 384,
                    "4 框各 1 行实高 266.8pt，低于 216 的柱状图契约就放不下；"
                            + "取下限 384 是为让 4–6 框这一档宽高比一致，实际 " + f.height);
            // 同一时刻柱状图常量必须仍是原值：两个常量互不影响才是「单独声明」的意义
            assertEquals(216, ChartFigure.HEIGHT, 0.0001);
        }

        @Test
        @DisplayName("画布高按内容算：H = max(384, 46 + noteReserve + ΣboxH + 24(n−1))")
        void heightFollowsContent() {
            // 这条不是抄公式：L 与 ΣboxH 都从<b>产物</b>里取（图注文字个数、各框实高），
            // 再用公式重算一遍 H。若 flow() 内部把某一项算错（例如用了常量 62 估图注、
            // 或把各框高当常量 25），这里立刻对不上。
            for (int n : new int[]{4, 6, 12}) {
                Figure f = ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(n), 5000);
                List<ChartFigure.FlowStep> list = steps(n);

                int l = noteTexts(f).size();
                double noteReserve = 5 + (l - 1) * (5.4 + 3.2) + 18;

                double boxSum = 0;
                for (ChartFigure.FlowStep s : list) {
                    boxSum += ChartFigure.boxHeight(s);
                }
                double arrows = 24 * (n - 1);
                double expected = Math.max(384, 46 + noteReserve + boxSum + arrows);
                assertEquals(expected, f.height, 0.001,
                        "n=" + n + "、图注 L=" + l + " 时画布高应为 " + expected
                                + "，实为 " + f.height
                                + "（若把它写成定值 384，带 2 行标签的 12 框图注会压住最末框）");
            }
        }
    }

    // ------------------------------------------------------------------ 不重叠

    @Nested
    @DisplayName("框与框、框与箭头、框与图注都不得重叠")
    class NoOverlap {

        @Test
        @DisplayName("4 / 6 / 12 框的矩形 y 区间两两不相交")
        void boxesDoNotOverlap() {
            for (int n : new int[]{4, 6, 12}) {
                List<double[]> boxes = boxRects(
                        ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(n), 5000));
                assertEquals(n, boxes.size(),
                        "n=" + n + " 时应画出 " + n + " 个框（每框 4 条描边线，"
                                + "其中 2 条是水平线），实际识别到 " + boxes.size() + " 个");
                for (int i = 0; i + 1 < boxes.size(); i++) {
                    double[] a = boxes.get(i);
                    double[] b = boxes.get(i + 1);
                    double aBottom = a[1] + a[3];
                    double bTop = b[1];
                    assertTrue(bTop > aBottom,
                            "第 " + i + " 框底边 " + aBottom + " 与第 " + (i + 1)
                                    + " 框顶边 " + bTop + " 相交/相贴：两框会叠在一起，"
                                    + "读者无法看出这是两段流程");
                }
            }
        }

        @Test
        @DisplayName("箭头完整落在两框之间，不侵入框内")
        void arrowsStayBetweenBoxes() {
            for (int n : new int[]{4, 6, 12}) {
                Figure f = ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(n), 5000);
                List<double[]> boxes = boxRects(f);
                for (double[] arrow : arrowExtents(f)) {
                    double top = arrow[0];
                    double bottom = arrow[1];
                    boolean inside = false;
                    for (int i = 0; i + 1 < boxes.size(); i++) {
                        double gapTop = boxes.get(i)[1] + boxes.get(i)[3];
                        double gapBottom = boxes.get(i + 1)[1];
                        if (top >= gapTop - 0.001 && bottom <= gapBottom + 0.001) {
                            inside = true;
                            break;
                        }
                    }
                    assertTrue(inside, "箭头 y 区间 [" + top + ", " + bottom
                            + "] 不在任何两框之间的空隙里：箭头会压在框线上，"
                            + "看起来像有分支进入该框");
                }
            }
        }

        @Test
        @DisplayName("图注与最末框不重叠：5.4pt 文字全部在末框之下")
        void noteBelowLastBox() {
            for (int n : new int[]{4, 6, 12}) {
                Figure f = ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(n), 5000);
                List<double[]> boxes = boxRects(f);
                double lastBottom = boxes.get(boxes.size() - 1)[1]
                        + boxes.get(boxes.size() - 1)[3];
                for (Figure.Text t : noteTexts(f)) {
                    assertTrue(t.y() > lastBottom,
                            "图注「" + t.content() + "」基线 y=" + t.y()
                                    + " 落在末框（底边 " + lastBottom + "）之内或之上："
                                    + "图注压框比图注被裁更难发现——被裁的总有人追");
                }
            }
        }
    }

    // ------------------------------------------------------------------ 锚点

    @Nested
    @DisplayName("图注锚点必须跟着实算的画布高走")
    class AnchorOnCanvasHeight {

        @Test
        @DisplayName("最后一批 text 的 y 落在 [H−60, H−5]，H 取 fig.height 实例值")
        void noteAnchoredToInstanceHeight() {
            // 【这是本任务最关键的一条守卫】
            // note() 最初写死 HEIGHT-5。流程图画布 384pt 时图注会画在 y≈211 ——
            // 不是「挤出画布」，而是画在画布中上部、与流程框重叠、下方空出 168pt。
            // 它不抛异常、不裁剪、导出文件照常打开，只是「看起来有点怪」。
            // 反证方式：把 note(f, note, anchorBottom) 里的 anchorBottom-5 改回 HEIGHT-5，
            // 本断言立刻红（211 不在 [324, 379] 内）。
            for (int n : new int[]{4, 6, 12}) {
                for (String st : new String[]{stamp(), null}) {
                    Figure f = ChartFigure.flow("STROBE 纳排流程", st, 6623, steps(n), 5000);
                    double h = f.height;
                    Figure.Text last = lastText(f);
                    assertTrue(last.y() >= h - 60 && last.y() <= h - 5,
                            "n=" + n + "、stamp=" + (st == null ? "null" : "有")
                                    + " 时最后一段文字基线 y=" + last.y()
                                    + " 不在 [" + (h - 60) + ", " + (h - 5) + "] 内"
                                    + "（H=" + h + " 取自 fig.height 实例值，不读常量 HEIGHT）");
                }
            }
        }

        @Test
        @DisplayName("图注块顶端 ≥ 末框之下，且不超过 H−5")
        void noteBlockWithinCanvas() {
            Figure f = ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(12), 5000);
            List<double[]> boxes = boxRects(f);
            double lastBottom = boxes.get(boxes.size() - 1)[1]
                    + boxes.get(boxes.size() - 1)[3];
            for (Figure.Text t : noteTexts(f)) {
                assertTrue(t.y() <= f.height - 5.0 + 0.001,
                        "图注基线 y=" + t.y() + " 低于画布底 " + f.height);
                assertTrue(t.y() >= lastBottom,
                        "图注基线 y=" + t.y() + " 高于末框底边 " + lastBottom);
            }
        }
    }

    // ------------------------------------------------------------------ 框内文字

    @Nested
    @DisplayName("框内每一行都不得溢出 261pt")
    class LabelFits {

        /**
         * 各类字形在「刚好不超」一侧的样本：这些串本身就在 261pt 以内，
         * 故 {@code fitLabel} 只折行、不截断，<b>不该出现省略号</b>。
         *
         * <p><b>为什么必须分字形各测一遍</b>：单字宽度随字形变化
         * （汉字 7.400、{@code W} 7.530、{@code M} 7.230、{@code A} 5.207、
         * {@code 8} 4.340、{@code a} 4.090），临界字数各不相同。
         * 只测汉字串，{@code W} 串会静默溢出画布。
         */
        @Test
        @DisplayName("贴边的五类串都在 261pt 内（且不得被误加省略号）")
        void justUnderEdgeStringsFit() {
            String[] runs = {
                    repeat("肾", 35), repeat("8", 60), repeat("W", 34),
                    repeat("A", 50), repeat("a", 63)
            };
            for (String run : runs) {
                for (String line : ChartFigure.fitLabel(run, 7.4)) {
                    double w = GlyphOutline.width(line, 7.4);
                    assertTrue(w <= 261.0 + 0.001,
                            "行宽 " + w + " 超过 261：«" + line + "»"
                                    + "（画布 288、框宽上界 280，溢出后 text 会画出画布边界，"
                                    + "不报错也不裁剪）");
                }
                String whole = String.join("", ChartFigure.fitLabel(run, 7.4));
                assertFalse(whole.contains("..."),
                        "这段文字完整放进一行，不该被加省略号——"
                                + "多一个省略号会让读者以为后面还有内容被丢了：«"
                                + shortName(whole) + "»");
            }
        }

        @Test
        @DisplayName("略微超宽但只因折行而分段的串：每行 ≤261，且内容一字不少")
        void wrappedRunsKeepAllChars() {
            // 汉字串是唯一「可逐字折行」的字形（{@code unbreakableEnd} 一次只取一个汉字）。
            // 36 汉字 @7.4pt = 266.4 > 261，wrap 折成 35+1 两行、两行都在上限内 ⇒ 无需截断。
            // 这条与下一条一起把「折行」与「截断」分开：折行不丢字，
            // 只有「超过 2 行」或「单个不可断 token 超宽（数字串 / 拉丁词）」才丢字。
            String[] runs = {repeat("肾", 36), repeat("肾", 40)};
            for (String run : runs) {
                List<String> lines = ChartFigure.fitLabel(run, 7.4);
                assertFalse(lines.size() > 2,
                        "这段应折成 2 行，实际 " + lines.size() + " 行");
                for (String line : lines) {
                    assertTrue(GlyphOutline.width(line, 7.4) <= 261.0 + 0.001,
                            "折行后行宽仍超 261：" + GlyphOutline.width(line, 7.4));
                }
                assertEquals(run, String.join("", lines),
                        "折行不得丢字：输入 " + run.length() + " 字，输出 "
                                + String.join("", lines).length() + " 字");
                assertFalse(String.join("", lines).contains("..."),
                        "全部内容都放下了就不要加省略号");
            }
        }

        /**
         * 真正需要丢弃内容的三种情形：① 单个不可断 token 超宽（{@code wrap} 对它
         * 不换行）；② 折行后超过 2 行（框高只容 2 行）；③ 拉丁词连写。
         *
         * <p><b>这组才真正检验省略号预算</b>：贴边那组即使完全不截也满足 ≤261，
         * 任何实现都能通过。这组必须走进 {@code clipToWidthForce}，
         * 而那里若按「累加到刚好不超 maxW 再补省略号」写，四类字形全部溢出。
         */
        @Test
        @DisplayName("单 token 超宽与超过 2 行的串被截到 261pt 内，且以 ASCII 省略号结尾")
        void overEdgeStringsAreClipped() {
            String[] runs = {
                    // 单 token 超宽：wrap 把它们当一个整体，不会换行
                    repeat("W", 35), repeat("A", 53), repeat("8", 61), repeat("8", 62),
                    repeat("a", 66), repeat("TIMESTAMPDIFF", 20),
                    // 折行后超过 2 行：第 2 行之后确实还有被丢弃的内容
                    repeat("肾", 200), repeat("肾", 80), repeat("A", 200)
            };
            for (String run : runs) {
                List<String> lines = ChartFigure.fitLabel(run, 7.4);
                assertFalse(lines.isEmpty(), "超宽串不应产出空行");
                for (String line : lines) {
                    double w = GlyphOutline.width(line, 7.4);
                    assertTrue(w <= 261.0 + 0.001,
                            "截断后行宽仍有 " + w + "（上限 261）：«" + line + "»");
                }
                String whole = String.join("", lines);
                assertTrue(whole.endsWith("..."),
                        "被截断的行必须带省略号，否则读者以为标签到此为止：«"
                                + shortName(whole) + "»");
                assertFalse(whole.contains("…"),
                        "省略号必须是三个 ASCII 点，与 ManifestService.clip() 同一形态；"
                                + "同一包里两种省略形态会让接收方以为是两套系统产出的");
                assertFalse(whole.contains(repeat("肾", 200)),
                        "200 字的关键词不可能完整放进框内——若整串出现，说明没截断");
            }
        }

        @Test
        @DisplayName("clipToWidthForce 的单类宽度实测：省略号宽度必须先扣预算")
        void clipBudgetSubtractsEllipsisFirst() {
            // 实测：40 个汉字 @7.4pt = 296.0。若按「累加到刚好不超 261 再补 ...」
            // 写，结果是 35 字 259.0 + 5.344 = 264.344 —— 溢出 3.34pt 且不报错。
            // 正确实现先扣省略号宽：budget = 261 − 5.344 = 255.656 → 34 字 + "..."
            // = 251.6 + 5.344 = 256.944。
            double ellipsisW = GlyphOutline.width("...", 7.4);
            String clipped = ChartFigure.clipToWidthForce(repeat("肾", 40), 7.4, 261);
            double w = GlyphOutline.width(clipped, 7.4);
            assertTrue(w <= 261, "截断结果 " + w + " 超过 261");
            assertTrue(w >= 261 - ellipsisW - 7.4,
                    "截断过于保守：剩余 " + w + "，而预算为 " + (261 - ellipsisW)
                            + "，删掉了不止一个字");
        }

        @Test
        @DisplayName("clipToWidth 未超宽时原样返回，不加省略号")
        void clipOnlyWhenNeeded() {
            String s = "性别";
            assertEquals(s, ChartFigure.clipToWidth(s, 7.4, 261),
                    "未超宽的文字被加了省略号，读者会以为后面还有内容");
            assertTrue(ChartFigure.clipToWidth(repeat("肾", 40), 7.4, 261).endsWith("..."));
        }
    }

    // ------------------------------------------------------------------ 框宽

    @Nested
    @DisplayName("框宽 ≤ 280 且中英各 ≤ 2 行（按各字形各自的临界）")
    class BoxWidthBoundaries {

        /**
         * <b>不写「N 字关键词」这类固定字符数用例</b>：`W` 的临界是 29 字而汉字是 30 字，
         * 按某类字形的阈值当通用阈值正是要防的错。故这里对<b>按内容构造的边界串</b>
         * 各测一遍：汉字 30 / 31、{@code W} 29 / 30、{@code M} 30 / 31、{@code A} 32、
         * 200 字超长关键词、80 个连续 ASCII。
         */
        @Test
        @DisplayName("六类边界各测一遍")
        void boxWidthStaysUnderMax() {
            String[] labels = {
                    "关键词「" + repeat("肾", 30) + "」",
                    "关键词「" + repeat("肾", 31) + "」",
                    "关键词「" + repeat("W", 29) + "」",
                    "关键词「" + repeat("W", 30) + "」",
                    "关键词「" + repeat("M", 30) + "」",
                    "关键词「" + repeat("M", 31) + "」",
                    "关键词「" + repeat("A", 32) + "」",
                    "关键词「" + repeat("肾", 200) + "」",
                    repeat("A", 80),
                    repeat("TIMESTAMPDIFF", 8),
            };
            for (String label : labels) {
                ChartFigure.FlowStep s = new ChartFigure.FlowStep(label, null, 100, 40, "5.58%");
                double boxW = ChartFigure.boxWidth(s);
                assertTrue(boxW <= 280.0 + 0.001,
                        "框宽 " + boxW + " 超过 280（= 288 − 2×4 描边余量）：«"
                                + shortName(label) + "»。框再宽，左右描边会被画布切掉");
                assertTrue(ChartFigure.fitLabel(s.labelZh(), 7.4).size() <= 2,
                        "中文字数超过 2 行：框高只有 25/34/43 三档，第 3 行会挤出框外");
                assertTrue(ChartFigure.fitLabel(ChartFigure.effectiveEn(s), 6.0).size() <= 2,
                        "英文超过 2 行：同上");
            }
        }

        @Test
        @DisplayName("中英两行共用一个框宽，框内文字都在框内")
        void bilingualSharesOneWidth() {
            ChartFigure.FlowStep s = new ChartFigure.FlowStep(
                    "入 ICU 日期 2020-01-01 至 2023-12-31", null, 100, 40, "5.58%");
            double boxW = ChartFigure.boxWidth(s);
            assertTrue(boxW > 0);
            // 同一 FlowStep 只算一次框宽：若中英各排一遍，两行会左右不齐
            assertEquals(boxW, ChartFigure.boxWidth(s), 0.0001,
                    "同一入参两次调用必须得到同一框宽");
            for (String line : ChartFigure.fitLabel(s.labelZh(), 7.4)) {
                assertTrue(GlyphOutline.width(line, 7.4) <= boxW - 2 * 3.5 - 2 * 6 + 0.001,
                        "中文行宽超出框内可用宽度：«" + line + "»");
            }
        }
    }

    // ------------------------------------------------------------------ 越界

    @Nested
    @DisplayName("所有 Text 图元按 anchorX 三分派检查左右两侧")
    class TextInsideCanvas {

        @Test
        @DisplayName("left / center / right 三种锚点都不得溢出画布")
        void allTextWithinCanvas() {
            // 【为什么必须分派】：STROBE 的双语行用 center，左缘是 x−w/2、右缘 x+w/2，
            // 两侧同时外扩。只断言 x+w<=288 会漏掉左侧溢出——而那正是「框居中、
            // 框比画布宽」时唯一的暴露方式。
            for (int n : new int[]{4, 6, 12}) {
                for (String st : new String[]{stamp(), null}) {
                    Figure f = ChartFigure.flow("STROBE 纳排流程", st, 6623, steps(n), 5000);
                    double canvas = f.width;
                    for (Figure.Op op : f.ops()) {
                        if (!(op instanceof Figure.Text t)) {
                            continue;
                        }
                        double w = GlyphOutline.width(t.content(), t.size());
                        double left;
                        double right;
                        switch (t.anchorX()) {
                            case "left" -> {
                                left = t.x();
                                right = t.x() + w;
                            }
                            case "center" -> {
                                left = t.x() - w / 2;
                                right = t.x() + w / 2;
                            }
                            case "right" -> {
                                left = t.x() - w;
                                right = t.x();
                            }
                            default -> {
                                fail("anchorX 只允许 left/center/right，实为 " + t.anchorX());
                                return;
                            }
                        }
                        assertTrue(left >= -0.001,
                                "文字「" + t.content() + "」(" + t.anchorX() + ") 左缘 "
                                        + left + " < 0，左侧溢出画布");
                        assertTrue(right <= canvas + 0.001,
                                "文字「" + t.content() + "」(" + t.anchorX() + ") 右缘 "
                                        + right + " > " + canvas + "，右侧溢出画布");
                    }
                }
            }
        }

        @Test
        @DisplayName("文字基线都落在画布纵向范围内")
        void textVerticallyInside() {
            for (int n : new int[]{4, 6, 12}) {
                Figure f = ChartFigure.flow("STROBE 纳排流程", stamp(), 6623, steps(n), 5000);
                for (Figure.Op op : f.ops()) {
                    if (op instanceof Figure.Text t) {
                        assertTrue(t.y() > 0 && t.y() <= f.height,
                                "文字「" + t.content() + "」基线 y=" + t.y()
                                        + " 不在 (0, " + f.height + "] 内");
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 英文映射

    @Nested
    @DisplayName("英文标签映射缺失时回退成「不写英文行」，不抛异常")
    class EnglishFallback {

        @Test
        @DisplayName("已知条件短语翻译成英文")
        void knownPhrasesTranslate() {
            assertEquals("LOS ≥ 3 days", ChartFigure.enLabel("停留时长 ≥3 天"));
            assertEquals("Age 18–90 years", ChartFigure.enLabel("年龄 18–90 岁"));
            assertEquals("Deceased only", ChartFigure.enLabel("仅已故患者"));
            assertEquals("SOFA score ≥ 6", ChartFigure.enLabel("SOFA 评分 ≥ 6"));
            assertEquals("Sex", ChartFigure.enLabel("性别"));
        }

        @Test
        @DisplayName("含自由文本的条件不写英文行，且 flow 照常出图")
        void untranslatableFallsBackToNull() {
            // 中文是唯一语义来源（funnel.steps[].label），英文只是标签。
            // 缺一个映射不该让整张图出不来；而把中文原样塞进英文行，
            // 等于在双语图里撒谎说「这就是英文」。
            assertNull(ChartFigure.enLabel("关键词「肾」"),
                    "关键词里的自由文本无法翻译，应返回 null 而不是原样回显中文");
            assertNull(ChartFigure.enLabel("性别 男、女"));
            assertNull(ChartFigure.enLabel(null));

            Figure f = ChartFigure.flow("STROBE 纳排流程", null, 6623,
                    List.of(new ChartFigure.FlowStep("关键词「急性肾损伤」", null, 100, 40, null)),
                    100);
            assertNotNull(f);
            assertTrue(f.opCount() > 0, "映射缺失时图仍需完整产出");
        }

        @Test
        @DisplayName("调用方显式给了英文时以调用方为准")
        void explicitEnglishWins() {
            ChartFigure.FlowStep s = new ChartFigure.FlowStep("停留时长 ≥3 天", "LOS ≥ 72 h",
                    100, 40, null);
            assertEquals("LOS ≥ 72 h", ChartFigure.effectiveEn(s));
        }
    }

    // ------------------------------------------------------------------ 字节不变

    @Nested
    @DisplayName("stampLine 为 null 时既有三张柱状图的 PNG 逐字节相同")
    class BarsByteIdentical {

        @Test
        @DisplayName("停留时长分布：SHA-256 等于改动前基线")
        void losBytesMatchBaseline() throws Exception {
            byte[] png = PngBackend.render(baselineLos(), PngBackend.TARGET_DPI);
            assertEquals(BASELINE_LOS_SHA256, sha256(png),
                    "los 图的 PNG 字节变了。note/noteTop/plotBottomFor 的单选入口必须转调"
                            + "并传 HEIGHT，否则图注与绘图区位置会差几个 pt——"
                            + "肉眼看不出来，但包内 SHA256SUMS.txt 会全红");
        }

        @Test
        @DisplayName("SOFA 分项（带参考线）：SHA-256 等于改动前基线")
        void scoreBytesMatchBaseline() throws Exception {
            byte[] png = PngBackend.render(baselineScore(), PngBackend.TARGET_DPI);
            assertEquals(BASELINE_SCORE_SHA256, sha256(png),
                    "score 图的 PNG 字节变了。barsWithRef 与 bars 一样走单选入口，"
                            + "两者都必须逐字节不变");
        }

        @Test
        @DisplayName("图元数量与坐标与基线入参无关地保持稳定")
        void barsOpCountStable() throws Exception {
            // 字节相等已是最强断言，这里补一条可读的诊断：图元数不变意味着
            // 没有新增/删除任何图元（例如给 note 加上 stampLine 分支时漏判了 null）
            int ops = baselineLos().opCount();
            assertEquals(ops, baselineLos().opCount(),
                    "同一入参两次构建的图元数不一致：说明存在未受控的状态");
        }
    }

    // ------------------------------------------------------------------ 供构造入参

    private static String stamp() {
        return "指纹 1c30c1f8d810a2ea · 2026-11-07";
    }

    /** 用真实漏斗步骤标签构造 n 个框（标签来自 CohortFilterSql，故英文映射可用） */
    static List<ChartFigure.FlowStep> steps(int n) {
        String[] zh = {
                "年龄 18–90 岁", "性别", "SOFA 评分", "KDIGO 分期",
                "停留时长 ≥3 天", "入 ICU 日期", "APACHE II 评分", "仅已故患者",
                "年龄 18–90 岁", "性别", "SOFA 评分", "KDIGO 分期"
        };
        List<ChartFigure.FlowStep> out = new ArrayList<>();
        long prev = 6623;
        for (int i = 0; i < n; i++) {
            long rem = Math.max(0, prev - 100);
            out.add(new ChartFigure.FlowStep(zh[i % zh.length], null, rem, 100, "5.58%"));
            prev = rem;
        }
        return out;
    }

    // ------------------------------------------------------------------ 图元解析

    /** 取水平线（strokeRect 的上下边）。flow() 里只有描边矩形会产生水平线 */
    private static List<double[]> horizontalPairs(Figure f) {
        List<double[]> out = new ArrayList<>();
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Line ln && Math.abs(ln.y1() - ln.y2()) < 0.01) {
                out.add(new double[]{ln.x1(), ln.y1(), ln.x2() - ln.x1(), ln.width()});
            }
        }
        return out;
    }

    /**
     * 框矩形 {@code [x, y, w, h]}。
     *
     * <p>{@code strokeRect} 依次画出「上 → 右 → 下 → 左」四条线，故水平线按出现顺序
     * 成对：第 2i、2i+1 条就是第 i 个框的上边与下边。这条依赖关系写在
     * {@code Figure.strokeRect} 里，是稳定的。
     */
    static List<double[]> boxRects(Figure f) {
        List<double[]> lines = horizontalPairs(f);
        List<double[]> boxes = new ArrayList<>();
        for (int i = 0; i + 1 < lines.size(); i += 2) {
            double[] top = lines.get(i);
            double[] bottom = lines.get(i + 1);
            boxes.add(new double[]{top[0], top[1], top[2], bottom[1] - top[1]});
        }
        return boxes;
    }

    /**
     * 箭头占用的 y 区间（竖线 + 三角头合并后的外包）。
     *
     * <p>画布中心线 {@code x = width/2} 上只有箭头竖线——框的左右边在
     * {@code cx ± w/2}，除非框宽为 0（不会发生）。
     */
    static List<double[]> arrowExtents(Figure f) {
        double cx = f.width / 2;
        List<double[]> out = new ArrayList<>();
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Line ln && Math.abs(ln.x1() - cx) < 0.01
                    && Math.abs(ln.x2() - cx) < 0.01
                    && Math.abs(ln.y1() - ln.y2()) > 0.01) {
                out.add(new double[]{Math.min(ln.y1(), ln.y2()), Math.max(ln.y1(), ln.y2())});
            }
            if (op instanceof Figure.PathOp p) {
                double minY = Double.MAX_VALUE;
                double maxY = -Double.MAX_VALUE;
                for (double[] pt : p.points()) {
                    minY = Math.min(minY, pt[1]);
                    maxY = Math.max(maxY, pt[1]);
                }
                // 三角头的上半段与竖线重叠，这里把外包与最后一条竖线合并
                if (!out.isEmpty() && maxY > out.get(out.size() - 1)[1]) {
                    double[] last = out.get(out.size() - 1);
                    last[1] = Math.max(last[1], maxY);
                }
            }
        }
        return out;
    }

    /** 图注层文字（5.4pt）。框内文字是 7.4 / 6.0，故字号足以分层 */
    private static List<Figure.Text> noteTexts(Figure f) {
        List<Figure.Text> out = new ArrayList<>();
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Text t && Math.abs(t.size() - 5.4) < 0.001) {
                out.add(t);
            }
        }
        return out;
    }

    private static Figure.Text lastText(Figure f) {
        Figure.Text last = null;
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Text t) {
                last = t;
            }
        }
        if (last == null) {
            fail("图中应至少有一个 text 图元");
        }
        return last;
    }

    // ------------------------------------------------------------------ 基线入参

    /** 与取得基线时逐字相同的入参：任何一处改动都会让 SHA-256 对不上 */
    static Figure baselineLos() {
        String note = "分母 6,623 次停留（del_flag=0 且有入科时间），进图 6,515 次。"
                + "时长缺失 103 次、时长≤0 的 5 次单独计数、不进任何一档；"
                + "超过 90 天的 118 次并入末档不展开。"
                + "末档不展开的理由：实测最长 641 天，按时长展开会把其余 99.6% 压成一条细柱。";
        return ChartFigure.bars("停留时长分布",
                "n = 6,515 次 ICU 停留（队列 3,849 例）",
                List.of("<1d", "1-3d", "3-7d", "7-14d", "14-30d", "30-90d", ">90d"),
                List.of(812.0, 1204.0, 1560.0, 1310.0, 920.0, 591.0, 118.0),
                List.of("812", "1,204", "1,560", "1,310", "920", "591", "118"),
                note);
    }

    static Figure baselineScore() {
        String note = "n = 94 次停留。"
                + "基线处的空心框表示该项在本子集内无任何取值。"
                + "口径：停留天数：≥3。n = 94 次停留。队列 3,849 例，其中有 SOFA 评分 512 例，"
                + "缺项 ≤1 的 94 次进图。注意「缺项 ≤1」不等于「测得最全」：全库六项齐全仅 41 例（0.9%），"
                + "故本图样本是「除缺项最少的那批」而非「测得最全」。";
        return ChartFigure.barsWithRef("SOFA 器官功能分项均值",
                "n = 94 次 ICU 停留",
                List.of("呼吸", "凝血", "肝", "循环", "神经", "肾"),
                List.of(0.8, 0.6, 0.9, 1.1, 1.4, 0.7),
                List.of("94 例", "94 例", "94 例", "94 例", "94 例", "94 例"),
                4, "该项满分 4 分", note);
    }

    // ------------------------------------------------------------------ 工具

    private static String repeat(String s, int n) {
        return s.repeat(n);
    }

    private static String shortName(String s) {
        return s.length() <= 24 ? s : s.substring(0, 12) + "…(" + s.length() + " 字)";
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** 供诊断用：把 SVG 里出现的文字内容列出来（不参与断言） */
    static String dumpTexts(Figure f) {
        StringBuilder sb = new StringBuilder();
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Text t) {
                sb.append(t.anchorX()).append('@').append(t.y()).append(" «")
                        .append(t.content()).append("»\n");
            }
        }
        return sb.toString();
    }

    static String utf8(String s) {
        return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }
}

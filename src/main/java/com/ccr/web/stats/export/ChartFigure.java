package com.ccr.web.stats.export;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 论文级图表的画布构建：把 {@code ChartService} 的数据排成一张 Figure。
 *
 * <p><b>本类只做排版，不做取数、不做格式转换。</b>三件事分开的原因是
 * 它们各自的失败模式完全不同：取数错是数字错、排版错是位置错、
 * 格式错是文件打不开。混在一起时「图看起来不对」无法定位到哪一层。
 *
 * <p><b>口径必须画进图内（方案 §5.5 第 2 条）。</b>每张图底部都有一行
 * 「分母 / 缺失 / 排除」说明。这不是装饰——一张只给均值的图，
 * 读者无法判断 n=0 的项是「没测」还是「真为 0」，也无法判断
 * 分母是 6,623 还是某个筛选后的子集。<b>图注和图一起被转发、被截图、
 * 被插入 Word，只有画在画布上的说明才跟着数据走。</b>
 *
 * <p><b>论文模式与平台模式配色不同（方案 §5.5 第 8 条）。</b>
 * 平台界面用墨蓝学术色系，而印刷用色需要更高对比度：期刊多为黑白或
 * 低饱和印刷，{@code #1B3A5C} 印出来接近黑，层次丢失。故导出改用
 * 单色系 + 明确的灰阶层级，柱体用 {@code #2F4F6F} 而不是平台主色。
 *
 * <p><b>尺寸统一 4×3 英寸（288×216 pt）：</b>这是单栏图的标准尺寸。
 * 双栏图需 7 英寸，但本轮三张图都是柱状图，4 英寸足够放下七个类目标签。
 */
public final class ChartFigure {

    /** 画布宽（pt）。4 英寸 = 单栏图标准宽度 */
    public static final double WIDTH = 288;
    /** 画布高（pt）。3 英寸：够放标题、绘图区与两行图注，又不占半页 */
    public static final double HEIGHT = 216;

    // ---------------------------------------------------------------- 论文配色
    /** 柱体：比平台主色稍浅，印刷时仍能区分于黑色文字 */
    static final int INK_BAR = Figure.rgb(0x2F, 0x4F, 0x6F);
    /** 主文字：近黑但不纯黑，纯黑在激光打印上会边缘发糊 */
    static final int INK_TEXT = Figure.rgb(0x1A, 0x1A, 0x1A);
    /** 次要文字（图注、轴标签）：一档灰，避免与数据抢注意力 */
    static final int INK_MUTED = Figure.rgb(0x5A, 0x5A, 0x5A);
    /** 网格与轴线：浅灰。再深会在复印时变成实线，把数据压掉 */
    static final int INK_RULE = Figure.rgb(0xC8, 0xC8, 0xC8);
    /** 参考线（如满分线）：中灰虚线，与柱体区分 */
    static final int INK_REF = Figure.rgb(0x8A, 0x8A, 0x8A);
    /** 无效/缺失标记：比次要文字更淡，表示「这里刻意留白」 */
    static final int INK_ABSENT = Figure.rgb(0xA8, 0xA8, 0xA8);

    // ---------------------------------------------------------------- 版面常量
    /** 左边距。要放下纵轴数字，8pt 的「6,000」约 24pt 宽 */
    private static final double PAD_LEFT = 46;
    private static final double PAD_RIGHT = 14;
    /** 上边距：标题基线上方留出字高 */
    private static final double PAD_TOP = 22;
    /**
     * 绘图区基础下边距：横轴标签（10pt 基线偏移）+ 轴端留白。
     * 图注高度是在此之上再让出的，见 {@link #plotBottomFor}。
     */
    private static final double PAD_BOTTOM_BASE = 40;

    /** 图注字号。5.4pt 在 300dpi 下约 22px，打印为小五号，是可读下限 */
    private static final double NOTE_SIZE = 5.4;
    /** 图注行距（在字号之外额外增加）。太密会让连读的两行粘在一起 */
    private static final double NOTE_LEADING = 3.2;
    /** 图注与横轴标签之间的最小空隙。太小会粘连，太大浪费版面 */
    private static final double NOTE_SAFE_GAP = 18;
    /** 图注左边与绘图区左缘对齐（PAD_LEFT - 2），使它们看起来是同一栏 */
    private static final double NOTE_LEFT = PAD_LEFT - 2;

    // ---------------------------------------------------------------- 流程图常量
    //
    // 【为什么这些常量单独一套，而不复用上面的 PAD_LEFT / PAD_RIGHT / HEIGHT】
    // 流程图与柱状图是两种排版：柱状图的边距服务纵轴刻度与横轴类目，
    // 流程图只有一条居中的纵向链。共用一套会让「改柱状图左边距」顺手改掉
    // 流程图版式——那次改动不会有任何测试变红，只是流程图看起来歪了一点。
    // 故两套常量各自独立，唯一共享的是 WIDTH/HEIGHT 的既有值不被触碰。

    /** 流程图画布宽（pt）。数值同 {@link #WIDTH}，但**单独声明**：改柱状图宽不该顺带改流程图宽 */
    private static final double FLOW_WIDTH = 288;

    /**
     * 流程图画布高<b>下限</b>（pt），不是定值。
     *
     * <p><b>为什么必须是下限：</b>实际高度按框数与标签行数算出来
     * （4 框各 1 行 266.8、6 框各 2 行 472.8、12 框各 2 行 874.8）。
     * 若写成定值，带长标签的 6 框图注会压住最末框——而压住不报错、不裁剪，
     * 只是读者看到一段文字叠在框里的乱码。
     *
     * <p>4–6 框这一最常见档位统一取下限，使同一批流程图宽高比一致，并排装订时不跳动。
     */
    private static final double FLOW_HEIGHT_MIN = 384;

    /** 框宽上界：288 − 2×4 描边余量。框再宽会在画布边缘被切掉描边 */
    static final double FLOW_BOX_MAX_W = 280;

    /** 框内单行文本可用宽度。= FLOW_BOX_MAX_W − 2×PAD(3.5) − 2×INSET(6) 的既定值 */
    static final double FLOW_TEXT_MAX_W = 261;

    /** 框内文字与框线的水平内缩 */
    private static final double FLOW_INSET = 6;
    /** 框内文字与框线的垂直内缩 */
    private static final double FLOW_PAD = 3.5;
    /** 框内行高（在字号之外另加）。中英各 1 行 → 25pt，各 2 行 → 43pt */
    private static final double FLOW_LINE_H = 9;
    /** 相邻两框之间留给箭头的高度 */
    private static final double FLOW_ARROW_GAP = 24;
    /** 顶部区：标题行 + 基数行，之后才是首框 */
    private static final double FLOW_HEAD = 46;

    /** 框内中文字号。与柱状图类目标签同量级，保证同一篇论文里图与图之间字号一致 */
    private static final double FLOW_ZH_SIZE = 7.4;
    /** 框内英文字号。比中文小一档：英文只是标签，中文才是语义来源 */
    private static final double FLOW_EN_SIZE = 6.0;
    /** 箭头旁排除量标注字号 */
    private static final double FLOW_TAG_SIZE = 6.0;

    private ChartFigure() {
    }

    /**
     * 画一张柱状图。
     *
     * @param title    标题（不含「图1」编号，编号由使用方加——同一张图在不同
     *                 论文里编号不同，画死在图里会让复用成为问题）
     * @param subtitle 副标题：通常是分母与单位，如「n = 6,623 次 ICU 停留」
     * @param categories 类目标签。顺序即绘制顺序，本类不排序
     * @param values   各柱的值。{@code null} 表示「该项无值」，画为空心 + 标注
     * @param valueLabels 柱顶数值标签。{@code null} 表示不标（标签过密时用）
     * @param note     图注。最多两行，超长自动折行——折行在这里做而不是交给
     *                 输出后端：后端不知道字体度量，折错位置会出现半个词换行
     */
    public static Figure bars(String title, String subtitle,
                              List<String> categories, List<Double> values,
                              List<String> valueLabels, String note) {
        return bars(title, subtitle, categories, values, valueLabels, note, null);
    }

    /**
     * 画一张柱状图，并在图注之后追加一行标识。
     *
     * <p><b>为什么标识行落在图注的最后一行而不是标题下或轴线旁：</b>
     * 图注与图一起被转发、被截图、被插进 Word；标识行（数据集与计算指纹）
     * 的作用是让单文件转发后仍能追到来源，故必须与图注同处、且在最后——
     * 它不参与阅读，只参与溯源，读到最后一行才遇到它是最不打扰的位置。
     *
     * <p><b>{@code stampLine == null} 时与 {@link #bars} 逐字节相同：</b>
     * 两者走同一实现，唯一差异是 {@code stampLine}。这正是
     * {@code ChartExportGuardTest} 的字节不变守卫能通过的结构保证。
     *
     * @param stampLine 标识行；{@code null} 表示不写
     */
    public static Figure bars(String title, String subtitle,
                              List<String> categories, List<Double> values,
                              List<String> valueLabels, String note, String stampLine) {
        Figure f = new Figure(WIDTH, HEIGHT).background(Figure.rgb(255, 255, 255));

        double plotLeft = PAD_LEFT;
        double plotRight = WIDTH - PAD_RIGHT;
        double plotTop = PAD_TOP + 14;
        double plotBottom = plotBottomFor(note, stampLine, HEIGHT);

        title(f, title, subtitle);

        double max = 0;
        for (Double v : values) {
            if (v != null && v > max) {
                max = v;
            }
        }
        // 纵轴上界留 8% 余量：柱顶贴住框线会让读者以为「还有更高的一根」
        double axisMax = niceCeil(max * 1.08);

        // 网格与纵轴刻度。
        //
        // 【刻度必须是「能被心算的数」，不能是 axisMax 的等分】
        // 上界 5 时按 4 等分得 1.25 / 2.50 / 3.75 / 5，读者无法心算；
        // 实测还出现过 1.3 / 2.5 / 3.8 这种四舍五入后的错落值。
        // 故 steps 由「上界取整后的步长」决定：上界 5 → 步长 1 → 4 条刻度；
        // 上界 4,000 → 步长 1,000 → 4 条刻度。
        double step = tickStep(axisMax);
        int gridLines = (int) Math.round(axisMax / step);
        for (int i = 1; i <= gridLines; i++) {
            double tick = step * i;
            double y = plotBottom - (plotBottom - plotTop) * tick / axisMax;
            f.line(plotLeft, y, plotRight, y, 0.4, INK_RULE);
            f.text(plotLeft - 4, y + 2.6, fmtTick(tick), 6, INK_MUTED, "right");
        }
        // 基线刻度 0 单独画：它压在 X 轴上，网格线会与轴线重叠成一条粗线
        f.text(plotLeft - 4, plotBottom + 2.6, "0", 6, INK_MUTED, "right");

        // 柱体与类目标签
        int n = categories.size();
        double band = (plotRight - plotLeft) / n;
        double barW = Math.min(band * 0.62, 22);
        for (int i = 0; i < n; i++) {
            double cx = plotLeft + band * (i + 0.5);
            double x = cx - barW / 2;
            Double v = values.get(i);
            if (v == null || v <= 0) {
                // 【无值柱的画法：贴基线的空心框，且不写「无数据」二字】
                // 最初在框里写了「无数据」，实测两个问题：
                // ① 它与横轴标签处于同一 y 区间，两段文字直接叠成一团，
                //    读者看到的是「凝血无数据」重合的四五个字，无法辨认；
                // ② 标签本身已经说明了「这一档是凝血」，框里再写一遍是重复。
                // 空心框 + 基线下与刻度同高的位置，已经足够表达
                // 「该项存在、但没有值」——这正是与「值为 0 的实心柱」的区别。
                // 语义解释放图注：那里有足够宽度，且不会与标签争位置。
                f.strokeRect(x, plotBottom - 2.5, barW, 2.5, 0.5, INK_ABSENT);
            } else {
                double h = (plotBottom - plotTop) * v / axisMax;
                f.rect(x, plotBottom - h, barW, h, INK_BAR);
                if (valueLabels != null && i < valueLabels.size()
                        && valueLabels.get(i) != null) {
                    f.text(cx, plotBottom - h - 3.2, valueLabels.get(i), 5.8,
                            INK_TEXT, "center");
                }
            }
            f.text(cx, plotBottom + 10, categories.get(i), 6.2, INK_MUTED, "center");
        }

        // 轴线：只画两条，不画完整边框。论文图惯例是 L 形，完整框会让
        // 图看起来像表格；且框线在缩小时容易与网格糊成一片
        f.line(plotLeft, plotTop, plotLeft, plotBottom, 0.7, INK_TEXT);
        f.line(plotLeft, plotBottom, plotRight, plotBottom, 0.7, INK_TEXT);

        note(f, note, stampLine, HEIGHT);
        return f;
    }

    /**
     * 画一张带参考线的柱状图（用于 SOFA 子分：满分 4 分是固定的判读基准）。
     *
     * <p><b>为什么满分线必须画出来：</b>只看「呼吸 0.8 分」没有意义——
     * 读者不知道满分是 4 还是 10，就无法判断这算轻还是重。
     * 参考线把「该项距离满分还有多远」变成可读的一眼信息。
     */
    public static Figure barsWithRef(String title, String subtitle,
                                     List<String> categories, List<Double> values,
                                     List<String> valueLabels, double refValue,
                                     String refLabel, String note) {
        return barsWithRef(title, subtitle, categories, values, valueLabels, refValue,
                refLabel, note, null);
    }

    /** 带参考线的柱状图 + 图注之后的标识行。{@code stampLine == null} 时逐字节同单选版 */
    public static Figure barsWithRef(String title, String subtitle,
                                     List<String> categories, List<Double> values,
                                     List<String> valueLabels, double refValue,
                                     String refLabel, String note, String stampLine) {
        double plotLeft = PAD_LEFT;
        double plotRight = WIDTH - PAD_RIGHT;
        double plotTop = PAD_TOP + 14;
        double plotBottom = plotBottomFor(note, stampLine, HEIGHT);

        double max = refValue;
        for (Double v : values) {
            if (v != null && v > max) {
                max = v;
            }
        }
        double axisMax = niceCeil(max * 1.08);
        double refY = plotBottom - (plotBottom - plotTop) * refValue / axisMax;

        // 【绘制顺序：网格 → 参考线 → 柱体 → 轴 → 文字】
        // 参考线必须画在柱体之前。若画在之后，虚线会横穿柱面，
        // 读者会把那几段线看成柱体上的标记；而柱体在参考线之上时，
        // 虚线只在柱间空隙可见，视觉上自然读作「背景基准」。
        // 本方法因此不能复用 bars()，而是自己走一遍排版——
        // 图元是追加式的，没有办法「插到中间」。
        Figure f = new Figure(WIDTH, HEIGHT).background(Figure.rgb(255, 255, 255));
        title(f, title, subtitle);

        // 刻度走与 bars() 同一套「整数步长」逻辑，理由见那一处注释
        double step = tickStep(axisMax);
        int gridLines = (int) Math.round(axisMax / step);
        for (int i = 1; i <= gridLines; i++) {
            double tick = step * i;
            double y = plotBottom - (plotBottom - plotTop) * tick / axisMax;
            f.line(plotLeft, y, plotRight, y, 0.4, INK_RULE);
            f.text(plotLeft - 4, y + 2.6, fmtTick(tick), 6, INK_MUTED, "right");
        }
        f.text(plotLeft - 4, plotBottom + 2.6, "0", 6, INK_MUTED, "right");
        // 参考线：虚线 + 右端标签，画在柱体之前
        f.line(plotLeft, refY, plotRight, refY, 0.6, INK_REF, true);
        f.text(plotRight, refY - 3.4, refLabel, 5.8, INK_REF, "right");

        int n = categories.size();
        double band = (plotRight - plotLeft) / n;
        double barW = Math.min(band * 0.62, 22);
        for (int i = 0; i < n; i++) {
            double cx = plotLeft + band * (i + 0.5);
            double x = cx - barW / 2;
            Double v = values.get(i);
            if (v == null || v <= 0) {
                // 与 bars() 同样的处理：只画空心框，不写字。理由见 bars() 处注释
                f.strokeRect(x, plotBottom - 2.5, barW, 2.5, 0.5, INK_ABSENT);
            } else {
                double h = (plotBottom - plotTop) * v / axisMax;
                f.rect(x, plotBottom - h, barW, h, INK_BAR);
                if (valueLabels != null && i < valueLabels.size()
                        && valueLabels.get(i) != null) {
                    f.text(cx, plotBottom - h - 3.2, valueLabels.get(i), 5.8,
                            INK_TEXT, "center");
                }
            }
            f.text(cx, plotBottom + 10, categories.get(i), 6.2, INK_MUTED, "center");
        }

        f.line(plotLeft, plotTop, plotLeft, plotBottom, 0.7, INK_TEXT);
        f.line(plotLeft, plotBottom, plotRight, plotBottom, 0.7, INK_TEXT);

        note(f, note, stampLine, HEIGHT);
        return f;
    }

    // ---------------------------------------------------------------- STROBE 流程图

    /**
     * 一个纳排步骤在流程图里的表述。
     *
     * @param labelZh   中文条件原文，来自 {@code funnel.steps[].label}——<b>唯一语义来源</b>
     * @param labelEn   英文标签。{@code null} 时按 {@link #enLabel} 从中文短语查表推导；
     *                  查不到映射就不画英文行（见 {@link #effectiveEn}）
     * @param remaining 执行本步<b>之后</b>剩余例数
     * @param excluded  本步边际排除例数
     * @param pct       排除率文案（如 {@code "5.58%"}）；{@code null} 时不写括号
     */
    public record FlowStep(String labelZh, String labelEn, long remaining, long excluded,
                           String pct) {
    }

    /**
     * STROBE 纳排流程图：单一纵向流程，无分支无合流。
     *
     * <p><b>为什么画布高是算出来的而不是 216：</b>4 个框各一行文字实测需 266.8 pt，
     * 6 个框各一行需 364.8 pt，都超过柱状图的 {@link #HEIGHT}=216。硬塞会
     * 让图注压住最末框——而压住不报错、不裁剪，读者只会看到一段文字叠在框里。
     * 故本图的画布高按内容算：
     * <pre>
     * L            = wrap(图注正文).size() + (stampLine == null ? 0 : 1)
     * noteReserve  = 5 + (L−1)*(NOTE_SIZE + NOTE_LEADING) + NOTE_SAFE_GAP
     * H            = max(FLOW_HEIGHT_MIN, 46 + noteReserve + ΣboxH_i + 24*(n−1))
     * </pre>
     * 这个算式是 {@link #noteTop} 的<b>逆运算</b>：图注锚在 {@code H} 上、
     * 由此往上逐行排，故「算出来的高度」与「画出来的位置」不可能对不上。
     * 两处各写一套算式才是这类缺陷的成因——改一处忘另一处，图看起来只是「有点怪」。
     *
     * <p><b>参考值</b>（图注 L=4：3 行正文 + 1 行 stamp → noteReserve=48.8）：
     * <table border="1">
     *   <caption>高度参考值</caption>
     *   <tr><th>框数 × 行数</th><th>算式</th><th>H</th></tr>
     *   <tr><td>4 框 × 1 行</td><td>46+48.8+4×25+3×24 = 266.8</td><td>384（取 {@link #FLOW_HEIGHT_MIN} 下限）</td></tr>
     *   <tr><td>6 框 × 1 行</td><td>46+48.8+6×25+5×24 = 364.8</td><td>384（取下限）</td></tr>
     *   <tr><td>6 框 × 2 行</td><td>46+48.8+6×43+5×24 = 472.8</td><td>472.8</td></tr>
     *   <tr><td>12 框 × 1 行</td><td>46+48.8+12×25+11×24 = 658.8</td><td>658.8</td></tr>
     *   <tr><td>12 框 × 2 行</td><td>46+48.8+12×43+11×24 = 874.8</td><td>874.8</td></tr>
     * </table>
     * 最坏 874.8 pt 在 300dpi 下 3645 px，远低于 {@code PngBackend} 的 8000px 上限。
     *
     * <p><b>{@link #FLOW_HEIGHT_MIN} 是下限不是定值。</b>写成定值会让带长标签的
     * 6 框图注压住最末框；取下限只是让 4–6 框这一最常见档位的宽高比一致，
     * 同一次分析的多张流程图并排装订时不跳动。
     *
     * <p><b>三后端全读 {@code Figure} 实例的 {@code width/height}</b>
     * （{@code PngBackend:54-60}、{@code SvgBackend:47-50}、{@code PdfBackend:73-74}），
     * 故换画布尺寸安全。<b>若将来有人把 {@link #WIDTH}/{@link #HEIGHT} 硬编码进任一后端，
     * 这张图会立刻被当成 4×3 裁切。</b>
     *
     * <p><b>为什么中英两行共用一个框宽：</b>两种语言各排一遍、各算一个框宽，
     * 结果是中文框与英文框左右不对齐——那种错不会被任何断言抓到，
     * 只会让读者觉得「这张图没对齐」。故只排一次框，宽度取双语行的最大宽度。
     *
     * <p><b>为什么不在图里写时间或批次号：</b>{@code Figure} 里出现随时间变化的字符串，
     * 同一份数据两次出图就不再逐字节相同，包的一致性校验会全红。
     * 需要留痕的身份信息由 {@code stampLine} 传入，且它是调用方给的稳定值。
     *
     * @param caption       图题（不含「图 N」编号：同一张图在不同论文里编号不同）
     * @param stampLine     标识行，位于图注正文之后的独立一行；{@code null} 表示不写
     * @param baseAvailable 基数：可用 ICU 停留总数，写在首框之前
     * @param steps         纳排步骤，顺序即流程顺序
     * @param finalCount    最终纳入例数，写在末框之后
     */
    public static Figure flow(String caption, String stampLine, long baseAvailable,
                              List<FlowStep> steps, long finalCount) {
        List<FlowStep> list = steps == null ? List.of() : List.copyOf(steps);
        String body = flowNote(baseAvailable, list, finalCount);
        String stamp = (stampLine == null || stampLine.isBlank()) ? null : stampLine.trim();

        // 高度先算：图注行数与各框行高都要先知道，才能定画布。
        // 行数走 noteLineCount()（与 plotBottomFor/note 同一来源），
        // 不在这里再 wrap 一遍——两处各算一次就会有一处先改、另一处忘改
        int totalLines = noteLineCount(body, stamp);
        double noteReserve = 5 + (totalLines - 1) * (NOTE_SIZE + NOTE_LEADING) + NOTE_SAFE_GAP;
        double boxSum = 0;
        for (FlowStep s : list) {
            boxSum += boxHeight(s);
        }
        double arrowSum = FLOW_ARROW_GAP * Math.max(0, list.size() - 1);
        double h = Math.max(FLOW_HEIGHT_MIN, FLOW_HEAD + noteReserve + boxSum + arrowSum);

        Figure f = new Figure(FLOW_WIDTH, h).background(Figure.rgb(255, 255, 255));
        double cx = FLOW_WIDTH / 2;

        // 题头：图题与基数行。二者都在首框之上，共占 FLOW_HEAD=46pt
        f.text(cx, 17, clipToWidth(caption == null ? "" : caption.trim(), 10,
                FLOW_WIDTH - 12), 10, INK_TEXT, "center");
        f.text(cx, 36, clipToWidth("可用 ICU 停留 " + fmt(baseAvailable) + " 例",
                FLOW_ZH_SIZE, FLOW_WIDTH - 12), FLOW_ZH_SIZE, INK_MUTED, "center");

        double y = FLOW_HEAD;
        for (int i = 0; i < list.size(); i++) {
            FlowStep s = list.get(i);
            double w = boxWidth(s);
            double bh = boxHeight(s);
            f.strokeRect(cx - w / 2, y, w, bh, 0.7, INK_TEXT);
            drawBoxText(f, cx, y, bh, s);

            if (i < list.size() - 1) {
                drawArrow(f, cx, y + bh, s);
                y += bh + FLOW_ARROW_GAP;
            }
        }

        // 末框之后的最终纳入行。它落在 noteReserve 的 NOTE_SAFE_GAP(18pt) 里，
        // 故与图注之间只有约 1pt 余量——这是高度算式没给它单独留位的直接后果，
        // 宁可贴近也不能压住（压住是静默缺陷，贴近只是排版紧凑）
        double lastBottom = list.isEmpty() ? FLOW_HEAD - 8 : y + boxHeight(list.get(list.size() - 1));
        f.text(cx, lastBottom + 10, clipToWidth("纳入分析 " + fmt(finalCount) + " 例",
                FLOW_ZH_SIZE, FLOW_WIDTH - 12), FLOW_ZH_SIZE, INK_TEXT, "center");

        // 图注：正文 + 标识行，锚在本图实算的画布高 h（不是常量 HEIGHT）
        note(f, body, stamp, h);
        return f;
    }

    /** 框内双语文字：中文在上、英文在下，两段共用框中心线 */
    private static void drawBoxText(Figure f, double cx, double boxTop, double boxH,
                                    FlowStep s) {
        List<String> zh = fitLabel(s.labelZh(), FLOW_ZH_SIZE);
        List<String> en = fitLabel(effectiveEn(s), FLOW_EN_SIZE);
        int zhN = Math.max(1, zh.size());
        int total = zhN + en.size();
        double block = (total - 1) * FLOW_LINE_H;
        double firstBaseline = boxTop + (boxH - block) / 2;
        for (int k = 0; k < total; k++) {
            boolean isZh = k < zhN;
            double size = isZh ? FLOW_ZH_SIZE : FLOW_EN_SIZE;
            // +0.35*size 把基线从「行盒中心」抬到光学中心：
            // 直接在行盒中心画基线会让文字整体偏下约半个字高
            double baseline = firstBaseline + k * FLOW_LINE_H + 0.35 * size;
            String line = isZh
                    ? (k < zh.size() ? zh.get(k) : "")
                    : en.get(k - zhN);
            f.text(cx, baseline, line, size, isZh ? INK_TEXT : INK_MUTED, "center");
        }
    }

    /**
     * 两框之间的箭头 + 排除量标注。
     *
     * <p>箭头由一条竖线与<b>两个三角</b>构成——左右各一半，合起来是一个实心三角头。
     * 用两个 {@code path} 而不是一个：{@code Figure} 的 {@code path} 会把点序列
     * 自动闭合，一个三角本来就是一个 {@code path}；但若将来要把箭头做成空心
     * 或带缺口，两半的结构可以直接改，不必重排几何。
     */
    private static void drawArrow(Figure f, double cx, double fromY, FlowStep s) {
        double tip = fromY + FLOW_ARROW_GAP - 0.4;
        double headBase = tip - 4.6;
        f.line(cx, fromY + 0.4, cx, headBase, 0.7, INK_TEXT);
        f.path(List.of(new double[]{cx, tip}, new double[]{cx - 3.2, headBase},
                new double[]{cx, headBase}), INK_TEXT);
        f.path(List.of(new double[]{cx, tip}, new double[]{cx + 3.2, headBase},
                new double[]{cx, headBase}), INK_TEXT);

        // 排除量写在箭头右侧：竖线本身只有 0.7pt，读者无法从「有没有线」判断排除多少
        String tag = "排除 " + fmt(s.excluded()) + " 例"
                + (s.pct() == null || s.pct().isBlank() ? "" : "（" + s.pct() + "）");
        double left = cx + 6;
        f.text(left, fromY + 13, clipToWidth(tag, FLOW_TAG_SIZE,
                FLOW_WIDTH - left - 2), FLOW_TAG_SIZE, INK_MUTED);
    }

    /**
     * 框宽 = 双语行实测最大宽度 + 左右内缩与文字内缩。
     *
     * <p><b>不夹到 {@link #FLOW_BOX_MAX_W}：</b>夹一下会让「框宽 ≤ 280」的断言永远成立，
     * 于是那条守卫等于没写。宽度能守住，靠的是 {@link #fitLabel} 把每行裁到
     * {@link #FLOW_TEXT_MAX_W}——真正的不变量在截断处，不在这里。
     */
    static double boxWidth(FlowStep s) {
        double w = 0;
        for (String line : fitLabel(s.labelZh(), FLOW_ZH_SIZE)) {
            w = Math.max(w, GlyphOutline.width(line, FLOW_ZH_SIZE));
        }
        for (String line : fitLabel(effectiveEn(s), FLOW_EN_SIZE)) {
            w = Math.max(w, GlyphOutline.width(line, FLOW_EN_SIZE));
        }
        return w + 2 * FLOW_PAD + 2 * FLOW_INSET;
    }

    /** 框高 = 上下内缩 + 行高 ×（中英行数之和）。中英各 ≤2 行 ⇒ 25 / 34 / 43 三档 */
    static double boxHeight(FlowStep s) {
        int zhN = Math.max(1, fitLabel(s.labelZh(), FLOW_ZH_SIZE).size());
        int enN = fitLabel(effectiveEn(s), FLOW_EN_SIZE).size();
        return 2 * FLOW_PAD + FLOW_LINE_H * (zhN + enN);
    }

    /**
     * 中文短语 → 英文标签。
     *
     * <p><b>中文是唯一语义来源</b>（{@code funnel.steps[].label}），英文只是标签。
     * 故：<b>映射缺失时返回 {@code null}（不写英文行），而不是抛异常或退回中文</b>——
     * 缺一个映射不该让整张图出不来；而把中文原样塞进英文行，等于在双语图里
     * 撒谎说「这就是英文」。
     *
     * <p>键是中文条件短语，取<b>最长前缀</b>匹配（「APACHE II」比「A」优先），
     * 后缀（区间与单位）做最小限度的词形替换；后缀里仍残留汉字（如
     * 「性别 男、女」「关键词「xxx」」这类含自由文本的条件）同样返回 {@code null}。
     */
    static String enLabel(String labelZh) {
        if (labelZh == null) {
            return null;
        }
        String zh = labelZh.trim();
        String key = null;
        for (String k : EN_LABELS.keySet()) {
            if (zh.startsWith(k) && (key == null || k.length() > key.length())) {
                key = k;
            }
        }
        if (key == null) {
            return null;
        }
        String rest = zh.substring(key.length()).trim()
                // 中文回显用「：」、SQL 步骤名用空格：两种都去掉，
                // 否则英文行会以「:」开头，或者残留一个全角冒号
                .replaceAll("^[：:]+", "")
                .replace('：', ' ')
                .replace("天", " days")
                .replace("岁", " years")
                .replace("至", " to ")
                .replace("≥", "≥ ").replace("≤", "≤ ")
                .replaceAll("\\s+", " ")
                .trim();
        // 残留汉字说明这段后缀是自由文本（关键词、性别枚举），翻不了就不翻
        for (int i = 0; i < rest.length(); i++) {
            if (rest.charAt(i) >= 0x4E00 && rest.charAt(i) <= 0x9FFF) {
                return null;
            }
        }
        String en = EN_LABELS.get(key);
        return rest.isEmpty() ? en : en + " " + rest;
    }

    /** 该步骤实际使用的英文标签：调用方给了就用，没给就查表，查不到返回 {@code null} */
    static String effectiveEn(FlowStep s) {
        String given = s.labelEn();
        if (given != null && !given.isBlank()) {
            return given.trim();
        }
        return enLabel(s.labelZh());
    }

    /**
     * 流程图图注正文。
     *
     * <p>正文里必须说清「各步排除量是累计口径」：独立的逐条件计数会把被多个条件
     * 同时排除的停留重复计入，于是「各步排除之和」大于「基数 − 最终纳入」，
     * 而两个数单独看都合理。STROBE 图最常见的可信度问题就是这个。
     */
    private static String flowNote(long base, List<FlowStep> steps, long finalCount) {
        long excludedSum = 0;
        for (FlowStep s : steps) {
            excludedSum += s.excluded();
        }
        return "基数 " + fmt(base) + " 例可用 ICU 停留；按 " + steps.size() + " 步纳排后纳入 "
                + fmt(finalCount) + " 例，累计排除 " + fmt(excludedSum) + " 例。"
                + "排除量按 cascade 口径逐级扣除（第 N 步的查询含前面全部条件），"
                + "故 基数 − Σ各步排除 = 最终纳入 恒成立，可逐项核对。"
                + "本图为序贯纳排，无并行分支。";
    }

    /**
     * 折行到 {@link #FLOW_TEXT_MAX_W}，最多保留两行；被丢弃的行与超宽的单 token
     * 一律按宽度截断。
     *
     * <p><b>为什么不能只靠 {@link #wrap}：</b>{@code unbreakableEnd()} 把连续拉丁/数字
     * 当一个不可断 token，而 {@code wrap()} 只在 {@code line.length() > 0} 时才换行，
     * <b>首个 token 超宽会原样画出画布边界，不报错不裁剪</b>（实测 80 个 {@code A}
     * @7.4pt = 416.5pt ≫ 261）。故最后每行都要再按测量宽度裁一次。
     *
     * <p><b>为什么按宽度裁而不设「N 字以内安全」常量：</b>单字宽度随字形变化
     * （汉字 7.400、{@code W} 7.530、{@code M} 7.230、{@code A} 5.207、{@code 8} 4.340、
     * {@code a} 4.090），按汉字标定则 {@code W} 串溢出，按最宽标定则汉字串平白少容纳
     * 半个字。数学上不存在一个对所有字形都对的字符数阈值。
     */
    static List<String> fitLabel(String text, double size) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(wrap(t, size, FLOW_TEXT_MAX_W));
        if (lines.size() > 2) {
            // 第 2 行后面确实还有被丢弃的行，故强制加省略号——
            // 不加会让读者以为这个标签就到这里为止
            lines = new ArrayList<>(lines.subList(0, 2));
            lines.set(1, clipToWidthForce(lines.get(1), size, FLOW_TEXT_MAX_W));
        }
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            out.add(clipToWidth(line, size, FLOW_TEXT_MAX_W));
        }
        return out;
    }

    /**
     * 仅当超宽才截；未超原样返回。
     *
     * <p>与 {@link #clipToWidthForce} 的差别是语义而非实现：这里用于「这段文字本来
     * 完整」，不该平白多一个省略号；那里用于「后面还有东西被丢了」，必须带省略号。
     */
    static String clipToWidth(String text, double size, double maxW) {
        String t = text == null ? "" : text;
        if (GlyphOutline.width(t, size) <= maxW) {
            return t;
        }
        return clipToWidthForce(t, size, maxW);
    }

    /**
     * 总是保证结果 ≤ {@code maxW} 且末尾有省略号。
     *
     * <p><b>省略号的宽度必须先从预算里扣掉，再逐字累加。</b>
     * 这是本方法唯一容易写错的地方，且写错了不会报错、只会让结果溢出：
     * <pre>
     * 错：累加到「刚好不超 maxW」→ 再拼 "..." → 四类字形全部超
     *     汉字 35 字 259.0 + 5.344 = 264.344
     *     数字 60 字 260.373 + 5.344 = 265.717
     *     大写 50 字 260.337 + 5.344 = 265.681
     *     小写 63 字 257.685 + 5.344 = 263.029   （上限 261，无一在内）
     * 对：budget = maxW − width("...") = 255.656，累加到不超 budget
     *     汉字 34 → 256.944、数字 58 → 257.038、大写 49 → 260.474、小写 62 → 258.939
     * </pre>
     * <b>「填满再补装饰」在任何地方都是错的</b>：装饰也是要占宽度的内容，
     * 事后加就等于事后溢出。
     *
     * <p>省略号一律用三个 ASCII 点，不用全角 {@code …}：与
     * {@code ManifestService.clip()} 同一形态，同一包里出现两种省略形态
     * 会让接收方以为是两套系统产出的。
     *
     * @param maxW 必须大于省略号本身的宽度；否则返回省略号（调用方此刻已无可用宽度）
     */
    static String clipToWidthForce(String text, double size, double maxW) {
        final String ellipsis = "...";
        String t = text == null ? "" : text;
        double budget = maxW - GlyphOutline.width(ellipsis, size);
        if (budget <= 0) {
            return ellipsis;
        }
        StringBuilder kept = new StringBuilder();
        int i = 0;
        while (i < t.length()) {
            int cp = t.codePointAt(i);
            String next = new String(Character.toChars(cp));
            if (GlyphOutline.width(kept.toString() + next, size) > budget) {
                break;
            }
            kept.append(next);
            i += Character.charCount(cp);
        }
        return kept + ellipsis;
    }

    /**
     * 中文条件短语 → 英文标签。
     *
     * <p>键逐字对齐 {@code CohortFilter.describe()} / {@code CohortFilterSql} 产出的
     * 前缀（那是 {@code funnel.steps[].label} 的来源）：键写错一个空格，
     * 该条件就<b>静默地不出英文行</b>——不会报错，只是少一行。故键值取原文前缀，
     * 不做大小写或空格归一化。
     */
    private static final Map<String, String> EN_LABELS = new LinkedHashMap<>();

    static {
        EN_LABELS.put("关键词", "Keyword");
        EN_LABELS.put("年龄", "Age");
        EN_LABELS.put("性别", "Sex");
        // 指标名的键必须含「评分 / 分期」：只写「SOFA」时，剩余片段「评分 ≥ 6」
        // 里还留着汉字，会被下面的残留汉字检查判成「翻不了」而整行不写
        EN_LABELS.put("SOFA 评分", "SOFA score");
        EN_LABELS.put("APACHE II 评分", "APACHE II score");
        EN_LABELS.put("KDIGO 分期", "KDIGO stage");
        EN_LABELS.put("入 ICU 日期", "ICU admission date");
        // 漏斗步骤里写作「停留时长」（CohortFilterSql:161），筛选回显里写作「停留天数」（CohortFilter:189）。
        // 两个键都要有：漏一个的话，同一条件在漏斗里能显示英文、在图注回显里不能
        EN_LABELS.put("停留时长", "LOS");
        EN_LABELS.put("停留天数", "LOS");
        EN_LABELS.put("仅已故患者", "Deceased only");
        EN_LABELS.put("仅已故", "Deceased only");
        // 【用药 / 诊断两条是后加的维度，键名与 CohortFilterSql 的步骤名逐字一致】
        // 注意它们与「关键词」是同一类：步骤名形如「用药「万古霉素」」，
        // 后缀是自由文本，含汉字，translate 会返回 null ⇒ **英文行不画，中文行照画，
        // 纳排步骤一行不少**。所以补这两个键不是为了救回一行记录（丢不了），
        // 而是保持「中文短语 → 英文标签」这张表对全部已知条件前缀都成立：
        // 将来若有人把步骤名改成不带自由文本的形态（如「诊断筛选」），
        // 这里已经有键，不必再回头补。
        EN_LABELS.put("用药", "Medication");
        EN_LABELS.put("诊断", "Diagnosis");
    }

    // ---------------------------------------------------------------- 版面助手

    private static void title(Figure f, String title, String subtitle) {
        f.text(PAD_LEFT - 2, PAD_TOP, title, 10, INK_TEXT);
        if (subtitle != null && !subtitle.isEmpty()) {
            f.text(PAD_LEFT - 2, PAD_TOP + 11, subtitle, 6.6, INK_MUTED);
        }
    }

    /**
     * 图注：自动折行，且从画布底部往上排。
     *
     * <p><b>为什么从底部往上排：</b>图注行数随文案长度变化（本版 3–5 行）。
     * 若从固定 y 往下排，行数一多最后一行就落到画布外——而落出去的那一行
     * 是「实测最长 641 天」这种关键说明。<b>被裁掉的图注比没有图注更糟</b>：
     * 读者不知道有东西被裁了。故以底边为锚，往上累加。
     */
    private static void note(Figure f, String note) {
        note(f, note, null, HEIGHT);
    }

    /**
     * 图注（指定底部锚点与可选标识行）。
     *
     * <p><b>为什么锚点必须是参数而不是类常量 {@link #HEIGHT}：</b>
     * STROBE 流程图的画布高随框数与标签行数变化（384 / 472.8 / 658.8 / 874.8）。
     * 若沿用 {@code HEIGHT=216}，图注会画在 y≈211 —— 不是「挤出画布」，
     * 而是画在画布中上部、与流程框重叠、下方空出上百 pt，且不报错不裁剪。
     * 这种缺陷比被裁掉的图注更难发现：被裁的总有人追，错位的会被当成排版选择。
     *
     * <p><b>标识行位置：图注正文之后、整块图注的最末一行。</b>
     * 不是正文之前（读者要先读正文才知道这行是什么），也不替换正文
     * （正文是口径说明，标识行是身份，两件事不能互换）。
     * 文案只来自调用方传入的 {@code stampLine}，本类不另拼——
     * 另拼一份的失败模式是「一处带 dataset_code、一处只带指纹」，
     * 单文件转发后就分不清它属于哪一份包。
     *
     * <p>既有三张柱状图走单选入口 {@code note(f, note)}，即 {@code stampLine=null}
     * 且锚点为 {@code HEIGHT}，故图元序列与绘制坐标逐字不变。
     *
     * @param stampLine 标识行；{@code null} 或空白表示不写
     */
    private static void note(Figure f, String note, String stampLine, double anchorBottom) {
        String body = (note == null || note.isBlank()) ? null : note.trim();
        String stamp = (stampLine == null || stampLine.isBlank()) ? null : stampLine.trim();
        if (body == null && stamp == null) {
            return;
        }
        double size = NOTE_SIZE;
        double maxWidth = noteMaxWidth();
        double lineHeight = size + NOTE_LEADING;
        // 最后一行基线距画布底 5pt：再小会与裁剪边界贴住，个别阅读器会削掉 1px
        double bottomBaseline = anchorBottom - 5;
        // 【图元顺序：正文先画、标识行最后画】
        // 标识行占视觉最底一行，故正文整体上移一行；但图元是<b>最后</b>发出的。
        // 这样「最后一个 Text 图元」就是标识行——守卫可以只查最后一个图元，
        // 而不必按字号/内容去猜哪一行是标识。
        //
        // 【stamp == null 时与本类改造前的实现逐字节相同】
        // 那条路径里 bottomBaseline 不动、循环仍从最底行往上，图元顺序与坐标都一致。
        // 这不是巧合：既有三张图的 PNG 字节基线正是靠这一点守住的。
        double y = stamp == null ? bottomBaseline : bottomBaseline - lineHeight;
        if (body != null) {
            List<String> lines = wrap(body, size, maxWidth);
            for (int i = lines.size() - 1; i >= 0; i--) {
                f.text(NOTE_LEFT, y, lines.get(i), size, INK_MUTED);
                y -= lineHeight;
            }
        }
        if (stamp != null) {
            f.text(NOTE_LEFT, bottomBaseline, clipToWidth(stamp, size, maxWidth),
                    size, INK_MUTED);
        }
    }

    /** 图注可用宽度。左边与绘图区左缘对齐，右边留 PAD_RIGHT，故不是画布全宽 */
    private static double noteMaxWidth() {
        return WIDTH - NOTE_LEFT - PAD_RIGHT;
    }

    /**
     * 图注总行数：正文折行数 + 标识行。
     *
     * <p><b>这是「高度」与「锚点」唯一共用的行数来源。</b>若 {@code plotBottomFor}
     * 只按正文行数算、而 {@code note} 又多画一行标识行，症状是标识行压住横轴标签
     * ——不报错、不出画布，只是字叠在一起；反过来少画一行则画布下方空一片。
     * 两种都要靠「两处同源」的结构消除，而不是靠人工对齐。
     */
    private static int noteLineCount(String note, String stampLine) {
        int lines = (note == null || note.isBlank()) ? 0 : wrap(note.trim(), NOTE_SIZE,
                noteMaxWidth()).size();
        if (stampLine != null && !stampLine.isBlank()) {
            lines++;
        }
        return lines;
    }

    /**
     * 图注块顶端的 y。图注是底边锚定的，行数越多顶端越靠上。
     *
     * <p>这个值必须与实际绘制位置一致。最初 {@code plotBottomFor} 直接用
     * 「固定下边距 + 图注总高度」估算，而图注实际是从画布底往上排——
     * 两者算法不同，导致横轴与图注之间空出约 41pt 的空白（实测 4 行图注时）。
     * 空白本身不算错误，但它把绘图区压矮了三分之一，柱体变短、量级对比变弱，
     * 而这正是论文图最要紧的部分。
     *
     * <p>锚点取参数而非类常量 {@link #HEIGHT}，理由见
     * {@link #note(Figure, String, String, double)}；本式与那一处的
     * {@code anchorBottom - 5} 是同一锚点，flow() 的高度公式正是它的逆运算。
     */
    private static double noteTop(int lineCount, double anchorBottom) {
        return anchorBottom - 5 - (lineCount - 1) * (NOTE_SIZE + NOTE_LEADING);
    }

    /**
     * 绘图区底边。
     *
     * <p>取「图注顶端再往上 18pt」：横轴标签基线在 plotBottom + 10，
     * 标签文字在基线之上约 6pt，故标签顶端在 plotBottom + 4；
     * 留 18pt 意味着标签与图注之间还有约 14pt 空隙，视觉上成组但不粘连。
     */
    static double plotBottomFor(String note) {
        return plotBottomFor(note, null, HEIGHT);
    }

    /**
     * 绘图区底边（指定底部锚点与标识行）。
     *
     * <p><b>标识行必须计入行数。</b>图注是底边锚定、往上累加的：
     * 总行数少算一行 ⇒ 图注块顶端算得偏低 ⇒ {@code plotBottom} 偏高 ⇒
     * 标识行画到横轴标签上（压字但不出画布）；多算一行 ⇒ 画布下方空一片。
     * 两种都不抛异常。故这里与 {@code note()} 共用 {@link #noteLineCount}，
     * 而不是各自 {@code wrap()} 一遍。
     */
    static double plotBottomFor(String note, String stampLine, double anchorBottom) {
        int lines = noteLineCount(note, stampLine);
        if (lines <= 0) {
            return anchorBottom - PAD_BOTTOM_BASE;
        }
        return noteTop(lines, anchorBottom) - NOTE_SAFE_GAP;
    }

    /**
     * 按字符宽度折行，并保护不可断片段。
     *
     * <p><b>为什么不能逐字硬切：</b>实测出过一次缺陷——「实测最长 641 天」
     * 被切成「实测最长 6 / 41 天」。数字被拆成两半后，读者读到的量级
     * 从 641 变成 6 和 41，而那正是图注里最关键的一个事实。
     * 故把连续的数字、小数点、千分位逗号、以及连续拉丁字母视为一个整体，
     * 整体放不下时才另起一行（宁可这一行短一点）。
     */
    static List<String> wrap(String text, double size, double maxWidth) {
        List<String> out = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            // 取出下一个「不可断片段」：一个汉字 / 一个数字串 / 一个词
            int end = unbreakableEnd(text, i);
            String token = text.substring(i, end);
            String candidate = line.toString() + token;
            if (GlyphOutline.width(candidate, size) > maxWidth && line.length() > 0) {
                out.add(line.toString());
                line = new StringBuilder();
            }
            line.append(token);
            i = end;
        }
        if (line.length() > 0) {
            out.add(line.toString());
        }
        return out;
    }

    /**
     * 从 {@code from} 起，返回一个不应被拆断的片段结束位置。
     *
     * <p>三类不可断：数字（含小数点、千分位、负号、百分号）、英文单词、
     * 单个汉字。中文标点可以断——句读处本来就是自然的换行点。
     */
    private static int unbreakableEnd(String text, int from) {
        char c = text.charAt(from);
        if (isNumericRun(c)) {
            int i = from + 1;
            while (i < text.length() && isNumericRun(text.charAt(i))) {
                i++;
            }
            // 「6,515」的千分位逗号属于数字串，但「103 次」之后的逗号不属于；
            // 故只吃掉「逗号后紧跟数字」的情形
            while (i < text.length() && text.charAt(i) == ',' && i + 1 < text.length()
                    && Character.isDigit(text.charAt(i + 1))) {
                i += 2;
                while (i < text.length() && isNumericRun(text.charAt(i))) {
                    i++;
                }
            }
            // 百分号附着在数字上，不可分开
            if (i < text.length() && (text.charAt(i) == '%' || text.charAt(i) == '‰')) {
                i++;
            }
            return i;
        }
        if (isLatin(c)) {
            int i = from + 1;
            while (i < text.length() && (isLatin(text.charAt(i)
                    ) || text.charAt(i) == '_')) {
                i++;
            }
            return i;
        }
        // 汉字与标点：一次一个
        return from + 1;
    }

    private static boolean isNumericRun(char c) {
        return Character.isDigit(c) || c == '.' || c == '-' || c == ' ';
    }

    private static boolean isLatin(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /**
     * 纵轴上界取「好看的整数」：1/2/5 × 10^k。
     *
     * <p>不用原始最大值：最大值 3,905 时上界取 3,905，刻度会变成
     * 977.5 / 1,955 / 2,932.5，读者无法心算。取 4,000 后刻度是
     * 1,000 / 2,000 / 3,000 / 4,000。
     */
    /**
     * 纵轴上界取「好看的整数」。
     *
     * <p><b>档位为什么含 4 和 2.5：</b>只有 1/2/5 时，3905 只能取 5000，
     * 最高柱只占绘图区高度的 78%，等于白白压缩了四分之一的可读纵向空间——
     * 而柱高的差异正是论文图要表达的东西。加入 4 档后 3905 取 4000，
     * 柱体占到 97%。2.5 档用于 24 分满分这类中间量（SOFA 满分 24 取 30 太松、
     * 取 25 正好）。
     *
     * <p>档位必须是 1/2/2.5/4/5/10——这些数乘以 10^k 后仍能被读者心算
     * （「4,000 的四分之一是 1,000」）。若加入 3 档，「上界 3,000 的六分之一」
     * 又要算刻度，反而更难读。
     */
    static double niceCeil(double v) {
        if (v <= 0) {
            return 1;
        }
        double exp = Math.floor(Math.log10(v));
        double pow = Math.pow(10, exp);
        double mant = v / pow;
        double nice;
        if (mant <= 1) {
            nice = 1;
        } else if (mant <= 2) {
            nice = 2;
        } else if (mant <= 2.5) {
            nice = 2.5;
        } else if (mant <= 4) {
            nice = 4;
        } else if (mant <= 5) {
            nice = 5;
        } else {
            nice = 10;
        }
        return nice * pow;
    }

    /**
     * 刻度步长：取「1/2/5 × 10^k」中能让刻度数落在 3–6 之间的那个。
     *
     * <p>为什么是这个区间：少于 3 条读不出中间量级，多于 6 条网格线本身
     * 变成噪声、并与柱体争视觉。1/2/5 这套取法保证刻度是整数或一位小数，
     * 读者能心算 1/4 处大约是多少。
     */
    static double tickStep(double axisMax) {
        if (axisMax <= 0) {
            return 1;
        }
        double[] mantissas = {1, 2, 5, 10, 20};
        double exp = Math.floor(Math.log10(axisMax));
        double pow = Math.pow(10, exp);
        for (double m : mantissas) {
            double step = m * pow / 10;
            double count = axisMax / step;
            if (count <= 6 && count >= 2.5) {
                return step;
            }
        }
        // 兜底：上界除以 4。理论上不会走到这里，因为 mantissas 覆盖了
        // 任意 10 倍区间；留着以防将来改 mantissas 破坏覆盖性
        return axisMax / 4;
    }

    /** 刻度数字：整数用千分位，小数保留一位 */
    static String fmtTick(double v) {
        if (Math.abs(v - Math.round(v)) < 0.01) {
            return String.format(Locale.ROOT, "%,d", (long) Math.round(v));
        }
        return String.format(Locale.ROOT, "%.1f", v);
    }

    /** 千分位整数。图注与副标题都用它，格式必须与页面一致 */
    public static String fmt(long v) {
        return String.format(Locale.ROOT, "%,d", v);
    }

    /** 一位小数百分比，如 2.58 → "2.58%"；null → "不可计算" */
    public static String pct(Double v) {
        if (v == null) {
            return "不可计算";
        }
        return String.format(Locale.ROOT, "%.2f%%", v);
    }
}

package com.ccr.web.stats.export;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
        Figure f = new Figure(WIDTH, HEIGHT).background(Figure.rgb(255, 255, 255));

        double plotLeft = PAD_LEFT;
        double plotRight = WIDTH - PAD_RIGHT;
        double plotTop = PAD_TOP + 14;
        double plotBottom = plotBottomFor(note);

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

        note(f, note);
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
        double plotLeft = PAD_LEFT;
        double plotRight = WIDTH - PAD_RIGHT;
        double plotTop = PAD_TOP + 14;
        double plotBottom = plotBottomFor(note);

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

        note(f, note);
        return f;
    }

    // ---------------------------------------------------------------- 版面助手

    /** 标题 + 副标题。标题下的短横线是论文图表惯例，用于分隔题头与图形 */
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
        if (note == null || note.isBlank()) {
            return;
        }
        double size = NOTE_SIZE;
        double maxWidth = noteMaxWidth();
        List<String> lines = wrap(note.trim(), size, maxWidth);
        double lineHeight = size + NOTE_LEADING;
        // 最后一行基线距画布底 5pt：再小会与裁剪边界贴住，个别阅读器会削掉 1px
        double y = HEIGHT - 5;
        for (int i = lines.size() - 1; i >= 0; i--) {
            f.text(NOTE_LEFT, y, lines.get(i), size, INK_MUTED);
            y -= lineHeight;
        }
    }

    /** 图注可用宽度。左边与绘图区左缘对齐，右边留 PAD_RIGHT，故不是画布全宽 */
    private static double noteMaxWidth() {
        return WIDTH - NOTE_LEFT - PAD_RIGHT;
    }

    /**
     * 图注块顶端的 y。图注是底边锚定的，行数越多顶端越靠上。
     *
     * <p>这个值必须与实际绘制位置一致。最初 {@code plotBottomFor} 直接用
     * 「固定下边距 + 图注总高度」估算，而图注实际是从画布底往上排——
     * 两者算法不同，导致横轴与图注之间空出约 41pt 的空白（实测 4 行图注时）。
     * 空白本身不算错误，但它把绘图区压矮了三分之一，柱体变短、量级对比变弱，
     * 而这正是论文图最要紧的部分。
     */
    private static double noteTop(String note, int lineCount) {
        return HEIGHT - 5 - (lineCount - 1) * (NOTE_SIZE + NOTE_LEADING);
    }

    /**
     * 绘图区底边。
     *
     * <p>取「图注顶端再往上 18pt」：横轴标签基线在 plotBottom + 10，
     * 标签文字在基线之上约 6pt，故标签顶端在 plotBottom + 4；
     * 留 18pt 意味着标签与图注之间还有约 14pt 空隙，视觉上成组但不粘连。
     */
    static double plotBottomFor(String note) {
        if (note == null || note.isBlank()) {
            return HEIGHT - PAD_BOTTOM_BASE;
        }
        int lines = wrap(note.trim(), NOTE_SIZE, noteMaxWidth()).size();
        return noteTop(note, lines) - NOTE_SAFE_GAP;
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

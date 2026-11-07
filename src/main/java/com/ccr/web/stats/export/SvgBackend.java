package com.ccr.web.stats.export;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SVG 后端：手写 SVG 1.1，文字一律转路径。
 *
 * <p><b>为什么 SVG 里的文字必须是 {@code <path>} 而不是 {@code <text>}：</b>
 * {@code <text>} 依赖阅读者机器上的字体，而中文字体在各系统的名字与字形都不同
 * （Windows 微软雅黑 / macOS 苹方 / Linux 思源）。同一份 SVG 在三台机器上会排出
 * 三种宽度，右对齐的纵轴数字溢出图框、居中标题偏移——这类问题只在别人的机器上
 * 出现，作者本地永远正常。转路径后 SVG 是一张纯几何图，与字体无关。
 *
 * <p><b>代价与取舍：</b>文字不可选中、不可搜索，且文件比 {@code <text>} 大
 * （每个汉字约 30–100 个路径点）。对论文插图这不构成缺陷——图本就作为图片使用，
 * 而「换台机器字体变了」是实打实的缺陷。已写入 {@link GlyphOutline#describe()}。
 *
 * <p><b>裁剪区按「组」实现而不是状态字段：</b>SVG 没有「设置当前裁剪区」的指令，
 * 只能包一层 {@code <g clip-path>}。渲染器因此把图元按 {@link Figure.Clip}
 * 分段：遇到 Clip 就开一组，后续图元进组，直到下一个 Clip。这样没有跨调用状态，
 * 同一 Figure 可被并发渲染（HTTP 请求是并发的，用静态字段必然互相污染）。
 */
public final class SvgBackend {

    private SvgBackend() {
    }

    public static byte[] render(Figure f) {
        return render(f, null).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * @param title 无障碍标题（{@code <title>}），为空则不写。
     *              投稿系统与屏幕阅读器会读它，是 SVG 比 PNG 多出的一个能力
     */
    public static String render(Figure f, String title) {
        List<Segment> segments = Segment.split(f);

        StringBuilder sb = new StringBuilder(4096);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n");
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" version=\"1.1\"\n");
        // width/height 用 pt，viewBox 同步：这样 SVG 打开时物理尺寸就是 4×3 英寸，
        // 不会因为「无单位」被当成 4×3 像素而缩成一点
        sb.append("  width=\"").append(fmt(f.width)).append("pt\" height=\"")
                .append(fmt(f.height)).append("pt\"\n");
        sb.append("  viewBox=\"0 0 ").append(fmt(f.width)).append(' ')
                .append(fmt(f.height)).append("\">\n");
        if (title != null && !title.isEmpty()) {
            sb.append("  <title>").append(escape(title)).append("</title>\n");
        }

        // 先声明全部 clipPath：引用必须先于使用或全部在前，
        // 才能保证 Inkscape 一类严格解析器不报「未定义引用」
        int clipSeq = 0;
        for (Segment seg : segments) {
            if (seg.clip != null) {
                clipSeq++;
            }
        }
        if (clipSeq > 0) {
            sb.append("  <defs>\n");
            int id = 0;
            for (Segment seg : segments) {
                if (seg.clip == null) {
                    continue;
                }
                id++;
                Figure.Clip c = seg.clip;
                sb.append("    <clipPath id=\"clip").append(id)
                        .append("\"><rect x=\"").append(fmt(c.x())).append("\" y=\"")
                        .append(fmt(c.y())).append("\" width=\"").append(fmt(c.w()))
                        .append("\" height=\"").append(fmt(c.h())).append("\"/></clipPath>\n");
            }
            sb.append("  </defs>\n");
        }

        int id = 0;
        for (Segment seg : segments) {
            String indent = "  ";
            if (seg.clip != null) {
                id++;
                sb.append("  <g clip-path=\"url(#clip").append(id).append(")\">\n");
                indent = "    ";
            }
            for (Figure.Op op : seg.ops) {
                appendOp(sb, op, indent);
            }
            if (seg.clip != null) {
                sb.append("  </g>\n");
            }
        }
        sb.append("</svg>\n");
        return sb.toString();
    }

    /**
     * 一个渲染段：可选的裁剪区 + 该区内的图元。
     *
     * <p>把「分段」抽出来而不是在渲染循环里维护状态，是因为三后端都要做同一件事，
     * 而各自的「设置裁剪」API 完全不同（SVG 分组、Java2D setClip、PDF 的 W n）。
     * 分段逻辑只写一份，三处按各自的 API 消费。
     */
    static final class Segment {
        final Figure.Clip clip;
        final List<Figure.Op> ops;

        private Segment(Figure.Clip clip) {
            this.clip = clip;
            this.ops = new ArrayList<>();
        }

        static List<Segment> split(Figure f) {
            List<Segment> out = new ArrayList<>();
            // 首段无裁剪，容纳 Clip 之前的所有图元（通常是背景与图框）
            Segment current = new Segment(null);
            out.add(current);
            for (Figure.Op op : f.ops()) {
                if (op instanceof Figure.Clip c) {
                    current = new Segment(c);
                    out.add(current);
                } else {
                    current.ops.add(op);
                }
            }
            return out;
        }
    }

    private static void appendOp(StringBuilder sb, Figure.Op op, String in) {
        if (op instanceof Figure.Rect r) {
            sb.append(in).append("<rect x=\"").append(fmt(r.x())).append("\" y=\"")
                    .append(fmt(r.y())).append("\" width=\"").append(fmt(r.w()))
                    .append("\" height=\"").append(fmt(r.h())).append("\" fill=\"")
                    .append(hex(r.rgb())).append("\"/>\n");
        } else if (op instanceof Figure.Line ln) {
            sb.append(in).append("<line x1=\"").append(fmt(ln.x1())).append("\" y1=\"")
                    .append(fmt(ln.y1())).append("\" x2=\"").append(fmt(ln.x2()))
                    .append("\" y2=\"").append(fmt(ln.y2())).append("\" stroke=\"")
                    .append(hex(ln.rgb())).append("\" stroke-width=\"")
                    .append(fmt(ln.width()));
            if (ln.dashed()) {
                // dasharray 以线宽为基准倍增：0.6pt 细线用绝对 3/2 会糊成实线
                sb.append("\" stroke-dasharray=\"")
                        .append(fmt(ln.width() * 4)).append(' ')
                        .append(fmt(ln.width() * 3)).append('"');
            } else {
                sb.append('"');
            }
            // butt：round 会让细线两端各多出半个线宽，图框四角会鼓出小圆点
            sb.append(" stroke-linecap=\"butt\"/>\n");
        } else if (op instanceof Figure.PathOp p) {
            sb.append(in).append("<path d=\"").append(pathData(p.points()))
                    .append("\" fill=\"").append(hex(p.rgb()))
                    .append("\" fill-rule=\"nonzero\"/>\n");
        } else if (op instanceof Figure.Text t) {
            appendText(sb, t, in);
        }
    }

    private static void appendText(StringBuilder sb, Figure.Text t, String in) {
        List<List<double[]>> outline = GlyphOutline.outline(t.content(), t.size());
        if (outline.isEmpty()) {
            // 轮廓为空说明该字体画不出这些字（GlyphOutline 里已挡过一次）。
            // 这里仍不静默成功：空白组留在 SVG 里，让「文字消失」在视觉上可查
            sb.append(in).append("<!-- 文本无轮廓：").append(escape(t.content()))
                    .append(" -->\n");
            return;
        }
        double x = t.x();
        if ("center".equals(t.anchorX())) {
            x -= GlyphOutline.width(t.content(), t.size()) / 2;
        } else if ("right".equals(t.anchorX())) {
            x -= GlyphOutline.width(t.content(), t.size());
        }
        sb.append(in).append("<g transform=\"translate(").append(fmt(x)).append(' ')
                .append(fmt(t.y())).append(") scale(1,-1)\">\n");
        sb.append(in).append("  <path d=\"");
        StringBuilder d = new StringBuilder();
        for (List<double[]> sub : outline) {
            appendSubPath(d, sub);
        }
        sb.append(d).append("\" fill=\"").append(hex(t.rgb()))
                .append("\" fill-rule=\"nonzero\"/>\n");
        sb.append(in).append("</g>\n");
    }

    /** 单条闭合子路径。字形常有多条子路径（「回」的内外框靠绕向相减） */
    private static void appendSubPath(StringBuilder d, List<double[]> sub) {
        if (sub.size() < 3) {
            return;
        }
        double[] first = sub.get(0);
        if (d.length() > 0) {
            d.append(' ');
        }
        // 【y 取负的原因，实测得来，不可省】
        // GlyphOutline 返回的轮廓 y 是负数（实测「停」字包围盒 y=-839，
        // 因为 Java2D 屏幕坐标 y 向下、基线在 y=0，字身在 y 负方向）。
        // 外层组已写 scale(1,-1)，组内点 (px,py) 映射到屏幕 y0-py。
        // 要让字身落在基线上方（屏幕 y 更小），须 py>0，故须对轮廓 y 取负。
        // 取负后：py=+839 → 屏幕 y0-839，正确。
        // 若这里写成 p[1]（保留负号），字会整体倒挂在基线下方，且
        // 因为仍「有字」，肉眼容易误判为字体渲染问题而不是坐标翻转。
        d.append('M').append(fmt(first[0])).append(' ').append(fmt(-first[1]));
        for (int i = 1; i < sub.size(); i++) {
            double[] p = sub.get(i);
            d.append(" L").append(fmt(p[0])).append(' ').append(fmt(-p[1]));
        }
        // Z 闭合并回到起点：不闭合时浏览器会自动闭合，但 Illustrator 会保留缺口，
        // 编辑部二次编辑矢量图就会出错
        d.append(" Z");
    }

    private static String pathData(List<double[]> points) {
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            d.append(i == 0 ? 'M' : 'L').append(fmt(p[0])).append(' ').append(fmt(p[1]));
            if (i < points.size() - 1) {
                d.append(' ');
            }
        }
        return d.toString();
    }

    /** {@code #RRGGBB} 小写。SVG 只认数字量，三位缩写会因取整而偏色 */
    static String hex(int rgb) {
        return String.format(Locale.ROOT, "#%02x%02x%02x",
                Figure.redOf(rgb), Figure.greenOf(rgb), Figure.blueOf(rgb));
    }

    /**
     * 数值格式化：两位小数并去掉多余尾零。
     *
     * <p>用 {@link Locale#ROOT}：默认 locale 在德语/法语环境会把小数点写成逗号，
     * 而 SVG 属性必须用点号——那样导出的文件在浏览器里整张图空白，
     * 且报错信息完全指不到「本地化」这个原因。
     */
    static String fmt(double v) {
        if (v == 0) {
            return "0";
        }
        String s = String.format(Locale.ROOT, "%.2f", v);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s.isEmpty() || "-0".equals(s) ? "0" : s;
    }

    /** XML 转义。&、<、> 必转；控制字符在 XML 1.0 里非法，会让整个文件解析失败 */
    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                default -> {
                    if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                        continue;
                    }
                    sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}

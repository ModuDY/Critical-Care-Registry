package com.ccr.web.stats.export;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * PDF 后端：手写 PDF 1.4，文字转路径，不嵌字体。
 *
 * <p><b>为什么手写而不是引 iText / OpenPDF：</b>与 {@code XlsxWriter} 同一理由。
 * 本项目走离线构建（{@code mvn -o}），现场医院内网无法拉取依赖；为导出 PDF
 * 引入十余 MB 的 PDF 库会让「能不能构建」变成「今天能不能连上仓库」。
 * 本层用到的 PDF 结构只有：目录 → 页树 → 一页 → 一条内容流，
 * 规范足够小，可逐字节核对。
 *
 * <p><b>PDF 与 PNG/SVG 的三处根本差异，都在本类里处理：</b>
 * <ol>
 *   <li><b>y 轴朝上。</b>Figure 用左上原点 + y 向下（与 Java2D 一致），
 *       PDF 原点在左下 + y 向上。翻转只在 {@link #emit} 一处发生。
 *       若各后端各写一次翻转，漏一处就是整张图上下颠倒——而颠倒的图
 *       仍「看起来像一张图」，容易被当成排版问题而非代码缺陷。</li>
 *   <li><b>内容流是一串后缀操作符</b>（{@code x y m}、{@code x y l}、
 *       {@code f}），不是 XML。故字形轮廓要逐点写成 {@code m}/{@code l}。</li>
 *   <li><b>必须有 xref 偏移表。</b>少一个字节偏移，阅读器就打不开文件，
 *       或报「文件已损坏」而不指出问题在哪。故按对象顺序累计偏移，
 *       写完再回填 {@code startxref}。</li>
 * </ol>
 *
 * <p><b>字号写进路径而不是用 {@code Tf}：</b>不嵌字体就没有 {@code /Font} 资源，
 * 文字只能以路径绘制。好处是任何机器、任何阅读器、任何印刷机结果一致；
 * 代价是文字不可检索。见 {@link GlyphOutline#describe()} 的取舍说明。
 */
public final class PdfBackend {

    /** A4 单栏常用 4×3 英寸；PtA 换算是 1pt = 1/72 inch */
    private static final double PT_PER_INCH = 72.0;

    private PdfBackend() {
    }

    public static byte[] render(Figure f) {
        return render(f, null);
    }

    /**
     * @param title 文档标题（写入 Info 字典），为空则用占位。
     *              投稿系统常从 Info 里读标题，缺省会让元数据为空。
     */
    public static byte[] render(Figure f, String title) {
        // 先算内容流长度，再组装对象——PDF 的 /Length 必须精确，
        // 写错时部分阅读器能容错、部分直接报损坏，故不留「大致对」的余地
        String content = buildContent(f);
        String info = "(" + pdfString(title == null ? "CCR 科研图表" : title) + ")";
        String creator = "(CCR critical-care-research chart export)";

        StringBuilder pdf = new StringBuilder(content.length() + 1024);
        pdf.append("%PDF-1.4\n");
        // 二进制标记注释：告诉阅读器本文件含 8 位以上字符。这里内容全是
        // ASCII，但加上它是 PDF 惯例，且不会有副作用
        pdf.append("%\u00E2\u00E3\u00CF\u00D3\n");

        List<Integer> offsets = new ArrayList<>();

        offsets.add(pdf.length());
        pdf.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");

        offsets.add(pdf.length());
        pdf.append("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");

        offsets.add(pdf.length());
        pdf.append("3 0 obj\n<< /Type /Page /Parent 2 0 R")
                .append(" /MediaBox [0 0 ").append(fmt(f.width)).append(' ')
                .append(fmt(f.height)).append(']')
                .append(" /Contents 4 0 R /Resources << >> >>\nendobj\n");

        offsets.add(pdf.length());
        pdf.append("4 0 obj\n<< /Length ").append(content.length()).append(" >>\n")
                .append("stream\n").append(content).append("\nendstream\nendobj\n");

        offsets.add(pdf.length());
        pdf.append("5 0 obj\n<< /Title ").append(info)
                .append(" /Creator ").append(creator)
                .append(" /Producer ").append(creator)
                .append(" >>\nendobj\n");

        // xref：第一个条目是自由链表头（固定 65535），其余按对象号顺序
        int xrefPos = pdf.length();
        pdf.append("xref\n0 6\n");
        pdf.append("0000000000 65535 f \n");
        for (int off : offsets) {
            pdf.append(String.format(Locale.ROOT, "%010d 00000 n \n", off));
        }
        pdf.append("trailer\n<< /Size 6 /Root 1 0 R /Info 5 0 R >>\n");
        pdf.append("startxref\n").append(xrefPos).append("\n%%EOF\n");

        return pdf.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** 组装页面内容流 */
    private static String buildContent(Figure f) {
        List<SvgBackend.Segment> segments = SvgBackend.Segment.split(f);
        StringBuilder cs = new StringBuilder(8192);
        // PDF 的图形状态（含裁剪）是「设置后一直生效」的，与 SVG 的组不同。
        // 故遇到 Clip 要先 q 保存、设裁剪、画完 Q 恢复。
        for (SvgBackend.Segment seg : segments) {
            boolean clipped = seg.clip != null;
            if (clipped) {
                cs.append("q\n");
                Figure.Clip c = seg.clip;
                // 裁剪区 y 也要翻转：PDF 的 re 是左下角 + 宽高
                cs.append(fmt(c.x())).append(' ')
                        .append(fmt(f.height - c.y() - c.h())).append(' ')
                        .append(fmt(c.w())).append(' ').append(fmt(c.h()))
                        .append(" re W n\n");
            }
            for (Figure.Op op : seg.ops) {
                emit(cs, op, f.height);
            }
            if (clipped) {
                cs.append("Q\n");
            }
        }
        return cs.toString();
    }

    /**
     * 单条图元。
     *
     * @param pageHeight 画布高度，用于 y 翻转
     */
    private static void emit(StringBuilder cs, Figure.Op op, double pageHeight) {
        if (op instanceof Figure.Rect r) {
            cs.append(color(r.rgb()))
                    .append(fmt(r.x())).append(' ')
                    .append(fmt(pageHeight - r.y() - r.h())).append(' ')
                    .append(fmt(r.w())).append(' ').append(fmt(r.h())).append(" re f\n");
        } else if (op instanceof Figure.Line ln) {
            cs.append(color(ln.rgb())).append(fmt(ln.width())).append(" w\n");
            if (ln.dashed()) {
                // d 数组：实 4 倍线宽、空 3 倍线宽。0.6pt 细线用绝对 3/2 会糊成实线
                cs.append('[').append(fmt(ln.width() * 4)).append(' ')
                        .append(fmt(ln.width() * 3)).append("] 0 d\n");
            } else {
                cs.append("[] 0 d\n");
            }
            cs.append(fmt(ln.x1())).append(' ').append(fmt(pageHeight - ln.y1())).append(" m ")
                    .append(fmt(ln.x2())).append(' ').append(fmt(pageHeight - ln.y2()))
                    .append(" l S\n");
        } else if (op instanceof Figure.PathOp p) {
            cs.append(color(p.rgb()));
            boolean first = true;
            for (double[] pt : p.points()) {
                cs.append(fmt(pt[0])).append(' ').append(fmt(pageHeight - pt[1]))
                        .append(first ? " m\n" : " l\n");
                first = false;
            }
            // h 闭合再填充：不闭合时 PDF 填充会自动闭合，但描边路径会留缺口
            cs.append("h f\n");
        } else if (op instanceof Figure.Text t) {
            emitText(cs, t, pageHeight);
        }
    }

    private static void emitText(StringBuilder cs, Figure.Text t, double pageHeight) {
        List<List<double[]>> outline = GlyphOutline.outline(t.content(), t.size());
        if (outline.isEmpty()) {
            // 轮廓为空代表字体画不出这些字。不静默成功：留一条注释便于事后定位，
            // 但也不抛异常——一张图里个别符号缺失不应让整份导出失败
            cs.append("% 文本无轮廓: ").append(t.content().replace('\n', ' ')).append('\n');
            return;
        }
        double x = t.x();
        if ("center".equals(t.anchorX())) {
            x -= GlyphOutline.width(t.content(), t.size()) / 2;
        } else if ("right".equals(t.anchorX())) {
            x -= GlyphOutline.width(t.content(), t.size());
        }
        double baseY = t.y();
        cs.append(color(t.rgb()));
        boolean firstSub = true;
        for (List<double[]> sub : outline) {
            if (sub.size() < 3) {
                continue;
            }
            // 多条子路径用同一颜色填充并一次填充：分开 f 会让后画的子路径
            // 覆盖先画的（「回」的内框会被填实）
            for (int i = 0; i < sub.size(); i++) {
                double[] pt = sub.get(i);
                // 【y 换算的推导，改这行前必须重推】
                // GlyphOutline 的轮廓 y 为负（实测「停」包围盒 y=-839，
                // 因为 Java2D 屏幕坐标 y 向下、字身在基线之上即 y 负方向）。
                // 屏坐标：screenY = baseY + py      （py<0 → 基线之上，正确）
                // PDF 坐标：pdfY = H - screenY
                //              = H - baseY - py      （py<0 → pdfY 更大，即更高，正确）
                // 故必须写「减 pt[1]」。
                // 曾写成「加 pt[1]」：文字整体翻到基线之下并左右镜像，
                // 但柱子与图框都正确、PDF 也能打开——渲染出来仍「像一张图」，
                // 只有把导出的 PDF 真渲染出来看才发现。仅检查文件结构或文字内容
                // 都拦不住这类缺陷。
                cs.append(fmt(x + pt[0])).append(' ')
                        .append(fmt(pageHeight - baseY - pt[1]))
                        .append(i == 0 ? " m\n" : " l\n");
            }
            firstSub = false;
        }
        if (!firstSub) {
            cs.append("h f\n");
        }
    }

    /** PDF 颜色操作符：{@code r g b rg}，分量归一化到 0–1 */
    static String color(int rgb) {
        return String.format(Locale.ROOT, "%.3f %.3f %.3f rg\n",
                Figure.redOf(rgb) / 255.0,
                Figure.greenOf(rgb) / 255.0,
                Figure.blueOf(rgb) / 255.0);
    }

    /**
     * PDF 字符串转义。用于 Info 字典的 Title。
     *
     * <p>只接受可打印 ASCII：本层输出编码固定 US-ASCII，中文字符串写进去
     * 会变成乱码。中文标题改用 {@code /Title} 的 UTF-16BE 形式超出本层范围，
     * 故此处统一以「把非 ASCII 换成 ?」的方式保持文件结构合法——
     * 元数据可读性不如文件能否打开重要。
     */
    static String pdfString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == ')' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c >= 0x20 && c < 0x7F) {
                sb.append(c);
            } else {
                sb.append('?');
            }
        }
        return sb.toString();
    }

    /** 数值格式化。{@link Locale#ROOT} 避免逗号小数点导致整份 PDF 无法解析 */
    static String fmt(double v) {
        if (v == 0) {
            return "0";
        }
        String s = String.format(Locale.ROOT, "%.2f", v);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s.isEmpty() || "-0".equals(s) ? "0" : s;
    }

    /** pt 数换算英寸，供接口返回「图宽 4.00 英寸 / 300dpi 下 1200px」这类说明 */
    public static double inches(double pt) {
        return pt / PT_PER_INCH;
    }
}

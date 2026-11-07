package com.ccr.web.stats.export;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

/**
 * 与输出格式无关的图元模型：一张图的全部绘制指令记在这里，再由后端分别渲染。
 *
 * <p><b>为什么要有这一层，而不是三种格式各画一遍：</b>PNG / SVG / PDF 若各写一套
 * 布局代码，三份「同一张图」的口径必然分叉——横轴留白差 2px、图注少一行、
 * 标签截断规则不同。这类分叉不会报错，只会让审稿人手里的 PDF 与作者看到的
 * 网页不是同一张图。故先描述「画什么」，最后才决定「怎么输出」。
 *
 * <p><b>坐标约定：</b>一律使用<b>左上角原点、y 轴向下</b>的设备无关单位（pt），
 * 与 Java2D 一致。PDF 的 y 轴朝上，转换只在 {@code PdfBackend} 一处发生——
 * 若各后端各自处理 y 轴翻转，翻转漏掉一处就是整张图上下颠倒。
 *
 * <p><b>颜色用 {@code int RGB} 而不直接存 {@link Color}：</b>SVG 与 PDF 只需要
 * 三个 0–255 分量，而 {@link Color} 带 alpha 通道。带透明的颜色导出到 PDF 会
 * 被静默丢弃 alpha 变成实色，与其让结果依赖后端支持程度，不如在这一层就
 * 只允许不透明色。
 */
public final class Figure {

    /** 画布尺寸，单位 pt（1pt = 1/72 英寸）。A4 单栏图常用 4×3 英寸。 */
    public final double width;
    public final double height;

    private final List<Op> ops = new ArrayList<>();

    public Figure(double width, double height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("画布尺寸必须为正："
                    + width + "×" + height);
        }
        this.width = width;
        this.height = height;
    }

    /** 一个绘制指令。用 sealed 接口而非 Object，让后端能穷举处理、漏一种编译就报错 */
    public sealed interface Op permits Rect, Line, Text, PathOp, Clip {
    }

    /** 填充矩形（也用于描边：先描边矩形再填充，见 {@link #strokeRect}） */
    public record Rect(double x, double y, double w, double h, int rgb) implements Op {
    }

    /** 线段。线宽由 {@link #strokeRect} / {@link #line} 调用方给出 */
    public record Line(double x1, double y1, double x2, double y2,
                       double width, int rgb, boolean dashed) implements Op {
    }

    /**
     * 文字。
     *
     * <p>{@code anchorX} 取值 {@code left / center / right}：柱状图的类目标签
     * 必须按柱中心对齐，纵轴数字必须右对齐。若只支持左对齐，每个标签都要
     * 由调用方自己减半个字宽，而字宽随字形变化——减不准就会看到标签忽左忽右。
     */
    public record Text(double x, double y, String content, double size, int rgb,
                       String anchorX) implements Op {
    }

    /** 任意路径（用于字形轮廓、参考线箭头等）。坐标是压平后的折线点序列 */
    public record PathOp(List<double[]> points, int rgb) implements Op {
    }

    /**
     * 裁剪区。之后所有图元都被限制在这个矩形内，直到下一个 Clip。
     *
     * <p><b>为什么需要它：</b>柱体高度超出绘图区时（例如某档 n 特别大而纵轴
     * 上界临时收紧），不裁剪会画出图框外。靠调用方保证「不会超」是靠不住的，
     * 而超出的柱体会盖住图注——那比数值画错更难发现，因为图看起来仍然整齐。
     */
    public record Clip(double x, double y, double w, double h) implements Op {
    }

    // ---------------------------------------------------------------- 绘图 API

    /** 铺底色。导出用纯白，不用平台米白：#FFFFFF 打印后不会偏色 */
    public Figure background(int rgb) {
        ops.add(new Rect(0, 0, width, height, rgb));
        return this;
    }

    public Figure rect(double x, double y, double w, double h, int rgb) {
        ops.add(new Rect(x, y, w, h, rgb));
        return this;
    }

    /** 矩形描边：画四条线，不用「描边矩形」图元——三后端的描边对齐规则不同 */
    public Figure strokeRect(double x, double y, double w, double h,
                             double lineWidth, int rgb) {
        line(x, y, x + w, y, lineWidth, rgb, false);
        line(x + w, y, x + w, y + h, lineWidth, rgb, false);
        line(x + w, y + h, x, y + h, lineWidth, rgb, false);
        line(x, y + h, x, y, lineWidth, rgb, false);
        return this;
    }

    public Figure line(double x1, double y1, double x2, double y2,
                       double lineWidth, int rgb) {
        return line(x1, y1, x2, y2, lineWidth, rgb, false);
    }

    public Figure line(double x1, double y1, double x2, double y2,
                       double lineWidth, int rgb, boolean dashed) {
        ops.add(new Line(x1, y1, x2, y2, lineWidth, rgb, dashed));
        return this;
    }

    public Figure text(double x, double y, String content, double size, int rgb) {
        return text(x, y, content, size, rgb, "left");
    }

    public Figure text(double x, double y, String content, double size, int rgb,
                       String anchorX) {
        if (content == null || content.isEmpty()) {
            // 空文本不记入：后端各自处理空串时行为不一（有的画一个点，有的跳过），
            // 与其让后端猜，不如在这里就不产生这个图元
            return this;
        }
        if (!"left".equals(anchorX) && !"center".equals(anchorX)
                && !"right".equals(anchorX)) {
            throw new IllegalArgumentException("anchorX 只允许 left/center/right：" + anchorX);
        }
        ops.add(new Text(x, y, content, size, rgb, anchorX));
        return this;
    }

    public Figure clip(double x, double y, double w, double h) {
        ops.add(new Clip(x, y, w, h));
        return this;
    }

    /** 重置裁剪区为整张画布 */
    public Figure clipReset() {
        ops.add(new Clip(0, 0, width, height));
        return this;
    }

    /** 折线（压平后的点序列）。用于字形轮廓与自定义图形 */
    public Figure path(List<double[]> points, int rgb) {
        if (points == null || points.size() < 3) {
            // 少于 3 点无法围成面。两个字形的轮廓可能有 2 点（退化字形），
            // 但那种情况填充后本来就不可见，跳过比画出错误图形更安全
            return this;
        }
        ops.add(new PathOp(List.copyOf(points), rgb));
        return this;
    }

    /** 只读视图。后端遍历它渲染，不需要也不允许改动图元 */
    public List<Op> ops() {
        return List.copyOf(ops);
    }

    public int opCount() {
        return ops.size();
    }

    // ---------------------------------------------------------------- 颜色工具

    public static int rgb(int r, int g, int b) {
        if (r < 0 || r > 255 || g < 0 || g > 255 || b < 0 || b > 255) {
            throw new IllegalArgumentException("RGB 分量必须在 0–255：" + r + "," + g + "," + b);
        }
        return (r << 16) | (g << 8) | b;
    }

    public static int redOf(int rgb) {
        return (rgb >> 16) & 0xFF;
    }

    public static int greenOf(int rgb) {
        return (rgb >> 8) & 0xFF;
    }

    public static int blueOf(int rgb) {
        return rgb & 0xFF;
    }

    /** 转 {@link Color}，供 Java2D 后端使用。alpha 恒为 255 */
    public static Color toAwt(int rgb) {
        return new Color(redOf(rgb), greenOf(rgb), blueOf(rgb));
    }
}

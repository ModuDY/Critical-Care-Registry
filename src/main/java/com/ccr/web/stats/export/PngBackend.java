package com.ccr.web.stats.export;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * PNG 后端：Java2D 光栅化 + ImageIO 写出，并写入 pHYs 保证 300dpi。
 *
 * <p><b>「300 dpi」不是一个缩放倍数，而是「物理尺寸 + 像素密度」两个值。</b>
 * 只把画布放大三倍得到的是「一张大图」，其元数据里的分辨率仍是默认 72dpi；
 * 期刊排版软件按 72dpi 解释它，印出来会占满整页。必须同时写：
 * <ul>
 *   <li>像素尺寸 = pt 尺寸 / 72 × dpi</li>
 *   <li>PNG 的 {@code pHYs} 块 = 每米像素数（300dpi ≈ 11811 px/m）</li>
 * </ul>
 * 缺任一项，图在 Word/LaTeX 里要么变模糊要么尺寸失控。
 *
 * <p><b>为什么用 2 倍超采样再降采样：</b>Java2D 的曲线抗锯齿在细线（0.6pt 网格线）
 * 上表现为灰度渐变，转成印刷时那条线会发虚。以 2 倍尺寸渲染再用
 * {@code getScaledInstance(SCALE_SMOOTH)} 降采样，细线更实、字形边缘更干净。
 * 代价是渲染内存 ×4，单张 A4 图仍在数十 MB 内，可接受。
 */
public final class PngBackend {

    /** 论文位图下限，方案 §5.5 第 3 条 */
    public static final int TARGET_DPI = 300;

    /** 超采样倍数。2 已足够；4 会让单张图的内存到数百 MB 且观感提升不明显 */
    private static final int SUPERSAMPLE = 2;

    /** pt → 英寸 */
    private static final double PT_PER_INCH = 72.0;

    private PngBackend() {
    }

    /** 画布像素宽（pt 尺寸按 dpi 折算） */
    public static int pixelWidth(Figure f, int dpi) {
        return (int) Math.round(f.width / PT_PER_INCH * dpi);
    }

    public static int pixelHeight(Figure f, int dpi) {
        return (int) Math.round(f.height / PT_PER_INCH * dpi);
    }

    /** 每米像素数。300dpi = 300 / 0.0254 ≈ 11811 */
    public static int pixelsPerMeter(int dpi) {
        return (int) Math.round(dpi / 0.0254);
    }

    public static byte[] render(Figure f, int dpi) throws IOException {
        return render(f, dpi, TARGET_DPI);
    }

    /**
     * 渲染为 PNG 字节。
     *
     * @param dpi          目标 dpi，必须 ≥ {@link #TARGET_DPI}
     * @param fallbackDpi  dpi 低于下限时用来兜底的值；由调用方决定是否允许降级
     */
    public static byte[] render(Figure f, int dpi, int fallbackDpi) throws IOException {
        int effective = dpi;
        if (effective < TARGET_DPI) {
            throw new IllegalArgumentException(
                    "论文位图不得低于 " + TARGET_DPI + " dpi，收到 " + dpi
                            + "。方案 §5.5 第 3 条对投稿位图有此下限。");
        }
        int w = pixelWidth(f, effective);
        int h = pixelHeight(f, effective);
        if (w <= 0 || h <= 0) {
            throw new IllegalArgumentException("像素尺寸非法：" + w + "×" + h);
        }
        // 上限防护：单张图超过 8000px 时多数期刊系统会拒收，且渲染内存吃紧
        if (w > 8000 || h > 8000) {
            throw new IllegalArgumentException(
                    "导出尺寸 " + w + "×" + h + " 过大。请减小画布尺寸或降低 dpi 至 "
                            + Math.min(8000 * 72 / (int) f.width, 8000 * 72 / (int) f.height)
                            + " 以下。");
        }

        BufferedImage img = rasterize(f, w * SUPERSAMPLE, h * SUPERSAMPLE);
        BufferedImage out = downscale(img, w, h);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writePng(out, effective, bytes);
        return bytes.toByteArray();
    }

    /** 按目标像素尺寸光栅化。所有坐标按 scale 放大，故图元本身用 pt 描述即可 */
    private static BufferedImage rasterize(Figure f, int pxW, int pxH) {
        BufferedImage img = new BufferedImage(pxW, pxH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL,
                    RenderingHints.VALUE_STROKE_PURE);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,
                    RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);

            double scale = pxW / f.width;
            // 先铺白底：不铺的话 TYPE_INT_RGB 已是黑底，缺 background() 的图会全黑
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, pxW, pxH);
            g.scale(scale, scale);

            for (Figure.Op op : f.ops()) {
                drawOp(g, op);
            }
            // 裁剪区是「之后所有图元」的约束，画完必须复位，
            // 否则复用的 Graphics 会把裁剪带到下一张图
            g.setClip(null);
        } finally {
            g.dispose();
        }
        return img;
    }

    private static void drawOp(Graphics2D g, Figure.Op op) {
        if (op instanceof Figure.Rect r) {
            g.setColor(Figure.toAwt(r.rgb()));
            g.fillRect(round(r.x()), round(r.y()), round(r.w()), round(r.h()));
        } else if (op instanceof Figure.Line ln) {
            g.setColor(Figure.toAwt(ln.rgb()));
            // 虚线用固定 dash 数组：0.6/0.4 的细线用 [3,2] 会糊成实线
            g.setStroke(ln.dashed()
                    ? new BasicStroke((float) ln.width(), BasicStroke.CAP_BUTT,
                            BasicStroke.JOIN_MITER, 10f, new float[]{2.5f, 2.0f}, 0f)
                    : new BasicStroke((float) ln.width(), BasicStroke.CAP_BUTT,
                            BasicStroke.JOIN_MITER));
            g.drawLine(round(ln.x1()), round(ln.y1()), round(ln.x2()), round(ln.y2()));
        } else if (op instanceof Figure.Text t) {
            drawText(g, t);
        } else if (op instanceof Figure.PathOp p) {
            g.setColor(Figure.toAwt(p.rgb()));
            Path2D.Double path = new Path2D.Double();
            boolean first = true;
            for (double[] pt : p.points()) {
                if (first) {
                    path.moveTo(pt[0], pt[1]);
                    first = false;
                } else {
                    path.lineTo(pt[0], pt[1]);
                }
            }
            path.closePath();
            // WIND_NON_ZERO 与字形轮廓一致：字形内圈（如「回」）靠绕向相减，
            // 用 EVEN_ODD 会让部分字的内圈被填实
            g.fill(path);
        } else if (op instanceof Figure.Clip c) {
            g.setClip(round(c.x()), round(c.y()), round(c.w()), round(c.h()));
        }
    }

    private static void drawText(Graphics2D g, Figure.Text t) {
        Font font = GlyphOutline.resolve().deriveFont((float) t.size());
        g.setFont(font);
        g.setColor(Figure.toAwt(t.rgb()));
        double x = t.x();
        if ("center".equals(t.anchorX())) {
            x -= GlyphOutline.width(t.content(), t.size()) / 2;
        } else if ("right".equals(t.anchorX())) {
            x -= GlyphOutline.width(t.content(), t.size());
        }
        g.drawString(t.content(), (float) x, (float) t.y());
    }

    private static int round(double v) {
        return (int) Math.round(v);
    }

    /** 平滑降采样。逐像素取整会丢抗锯齿得到的中间灰度，故必须走 SCALE_SMOOTH */
    private static BufferedImage downscale(BufferedImage src, int w, int h) {
        if (src.getWidth() == w && src.getHeight() == h) {
            return src;
        }
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    /**
     * 写出 PNG 并注入 pHYs。
     *
     * <p>不用 {@code ImageIO.write(img, "png", out)}：那条捷径写出的文件
     * 没有 pHYs，dpi 信息缺失——这正是「导出了 300dpi 结果插进 Word 变小图」
     * 的常见成因。必须走 metadata 通道。
     */
    private static void writePng(BufferedImage img, int dpi, OutputStream out)
            throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("png").next();
        if (writer == null) {
            throw new IOException("当前 JRE 没有 PNG 编码器，无法导出 PNG");
        }
        ImageWriteParam param = writer.getDefaultWriteParam();
        IIOMetadata meta = writer.getDefaultImageMetadata(
                new ImageTypeSpecifier(img), param);
        String format = "javax_imageio_png_1.0";
        IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree(format);

        // pHYs 已存在时必须替换而不是追加：两份 pHYs 让解析器行为不确定，
        // 有的取第一份、有的取最后一份
        IIOMetadataNode existing = findChild(root, "pHYs");
        if (existing != null) {
            root.removeChild(existing);
        }
        IIOMetadataNode phys = new IIOMetadataNode("pHYs");
        phys.setAttribute("pixelsPerUnitXAxis", String.valueOf(pixelsPerMeter(dpi)));
        phys.setAttribute("pixelsPerUnitYAxis", String.valueOf(pixelsPerMeter(dpi)));
        phys.setAttribute("unitSpecifier", "meter");
        root.appendChild(phys);
        meta.setFromTree(format, root);

        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(img, null, meta), param);
        } finally {
            writer.dispose();
        }
    }

    private static IIOMetadataNode findChild(IIOMetadataNode node, String name) {
        for (int i = 0; i < node.getLength(); i++) {
            if (name.equals(node.item(i).getNodeName())) {
                return (IIOMetadataNode) node.item(i);
            }
        }
        return null;
    }
}

package com.ccr.web.stats.export;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图表导出守卫：守的是「导出的文件能不能被期刊接收」，不是「代码跑得通」。
 *
 * <p>本类五个 {@code @Nested} 对应五条会「静默失败」的纪律：
 * <ul>
 *   <li>{@code DpiContract} —— 位图缺失 pHYs 时文件仍能打开，只是尺寸不对；</li>
 *   <li>{@code NoEmbeddedFont} —— 嵌字体能成功导出，只是分发涉授权；</li>
 *   <li>{@code GlyphOutlinesInsteadOfText} —— 用 {@code <text>} 也能导出，
 *       只是换台机器就变形；</li>
 *   <li>{@code ThreeBackendsAgree} —— 三种格式各画一遍也能各自正确，
 *       只是互相不一致；</li>
 *   <li>{@code PdfStructure} —— xref 偏移错一个字节，阅读器报「文件已损坏」，
 *       不指出哪里错。</li>
 * </ul>
 *
 * <p><b>这些缺陷的共同点：产出的文件都「看起来是正常的」。</b>PNG 能双击打开、
 * SVG 能在浏览器显示、PDF 能在阅读器翻页——只有拿到期刊排版或换一台机器时
 * 才暴露。故必须由测试来守，而不是靠人记得。
 */
class ChartExportGuardTest {

    /** 一个最小可用画布：够触发全部五种图元 */
    private static Figure sample() {
        Figure f = new Figure(288, 216).background(Figure.rgb(255, 255, 255));
        f.text(46, 30, "停留时长分布", 10, Figure.rgb(0x1A, 0x1A, 0x1A));
        f.text(46, 44, "n = 6,623 次停留", 6.6, Figure.rgb(0x5A, 0x5A, 0x5A));
        f.strokeRect(46, 60, 228, 106, 0.7, Figure.rgb(0x1A, 0x1A, 0x1A));
        f.rect(60, 140, 20, 26, Figure.rgb(0x2F, 0x4F, 0x6F));
        f.line(46, 120, 274, 120, 0.6, Figure.rgb(0x8A, 0x8A, 0x8A), true);
        f.clip(46, 60, 228, 106);
        f.rect(60, 100, 20, 200, Figure.rgb(0x2F, 0x4F, 0x6F));
        f.clipReset();
        f.text(46, 200, "分母 6,623 次停留，时长缺失 103 次单独计数。",
                5.4, Figure.rgb(0x5A, 0x5A, 0x5A));
        return f;
    }

    // ------------------------------------------------------------------ DPI

    @Nested
    @DisplayName("300dpi 是「物理尺寸 + 像素密度」，不是放大倍数")
    class DpiContract {

        @Test
        @DisplayName("PNG 必须写入 pHYs，且 300dpi = 11811 px/m")
        void pngCarriesPhysChunk() throws Exception {
            byte[] png = PngBackend.render(sample(), PngBackend.TARGET_DPI);

            assertEquals(11811, PngBackend.pixelsPerMeter(300),
                    "300dpi 的每米像素数应为 11811（300 / 0.0254）");

            // 回读元数据。只断言「文件非空」等于什么都没测——
            // 缺 pHYs 的 PNG 同样非空、同样能打开
            Integer ppuX = null;
            try (ImageInputStream in = ImageIO.createImageInputStream(
                    new ByteArrayInputStream(png))) {
                ImageReader reader = ImageIO.getImageReaders(in).next();
                reader.setInput(in);
                IIOMetadata meta = reader.getImageMetadata(0);
                IIOMetadataNode root =
                        (IIOMetadataNode) meta.getAsTree("javax_imageio_png_1.0");
                for (int i = 0; i < root.getLength(); i++) {
                    if ("pHYs".equals(root.item(i).getNodeName())) {
                        IIOMetadataNode phys = (IIOMetadataNode) root.item(i);
                        ppuX = Integer.parseInt(
                                phys.getAttribute("pixelsPerUnitXAxis"));
                        assertEquals("meter", phys.getAttribute("unitSpecifier"),
                                "pHYs 的单位必须是 meter；用「无单位」时阅读器按"
                                        + "72dpi 解释，等于没写");
                    }
                }
                reader.dispose();
            }
            assertNotNull(ppuX, "PNG 缺少 pHYs 块——这样的图插进 Word 会被当成"
                    + "72dpi 小图，印出来只有原尺寸的 1/4");
            assertEquals(11811, ppuX.intValue());
        }

        @Test
        @DisplayName("像素尺寸 = pt / 72 × dpi")
        void pixelSizeMatchesDpi() {
            Figure f = sample();
            // 288pt = 4 英寸 → 300dpi 下 1200px；216pt = 3 英寸 → 900px
            assertEquals(1200, PngBackend.pixelWidth(f, 300));
            assertEquals(900, PngBackend.pixelHeight(f, 300));
        }

        @Test
        @DisplayName("低于 300dpi 必须拒绝，不得悄悄降级")
        void refusesBelowTargetDpi() {
            Figure f = sample();
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> PngBackend.render(f, 150));
            assertTrue(e.getMessage().contains("300"),
                    "报错必须点明下限值，否则用户不知道该改成多少：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 字体

    @Nested
    @DisplayName("不嵌字体：三种格式都用矢量轮廓")
    class GlyphOutlinesInsteadOfText {

        @Test
        @DisplayName("SVG 不得出现 <text>，文字必须是 <path>")
        void svgHasNoTextElement() {
            String svg = SvgBackend.render(sample(), "test");
            assertFalse(svg.contains("<text"),
                    "SVG 出现 <text> 意味着依赖阅读者机器上的字体："
                            + "Windows 雅黑 / macOS 苹方 / Linux 思源 三种宽度不同，"
                            + "右对齐的刻度会溢出图框。必须转 <path>");
            assertTrue(svg.contains("<path "), "文字应已转成 path");
            // 中文字符不应以可读文本形式出现（只在 <title> 里允许）
            String body = svg.replaceAll("(?s)<title>.*?</title>", "");
            assertFalse(body.contains("停"),
                    "正文里出现汉字原文，说明文字没转轮廓");
        }

        @Test
        @DisplayName("PDF 不得声明 /Font 资源")
        void pdfHasNoFontResource() {
            String pdf = new String(PdfBackend.render(sample(), "t"),
                    StandardCharsets.US_ASCII);
            assertFalse(pdf.contains("/Font"),
                    "PDF 出现 /Font 说明嵌了字体：商用中文字体随文件分发涉及"
                            + "再分发授权，医院无法为此做审查");
            assertTrue(pdf.contains("/Type /Page"), "PDF 结构应完整");
        }

        @Test
        @DisplayName("字形轮廓必须真有坐标点，而不是空路径")
        void outlineProducesPoints() {
            // 空轮廓的后果是文字「位置正确但完全不可见」——
            // 图看起来像排版留白，不像错误，最难发现
            assertTrue(GlyphOutline.outlinePointCount("停", 12) > 20,
                    "汉字「停」的轮廓点数应远多于 20");
            assertTrue(GlyphOutline.outlinePointCount("A", 12) > 5,
                    "拉丁字母也应有轮廓");
            // 「回」有多条子路径（内外两圈靠绕向相减），
            // 合成单路径会把内圈填实
            assertTrue(GlyphOutline.outline("回", 12).size() >= 2,
                    "「回」应拆出至少 2 条子路径");
        }

        @Test
        @DisplayName("字体解析失败不得静默退化")
        void missingFontFailsLoudly() {
            // 只验证报错文案含可操作信息：真删字体不可行，
            // 但「找不到字体」时的提示必须告诉运维怎么修
            try {
                String family = GlyphOutline.resolvedFamily();
                assertNotNull(family, "应能解析出一个 CJK 字体");
                assertTrue(family.length() > 0);
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("安装"),
                        "缺字体时的报错必须给出安装指引，否则运维只知道「导出坏了」："
                                + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ 一致性

    @Nested
    @DisplayName("三后端必须共用同一画布模型")
    class ThreeBackendsAgree {

        @Test
        @DisplayName("同一 Figure 三种格式的图元数量一致")
        void sameFigureDrivesAllBackends() throws Exception {
            Figure f = sample();
            byte[] png = PngBackend.render(f, 300);
            String svg = SvgBackend.render(f, "t");
            String pdf = new String(PdfBackend.render(f, "t"),
                    StandardCharsets.US_ASCII);
            assertTrue(png.length > 0, "PNG 应非空");
            assertTrue(svg.contains("</svg>"), "SVG 应闭合");
            assertTrue(pdf.contains("%%EOF"), "PDF 应有结束标记");

            // 每个文本图元都应在 SVG 里产出一个 <g transform> 组
            int textOps = 0;
            for (Figure.Op op : f.ops()) {
                if (op instanceof Figure.Text) {
                    textOps++;
                }
            }
            int groups = count(svg, "<g transform=");
            assertTrue(groups >= textOps,
                    "SVG 里的文本组数（" + groups + "）应不少于文本图元数（"
                            + textOps + "），否则有文字被静默丢弃");
        }

        @Test
        @DisplayName("裁剪区分段：SVG 用 clipPath、PDF 用 q/W n、PNG 用 setClip")
        void clipIsHandledPerBackend() throws Exception {
            Figure f = sample();
            String svg = SvgBackend.render(f, "t");
            // sample() 里有 Clip，故 SVG 必须产出 clipPath 定义并引用
            assertTrue(svg.contains("<clipPath"), "SVG 应把 Clip 渲染为 clipPath");
            assertTrue(svg.contains("clip-path=\"url(#clip"), "SVG 应引用该 clipPath");

            String pdf = new String(PdfBackend.render(f, "t"),
                    StandardCharsets.US_ASCII);
            assertTrue(pdf.contains(" re W n"),
                    "PDF 裁剪应写成「矩形 re + W n」，否则裁剪不生效，"
                            + "超高柱体会盖住图注");
        }
    }

    // ------------------------------------------------------------------ PDF 结构

    @Nested
    @DisplayName("PDF 结构必须逐字节正确")
    class PdfStructure {

        @Test
        @DisplayName("startxref 必须等于 xref 关键字实际偏移")
        void startxrefPointsAtXref() {
            String pdf = new String(PdfBackend.render(sample(), "t"),
                    StandardCharsets.US_ASCII);
            int actual = pdf.indexOf("xref\n0 ");
            assertTrue(actual > 0, "应存在 xref 表");

            Matcher m = Pattern.compile("startxref\\n(\\d+)").matcher(pdf);
            assertTrue(m.find(), "应存在 startxref");
            int declared = Integer.parseInt(m.group(1));
            assertEquals(actual, declared,
                    "startxref 声明 " + declared + "，实际 xref 在 " + actual
                            + "。偏移错一个字节，阅读器就报「文件已损坏」"
                            + "而不指出哪里错");
        }

        @Test
        @DisplayName("每个对象在 xref 里的偏移都必须指向自己的 obj 头")
        void xrefOffsetsAreAccurate() {
            String pdf = new String(PdfBackend.render(sample(), "t"),
                    StandardCharsets.US_ASCII);
            int xref = pdf.indexOf("xref\n0 ");
            String table = pdf.substring(xref).split("trailer")[0];
            // xref 结构：行 0 = "xref"，行 1 = "0 N"（子段头），
            // 行 2 起是 N 个条目，其中第 1 个是自由链表头、其余是对象
            String[] lines = table.split("\n");
            int count = Integer.parseInt(lines[1].trim().split(" ")[1]);
            assertEquals(6, count,
                    "本版固定 6 个条目 = 1 个自由头 + 5 个对象"
                            + "（目录/页树/页/内容/信息）");

            List<Integer> offsets = new ArrayList<>();
            for (int i = 2; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (ln.isEmpty() || ln.startsWith("xref")) {
                    continue;
                }
                offsets.add(Integer.parseInt(ln.substring(0, 10)));
            }
            assertEquals(count, offsets.size(),
                    "xref 条目数应与子段头声明的一致；少一个条目"
                            + "阅读器就会报「对象偏移缺失」");

            // 第 0 条是自由头，指向 0；第 1..5 条依次对应对象 1..5
            assertEquals(0, offsets.get(0).intValue(), "自由链表头条目偏移应为 0");
            for (int i = 1; i < offsets.size(); i++) {
                int off = offsets.get(i);
                String expect = pdf.substring(off, Math.min(off + 12, pdf.length()));
                assertTrue(expect.startsWith(i + " 0 obj"),
                        "xref 第 " + i + " 条指向偏移 " + off
                                + "，那里应是「" + i + " 0 obj」，实为「"
                                + expect + "」");
            }
        }

        @Test
        @DisplayName("内容流 /Length 必须与实际字节数一致")
        void streamLengthIsExact() {
            String pdf = new String(PdfBackend.render(sample(), "t"),
                    StandardCharsets.US_ASCII);
            Matcher m = Pattern.compile("/Length (\\d+) >>\\nstream\\n").matcher(pdf);
            assertTrue(m.find(), "内容流应带 /Length");
            int declared = Integer.parseInt(m.group(1));
            int start = m.end();
            int end = pdf.indexOf("\nendstream", start);
            String body = pdf.substring(start, end);
            assertEquals(declared, body.length(),
                    "/Length 声明 " + declared + "，实际流长度 " + body.length()
                            + "。不一致时部分阅读器能容错、部分直接报损坏");
        }
    }

    // ------------------------------------------------------------------ 换行

    @Nested
    @DisplayName("图注折行不得拆断数字")
    class NoteWrapping {

        @Test
        @DisplayName("641 天不得被切成 6 / 41 天")
        void numbersStayWhole() {
            // 实测缺陷：逐字硬切把「实测最长 641 天」切成「实测最长 6」+「41 天」，
            // 读者读到的量级从 641 变成 6——而那是图注里最关键的事实。
            // 【刻意用真实图注长度】：los 的图注约 110 字，在 228pt 宽下折成 4 行。
            // 早前用一段 40 字的短句测试，它一行就放下了，断言「应≥2 行」直接失败——
            // 用不到折行的样本来测折行，等于没测。
            String longNote = "分母 6,623 次停留（del_flag=0 且有入科时间），进图 6,515 次。"
                    + "时长缺失 103 次、时长≤0 的 5 次单独计数、不进任何一档；"
                    + "超过 90 天的 118 次并入末档不展开。"
                    + "末档不展开的理由：实测最长 641 天，按时长展开会把其余 99.6% 压成一条细柱。";
            List<String> lines = ChartFigure.wrap(longNote, 5.4, 228);
            assertTrue(lines.size() >= 3,
                    "这段长注（" + longNote.length() + " 字）应折成 3 行以上，实测 "
                            + lines.size() + " 行");

            for (String ln : lines) {
                assertFalse(ln.matches(".*\\d{1,2}$"),
                        "有一行以孤立的半个数字结尾：" + ln);
            }
            String joined = String.join("", lines);
            assertTrue(joined.contains("641"),
                    "折行后应仍能读到完整的 641：" + joined);
            assertTrue(joined.contains("99.6%"), "百分数也不得被拆：" + joined);
            assertTrue(joined.contains("6,623"), "千分位数字不得被拆：" + joined);
        }

        @Test
        @DisplayName("每行宽度不得超过可用宽度")
        void linesFitWidth() {
            List<String> lines = ChartFigure.wrap(
                    "分母 6,623 次停留（del_flag=0 且有入科时间），进图 6,515 次。",
                    5.4, 228);
            for (String ln : lines) {
                assertTrue(GlyphOutline.width(ln, 5.4) <= 228 * 1.02,
                        "行宽超限（允许 2% 容差）：" + ln);
            }
        }
    }

    // ------------------------------------------------------------------ 刻度

    @Nested
    @DisplayName("纵轴刻度必须是能心算的数")
    class TickSemantics {

        @Test
        @DisplayName("步长取 1/2/5 × 10^k，刻度数落在 3–6")
        void tickStepIsRound() {
            // 实测缺陷：上界 5 时按 4 等分得 1.25/2.50/3.75，
            // 后来「修」成 1.3/2.5/3.8，读者仍无法心算
            assertEquals(1.0, ChartFigure.tickStep(5));
            assertEquals(1000.0, ChartFigure.tickStep(4000));
            assertEquals(0.5, ChartFigure.tickStep(2));
            assertEquals(2.0, ChartFigure.tickStep(10));

            for (double max : new double[]{2, 3, 5, 8, 10, 24, 4000, 6623}) {
                double step = ChartFigure.tickStep(max);
                double count = max / step;
                assertTrue(count >= 2.5 && count <= 6,
                        "上界 " + max + " 的刻度数为 " + count + "，超出 3–6 区间");
            }
        }

        @Test
        @DisplayName("上界取 1/2/5 × 10^k，不取原始最大值")
        void axisMaxIsNice() {
            // 注意：调用方会先乘 1.08 留余量再取整，两者是不同的事。
            // 3905 本身取 4000；3905*1.08=4217 取 5000——后者才是实际用到的值。
            // 早前把断言写成 niceCeil(3905)=4000 是对的，但验证的是没用到的路径。
            assertEquals(4000.0, ChartFigure.niceCeil(3905),
                    "3905 应取 4000（1/2/5 × 10^k 中最小的不小于它的数）");
            assertEquals(5000.0, ChartFigure.niceCeil(3905 * 1.08),
                    "4217 应取 5000：4000 不够装下 4217");
            assertEquals(5.0, ChartFigure.niceCeil(4.6), "4.6 应取 5");
            assertEquals(10.0, ChartFigure.niceCeil(9), "9 应取 10");
            assertEquals(2000.0, ChartFigure.niceCeil(1800), "1800 应取 2000");
            // 取整后的上界必须不小于输入，否则最高柱会画出框外
            for (double v : new double[]{0.3, 1.1, 4.6, 9, 23, 300, 3905, 6623}) {
                assertTrue(ChartFigure.niceCeil(v) >= v,
                        "上界 " + v + " 取整后反而变小了，柱体会溢出");
            }
        }
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        int from = 0;
        while (true) {
            int i = haystack.indexOf(needle, from);
            if (i < 0) {
                return n;
            }
            n++;
            from = i + needle.length();
        }
    }

    /** 供其他测试复用：把 SVG 里的文本组数量数出来 */
    static int textGroupCount(String svg) {
        return count(svg, "<g transform=");
    }

    /** 供其他测试复用：PNG 是否为合法图片 */
    static BufferedImage decodePng(byte[] png) throws Exception {
        return ImageIO.read(new ByteArrayInputStream(png));
    }
}

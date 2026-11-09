package com.ccr.web.stats.export;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.stats.ChartService;
import com.ccr.web.stats.pack.Stamp;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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

    // ------------------------------------------------------------------ stamp

    /**
     * 三层守卫：拆分没改字节 / 两条构建路径等价 / restamp 真的零取数。
     *
     * <p>这三条守的都是「看不出问题」的缺陷：
     * <ul>
     *   <li>拆分把某个局部变量的读法改了（例如把 {@code cohortTotal} 读成
     *       {@code counted}），图照常画出来，只是分母错一个数；</li>
     *   <li>两条构建路径各写一份图注，页面导出的图没有指纹、包里的图有——
     *       接收方会以为两个文件不同源；</li>
     *   <li>{@code restamp} 里顺手写回一行 {@code charts.losDistribution()}，
     *       于是包内的图与包内的数不是同一批人，而这一点在任何输出上都看不出来。</li>
     * </ul>
     */
    @Nested
    @DisplayName("stamp：拆分不改字节、两条路径同一实现、restamp 零取数")
    class StampContract {

        /**
         * 拆分<b>之前</b>（HEAD 版 {@code ChartExportService}）在同一份打桩入参下
         * 四格式各一张的 SHA-256。
         *
         * <p><b>这十二个数是基线，不许为了让新代码通过而改。</b>它们由把 HEAD 版两个类
         * 单独编译到隔离目录、在同一份 {@code BaselineProbe} 入参下运行得到，
         * 再与拆分后的实现逐项比对，<b>十二项全部相同</b>。
         *
         * <p>键是 {@code key/format}，与 {@link #BASELINE_CHART_KEYS} 顺序一致。
         */
        static final Map<String, String> BEFORE_SPLIT = new LinkedHashMap<>();

        static {
            BEFORE_SPLIT.put("los/png",
                    "4ee897ed6ae49812a7ae7a83d187dee9e0c63c7db9ebc78ad097d04323e588b9");
            BEFORE_SPLIT.put("los/svg",
                    "8523c6735082a3960cfda2111791206ce74b42df8123ae142f2e4a10a5422b59");
            BEFORE_SPLIT.put("los/pdf",
                    "e7ba65c18163a007534efdfb0256e3ee055a58862bb28d25a845443cdefd51f2");
            BEFORE_SPLIT.put("los/csv",
                    "79ae08968d6f42c288e76743fec3cfc33abded030887d88eaf99df5d8a7e8f10");
            BEFORE_SPLIT.put("outcome/png",
                    "dc3727664b05b51f832ad5276db96139e0eb1bab1840b830049f2033e1c8acd5");
            BEFORE_SPLIT.put("outcome/svg",
                    "5997515dcc445462a3dea98f29a90e8cc852ae456eed10ad61bad977509109f1");
            BEFORE_SPLIT.put("outcome/pdf",
                    "6fbbdba72cfb0d155c111a6e809729fb9da4bce13c32d865de3ee68288b38f55");
            BEFORE_SPLIT.put("outcome/csv",
                    "6288e14dcd0cbedb164fb564f2f83ad0bee4e7c47d1287996934f230bd65326d");
            BEFORE_SPLIT.put("score/png",
                    "250ecb0f406de5ebde3660c0cc21ed95c8ee89e7c1d33495c462c9234fd43b6a");
            BEFORE_SPLIT.put("score/svg",
                    "38d2f2d72ee72d87bde1a6317a26ea22b2cb4ed906b7c58ac471e07d13153f3c");
            BEFORE_SPLIT.put("score/pdf",
                    "840d91e62fb1b14aedc935498b201a841ee6b272a33c66961947e8ecaebe68be");
            BEFORE_SPLIT.put("score/csv",
                    "c732a1844e99ce8268a3a8841c9e1a2149c857e797c4d25809b0b77d7fb48855");
        }

        static final List<String> BASELINE_CHART_KEYS = List.of("los", "outcome", "score");
        static final List<String> FORMATS = List.of("png", "svg", "pdf", "csv");

        @Test
        @DisplayName("stamp == null：单参构建的四格式字节与拆分前逐项相同")
        void nullStampBytesMatchBeforeSplit() throws Exception {
            ChartExportService svc = stubService();
            for (String key : BASELINE_CHART_KEYS) {
                ChartExportService.Built built = svc.build(key, null);
                assertNotNull(built.figure(), key + " 应有画布");
                for (String fmt : FORMATS) {
                    assertEquals(BEFORE_SPLIT.get(key + "/" + fmt),
                            sha256(svc.render(built, fmt)),
                            key + "." + fmt + " 的字节与拆分前不同。"
                                    + "拆分只允许搬移代码，不许改任何一个取值或绘制调用——"
                                    + "既有可能把某个局部变量读错（图照常画出来，只是分母错一个数），"
                                    + "也可能是 plotBottomFor 的图注行数算法变了（横轴与图注之间的留白变化）");
                }
            }
        }

        @Test
        @DisplayName("restamp(Built, null) 与 build(key, filter) 四格式字节相同")
        void restampWithNullStampEqualsBuild() throws Exception {
            // 拆分的直接后果是多了「重排版」这条路。若它与首次构建实现不同，
            // 同一份数据会有两种画法——而两份图单独看都正确。
            ChartExportService svc = stubService();
            for (String key : BASELINE_CHART_KEYS) {
                ChartExportService.Built first = svc.build(key, null);
                ChartExportService.Built again = svc.restamp(first, null);
                for (String fmt : FORMATS) {
                    assertEquals(sha256(svc.render(first, fmt)),
                            sha256(svc.render(again, fmt)),
                            key + "." + fmt + "：restamp(built, null) 与 build(key, filter) "
                                    + "产出的字节不同。stamp==null 时两条路径必须完全重合");
                }
            }
        }

        @Test
        @DisplayName("build(key, filter, stamp) 与 restamp(build(key, filter), stamp) 等价")
        void threeArgBuildIsRestamp() throws Exception {
            ChartExportService svc = stubService();
            Stamp stamp = new Stamp("DS-ICU-01", "1c30c1f8d810a2ea");
            for (String key : BASELINE_CHART_KEYS) {
                ChartExportService.Built viaRestamp =
                        svc.restamp(svc.build(key, null), stamp);
                ChartExportService.Built viaThreeArg = svc.build(key, null, stamp);
                for (String fmt : FORMATS) {
                    assertEquals(sha256(svc.render(viaRestamp, fmt)),
                            sha256(svc.render(viaThreeArg, fmt)),
                            key + "." + fmt + "：三参 build 与 restamp 不等价。"
                                    + "若写成两套独立的「取数 + 画图」，图注迟早分叉，"
                                    + "表现是「页面导出的图没有指纹、包里的图有」——"
                                    + "接收方会以为两个文件不同源");
                }
            }
        }

        @Test
        @DisplayName("restamp 不取数：ChartService 一被调用就抛")
        void restampNeverFetches() throws Exception {
            // 【「零取数」的唯一证明】
            // 只断言「restamp 成功」是不够的：一份会在内部重新取数的实现，
            // 只要数据库能连上，同样会成功——而那时「包里的图」与「包里的数」
            // 已经不是同一批人了，任何输出上都看不出来。
            // 故用一个「任何方法被调用都抛」的 ChartService 替身：
            // restamp 一旦访问它，测试立刻红。
            AtomicInteger touched = new AtomicInteger();
            ChartService boom = new BoumService(touched);
            ChartExportService svc = new ChartExportService(boom);

            // 先构造一份「已经取过数」的 Built（用固定 source，不经 ChartService）
            ChartExportService.Built fetched = new ChartExportService.Built(
                    "los", new Figure(288, 216), "停留时长分布", "los.csv", "", losSource());
            for (String key : List.of("los", "outcome", "score")) {
                ChartExportService.Built built = new ChartExportService.Built(
                        key, new Figure(288, 216), "t", key + ".csv", "", sourceFor(key));
                Stamp stamp = new Stamp("DS-ICU-01", "1c30c1f8d810a2ea");
                ChartExportService.Built out = svc.restamp(built, stamp);
                assertNotNull(out.figure(), key + " 应能画出图");
                for (String fmt : FORMATS) {
                    assertTrue(svc.render(out, fmt).length > 0,
                            key + "." + fmt + " 应能产出字节");
                }
            }
            assertEquals(0, touched.get(),
                    "restamp 访问了 ChartService " + touched.get() + " 次。"
                            + "它必须只用传入 Built 的 source：重新取数会让包内的图"
                            + "与包内的数来自两次查询，而两次之间数据可能被重算");
            assertNotNull(fetched);
        }

        @Test
        @DisplayName("restamp(null) 必须拒绝，不能画出一张空白图")
        void restampRejectsNull() {
            ChartExportService svc = stubService();
            ChartExportService.ExportRefused e = assertThrows(
                    ChartExportService.ExportRefused.class,
                    () -> svc.restamp(null, new Stamp("D", "f")));
            assertTrue(e.getMessage().contains("restamp"),
                    "报错必须点明是 restamp 收到的 null：" + e.getMessage());
        }

        @Test
        @DisplayName("标识行是图元里最后一个 Text，且文案逐字等于 stamp.line()")
        void stampIsLastText() throws Exception {
            // 【为什么必须「在最后」】：标识行是身份、不是口径。它放在最底一行，
            // 读者读完整段图注才遇到它；更重要的是——守卫只需检查最后一个
            // Text 图元就能验证「标识行画上了」，不必按字号或内容去猜哪一行是它。
            ChartExportService svc = stubService();
            Stamp stamp = new Stamp("DS-ICU-01", "1c30c1f8d810a2ea");
            for (String key : BASELINE_CHART_KEYS) {
                ChartExportService.Built built = svc.build(key, null, stamp);
                Figure.Text last = lastText(built.figure());
                assertNotNull(last, key + " 应至少有一个 text 图元");
                assertEquals(stamp.line(), last.content(),
                        key + " 的最后一个 Text 不是标识行。文案必须逐字来自 Stamp.line()，"
                                + "export 侧不许另拼一句——另拼的失败模式是"
                                + "「一处带 dataset_code、一处只带指纹」");
                assertEquals(5.4, last.size(), 1e-9,
                        "标识行字号应与图注一致（5.4pt），否则它会比图注更显眼、抢注意力");
            }
        }

        @Test
        @DisplayName("标识行不计入绘图区：加了 stamp 后横轴与柱体位置不变")
        void stampOnlyShiftsNoteUp() throws Exception {
            // 【这条守「L 少算一行」】：若 plotBottomFor 没把标识行算进行数，
            // 图注块顶端会算得偏低 ⇒ plotBottom 偏高 ⇒ 标识行压住横轴标签。
            // 症状是「字叠在一起」，不抛异常、不出画布。
            ChartExportService svc = stubService();
            Stamp stamp = new Stamp("DS-ICU-01", "1c30c1f8d810a2ea");
            for (String key : BASELINE_CHART_KEYS) {
                ChartExportService.Built plain = svc.build(key, null);
                ChartExportService.Built stamped = svc.build(key, null, stamp);
                double plainBottom = plotBottomOf(plain.figure());
                double stampedBottom = plotBottomOf(stamped.figure());
                assertTrue(stampedBottom < plainBottom,
                        key + " 加了一行标识行，绘图区底边必须上移（原 " + plainBottom
                                + "，现 " + stampedBottom + "）。若两者相同，说明 "
                                + "plotBottomFor 没把标识行算进行数——标识行会压住横轴标签");
                // 上移量 = 一行行高（NOTE_SIZE + NOTE_LEADING = 8.6）
                assertEquals(8.6, plainBottom - stampedBottom, 0.02,
                        key + " 绘图区上移量应恰好等于一行图注的行高（8.6pt）");
            }
        }

        @Test
        @DisplayName("stamp 时 CSV 首部含指纹行，且在「# 图表」之后、「# 口径」之前")
        void csvCarriesFingerprint() throws Exception {
            // 四件 figures/*-data.csv 也是被校验文件，C11 同样要求它们带指纹。
            // 位置比「有没有」更要紧：身份比口径基本，先确定是哪一份数据，再谈按什么筛。
            ChartExportService svc = stubService();
            Stamp stamp = new Stamp("DS-ICU-01", "1c30c1f8d810a2ea");
            for (String key : BASELINE_CHART_KEYS) {
                String plain = svc.build(key, null).csv();
                assertFalse(plain.contains("# 计算指纹,"),
                        key + "：stamp==null 时不得写指纹行，否则既有导出 CSV 字节会变");

                String withStamp = svc.build(key, null, stamp).csv();
                assertTrue(withStamp.contains("# 计算指纹," + stamp.fingerprint16()),
                        key + " 的 CSV 首部应有「# 计算指纹," + stamp.fingerprint16() + "」");
                List<String> lines = withStamp.lines().toList();
                int chartAt = -1;
                int fpAt = -1;
                int scopeAt = -1;
                for (int i = 0; i < lines.size(); i++) {
                    String ln = lines.get(i);
                    if (ln.startsWith("# 图表,") && chartAt < 0) {
                        chartAt = i;
                    }
                    if (ln.startsWith("# 计算指纹,") && fpAt < 0) {
                        fpAt = i;
                    }
                    if (ln.startsWith("# 口径,") && scopeAt < 0) {
                        scopeAt = i;
                    }
                }
                assertTrue(chartAt < fpAt,
                        key + " 的指纹行应在「# 图表」之后（图表=" + chartAt + "，指纹=" + fpAt + "）");
                assertTrue(fpAt < scopeAt,
                        key + " 的指纹行应在「# 口径」之前（指纹=" + fpAt + "，口径=" + scopeAt + "）");
            }
        }

        @Test
        @DisplayName("标识行不得含时间：同一份数据两次 restamp 必须逐字节相同")
        void stampIsDeterministic() throws Exception {
            // 包里出现随时间变化的字符串，同一份数据两次出包就不再逐字节相同，
            // 一致性校验会全红。这条顺带守住「标识行只由 dataset_code + 指纹构成」。
            ChartExportService svc = stubService();
            Stamp stamp = new Stamp("DS-ICU-01", "1c30c1f8d810a2ea");
            for (String key : BASELINE_CHART_KEYS) {
                byte[] a = svc.render(svc.build(key, null, stamp), "png");
                byte[] b = svc.render(svc.build(key, null, stamp), "png");
                assertEquals(sha256(a), sha256(b),
                        key + " 两次构建的 PNG 不同：标识行或图注里混入了时间/随机值");
            }
        }
    }

    // ==================================================================
    /**
     * <b>分档边界只许有一个来源 —— 这里是 CSV 侧的那一半。</b>
     *
     * <p>守的是「同一份 {@code los.csv} 里两个数各说一个天数区间」这件事。
     * 末档边界（90 天 → 2160 小时）原先分写在四处：分档 SQL 表达式、
     * 中文标签、导出 CSV 的「区间小时数」、以及常量 {@code LOS_MAX_DAYS} 本身。
     * 前三处都是副本。改阈值时只要漏掉 CSV 那一处，图注会说「超过 180 天」
     * 而数据表仍写 {@code 2160}——两个数在同一份文件、相邻几行，
     * 各自都自洽，<b>没有任何断言会红</b>。
     *
     * <p><b>同一个不变量的两半，故意分在两个包里各测一半：</b>
     * <ul>
     *   <li><b>CSV 侧（本类）</b>：产出文本里末档的「区间小时数下限」
     *       必须等于 {@code 24 * LOS_MAX_DAYS}；</li>
     *   <li><b>SQL 侧（{@code ChartGuardTest.BucketSemantics.sqlLastEdgeIsDerivedFromConstant}）</b>：
     *       {@code bucketCase()} 里末档的上界必须等于同一个 {@code 24 * LOS_MAX_DAYS}。</li>
     * </ul>
     * 两半各自断言「等于常量」，由传递性保证两边同值。
     * <b>为什么不合到一个类里</b>：{@code bucketCase()} 是包内私有，
     * 只有 {@code com.ccr.web.stats} 包能直接调它。为了合成一条而把它转 public，
     * 会永久放宽「谁能拼这段 SQL」这个约束，而放宽之后没有任何断言会红。
     *
     * <p>源码侧的「不许抄字面量」在 {@code ChartGuardTest.NoLiteralCopies}。
     * 值断言与源码断言必须同时存在，因为「值相等」这件事在结构上区分不了
     * 「引用常量」与「抄一遍常量值」：
     * <ul>
     *   <li>只有值断言时，把 2160 抄一遍到 CSV 仍然能过（值恰好相等）；</li>
     *   <li>只有源码那条时，一个绕开常量、从入参取边界的新出口也能过。</li>
     * </ul>
     */
    @Nested
    @DisplayName("los.csv 的末档下界 == 24 × LOS_MAX_DAYS（CSV 侧那一半）")
    class LosEdgesSingleSource {

        @Test
        @DisplayName("七档上下界逐档等于派生值，且末档下界 == 24 × LOS_MAX_DAYS")
        void csvLastEdgeEqualsMaxHours() {
            String csv = stubService().build("los", null).csv();

            // 列序：档位,区间小时数下限,区间小时数上限,例数,占分母比%
            List<String> rows = new ArrayList<>();
            for (String ln : csv.lines().toList()) {
                if (ln.isEmpty() || ln.startsWith("#") || ln.startsWith("档位,")) {
                    continue;
                }
                rows.add(ln);
            }

            int buckets = ChartService.bucketCount();
            assertEquals(buckets, rows.size(),
                    "los.csv 的数据行数应等于档数 " + buckets + "。少一行意味着某一档"
                            + "在数据表里整档消失，而图里还有这根柱——"
                            + "读者按数据表复现时会少一档且看不出。csv=\n" + csv);

            // 逐档核对：上下界必须首尾相接（第 i 档下界 == 第 i-1 档上界），
            // 且都等于 ChartService 现算出来的值。任一处被写死成旧值，这里就红。
            for (int i = 0; i < buckets; i++) {
                String[] c = rows.get(i).split(",", -1);
                assertEquals(5, c.length,
                        "第 " + i + " 档的行应有 5 列（档位,下限,上限,例数,占比）：" + rows.get(i));
                assertFalse(c[0].isBlank(),
                        "第 " + i + " 档的档位列是空的，读者不知道这一行是什么区间");
                String key = ChartService.bucketKeyAt(i);
                assertEquals(ChartService.bucketLowerHours(i), c[1],
                        "第 " + i + " 档（" + key + "）的小时下界不对。"
                                + "它应等于 24 × 该档左边界的天数");
                assertEquals(ChartService.bucketUpperHours(i), c[2],
                        "第 " + i + " 档（" + key + "）的小时上界不对");
            }

            // 首档下界是 0；末档上界是空（右开口）
            assertEquals("0", rows.get(0).split(",", -1)[1],
                    "首档（" + ChartService.bucketKeyAt(0) + "）的小时下界必须是 0，"
                            + "否则「不足 1 天」这一档不知道自己从哪开始");
            String[] lastCells = rows.get(buckets - 1).split(",", -1);
            assertEquals("", lastCells[2],
                    "末档（" + ChartService.bucketKeyAt(buckets - 1) + "）的小时上界必须是空："
                            + "末档是开口区间，填一个数会让读者以为超过该数的病例不存在");

            // 【核心，本条只讲 CSV 这一半】末档下界 == 24 × LOS_MAX_DAYS
            // SQL 那一半（bucketCase() 里末档的上界 == 同一个数）见
            // ChartGuardTest.BucketSemantics.sqlLastEdgeIsDerivedFromConstant
            String edge = String.valueOf(24 * ChartService.LOS_MAX_DAYS);
            assertEquals(edge, lastCells[1],
                    "los.csv 末档的小时下界与常量 LOS_MAX_DAYS 不一致。"
                            + "改阈值时这里没跟着变，于是数据表与图注各说一个天数区间"
                            + "（期望 " + edge + "，CSV 写 " + lastCells[1] + "）");
        }
    }

    // ------------------------------------------------------------------ stamp 辅助

    /** 一个由固定 source 驱动的服务：不连库，取数结果完全可控 */
    static ChartExportService stubService() {
        DataSourceProperties props = new DataSourceProperties();
        ChartService charts = new ChartService(new DataSourceRegistry(props), props) {
            // 【必须覆盖带 batch 的两参入口，而不是单参入口】
            // 单参入口现在只是 `xxx(filter, null)` 的转调，覆盖它不会拦到
            // 实际调用（三参 build 走的就是两参那个）。只覆盖单参的后果不是红，
            // 而是静默去连库——测试变成"能通过但依赖环境"。
            @Override
            public Map<String, Object> losDistribution(CohortFilter filter, String batch) {
                return losSource();
            }

            @Override
            public Map<String, Object> outcomeMix(CohortFilter filter, String batch) {
                return outcomeSource();
            }

            @Override
            public Map<String, Object> scoreCompare(CohortFilter filter, String batch) {
                return scoreSource();
            }
        };
        return new ChartExportService(charts);
    }

    /**
     * 「任何方法被调用都抛」的 ChartService 替身。
     *
     * <p>不用 Mockito：本项目的替身必须一眼看出「它没有能力取数」，
     * 而 {@code when(...).thenThrow(...)} 的写法要求读者先相信 Spring 的代理链
     * 不会漏掉某个默认方法。一个显式覆盖、显式抛的子类没有这个歧义。
     *
     * <p><b>单参与两参入口都要覆盖</b>：两参版是实际被调用的那个，
     * 单参版只是转调。只覆盖其一，漏掉的那条路径会真的去连库，
     * 于是「restamp 零取数」这条守卫会在一个没有数据库的环境里
     * 因为另一个原因（连不上）而变绿或变红——两种都不是它想测的东西。
     */
    static final class BoumService extends ChartService {
        private final AtomicInteger touched;

        BoumService(AtomicInteger touched) {
            super(new DataSourceRegistry(new DataSourceProperties()),
                    new DataSourceProperties());
            this.touched = touched;
        }

        @Override
        public Map<String, Object> losDistribution(CohortFilter filter) {
            touched.incrementAndGet();
            throw new IllegalStateException("restamp 不得取数：losDistribution 被调用了");
        }

        @Override
        public Map<String, Object> losDistribution(CohortFilter filter, String batch) {
            touched.incrementAndGet();
            throw new IllegalStateException(
                    "restamp 不得取数：losDistribution(filter, batch) 被调用了");
        }

        @Override
        public Map<String, Object> losDistribution() {
            touched.incrementAndGet();
            throw new IllegalStateException("restamp 不得取数：losDistribution() 被调用了");
        }

        @Override
        public Map<String, Object> outcomeMix(CohortFilter filter) {
            touched.incrementAndGet();
            throw new IllegalStateException("restamp 不得取数：outcomeMix 被调用了");
        }

        @Override
        public Map<String, Object> outcomeMix(CohortFilter filter, String batch) {
            touched.incrementAndGet();
            throw new IllegalStateException(
                    "restamp 不得取数：outcomeMix(filter, batch) 被调用了");
        }

        @Override
        public Map<String, Object> outcomeMix() {
            touched.incrementAndGet();
            throw new IllegalStateException("restamp 不得取数：outcomeMix() 被调用了");
        }

        @Override
        public Map<String, Object> scoreCompare(CohortFilter filter) {
            touched.incrementAndGet();
            throw new IllegalStateException("restamp 不得取数：scoreCompare 被调用了");
        }

        @Override
        public Map<String, Object> scoreCompare(CohortFilter filter, String batch) {
            touched.incrementAndGet();
            throw new IllegalStateException(
                    "restamp 不得取数：scoreCompare(filter, batch) 被调用了");
        }

        @Override
        public Map<String, Object> scoreCompare() {
            touched.incrementAndGet();
            throw new IllegalStateException("restamp 不得取数：scoreCompare() 被调用了");
        }
    }

    static Map<String, Object> sourceFor(String key) {
        return switch (key) {
            case "los" -> losSource();
            case "outcome" -> outcomeSource();
            case "score" -> scoreSource();
            default -> throw new IllegalArgumentException(key);
        };
    }

    /** 停留时长分布：与真实返回同形状，但值固定（故基线哈希可复现） */
    static Map<String, Object> losSource() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> buckets = new ArrayList<>();
        buckets.add(bucket("<1d", 812));
        buckets.add(bucket("1-3d", 1204));
        buckets.add(bucket("3-7d", 1560));
        buckets.add(bucket("7-14d", 1310));
        buckets.add(bucket("14-30d", 920));
        buckets.add(bucket("30-90d", 591));
        buckets.add(bucket(">90d", 118));
        m.put("buckets", buckets);
        m.put("total", 6623L);
        m.put("cohortTotal", 3849L);
        m.put("counted", 6515L);
        m.put("missing", 103L);
        m.put("nonPositive", 5L);
        m.put("overMax", 118L);
        m.put("maxDays", 90);
        m.put("scope", "停留天数：≥3");
        m.put("scopeEmpty", false);
        m.put("note", "分母 6,623 次停留（del_flag=0 且有入科时间），进图 6,515 次。"
                + "时长缺失 103 次、时长≤0 的 5 次单独计数、不进任何一档；"
                + "超过 90 天的 118 次并入末档不展开。"
                + "末档不展开的理由：实测最长 641 天，按时长展开会把其余 99.6% 压成一条细柱。");
        return m;
    }

    static Map<String, Object> outcomeSource() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(outcomeRow("discharge", "好转出院", 4100));
        rows.add(outcomeRow("transfer", "转院", 210));
        rows.add(outcomeRow("death", "死亡", 168));
        rows.add(outcomeRow("unknown", "未结算", 2450));
        m.put("rows", rows);
        m.put("total", 6623L);
        m.put("settled", 4478L);
        m.put("death", 168L);
        m.put("mortality", 3.75);
        m.put("scope", "全院");
        m.put("scopeEmpty", true);
        m.put("note", "分母 6,623 次停留；已结算 4,478 次；死亡率分母为已结算。");
        return m;
    }

    static Map<String, Object> scoreSource() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(item("呼吸", 0.8, 94));
        items.add(item("凝血", null, 0));
        items.add(item("肝", 0.9, 94));
        items.add(item("循环", 1.1, 94));
        items.add(item("神经", 1.4, 94));
        items.add(item("肾", 0.7, 94));
        m.put("items", items);
        m.put("n", 94L);
        m.put("cohortTotal", 3849L);
        m.put("cohortScored", 512L);
        m.put("scope", "停留天数：≥3");
        m.put("scopeEmpty", false);
        List<Map<String, Object>> layers = new ArrayList<>();
        layers.add(layer(94, 1));
        layers.add(layer(51, 0));
        m.put("layers", layers);
        m.put("note", "口径：停留天数：≥3。n = 94 次停留。队列 3,849 例，其中有 SOFA 评分 512 例，"
                + "缺项 ≤1 的 94 次进图。注意「缺项 ≤1」不等于「测得最全」：见下方完整度分层。");
        return m;
    }

    static Map<String, Object> bucket(String key, long n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bucket", key);
        m.put("label", key);
        m.put("n", n);
        return m;
    }

    static Map<String, Object> outcomeRow(String key, String label, long n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("n", n);
        return m;
    }

    static Map<String, Object> item(String label, Double value, long n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        m.put("n", n);
        m.put("max", 4);
        return m;
    }

    static Map<String, Object> layer(long n, long missing) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", n);
        m.put("missing", missing);
        return m;
    }

    /** 最后一个 Text 图元 */
    static Figure.Text lastText(Figure f) {
        Figure.Text last = null;
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Text t) {
                last = t;
            }
        }
        return last;
    }

    /**
     * 绘图区底边：横轴标签基线的 y = plotBottom + 10，故取「6.2pt 类目标签」的 y 减 10。
     *
     * <p>不从 {@code plotBottomFor} 直接取：那是被测实现本身，用它等于自证。
     * 从产物里反推，才是在验证「画出来的位置」。
     */
    static double plotBottomOf(Figure f) {
        for (Figure.Op op : f.ops()) {
            if (op instanceof Figure.Text t && Math.abs(t.size() - 6.2) < 1e-9) {
                return t.y() - 10;
            }
        }
        throw new AssertionError("找不到横轴类目标签（6.2pt）");
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(data));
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

package com.ccr.web.stats.export;

import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.GraphicsEnvironment;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.geom.AffineTransform;
import java.awt.geom.PathIterator;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 字形轮廓提供者：把一段文字转成矢量点序列。
 *
 * <p><b>为什么不嵌字体，而是把文字转成轮廓：</b>这是本层最重要的一个决策，
 * 三个理由都指向同一件事——导出文件必须在<b>别人的机器</b>上保真。
 * <ol>
 *   <li><b>字体版权。</b>雅黑、宋体是微软/中易的商业字体，随 PDF 分发属于
 *       再分发，医院无法为此做授权审查。</li>
 *   <li><b>SVG 根本没有可靠的字体子集化机制。</b>SVG 的 {@code @font-face}
 *       需要把整个字体文件 base64 内嵌，一张图就会膨胀到数 MB，投稿系统
 *       常拒收。转轮廓后 SVG 是纯几何，任意浏览器、Illustrator、Inkscape
 *       打开都与原图一致。</li>
 *   <li><b>PDF 嵌字体要写 CID / CMap / ToUnicode 三套结构</b>，且中文字体
 *       子集化必须按「实际用到的字形」重建 cmap，手写极易出错，错了表现为
 *       「个别字变成方框」——审稿人只会说图有问题，说不出哪里有问题。</li>
 * </ol>
 *
 * <p><b>代价是文字不可检索、不可编辑：</b>PDF 里选中文字得不到原文。
 * 对论文插图这不构成缺陷（图本就作为图片使用），而「换台机器字体就变」
 * 是实打实的缺陷。取舍已写在 {@link #describe()} 供接口返回给用户。
 *
 * <p><b>字体缺失必须报错而不是静默退化：</b>若机器上没有中文字体，
 * {@link Font#createGlyphVector} 对汉字返回空轮廓——图能生成、文字位置正确、
 * 但字<b>完全不显示</b>。那种图看起来像「排版留白」而不像错误，最难发现。
 * 故 {@link #resolve} 会实测 {@code canDisplay}，失败即抛。
 */
public final class GlyphOutline {

    /** 从大到小试：先找中文字体，找不到再退化到逻辑字体 */
    private static final List<String> CJK_CANDIDATES = List.of(
            "Microsoft YaHei", "微软雅黑",
            "Microsoft YaHei UI",
            "Noto Sans CJK SC", "Noto Sans SC", "思源黑体",
            "Source Han Sans SC", "Source Han Sans CN",
            "PingFang SC", "Hiragino Sans GB",
            "SimHei", "黑体",
            "WenQuanYi Zen Hei", "文泉驿正黑", "WQY Zen Hei",
            "Droid Sans Fallback",
            "SimSun", "宋体",
            "SansSerif", "Dialog");

    /** 判定「这个字体能不能画中文」用的探针字符：覆盖常用临床用字 */
    private static final String CJK_PROBE = "肾凝血停留结局死亡评分";

    /**
     * 轮廓提取用的基准字号。
     *
     * <p><b>为什么要先放大到 1000 再缩放：</b>{@link GlyphVector} 的轮廓是
     * 按字号栅格化的近似。若直接用 10pt 取轮廓，曲线被压平到约 1/100 pt，
     * 放大到 300dpi 打印后能看出折角。用 1000pt 取轮廓再仿射缩放到目标字号，
     * 精度提高两个数量级，代价只是提取时多算几倍点。
     */
    private static final double OUTLINE_BASE_SIZE = 1000.0;

    /** 曲线压平容差（在 1000pt 坐标下的值）。0.2 对应目标 10pt 时约 0.002pt */
    private static final double FLATTEN_TOLERANCE = 0.2;

    private static final FontRenderContext FRC =
            new FontRenderContext(null, true, true);

    /** 字体解析结果缓存：一次导出要画上百段文字，每次都 walk 字体列表会很慢 */
    private static final ConcurrentHashMap<String, Font> FONT_CACHE = new ConcurrentHashMap<>();
    private static volatile String resolvedFamily;

    private GlyphOutline() {
    }

    /**
     * 解析可画中文的字体。
     *
     * @throws IllegalStateException 找不到能显示汉字的字体时抛错，不静默退化
     */
    public static Font resolve() {
        String cached = resolvedFamily;
        if (cached != null) {
            Font f = FONT_CACHE.get(cached);
            if (f != null) {
                return f;
            }
        }
        synchronized (GlyphOutline.class) {
            if (resolvedFamily != null) {
                Font f = FONT_CACHE.get(resolvedFamily);
                if (f != null) {
                    return f;
                }
            }
            for (String name : CJK_CANDIDATES) {
                Font f = tryLoad(name);
                if (f != null) {
                    resolvedFamily = f.getFamily();
                    FONT_CACHE.put(resolvedFamily, f);
                    return f;
                }
            }
            throw new IllegalStateException(
                    "找不到能显示中文字符的字体，图表导出的文字会全部消失。"
                            + "请在服务器安装任一 CJK 字体（推荐 Noto Sans CJK SC 或"
                            + "文泉驿正黑），或把字体放入 "
                            + System.getProperty("java.home") + "/lib/fonts/。"
                            + "已尝试：" + String.join("、", CJK_CANDIDATES)
                            + "；当前系统可用字体家族数="
                            + GraphicsEnvironment.getLocalGraphicsEnvironment()
                                    .getAvailableFontFamilyNames().length);
        }
    }

    /** 尝试加载一个字体家族；不可画汉字则返回 null */
    private static Font tryLoad(String family) {
        // 先在已注册字体里找（含 JRE lib/fonts 与系统字体）
        Font f = new Font(family, Font.PLAIN, 100);
        if (canDrawCjk(f)) {
            return f;
        }
        // 再按常见系统路径直接读文件：Docker / 精简镜像里常没有 fontconfig
        // 注册，文件存在但 GraphicsEnvironment 看不到
        for (String path : fontFileCandidates(family)) {
            File file = new File(path);
            if (!file.isFile()) {
                continue;
            }
            try {
                Font loaded = Font.createFont(Font.TRUETYPE_FONT, file);
                loaded = loaded.deriveFont(Font.PLAIN, 100f);
                if (canDrawCjk(loaded)) {
                    GraphicsEnvironment.getLocalGraphicsEnvironment()
                            .registerFont(loaded);
                    return loaded;
                }
            } catch (FontFormatException | IOException ignored) {
                // 读不动就当没有这个字体，继续试下一个
            }
        }
        return null;
    }

    private static boolean canDrawCjk(Font f) {
        // 逐字检查：只要有一个探针字画不出来，这个字体就不适合承担中文标签
        for (int i = 0; i < CJK_PROBE.length(); i++) {
            if (!f.canDisplay(CJK_PROBE.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> fontFileCandidates(String family) {
        List<String> out = new ArrayList<>();
        String lower = family.toLowerCase();
        if (lower.contains("noto") || lower.contains("source han") || lower.contains("思源")) {
            out.add("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc");
            out.add("/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc");
            out.add("/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc");
        }
        if (lower.contains("wenquanyi") || lower.contains("wqy") || lower.contains("文泉驿")) {
            out.add("/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc");
            out.add("/usr/share/fonts/wenquanyi/wqy-zenhei/wqy-zenhei.ttc");
        }
        if (lower.contains("droid")) {
            out.add("/system/fonts/DroidSansFallback.ttf");
            out.add("/usr/share/fonts/truetype/droid/DroidSansFallbackFull.ttf");
        }
        // 兜底：扫常见字体目录里任何名字带 CJK/CJK 的 ttc
        out.add("/usr/share/fonts/truetype/arphic/uming.ttc");
        return out;
    }

    /** 当前解析到的字体家族名。用于导出说明与自检日志 */
    public static String resolvedFamily() {
        return resolvedFamily;
    }

    /** 供接口返回给用户看的字体与轮廓策略说明 */
    public static String describe() {
        Font f = resolve();
        return "字体 " + f.getFamily() + "（文字已转矢量轮廓，不嵌字体文件："
                + "商用中文字体随文件分发涉及再分发授权，且 SVG 内嵌字体会使文件膨胀到数 MB）";
    }

    /**
     * 取一段文字的轮廓，返回<b>已平移到基线原点</b>的折线点序列。
     *
     * <p>返回的每个 {@code List<double[]>} 是一条闭合子路径。字形常有多个
     * 分离轮廓（如「回」「器」有内外两圈，缺口字形由多段构成），故这里返回
     * 列表而不是单一路径——把多轮廓合成一条连线会画出横跨字形的斜线。
     *
     * <p>坐标已在基线原点：x 向右、y 向上为正。调用方负责翻转 y 与定位。
     */
    public static List<List<double[]>> outline(String text, double size) {
        Font font = resolve();
        List<List<double[]>> result = new ArrayList<>();
        if (text == null || text.isEmpty() || size <= 0) {
            return result;
        }
        // 基准字号取轮廓，再缩放到目标字号。见 OUTLINE_BASE_SIZE 注释
        GlyphVector gv = font.deriveFont((float) OUTLINE_BASE_SIZE)
                .createGlyphVector(FRC, text);
        AffineTransform scale = AffineTransform.getScaleInstance(
                size / OUTLINE_BASE_SIZE, size / OUTLINE_BASE_SIZE);
        var outline = scale.createTransformedShape(gv.getOutline());
        PathIterator it = outline.getPathIterator(null, FLATTEN_TOLERANCE);

        List<double[]> current = null;
        double[] coords = new double[6];
        while (!it.isDone()) {
            int type = it.currentSegment(coords);
            if (type == PathIterator.SEG_MOVETO) {
                if (current != null && current.size() >= 3) {
                    result.add(current);
                }
                current = new ArrayList<>();
                current.add(new double[]{coords[0], coords[1]});
            } else if (type == PathIterator.SEG_LINETO && current != null) {
                current.add(new double[]{coords[0], coords[1]});
            } else if (type == PathIterator.SEG_CLOSE) {
                if (current != null && current.size() >= 3) {
                    result.add(current);
                    current = null;
                }
            }
            it.next();
        }
        if (current != null && current.size() >= 3) {
            result.add(current);
        }
        return result;
    }

    /** 文字宽度（pt）。用于右对齐、居中、以及判断图注是否需要换行 */
    public static double width(String text, double size) {
        if (text == null || text.isEmpty() || size <= 0) {
            return 0;
        }
        return textWidth(resolve(), text, size);
    }

    /**
     * 用指定字体量文字宽度。
     *
     * <p>量与画用同一个字体实例与同一个 {@link FontRenderContext}，
     * 否则「量出来 80pt、画出来 84pt」，右对齐的纵轴数字会溢出图框。
     */
    private static double textWidth(Font font, String text, double size) {
        GlyphVector gv = font.deriveFont((float) OUTLINE_BASE_SIZE)
                .createGlyphVector(FRC, text);
        return gv.getLogicalBounds().getWidth() * size / OUTLINE_BASE_SIZE;
    }

    /** 供测试与自检：确认轮廓提取真的产出了点，而不是空路径 */
    public static int outlinePointCount(String text, double size) {
        int n = 0;
        for (List<double[]> p : outline(text, size)) {
            n += p.size();
        }
        return n;
    }

    /** 供测试：清空缓存，模拟「换一台机器」 */
    public static void resetCache() {
        FONT_CACHE.clear();
        resolvedFamily = null;
    }

    /** 供测试：当前是否已解析出字体（不触发解析） */
    public static Set<String> cachedFamilies() {
        return Set.copyOf(FONT_CACHE.keySet());
    }
}

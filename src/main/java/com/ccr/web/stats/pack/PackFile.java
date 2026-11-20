package com.ccr.web.stats.pack;

import java.util.List;
import java.util.Objects;

/**
 * 出包的单件产物（T7.2a）。
 *
 * @param path     包内相对路径，如 {@code figures/los.png}。**必须用 {@code /} 分隔**：
 *                 ZIP entry 名是协议字段，用平台分隔符会让 Windows 上打出的包
 *                 在接收方的 {@code sha256sum -c} 里全部对不上
 * @param kind     来源类型，决定它属于「复用/新建/日志/校验清单」哪一类
 * @param verified 是否进 {@code SHA256SUMS.txt} 并参与 {@code pack_fingerprint}。
 *                 **与被校验清单一一对应**：22 件为 true，{@code PACK-LOG.txt}
 *                 与 {@code SHA256SUMS.txt} 为 false（后者校验自身无意义，前者每次不同）
 * @param bytes    产物字节。**只在内存里流转**：失败时磁盘上不留任何半成品，
 *                 避免出现「解压报文件损坏」的半截 ZIP
 */
public record PackFile(String path, Kind kind, boolean verified, byte[] bytes) {

    /**
     * 包内被校验文件总数（PRD §3.1 / §7.3：{@code verified==true} 恒为 22 件）。
     *
     * <p><b>为什么这个数写死而不是数一遍：</b>它是 PRD 的硬验收项
     * （{@code SHA256SUMS.txt} 覆盖 22 个文件）。数出来的值只能证明
     * 「当前实现产生了多少件」，不能证明「是否漏了一件」——
     * 而漏一件正是本包最危险的失败模式：清单里也没提，接收方以为拿到了完整的包。
     */
    public static final int VERIFIED_TOTAL = 22;

    /** 包内文件总数（PRD §7.3：24 = 22 被校验 + PACK-LOG.txt + SHA256SUMS.txt） */
    public static final int FILE_TOTAL = 24;

    /**
     * 每张附加图件产出的格式数（png / svg / pdf / csv）。
     *
     * <p>写成常量而不是散在算式里：件数的动态部分只有一个乘数来源，
     * 将来若把某种格式加进包里，只需改这一处。
     */
    public static final int EXTRA_FIGURE_FORMATS = 4;

    /**
     * 含 {@code extraFigures} 张附加图时的被校验件数。
     *
     * <p><b>为什么是方法而不是在构建器里写 {@code VERIFIED_TOTAL + 4 * N}：</b>
     * 那样等于把「基础件数」这件事表达了两遍，而「24 只能有一个真相来源」的纪律
     * 要求所有派生值都从这两个基础常量出发。本方法是唯一允许做加法的入口。
     *
     * <p>{@code 0} 时逐字节退化为 {@link #VERIFIED_TOTAL}——这是「无附加图=24 件」
     * 这条硬回归约束的算术表达。
     */
    public static int verifiedTotalWith(int extraFigures) {
        if (extraFigures < 0) {
            throw new IllegalArgumentException("附加图件数不能为负：" + extraFigures);
        }
        return VERIFIED_TOTAL + EXTRA_FIGURE_FORMATS * extraFigures;
    }

    /** 含 {@code extraFigures} 张附加图时的包内总件数；基础值只有 {@link #FILE_TOTAL} 一处 */
    public static int fileTotalWith(int extraFigures) {
        if (extraFigures < 0) {
            throw new IllegalArgumentException("附加图件数不能为负：" + extraFigures);
        }
        return FILE_TOTAL + EXTRA_FIGURE_FORMATS * extraFigures;
    }

    public PackFile {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("PackFile.path 不能为空：空路径的 ZIP entry 无法被解压");
        }
        // 路径分隔符必须是 /。写成 \ 时在 Linux 上会被当成文件名字符，
        // 解压出来是一个名字里带反斜杠的单文件，而 sha256sum -c 按 / 找文件必然找不到。
        if (path.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("PackFile.path 必须用 / 分隔，不得出现反斜杠: " + path);
        }
        // 目录穿越：包是发给外部机构的，entry 名里带 .. 会让解压方写到目标目录之外
        if (path.startsWith("/") || path.contains("../")) {
            throw new IllegalArgumentException("PackFile.path 不得为绝对路径或含 ..: " + path);
        }
        kind = kind == null ? Kind.GENERATED : kind;
        bytes = bytes == null ? new byte[0] : bytes;
    }

    /**
     * 产物来源。
     *
     * <p><b>为什么用四类而不是一个「是否生成」的布尔：</b>这四类的处置规则
     * 各不相同，且差别不是措辞而是行为——
     * <ul>
     *   <li>{@code REUSED}：既有导出路径已经产出过的字节（三张图的 12 件）。
     *       它们必须与页面导出<b>逐字节相同</b>，否则「包里的图与页面上看到的图」
     *       就是两张图，而研究者会以为只是「导出参数不同」。</li>
     *   <li>{@code GENERATED}：包内新建序列化（表 1、字典、INDEX.md 等）。
     *       它们的确定性由序列化代码本身保证，不依赖既有渲染后端。</li>
     *   <li>{@code LOG}：包内唯一含「时间 + 人」的文件。它<b>必然每次不同</b>，
     *       故既不进校验清单也不进指纹——放进去等于让「两次出包逐字节相同」
     *       这条验收永远不成立。</li>
     *   <li>{@code CHECKSUM}：校验清单自身。若它进自己的覆盖范围就是自指环。</li>
     * </ul>
     */
    public enum Kind {
        /** 复用既有导出实现产出的字节（三张图 × 四格式） */
        REUSED,
        /** 包内新建序列化（表 1、字典、索引、配置、校验报告） */
        GENERATED,
        /** 记录本次外发的人与时间，每次出包必然不同 */
        LOG,
        /** 校验清单（SHA256SUMS.txt） */
        CHECKSUM
    }

    /** 字节数。列表接口与 {@code INDEX.md} 对照表都读它，避免两处各算一遍 */
    public int byteSize() {
        return bytes.length;
    }

    /**
     * 两次出包之间该件是否必须逐字节相同。
     *
     * <p><b>为什么单独提供这个方法：</b>两次出包的可比范围只有
     * {@code verified == true} 的 22 件。拿 {@code PACK-LOG.txt} 去比对字节，
     * 测出来的永远是「不相同」，于是真正该被发现的差异会被这条噪声淹掉。
     */
    public boolean stableAcrossRuns() {
        return verified;
    }

    /**
     * 算出「预期清单里缺了哪几个具体路径」。
     *
     * <p><b>为什么返回路径列表而不是一个布尔或一个数字：</b>PRD §7.1 第 8 条要求
     * 拒绝时报文<b>列出缺哪几个具体文件</b>（如 {@code 缺失：figures/los.png、
     * dictionary/variable-dictionary.csv}）。只写「有一个文件失败」等于让用户
     * 自己去猜，而猜不出来的用户会反复重试同一操作。
     *
     * @param built    已产出的产物
     * @param expected 预期路径清单（按包内目录树顺序）
     * @return 缺失的路径；空列表表示齐备
     */
    public static List<String> missingPaths(List<PackFile> built, List<String> expected) {
        if (expected == null || expected.isEmpty()) {
            return List.of();
        }
        List<String> present = built == null ? List.of()
                : built.stream().map(PackFile::path).filter(Objects::nonNull).toList();
        return expected.stream().filter(p -> !present.contains(p)).toList();
    }
}

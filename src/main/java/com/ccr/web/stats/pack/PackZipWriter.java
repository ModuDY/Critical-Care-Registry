package com.ccr.web.stats.pack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 把 24 件产物打成 ZIP（T7.2c）。
 *
 * <p><b>三个设计点，每一条都对应一种「看起来正常但不可用」的失败形态：</b>
 * <ol>
 *   <li><b>每个 entry 一律 {@code setTime(0)}。</b>ZIP 本地头里每个 entry 自带 mtime，
 *       不设就是「现在」。于是「两次出包 22 件逐字节相同」这条验收里，
 *       可变的部分从 1 处（{@code PACK-LOG.txt}）扩到 24 处——
 *       而「解压后逐文件比对」正是接收方唯一能自己做的复核手段。
 *       更隐蔽的是：解压后<b>文件内容</b>确实逐字节相同，只有 ZIP 里的元数据不同，
 *       所以 {@code sha256sum -c} 全 OK，只有把两个 ZIP 的 entry 元数据并排看才发现。
 *       {@code setTime(0)} 的取值本身不重要（1970 或 1980 都由 ZIP 规范映射），
 *       重要的是它<b>恒定</b>；Java 的 {@code ZipEntry} 在 DOS 时间下把 0 落成
 *       1980-01-01，这是 {@code ZipInputStream} 读回 {@code getTime()==0} 的原因
 *       （见 {@code PackDeterminismGuardTest} 的断言）。</li>
 *   <li><b>写进内存 {@code byte[]}，不直接落盘。</b>失败时磁盘上不留半成品。
 *       落盘再写的形态是「写了一半报错」，而那个半截 ZIP 文件名看起来完全正常
 *       （扩展名对、大小非零），用户会把它发出去，接收方解压得到「文件已损坏」。</li>
 *   <li><b>entry 名一律用 {@code /}</b>。这条已由 {@link PackFile} 的构造器强制
 *       （见那里的注释），本类不再检查——重复的校验只会掩盖「其中一处被误删」。</li>
 * </ol>
 *
 * <p><b>为什么不设压缩级别：</b>{@link ZipOutputStream} 的默认级别是
 * {@code DEFLATED} + 默认级别，对同一份输入是确定的。显式设级别会引入
 * 「JDK 版本改了默认值」的隐性依赖，而不设则沿用 JDK 自己的默认——
 * 后者在同一个 JDK 内恒定，跨 JDK 变化时 {@code pack_fingerprint} 仍不变
 * （它算的是文件字节，不是 ZIP 字节）。这正是把 {@code pack_fingerprint}
 * 定义在「文件级」而不是「ZIP 级」的收益。
 */
public final class PackZipWriter {

    /**
     * ZIP 大小上限（50 MB）。超限拒绝并给实际字节数。
     *
     * <p><b>为什么需要上限：</b>本包 24 件里 3 张 PNG 在 300dpi 下各约 0.3–1 MB，
     * 正常总量在个位数 MB。超过 50 MB 只有两种成因：某件产物异常膨胀
     * （如流程图框数异常导致 PNG 高度失控），或有人往包里塞了别的东西。
     * 两种都必须是显式失败——而「写出去再说」会让接收方收到一个下不动的附件，
     * 且没有人知道它是怎么变大的。
     */
    public static final long MAX_BYTES = 50L * 1024 * 1024;

    private PackZipWriter() {
    }

    /**
     * 打包。
     *
     * @param files 已产出的产物，顺序即 entry 顺序。<b>调用方负责顺序</b>
     *              （依赖顺序见 {@link PackBuilder}），本类不重排：
     *              重排会让「按代码里的先后列出 24 件」这条交付要求失去与实现的对应
     * @return ZIP 字节
     * @throws PackBuildException 写入失败，或总量超限
     */
    public static byte[] write(List<PackFile> files) {
        if (files == null || files.isEmpty()) {
            throw new PackBuildException("zip:empty", "没有可打包的文件：空 ZIP 解压后是空目录，"
                    + "接收方会以为包已损坏。", null);
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024 * 1024);
        try (ZipOutputStream zip = new ZipOutputStream(buf)) {
            List<String> seen = new ArrayList<>();
            for (PackFile f : files) {
                // 同名 entry 在 ZIP 里允许（后一个覆盖前一个），于是「24 件」在
                // 解压后可能只剩 23 个文件，而条目数仍是 24。这个失败形态下
                // 清单与校验值都能通过（覆盖范围也是 24 条），只有数文件时才露。
                // 故在写入侧就拒绝重名，而不是靠事后数
                if (seen.contains(f.path())) {
                    throw new PackBuildException("zip:duplicate",
                            "包内路径重复：「" + f.path() + "」。同名的两个 entry 解压后只剩一个文件，"
                                    + "而条目数仍是 24——清单与校验值都会通过，只有实际文件数少了一件。",
                            null);
                }
                seen.add(f.path());

                ZipEntry e = new ZipEntry(f.path());
                // 【恒定时间戳】理由见类注释第 1 条。setTime 用 0 而不是某个业务时间
                e.setTime(0L);
                // 不设 size / compressedSize：让 ZipOutputStream 自己算（流式写入）。
                // 设了 size 就必须同时设压缩后大小，否则抛出「invalid entry size」
                zip.putNextEntry(e);
                zip.write(f.bytes());
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new PackBuildException("zip", "打包失败：" + e.getMessage(), e);
        }

        byte[] out = buf.toByteArray();
        if (out.length > MAX_BYTES) {
            throw new PackBuildException("zip:size",
                    "包体积 " + out.length + " 字节超过上限 " + MAX_BYTES
                            + " 字节。正常 24 件应在个位数 MB——超限通常意味着"
                            + "某件产物异常膨胀（如流程图框数导致 PNG 高度失控），"
                            + "须查明是哪一件，而不是放宽上限。", null);
        }
        return out;
    }

    /**
     * 打包后的字节数。给编排层写 {@code research_export.file_size} 用。
     *
     * <p>单独提供而不是让调用方 {@code write(...).length}：那样每处调用都可能
     * 先拿字节再取长度，而其中一处迟早会忘记录大小。
     */
    public static int sizeOf(byte[] zip) {
        return zip == null ? 0 : zip.length;
    }
}

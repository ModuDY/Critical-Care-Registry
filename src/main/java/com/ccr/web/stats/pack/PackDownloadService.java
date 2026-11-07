package com.ccr.web.stats.pack;

import com.ccr.web.stats.pack.PackTaskStore.PackTaskRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 包文件的取用：<b>先在磁盘上找，找不到就按登记时的条件重新算一份</b>。
 *
 * <p><b>为什么不能只有「磁盘」一条路：</b>存放目录会被清理（运维按保留期删、
 * 容器重建、换机器）。磁盘未命中就报错的话，历史包会永久不可下载——
 * 而用户论文里引用的正是那个 {@code pack_id}。这比「下载慢几十秒」严重得多。
 *
 * <p><b>为什么也不能「一律重算」：</b>每次下载都跑一次全量取数不现实；
 * 更重要的是，重算得到的是<b>今天的数据</b>，与当初那份包可能已不是同一批人。
 * 磁盘上的字节是唯一能证明「当初给出去的是这一份」的东西，命中时绝不该重算。
 *
 * <h2>重建时必须校验 {@code pack_id} —— 这是「同一份包」唯一可验证的判据</h2>
 *
 * <p>{@code pack_id} 由包内 21 件内容文件的哈希派生（{@code pk} + 前 12 位），
 * 不含时间、不含人名。于是：
 * <ul>
 *   <li><b>相同</b> → 重建出来的 24 件与当初逐字节一致（唯一天然不同的是包内日志，
 *       它被排除在指纹之外）。交出去是对的。</li>
 *   <li><b>不同</b> → 数据已经变了（数据集被重建、补了数据、重跑了派生层）。
 *       <b>必须拒绝</b>：把新包当作旧包交出去，等于给两份不同材料用同一个名字。
 *       而用户会拿它去替换论文里已引用的旧包——两份包的表格数字不一致，
 *       且任何人看不出哪份是哪份。</li>
 * </ul>
 *
 * <p>判据只能是 {@code pack_id}，不能是「文件名」或「任务 id」：后两者在重建时
 * 必然相同，因而<b>永远验证不出数据已变</b>。也不能只比 {@code compute_fingerprint}：
 * 它只反映「算的是同一件事」，条件不变而数据分布变了时它可能不变。
 */
@Service
public class PackDownloadService {

    private static final Logger log = LoggerFactory.getLogger(PackDownloadService.class);

    /**
     * 重建得到的包与任务记录不是同一份。
     *
     * <p><b>为什么单独一个异常、不复用 {@link PackRefused}：</b>这不是「不该出包」
     * （那份包当初是合格的），而是「你现在要的这一份已经不存在了」。
     * 两者的用户动作完全不同：前者要改条件，后者要么接受「这是新包」、
     * 要么找回旧文件。混成一个就只能给出一句笼统的拒绝。
     */
    public static class StaleException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String expectedPackId;
        private final String actualPackId;

        public StaleException(String expectedPackId, String actualPackId) {
            super("磁盘上已没有这份包，按登记条件重新计算得到的却是另一份："
                    + "记录中的包标识是 " + text(expectedPackId) + "，重算得到 "
                    + text(actualPackId) + "。这说明数据集在出包之后被重建或补过数据，"
                    + "旧包无法复现。两份包的数字不得混用——若论文已引用旧包，"
                    + "请找回当初下载的文件；若要继续用当前数据，请重新出包（会得到新的批次号）。");
            this.expectedPackId = expectedPackId;
            this.actualPackId = actualPackId;
        }

        public String expectedPackId() {
            return expectedPackId;
        }

        public String actualPackId() {
            return actualPackId;
        }

        private static String text(String s) {
            return s == null || s.isBlank() ? "(未记录)" : s;
        }
    }

    /**
     * 一次下载的来源。
     *
     * <p><b>为什么把来源显式返回、并要求写进响应头：</b>「磁盘上那份」与
     * 「刚重算的那份」对用户的意义不同——前者是当初发出去的字节，
     * 后者是今天复现的字节（虽有 {@code pack_id} 佐证，但用户有权知道）。
     * 只给字节不给来源，接收方会以为两者随时等价。
     */
    public record Served(byte[] bytes, String source, String packId) {

        /** 磁盘命中：与当初外发的字节完全相同 */
        public static final String DISK = "disk";

        /** 重算产出：{@code pack_id} 与记录一致，故内容也应逐字节一致 */
        public static final String REGENERATED = "regenerated";
    }

    /**
     * 包内单件的清单行。<b>只含元数据，不含内容</b>：用户要核对的是
     * 「我手里这份文件的第 5 件是不是这一件」，整包下载走另一个端点。
     */
    public record FileLine(String path, long bytes, String sha256, boolean verified) {
    }

    /**
     * 清单结果。
     *
     * @param source {@link Served#DISK} 或 {@link Served#REGENERATED}
     * @param files  24 行
     */
    public record Listing(String source, List<FileLine> files) {
    }

    private final PackService service;
    private final PackAuditWriter audit;

    public PackDownloadService(PackService service, PackAuditWriter audit) {
        this.service = service;
        this.audit = audit;
    }

    /**
     * 磁盘命中就读磁盘；未命中返回空，由控制器回 410 并给重生成入口。
     *
     * <p><b>为什么不在这里直接重算：</b>重算要跑一次全量取数，耗时几十秒。
     * 下载是用户点一下就期待开始的浏览器动作，把几十秒挂在同步响应上会让
     * 浏览器或反向代理超时，而超时之后用户不知道那次重算到底有没有发生。
     */
    public Optional<Served> openDisk(PackTaskRow row) {
        Optional<Path> path = service.zipPathOf(row);
        if (path.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Served(Files.readAllBytes(path.get()),
                    Served.DISK, row.packId()));
        } catch (IOException e) {
            // 文件在但读不出来（权限、被占用、同时被清理）。按未命中处理：
            // 重算仍能给出可用的包，而报 500 会让用户以为系统坏了
            log.warn("读取包文件失败（任务 {}，路径 {}）：{}", row.taskId(), path.get(), e.toString());
            return Optional.empty();
        }
    }

    /**
     * 包内 24 件清单。
     *
     * <p><b>为什么两种来源必须给出同一种形态：</b>磁盘命中时从 ZIP 里解出清单
     * （比重新取数快两个数量级），未命中时只能重算。若两边形态不同，
     * 用户在「文件还在」与「文件被清理」两种时刻会看到两种表格，
     * 于是以为包的结构变了。
     *
     * <p>磁盘未命中会走一次全量重算（几十秒），且同样校验 {@code pack_id}——
     * 列清单时也必须确认「列的这一份就是记录里的那一份」，否则清单描述的是
     * 另一份包。
     */
    public Listing listing(PackTaskRow row) throws IOException {
        Optional<byte[]> disk = readDisk(row);
        if (disk.isPresent()) {
            List<FileLine> files = new ArrayList<>();
            for (Entry e : unzip(disk.get())) {
                files.add(new FileLine(e.path(), e.bytes().length,
                        PackTextWriter.sha256Hex(e.bytes()),
                        !PackBuilder.UNVERIFIED_PATHS.contains(e.path())));
            }
            return new Listing(Served.DISK, List.copyOf(files));
        }
        PackBuilder.Built built = rebuildChecked(row);
        List<FileLine> files = new ArrayList<>();
        for (PackFile f : built.files()) {
            files.add(new FileLine(f.path(), f.byteSize(),
                    PackTextWriter.sha256Hex(f.bytes()), f.verified()));
        }
        return new Listing(Served.REGENERATED, List.copyOf(files));
    }

    /**
     * 按登记条件重算一份包，校验身份后落盘，并写一行审计。
     *
     * <p>耗时几十秒（全量取数 + 组装 24 件）。
     *
     * @throws StaleException     重算得到的 {@code pack_id} 与记录不一致（数据已变）
     * @throws PackRefused        登记条件已不可解析，或数据集已不可用
     * @throws PackBuildException 取数或组装失败（技术失败，可重试）
     */
    public Served regenerate(PackTaskRow row) {
        String computedAt = PackAuditWriter.nowText();
        PackBuilder.Built built = rebuildChecked(row);
        String packId = built.packId();

        byte[] zip = service.zipOf(built);
        Path path = service.writeZip(row.taskId(), packId, zip);

        // 审计追加一行，说明这是重算：审计只增不删，两次记录并排存在才说得清经过
        PackSpec spec = PackService.specOf(row);
        service.writeAudit(row, spec, built, null, zip.length, computedAt,
                "重新生成（磁盘上已无原文件）");

        log.info("任务 {} 已按登记条件重算并落盘（包 {}，{} 字节，路径 {}）",
                row.taskId(), packId, zip.length, path);
        return new Served(zip, Served.REGENERATED, packId);
    }

    /**
     * 重算并校验身份。<b>不一致就不返回任何东西</b>——这是本类唯一的关键判据。
     *
     * <p>不一致时不落盘、不写审计：落盘会让下一轮下载在磁盘上命中一个
     * 「名字是旧包、内容是今天的数据」的文件，而那时这次校验根本不会再跑一遍。
     */
    public PackBuilder.Built rebuildChecked(PackTaskRow row) {
        String expected = row.packId();
        PackBuilder.Built built = service.rebuild(row, PackAuditWriter.nowText());
        String actual = built.packId();
        if (expected != null && !expected.isBlank() && !expected.equals(actual)) {
            log.warn("任务 {} 重算得到的包标识与记录不一致（记录 {}，重算 {}）",
                    row.taskId(), expected, actual);
            throw new StaleException(expected, actual);
        }
        return built;
    }

    // ---------------------------------------------------------------- 内部

    private Optional<byte[]> readDisk(PackTaskRow row) {
        Optional<Path> p = service.zipPathOf(row);
        if (p.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(p.get()));
        } catch (IOException e) {
            log.warn("读取包文件失败（任务 {}）：{}", row.taskId(), e.toString());
            return Optional.empty();
        }
    }

    /** ZIP 内的一件：路径 + 字节。字节数取实际读出的长度，不取 entry 声明的值 */
    private record Entry(String path, byte[] bytes) {
    }

    /**
     * 解开 ZIP 的内存形态。
     *
     * <p><b>为什么不直接读 {@code entry.getSize()}：</b>流式写出的 ZIP 里该字段
     * 可能是 -1（未记录）。读声明的值会得到「清单说 0 字节、解压出来非空」的矛盾，
     * 而这种矛盾会让人以为包坏了。
     */
    private static List<Entry> unzip(byte[] zip) throws IOException {
        List<Entry> out = new ArrayList<>();
        try (InputStream in = new java.io.ByteArrayInputStream(zip);
             ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = zin.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                out.add(new Entry(e.getName(), buf.toByteArray()));
            }
        }
        return out;
    }
}

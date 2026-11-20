package com.ccr.web.stats.pack;

import com.ccr.web.stats.export.ChartExportService;
import com.ccr.web.stats.export.ChartFigure;
import com.ccr.web.stats.export.PdfBackend;
import com.ccr.web.stats.export.PngBackend;
import com.ccr.web.stats.export.SvgBackend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 24 件产物的组装（T7.2c）。
 *
 * <p><b>本类不取数。</b>构造参数里没有任何 {@code Service}：它只拿一个
 * {@link PackSnapshot}（checking 与 building 传的<b>同一个引用</b>）、
 * 一份从该快照派生的 {@link PackMeasures}、本次任务自己算出的
 * {@link ConsistencyItem} 列表，以及三张图的 {@code Built}。
 * 于是「不得中途重取数」不是注释约定，而是编译期保证——这条纪律的失效形态
 * （包内前一半文件按旧值、后一半按新值）比跨组不一致更难发现，
 * 因为两者都在包里且没有区分标记。
 *
 * <p><b>为什么一致性记录收 {@code List<ConsistencyItem>} 而不是
 * {@code PrecheckResult}：</b>预检与生成之间隔着用户读差异表、改分组、犹豫的几分钟，
 * 期间可能有人重建数据集或补数据。拿旧的预检结果进包，等于把
 * 「N 个数字算两次都对、但两次不同」——本包唯一不能接受的形态——反向实现。
 * 故包内每一行都必须来自<b>同一次取数</b>（同一个快照引用）。
 * {@code PrecheckResult} 的去处是端点响应与页面诊断，不进包内文件。
 * 由此得到的结构性好处：校验记录里说 6,623、图里也是 6,623，
 * 不是运气，是同一个 {@code PackSnapshot} 对象。
 *
 * <h2>三个身份，三处去处，不得混用</h2>
 * <table>
 *   <tr><th>值</th><th>怎么算</th><th>去哪</th></tr>
 *   <tr><td>{@code compute_fingerprint}</td>
 *       <td><b>不由本类算</b>，取 {@code snapshot.computeFingerprint()}
 *           （由 {@code PackConsistencyChecker.fingerprintOf} 算）</td>
 *       <td>前 16 位进 22 个被校验文件；完整值进 {@code INDEX.md} 与
 *           {@code analysis-config.json}</td></tr>
 *   <tr><td>{@code pack_fingerprint}</td>
 *       <td>SHA-256 over <b>21</b> 个 {@code path:hash}（22 被校验 − {@code INDEX.md}），
 *           按 path 字典序串接</td>
 *       <td><b>只进</b> {@code SHA256SUMS.txt} 首行注释</td></tr>
 *   <tr><td>{@code pack_id}</td>
 *       <td>{@code "pk" + pack_fingerprint.substring(0,12)}</td>
 *       <td><b>只进</b> {@code PACK-LOG.txt}（与库表）。<b>不进那 22 件，
 *           也不进 {@code SHA256SUMS.txt} 正文</b></td></tr>
 * </table>
 *
 * <p><b>为什么 {@code pack_fingerprint} 排除 {@code INDEX.md}：</b>
 * {@code INDEX.md} 的对照表要列其余文件的 SHA-256，若它又进 {@code pack_fingerprint}，
 * 就是 {@code INDEX.md → hash → pack_fingerprint → pack_id → PACK-LOG}
 * 与 {@code INDEX.md} 之间成环。按「谁依赖谁」切断：{@code INDEX.md} 是最下游
 * （依赖所有人），故被排除。<b>点算得 21 = 22 − 1</b>——
 * {@code PACK-LOG.txt} 与 {@code SHA256SUMS.txt} 本就不在那 22 之内，二者已先被排除。
 * <b>不要写成 20</b>：把 {@code SHA256SUMS.txt} 再减一次等于把它在 22 里算了两次，
 * 会漏掉 {@code manifest.csv}，而 {@code manifest.csv} 承载证据项、必须被覆盖。
 *
 * <p><b>为什么 {@code pack_id} 不取 {@code compute_fingerprint} 前 12 位：</b>
 * 那样它只反映「算的是同一件事」，两次出包只要有一个人名/时间不同就仍是两个
 * {@code pack_id}，「同名即同一快照」这条要建立的直觉在 {@code pack_id} 层失效。
 * 取 {@code pack_fingerprint} 后，同快照两次出包 {@code pack_id} 相同、
 * 内容逐字节相同（{@code PACK-LOG.txt} 除外）。而它<b>依然不是时间函数</b>：
 * 只由文件内容决定。
 */
public class PackBuilder {

    /** 包内文件总数。**不另写数字**：唯一真相来源在 {@link PackFile} */
    public static final int TOTAL_FILES = PackFile.FILE_TOTAL;

    /** 被校验文件数（22）。同上，不另写数字 */
    public static final int VERIFIED_FILES = PackFile.VERIFIED_TOTAL;

    /**
     * {@code pack_fingerprint} 覆盖的文件数（21 = 22 被校验 − {@code INDEX.md}）。
     *
     * <p>以 {@link #VERIFIED_FILES} 减去 1 表达，而不是写死 21：
     * 写死时「改了被校验清单但忘改这里」不会有任何症状，
     * 而症状本身是「21 项 vs 22 项」这种只有数一遍才发现的偏差。
     */
    public static final int FINGERPRINT_COVERED = VERIFIED_FILES - 1;

    /**
     * 含 {@code extraFigures} 张附加图时 {@code pack_fingerprint} 覆盖的件数。
     * 仍以被校验件数减 1 表达，不写死 21+N——基础数只有一个真相来源。
     */
    public static int fingerprintCoveredWith(int extraFigures) {
        return PackFile.verifiedTotalWith(extraFigures) - 1;
    }

    /** {@code INDEX.md} 抬头与 {@code PACK-LOG} 里指纹的截取长度（进 22 件的那个是 16） */
    public static final int STAMP_CHARS = 16;

    /** {@code pack_id} 里取自 {@code pack_fingerprint} 的字符数 */
    public static final int PACK_ID_CHARS = 12;

    /** {@code pack_id} 前缀。让它在界面与日志里一眼可辨，不与 {@code export_code} 混 */
    public static final String PACK_ID_PREFIX = "pk";

    // ---------------------------------------------------------------- 路径常量
    // 逐字照 PRD §3.1。写成常量而不是散在方法里：路径是协议字段，
    // 拼错一个字（如 strobe 写成 strobes）会让 sha256sum -c 找不到文件，
    // 而错误信息只说「No such file」，不指出是包内哪一处生成错了

    public static final String P_INDEX = "INDEX.md";
    public static final String P_MANIFEST = "manifest.csv";
    public static final String P_CONFIG = "analysis-config.json";
    public static final String P_CONSISTENCY = "consistency-check.csv";
    public static final String P_STROBE_CSV = "strobe/strobe-flow.csv";
    public static final String P_STROBE_SVG = "strobe/strobe-flow.svg";
    public static final String P_STROBE_PNG = "strobe/strobe-flow.png";
    public static final String P_TABLE1_CSV = "table1/table1.csv";
    public static final String P_TABLE1_MD = "table1/table1.md";
    public static final String P_DICT = "dictionary/variable-dictionary.csv";
    public static final String P_LOG = "PACK-LOG.txt";
    public static final String P_SUMS = "SHA256SUMS.txt";

    /**
     * 被校验 22 件的完整清单，<b>顺序即组装顺序</b>（前 21 件内容文件 + {@code INDEX.md}）。
     *
     * <p><b>为什么这份清单必须存在且必须写全：</b>
     * 它是 {@link PackFile#missingPaths} 的比对基准，也是「漏一件」的唯一检出手段。
     * 漏一件的失败模式是：包里 23 个文件、{@code SHA256SUMS.txt} 覆盖 21 行、
     * 清单里也没提漏了什么——接收方以为拿到了完整的包。
     * 那比报错危险得多，因为它不会引发任何追问。
     */
    public static final List<String> VERIFIED_PATHS = List.of(
            P_MANIFEST,
            P_CONFIG,
            P_CONSISTENCY,
            P_STROBE_CSV,
            P_STROBE_SVG,
            P_STROBE_PNG,
            P_TABLE1_CSV,
            P_TABLE1_MD,
            "figures/los.png",
            "figures/los.svg",
            "figures/los.pdf",
            "figures/los-data.csv",
            "figures/outcome.png",
            "figures/outcome.svg",
            "figures/outcome.pdf",
            "figures/outcome-data.csv",
            "figures/score.png",
            "figures/score.svg",
            "figures/score.pdf",
            "figures/score-data.csv",
            P_DICT,
            P_INDEX);

    /**
     * 不校验的 2 件。
     *
     * <p><b>这份清单只用于「件数是否齐备」的比对，不代表组装顺序。</b>
     * 组装时 {@code SHA256SUMS.txt} 必须先于 {@code PACK-LOG.txt}（见 build 的顺序说明：
     * PACK-LOG 要写 {@code pack_id}，而它从 {@code pack_fingerprint} 派生）。
     * 两件事分开写，是因为混在一起后必然有人按清单顺序去排组装，而那样算不出 pack_id。
     */
    public static final List<String> UNVERIFIED_PATHS = List.of(P_SUMS, P_LOG);

    /**
     * 含附加图时的被校验路径清单，**顺序即组装顺序**。
     *
     * <p>附加图插在三张固定图之后、变量字典之前，与 {@code appendExtraFigures} 的
     * 调用位置一致——「清单顺序即组装顺序」这句话在两种包形态下都成立。
     * 基础清单仍只有 {@link #VERIFIED_PATHS} 一处。
     */
    public static List<String> verifiedPathsWith(List<PackSpec.ExtraFigureSpec> extras) {
        if (extras == null || extras.isEmpty()) {
            return VERIFIED_PATHS;
        }
        List<String> paths = new ArrayList<>(VERIFIED_PATHS);
        int dictAt = paths.indexOf(P_DICT);
        paths.addAll(dictAt < 0 ? paths.size() : dictAt, PackExtraFigures.allPaths(extras));
        return List.copyOf(paths);
    }

    /** 含附加图时的全部路径（先被校验，后两件不校验） */
    public static List<String> allPathsWith(List<PackSpec.ExtraFigureSpec> extras) {
        List<String> all = new ArrayList<>(verifiedPathsWith(extras));
        all.addAll(UNVERIFIED_PATHS);
        return List.copyOf(all);
    }

    /** 全部 24 件的路径（顺序：先 22 件被校验，后 2 件不校验） */
    public static List<String> allPaths() {
        return allPathsWith(List.of());
    }

    // ---------------------------------------------------------------- 依赖

    /**
     * {@code manifest.csv} 的行来源。
     *
     * <p><b>为什么是函数式接口而不是注入 {@code ExportService}：</b>
     * {@code manifestRows} 内部要连库（{@code manifest.load()}）。注入整个服务
     * 等于给本类一个取数能力，而「builder 不取数」是本特性的结构性保证
     * （见 {@link PackSnapshot} 类注释第 21 行）。用一个只有一行签名的函数，
     * 依赖面收窄到「给一段标签/值」，而测试传固定行即可，不必构造
     * {@code ExportService} 的三层依赖（registry / props / manifest）。
     */
    @FunctionalInterface
    public interface ManifestRowsProvider {
        List<String[]> rows(String datasetCode);
    }

    /**
     * 零取数重排版：把一份<b>已取数</b>的图带上述标再画一次。
     *
     * <p><b>为什么这件事不能留给编排层「记得去做」：</b>包内 12 件图件与它们的
     * 绘图数据表都必须带 {@code compute_fingerprint} 前 16 位（PRD §9.3 C11）。
     * 若靠编排层每次自己记得调 {@code restamp}，那么「漏调」的失败形态是
     * <b>包完全合格、{@code SHA256SUMS.txt} 逐行通过、只是 12 件图没有身份</b>——
     * 而 {@code los.png} 会被贴进 PPT、{@code los-data.csv} 会被贴进 R，
     * 脱离之后两份同 {@code dataset_code} 不同时刻的图在邮箱里就无法分辨。
     * 把它做成构造参数，本类就<b>无法在不重排版的情况下出包</b>。
     *
     * <p><b>为什么用函数式接口而不是注入 {@link ChartExportService}：</b>
     * 注入整个服务等于给本类一个取数能力，而「builder 不取数」是结构性保证
     * （见 {@link PackSnapshot} 类注释第 21 行）。{@code restamp} 按契约零取数，
     * 依赖面收窄到「给一份已取数的结果，返回重排版结果」。
     * 该契约由 {@code ChartExportGuardTest} 的「一调就抛的替身」守卫
     * （{@code restampNeverFetches}）：任何取数方法被调用都会让那条测试红。
     */
    @FunctionalInterface
    public interface Restamper {
        ChartExportService.Built restamp(ChartExportService.Built fetched, Stamp stamp);
    }

    /**
     * 三张图的取数结果（PNG/SVG/PDF/CSV 四种格式的共同来源）。
     *
     * <p><b>为什么收一个 record 而不是三个参数：</b>三个 {@code Built} 同名同型，
     * 传错位置编译器抓不到，而症状是「los.png 里是结局构成的图」——
     * 包看起来完全正常，只有翻开图才发现。具名访问器让「哪张是哪张」不可混。
     *
     * <p><b>三个都必须已 {@code restamp}。</b>取数时还没有指纹（指纹的输入包含
     * 取数结果），指纹算完才有标识行，故顺序是「取数 → 算指纹 → 重排版」。
     * 若直接用取数那份，这 12 件里有 4 件不带 {@code compute_fingerprint} 前 16 位，
     * 而 {@code los.png} 会被贴进 PPT——脱离包之后，两份同
     * {@code dataset_code} 不同时刻的 {@code los.png} 在邮箱里就无法分辨
     * （PRD 第 350 行、验收项 C11）。
     */
    public record ChartFigures(ChartExportService.Built los,
                               ChartExportService.Built outcome,
                               ChartExportService.Built score) {
        public ChartFigures {
            if (los == null || outcome == null || score == null) {
                throw new IllegalArgumentException(
                        "三张图的取数结果都必须给出（缺一件即包内少 4 个文件，"
                                + "而缺件的包看起来和完整包一样）；收到 los="
                                + (los != null) + " outcome=" + (outcome != null)
                                + " score=" + (score != null));
            }
        }
    }

    private final ManifestRowsProvider manifestRows;

    private final Restamper restamper;

    public PackBuilder(ManifestRowsProvider manifestRows, Restamper restamper) {
        if (manifestRows == null) {
            throw new IllegalArgumentException(
                    "manifestRows 不能为空：manifest.csv 承载「用的是哪批数据、哪版算法」的全部证据，"
                            + "缺它则包无法自证，不应出包。");
        }
        if (restamper == null) {
            throw new IllegalArgumentException(
                    "restamper 不能为空：包内 12 件图件必须带计算指纹（PRD §9.3 C11），"
                            + "而指纹只能在取数之后算出，故必须有一次零取数重排版。"
                            + "允许它为 null 等于允许出一份「图没有身份」的包。");
        }
        this.manifestRows = manifestRows;
        this.restamper = restamper;
    }

    /**
     * 一次出包的产出。
     *
     * @param files             全部 24 件，顺序与构建顺序一致
     * @param packFingerprint   21 项 {@code path:hash} 的 SHA-256
     * @param packId            {@code pk} + {@code packFingerprint} 前 12 位
     * @param computeFingerprint 取自快照，本类不另行计算
     * @param verifiedCount     实际产出的被校验件数（必须等于 22）
     * @param fileCount         实际产出的总件数（必须等于 24）
     */
    public record Built(List<PackFile> files, String packFingerprint, String packId,
                        String computeFingerprint, int verifiedCount, int fileCount) {

        /** 按路径取一件；不存在返回 {@code null}（列表接口与下载按名取用） */
        public PackFile file(String path) {
            for (PackFile f : files) {
                if (f.path().equals(path)) {
                    return f;
                }
            }
            return null;
        }

        /** 打个 ZIP，供下载端点直接写响应。失败即抛 {@link PackBuildException} */
        public byte[] zip() {
            return PackZipWriter.write(files);
        }
    }

    // ================================================================
    // 构建主流程
    // ================================================================

    /**
     * 组装 24 件。
     *
     * <p><b>顺序是依赖顺序，不是风格问题。</b>整条链只有一条合法拓扑序：
     * <pre>
     * ① 21 件内容文件（manifest / config / consistency / strobe 3 / table1 2 / figures 12 / dict）
     *    → 逐件算 SHA-256
     * ② INDEX.md（对照表要列其余 21 件的行数与 SHA-256）        ← 第 22 件
     * ③ SHA256SUMS.txt（覆盖 22 件 + 首行 pack_fingerprint）    ← 第 23 件
     * ④ PACK-LOG.txt（含 pack_id，pack_id 由 pack_fingerprint 派生）← 第 24 件
     * </pre>
     * <b>注意 ③ 在 ④ 之前</b>：{@code PACK-LOG} 要写 {@code pack_id}，而 {@code pack_id}
     * 从 {@code pack_fingerprint} 派生，{@code pack_fingerprint} 又不含 {@code PACK-LOG}
     * （含了每次不同）。顺序反了就算不出来。<b>本方法里 ③ 与 ④ 的相对位置
     * 就是这条依赖的落地形态</b>——把 {@code packLog(...)} 移到 {@code sha256Sums(...)}
     * 之前会立刻编译失败（{@code packId} 尚未算出），这是刻意的：用编译器守住顺序。
     *
     * @param snapshot   取数快照。<b>必须已 {@code withFingerprint}</b> 且
     *                   {@code requireClean()} 通过（本类会再查一次指纹非空）
     * @param items      本次任务自己算出的校验项（{@code checker.check(s)} 的返回值）。
     *                   <b>不是预检那份</b>：理由见类注释。它们的 A/B 两侧值
     *                   读的都是同一个 {@code snapshot}，故「校验说 6,623、图里也是 6,623」
     *                   是结构性的，不是运气
     * @param measures   从同一快照派生的标量组（{@code PackMeasures.fromSnapshot(s)}）。
     *                   用它派生的分母表（{@code PackConsistencyChecker.denominators(m)}，
     *                   已提成 {@code static}）。<b>不许在 builder 里另拼一套分母</b>：
     *                   等价副本的一致性没有守卫，两份分叉时
     *                   {@code consistency-check.csv} 与 {@code INDEX.md} 各自都通顺，
     *                   而没有测试会红
     * @param figures    三张图的取数结果，按 {@link ChartFigures} 三件传入。
     *                   <b>必须是 {@code restamp} 后的版本</b>：否则这 12 件不含
     *                   {@code compute_fingerprint} 前 16 位，PRD C11 在它们身上不成立
     *                   （理由见 PRD 第 350 行「{@code los.png} 会被贴进 PPT，脱离之后
     *                   如果只带 {@code dataset_code}，两份同 code 不同时刻的
     *                   {@code los.png} 在邮箱里就无法分辨」）
     * @param spec       出包输入（接收方、用途、备注、操作人）
     * @param exportCode 导出批次号（{@code PK…}）。<b>{@code null} 或空直接抛</b>：
     *                   它是「这一次外发」的唯一标识，{@code PACK-LOG.txt} 没有它
     *                   就无法与 {@code research_export} 的审计行对应。
     *                   空值不是「尚未分配」，是「这次外发没有身份」。
     *                   <b>本类不生成它</b>：那会让 PACK-LOG 多一个时间源
     * @param computedAt 出包时间文本（已格式化）。{@code null} 时写「(未记录)」
     * @throws PackBuildException 任一必需输入缺失、任一件产物渲染失败、或件数不符
     */
    public Built build(PackSnapshot snapshot, List<ConsistencyItem> items,
                       PackMeasures measures, ChartFigures figures,
                       PackSpec spec, String exportCode, String computedAt) {
        // 既有 6 参调用点全部走这条：不传回调等于「不需要进度」
        return build(snapshot, items, measures, figures, spec, exportCode, computedAt,
                f -> { });
    }

    /**
     * 组装 24 件，<b>每产出一件就回调一次</b>。
     *
     * <p><b>为什么回调必须是「每件立刻调」而不是「循环结束后补一轮」：</b>
     * 后者在功能上等价于「不回调」——那时 {@code done_count} 仍只有 0 与 24 两个取值，
     * 而 24 件组装 + ZIP 压缩的十几到二十几秒静默全部落在 60 s 心跳阈值这一层。
     * 「已生成 18/24」这类显示此前从来没被真实数据驱动过，它是一个只有两个取值的动画。
     *
     * <p>故本方法的落地形态是：<b>每个 {@code files.add} 都被替换成
     * {@link Emitter#add}</b>，包括 {@code appendStrobe} / {@code appendTable1} /
     * {@code appendOneChart} 里面那些。这份纪律有一个可执行判据：
     * 把回调换成空实现后，{@code progress} 序列必须退化成 {@code [0, 24]}；
     * 而这只有在「回调真的每件都调」时才成立。
     *
     * <p><b>为什么回调参数是 {@link PackFile} 而不是「第几件」：</b>件序号与路径的对应
     * 关系在 {@link #VERIFIED_PATHS} 里已经声明过一次；再传一个序号等于把同一件事
     * 表达两遍，而两处对不上时（清单顺序改了、组装顺序没改）没有任何断言能发现。
     * 传文件对象，调用方数个数即可，也可以按路径做别的判断。
     *
     * <p><b>回调里不得取数</b>：它的职责是「记一笔」，不是推进业务。往回调里塞一次查库，
     * 就等于给「构建器不取数」这条编译期保证开了一个后门。回调里抛异常会中止组装并
     * 原样上抛——这是刻意的：写库失败时继续算完剩下 20 件，只会让一批没人能取的产物
     * 白算一遍。
     *
     * @param onFile 每件产物<b>加入列表之后立刻</b>调用。不得为 {@code null}
     *               （6 参重载已给出空实现，调用方不必判断）
     */
    public Built build(PackSnapshot snapshot, List<ConsistencyItem> items,
                       PackMeasures measures, ChartFigures figures,
                       PackSpec spec, String exportCode, String computedAt,
                       Consumer<PackFile> onFile) {
        // 【null 必须在这里拦，不能靠每个 emit 处判断】
        // 允许 null 就得在每次回调处判一次，而漏判的那一处会在真库上抛 NPE——
        // 失败点（第十几件产物）离原因（调用方漏传）很远。
        // 抛 IllegalArgumentException 而不是 PackBuildException：这是**程序写错**，
        // 不是「这批数据出不了包」，两者的处置不同（改代码 vs 改条件）。
        if (onFile == null) {
            throw new IllegalArgumentException(
                    "进度回调不能为 null：不需要进度请用 6 参重载，它内部传的是空实现。");
        }
        // ---------------- 前置校验 ----------------
        if (snapshot == null) {
            throw new PackBuildException("precheck", "取数快照为空，无法出包。", null);
        }
        if (spec == null) {
            throw new PackBuildException("precheck", "出包输入为空，无法出包。", null);
        }
        if (measures == null) {
            throw new PackBuildException("precheck",
                    "没有从快照派生的标量组（PackMeasures），无法写 INDEX.md 的分母表。"
                            + "分母必须由同一个快照派生：在 builder 里另拼一套分母会与"
                            + "pack_fingerprint 的输入清单分叉——那是同一类失败。", null);
        }
        if (items == null) {
            throw new PackBuildException("precheck",
                    "没有本次任务的校验项（List<ConsistencyItem>），无法写包内校验记录。"
                            + "包内 consistency-check.csv 的每一行都必须来自本次取数——"
                            + "拿旧的预检结果进包，等于把「N 个数字算两次都对、但两次不同」"
                            + "这条唯一不可接受的形态反向实现。", null);
        }
        // 指纹必须已在快照上：本类不算指纹（三个身份分离的硬约束）
        String computeFp = snapshot.computeFingerprint();
        if (computeFp == null || computeFp.isBlank()) {
            throw new PackBuildException("precheck",
                    "快照上没有 compute_fingerprint，无法出包。"
                            + "指纹由 checking 阶段算出并写入快照（withFingerprint），"
                            + "本类不代算——代算会让「写进包里的指纹」与「判定用的指纹」"
                            + "来自两次计算，而两次之间数据可能已被重算。", null);
        }
        // 附加图的校验项也必须与包内其余行来自同一次取数：先并入、再拦截。
        // 否则「校验说附加图口径不对、包照样出」会成立
        List<PackSpec.ExtraFigureSpec> extras = spec.extraFigureSpecs();
        int extraCount = extras == null ? 0 : extras.size();
        List<ConsistencyItem> allItems = new ArrayList<>(items);
        allItems.addAll(PackConsistencyChecker.checkExtraFigures(spec, snapshot));

        // 校验项里不许有阻断项：到了构建说明编排层漏了拦截，此处兜住。
        // 判据用 ConsistencyItem.blocks()（唯一的「后果」判定），不在这里重算规则——
        // 重算会让「该不该阻断」这条规则存在于两处
        List<String> blockNames = new ArrayList<>();
        for (ConsistencyItem it : allItems) {
            if (it.blocks()) {
                blockNames.add(it.name() + "（" + it.verdict() + "）");
            }
        }
        if (!blockNames.isEmpty()) {
            throw new PackBuildException("precheck",
                    "校验项中有 " + blockNames.size() + " 项阻断，不应进入构建："
                            + String.join("；", blockNames), null);
        }
        // export_code 为空直接抛：空值不是「尚未分配」，是「这次外发没有身份」。
        // 留一条「(未分配)」能跑通的路，等于给「漏传」留了一个缺口，
        // 而 PACK-LOG 正是审计追「这一次外发」的唯一线索（PRD §3.1 第 23 件）
        if (exportCode == null || exportCode.isBlank()) {
            throw new PackBuildException("assemble",
                    "export_code 为空，无法出包。它是「这一次外发」的唯一标识，"
                            + "PACK-LOG.txt 没有它就无法与 research_export 的审计行对应。"
                            + "空值不是「尚未分配」，是「这次外发没有身份」。", null);
        }
        // 取数结果必须干净。requireClean 会按 errorCode 分派三种 Table 1 失败的文案
        snapshot.requireClean();

        // 【附加图只改变件数，不改变基础件数的真相来源】
        // 三个数都从 PackFile 的基础常量派生，这里不出现 24+N / 22+N 的字面量算式
        int verifiedTotalWithExtras = PackFile.verifiedTotalWith(extraCount);
        int fileTotalWithExtras = PackFile.fileTotalWith(extraCount);
        int fingerprintCoveredWithExtras = fingerprintCoveredWith(extraCount);
        List<String> allPathsNow = allPathsWith(extras);

        String stampFp = computeFp.substring(0, Math.min(STAMP_CHARS, computeFp.length()));
        String datasetCode = snapshot.datasetCode();
        Stamp stamp = new Stamp(datasetCode, stampFp);
        List<String> filterEcho = snapshot.filter().describe();

        // ---------------- ① 内容文件 ----------------
        List<PackFile> files = new ArrayList<>(fileTotalWithExtras);
        // 【发布器】每个追加都必须走它（不是直接 files.add），见 Emitter 的注释
        Emitter out = new Emitter(files, onFile);

        // 1) manifest.csv
        // manifestRows 只允许调一次：同一 datasetCode 调两次等于允许两次读库之间表变了，
        // 而两次之间变了的表现是「同一个 CSV 里两段证据来自不同时刻」——无人能发现
        List<String[]> manifest = manifestRows.rows(datasetCode);
        out.add(generated(P_MANIFEST, PackTextWriter.manifestCsv(
                manifest, datasetCode, stampFp)));

        // 2) analysis-config.json
        out.add(generated(P_CONFIG, PackTextWriter.analysisConfig(
                configInput(snapshot, spec, computeFp, measures))));

        // 3) consistency-check.csv（与 /api/packs/precheck.csv 同一实现）
        out.add(generated(P_CONSISTENCY, PackTextWriter.consistencyCsv(
                allItems, PackConsistencyChecker.denominators(measures), snapshot.dictionaryCounts(),
                datasetCode, stampFp, snapshot.filter().describe().isEmpty()
                        ? "(无附加条件)" : String.join("；", filterEcho))));

        // 4–6) strobe 三件：同一 funnel，一张 Figure 出两种字节 + 一张 CSV
        appendStrobe(out, snapshot, stamp);

        // 7–8) table1 两件：同一 build() Map 两次序列化。BOM 只加在 .csv 上
        appendTable1(out, snapshot, stampFp);

        // 9–20) 三张图 × 四格式
        appendFigures(out, figures, datasetCode, stampFp);

        // 附加图：每张再出四格式（GENERATED 件，非页面复用字节）
        appendExtraFigures(out, extras, snapshot, stampFp);

        // 变量字典
        out.add(generated(P_DICT, PackTextWriter.dictionaryCsv(
                snapshot.dictionaryRows(), snapshot.dictionaryCounts(),
                datasetCode, stampFp,
                snapshot.manifest() == null ? null : snapshot.manifest().get("dictionaryVersion"))));

        // 到这里必须恰好是「被校验件数 − 1（INDEX.md）」件内容文件
        requireCount(files, verifiedTotalWithExtras - 1, "内容文件（不含 INDEX.md）");

        // ---------------- ② INDEX.md（第 22 件） ----------------
        Map<String, String> hashByPath = indexHashes(files);
        List<PackTextWriter.IndexRow> rows = new ArrayList<>();
        for (PackFile f : files) {
            rows.add(new PackTextWriter.IndexRow(
                    f.path(), f.byteSize(), hashByPath.get(f.path()), true, false));
        }
        // INDEX.md 自身：本文件之后才有自身哈希，写 null（表内显示「—」）
        rows.add(new PackTextWriter.IndexRow(P_INDEX, 0, null, true, true));
        // 后两件：在本文之后生成
        rows.add(new PackTextWriter.IndexRow(P_LOG, 0, null, false, true));
        rows.add(new PackTextWriter.IndexRow(P_SUMS, 0, null, false, true));
        // 对照表按 path 排序：与 SHA256SUMS.txt 的顺序一致，
        // 接收方可以两处对读。**这不会引入不确定**（排序是确定的）
        rows.sort(Comparator.comparing(PackTextWriter.IndexRow::path));

        PackFile indexFile = generated(P_INDEX, PackTextWriter.indexMd(
                new PackTextWriter.IndexInput(
                        datasetCode, snapshot.tableName(), computeFp,
                        snapshot.filter().describe().isEmpty() ? "" : String.join("；", filterEcho),
                        filterEcho, PackConsistencyChecker.denominators(measures), String.valueOf(
                                PackTextWriter.num(snapshot.funnel() == null
                                        ? null : snapshot.funnel().get("finalCount"))),
                        softGapsOf(allItems), snapshot.manifest(), rows,
                        // N（第 5 / 5b 句的判据）：数 Table 1 里真的做了检验的行数。
                        // 走 test.computed，**不读 CSV**——三条「更简单」的数法都错，见方法注释
                        PackTextWriter.computedTestCount(snapshot.table1()),
                        PackTextWriter.gap5bReason(snapshot.table1()))));
        out.add(indexFile);

        // 【自我校验】对照表列出的路径集合必须 == 其余 21 个被校验文件
        // 漏列一件时不报错，接收方会以为拿到了完整的包——比报错危险得多
        selfCheckIndex(files, allPathsNow);

        requireCount(files, verifiedTotalWithExtras, "被校验文件（含 INDEX.md）");

        // ---------------- ③ 三个身份 ----------------
        // pack_fingerprint：21 项（22 被校验 − INDEX.md），按 path 字典序
        String packFp = packFingerprint(files, fingerprintCoveredWithExtras);

        // pack_fingerprint 必须在 INDEX.md 之后才算，且不得回写进 INDEX.md
        // （回写会成环）。这里断言一次，防止将来有人「顺手把 pack_id 也写进索引」
        assertNoPackIdentityIn(files, P_INDEX, packFp);

        // ---------------- ③ SHA256SUMS.txt（第 23 件） ----------------
        out.add(new PackFile(P_SUMS, PackFile.Kind.CHECKSUM, false,
                PackTextWriter.sha256Sums(files, packFp, fingerprintCoveredWithExtras)));
        int sumsLines = countSumLines(files);
        if (sumsLines != verifiedTotalWithExtras) {
            throw new PackBuildException("sha256Sums",
                    "SHA256SUMS.txt 覆盖 " + sumsLines + " 行，必须为 " + verifiedTotalWithExtras
                            + " 行。覆盖数不对时 sha256sum -c 仍会全部通过（它只校验列出的文件），"
                            + "故漏项不会被工具发现，只能在这里拦住。", null);
        }

        // ---------------- ④ PACK-LOG.txt（第 24 件） ----------------
        // pack_id 由 packFingerprint 派生。**必须在 packFingerprint 之后**：
        // 它是本次构建里最后一个依赖 pack_fingerprint 的产物
        String packId = PACK_ID_PREFIX + packFp.substring(0,
                Math.min(PACK_ID_CHARS, packFp.length()));
        out.add(new PackFile(P_LOG, PackFile.Kind.LOG, false,
                PackTextWriter.packLog(packId, computedAt, spec, exportCode, datasetCode,
                        computeFp, fileTotalWithExtras, verifiedTotalWithExtras)));

        // ---------------- 最终件数 ----------------
        requireCount(files, fileTotalWithExtras, "包内文件");
        int verified = (int) files.stream().filter(PackFile::verified).count();
        if (verified != verifiedTotalWithExtras) {
            throw new PackBuildException("assemble",
                    "被校验文件 " + verified + " 件，必须为 " + verifiedTotalWithExtras + " 件。", null);
        }
        // 缺件报文必须列出具体路径（PRD §7.1 第 8 条）：
        // 只写「有一个文件失败」等于让用户自己猜，而猜不出来的用户会反复重试同一操作
        List<String> missing = PackFile.missingPaths(files, allPathsNow);
        if (!missing.isEmpty()) {
            throw new PackBuildException("assemble",
                    "包内缺少 " + missing.size() + " 件产物："
                            + String.join("、", missing)
                            + "。缺件的包在形式上是合格的（校验清单只覆盖列出的文件），"
                            + "故必须在此拦住。", null);
        }

        return new Built(List.copyOf(files), packFp, packId, computeFp,
                verified, files.size());
    }

    // ================================================================
    // 各段产物
    // ================================================================

    /**
     * 只做一件事的发布器：<b>把一件产物加进列表，然后立刻通知调用方</b>。
     *
     * <p><b>为什么要把 {@code files.add} 收成一个对象，而不是每处写
     * {@code files.add(x); onFile.accept(x);} 两行：</b>
     * 两行写法下，「漏掉第二行」是一个不会报错、也不会被任何断言发现的错误——
     * 症状只是「某一件产物的进度没刷」，而那件恰好是最后一个时，
     * 界面显示 23/24 直到 ready。<b>收成一个方法后，漏掉第二行这件事在结构上写不出来。</b>
     *
     * <p>这条纪律有一份可执行判据（{@code PackDeterminismGuardTest}）：
     * 把回调换成空实现，{@code progress} 序列必须退化成 {@code [0, 24]}；
     * 而序列正常时它必须是 24 个递增值、路径集合恰等于
     * {@link #VERIFIED_PATHS} ∪ {@link #UNVERIFIED_PATHS} 且无重复。
     *
     * <p><b>为什么不直接在 {@code files} 外面包一个 {@code List} 实现：</b>
     * 那样「追加」与「通知」的耦合藏在一个接口实现里，
     * 而 {@code files} 还会被 {@code indexHashes} / {@code packFingerprint} /
     * {@code selfCheckIndex} 读——那些读操作不该经过一个带副作用的包装。
     * 副作用只在「写入那一刻」发生，这是本类唯一需要的确定性。
     */
    private static final class Emitter {

        private final List<PackFile> files;
        private final Consumer<PackFile> onFile;

        Emitter(List<PackFile> files, Consumer<PackFile> onFile) {
            this.files = files;
            this.onFile = onFile;
        }

        /** 追加一件并<b>立即</b>回调。回调顺序 == 追加顺序 == 组装顺序 */
        void add(PackFile file) {
            files.add(file);
            onFile.accept(file);
        }
    }

    /**
     * strobe 三件：一张 {@link Figure} 出 SVG 与 PNG，另有一张 CSV。
     *
     * <p><b>为什么 CSV 与图必须来自同一份 funnel：</b>图中的「本步排除 214」与
     * CSV 中的那一行如果来自两次取数，就会出现「图说 214、表说 215」，
     * 而两处都看起来合理。故三者全部由 {@code snapshot.funnel()} 一次映射驱动。
     *
     * <p><b>CSV 里的 label 是未截断原文</b>（{@code funnel.steps[].label} 直取）。
     * 图内 label 有宽度上限会被 {@code fitLabel} 截断，若两处都截，
     * 被截掉的那半句就彻底丢了。
     */
    private void appendStrobe(Emitter out, PackSnapshot snapshot, Stamp stamp) {
        Map<String, Object> funnel = snapshot.funnel();
        long base = PackTextWriter.num(funnel.get("baseAvailable"));
        long finalCount = PackTextWriter.num(funnel.get("finalCount"));

        List<ChartFigure.FlowStep> steps = new ArrayList<>();
        long prev = base;
        for (Map<String, Object> s : PackTextWriter.maps(funnel.get("steps"))) {
            String label = String.valueOf(s.get("label"));
            long remaining = PackTextWriter.num(s.get("remaining"));
            long excluded = s.get("excluded") == null
                    ? prev - remaining : PackTextWriter.num(s.get("excluded"));
            // 排除率相对「上一步剩余」而不是基数：相对基数会让后面几步
            // 看起来排除得很少，掩盖它才是真凶的那一步
            String pct = prev <= 0 ? null
                    : String.format(Locale.ROOT, "%.2f%%", excluded * 100.0 / prev);
            // labelEn 传 null：由 ChartFigure 按中文短语查表推导英文；
            // 查不到就不画英文行（见 enLabel/effectiveEn）。这就是
            // 「中文是唯一语义来源，英文只是标签」的落地形态
            steps.add(new ChartFigure.FlowStep(label, null, remaining, excluded, pct));
            prev = remaining;
        }

        // 图注取 funnel 自带的 note（唯一来源）+ 口径回显。
        // 不在导出侧另写一份：两份文案各自演化时，图里与页面上的说法会分叉，
        // 而两边单独看都通顺
        String caption = "STROBE 纳排流程";
        FigureHolder holder = renderFlow(caption, stamp.line(), base, steps, finalCount);

        // 件序与 {@link #VERIFIED_PATHS} 的声明一致（csv → svg → png），
        // 这样「清单顺序即组装顺序」这句话才成立；否则读清单去对代码的人会
        // 以为漏了 CSV。顺序不影响任何哈希：pack_fingerprint 与 SHA256SUMS
        // 都按 path 字典序重排
        out.add(generated(P_STROBE_CSV, PackTextWriter.strobeCsv(
                funnel, snapshot.datasetCode(),
                stamp.fingerprint16(), snapshot.filter().describe())));
        out.add(new PackFile(P_STROBE_SVG, PackFile.Kind.GENERATED, true,
                holder.svg()));
        out.add(new PackFile(P_STROBE_PNG, PackFile.Kind.GENERATED, true,
                holder.png()));
    }

    /** 流程图两种字节的持有者。避免把 Figure 泄漏到方法外部 */
    private record FigureHolder(byte[] svg, byte[] png) {
    }

    /**
     * 渲染流程图。
     *
     * <p><b>{@code ChartFigure.flow} 的签名在此逐字落地</b>：
     * {@code flow(String caption, String stampLine, long baseAvailable,
     * List<FlowStep> steps, long finalCount)}。{@code stampLine} 非空时，
     * 标识行（「数据集 X · 计算指纹 Y」）作为图注正文之后的独立一行。
     */
    private static FigureHolder renderFlow(String caption, String stampLine,
                                           long base, List<ChartFigure.FlowStep> steps,
                                           long finalCount) {
        com.ccr.web.stats.export.Figure figure;
        try {
            figure = ChartFigure.flow(caption, stampLine, base, steps, finalCount);
        } catch (RuntimeException e) {
            throw new PackBuildException("render:strobe-flow",
                    "STROBE 流程图排版失败：" + e.getMessage(), e);
        }
        try {
            byte[] svg = SvgBackend.render(figure, caption).getBytes(StandardCharsets.UTF_8);
            byte[] png = PngBackend.render(figure, PngBackend.TARGET_DPI);
            return new FigureHolder(svg, png);
        } catch (IOException e) {
            throw new PackBuildException("render:strobe-flow",
                    "STROBE 流程图渲染失败：" + e.getMessage(), e);
        }
    }

    /**
     * table1 两件：同一 {@code build()} 结果两次序列化，不重算。
     *
     * <p><b>BOM 只在 {@code .csv} 上。</b>{@code .md} 带 BOM 会让部分 Markdown
     * 解析器把 BOM 当正文首字符，首行标题渲染成乱码方块。两处都加是常见错法。
     */
    private void appendTable1(Emitter out, PackSnapshot snapshot, String stampFp) {
        Map<String, Object> table1 = snapshot.table1();
        String filterText = snapshot.filter().describe().isEmpty()
                ? "未加任何筛选条件（全院口径）"
                : String.join("；", snapshot.filter().describe());

        out.add(generated(P_TABLE1_CSV, PackTextWriter.table1Csv(
                table1, snapshot.datasetCode(), stampFp, groupKeyOf(snapshot), filterText)));
        out.add(generated(P_TABLE1_MD, PackTextWriter.table1Md(
                table1, snapshot.datasetCode(), stampFp, groupKeyOf(snapshot), filterText)));
    }

    /** 分组键。取 table1 回显的那一个（它就是本次实际生效的分组），不读 spec */
    private static String groupKeyOf(PackSnapshot snapshot) {
        Object g = snapshot.table1() == null ? null : snapshot.table1().get("groupKey");
        return g == null ? "(未分组)" : String.valueOf(g);
    }

    /**
     * 三张图 × 四格式 = 12 件。
     *
     * <p><b>四格式必须同源</b>：三个渲染后端共用同一个 {@code Figure} 对象，
     * 故同一张图在 png/svg/pdf 中的数据、标签与口径说明完全一致。
     * 这是「正文图与附录数据对不上」的系统性解法。
     *
     * <p><b>必须先重排版，再用它渲染</b>：{@code snapshot} 里的 {@code Built}
     * 是 checking 阶段取的数、<b>不带标识行</b>（那时指纹还没算出来）。
     * 本方法用 {@link Restamper} 在同一份 {@code source} 上重排版一次——
     * 零取数，故「包里的图」与「包里的数」仍是同一批人。
     * 顺序不能反：指纹的输入包含取数结果，故「先有数、再算指纹、最后画图」。
     *
     * <p><b>不满足就地抛，不降级出包。</b>降级出包（比如「没有指纹也照出，
     * 只记一条缺口」）会让 12 件图在形式上合格而失去身份，
     * 而 {@code los.png} 会被贴进 PPT、{@code los-data.csv} 会被贴进 R——
     * 脱离之后两份同编码不同时刻的图在邮箱里无法分辨。
     */
    private void appendFigures(Emitter out, ChartFigures figures,
                               String datasetCode, String stampFp) {
        Stamp stamp = new Stamp(datasetCode, stampFp);
        appendOneChart(out, "los", restampOf(figures.los(), stamp), stampFp);
        appendOneChart(out, "outcome", restampOf(figures.outcome(), stamp), stampFp);
        appendOneChart(out, "score", restampOf(figures.score(), stamp), stampFp);
    }

    /**
     * 对一张图做零取数重排版。
     *
     * <p>{@code null} 直接透传：缺件由 {@link #appendOneChart} 报「取数结果为空」，
     * 那里的文案比「restamp 收到 null」更能指向真正的原因（取数失败而非排队逻辑）。
     */
    private ChartExportService.Built restampOf(ChartExportService.Built fetched, Stamp stamp) {
        return fetched == null ? null : restamper.restamp(fetched, stamp);
    }

    /**
     * 每张附加图四件（png/svg/pdf/csv）。
     *
     * <p><b>不再走 restamper：</b>{@code restamp} 只认识三张固定图的 key，
     * 而附加图的字节在 {@link PackExtraFigures#built} 里已经用本包指纹排好版，
     * 再 restamp 一次会抛「不支持的图表」。这里直接把生成件交给四格式渲染路径，
     * 并把来源标记为 {@code GENERATED}——它不是页面导出的复用字节，不能冒充。
     */
    private void appendExtraFigures(Emitter out, List<PackSpec.ExtraFigureSpec> extras,
                                    PackSnapshot snapshot, String stampFp) {
        if (extras == null || extras.isEmpty()) {
            return;
        }
        for (PackSpec.ExtraFigureSpec f : extras) {
            ChartExportService.Built built = PackExtraFigures.built(f, snapshot, stampFp);
            appendOneChart(out, f.key(), built, stampFp,
                    "figures/" + f.fileBase(), PackFile.Kind.GENERATED);
        }
    }

    /**
     * 进包的图与它的数据表必须带<b>本包</b>的指纹。
     *
     * <p><b>判据是「值等于 {@code stampFp}」，不是「含有 {@code # 计算指纹} 这一行」。</b>
     * 只查行存在的话，任何一份旧包的 CSV 复制进来都能通过，而
     * 「12 件图件带的是别的包的指纹」比「没带指纹」更难发现——前者看起来有身份。
     *
     * <p>PNG/SVG/PDF 不在这里查：它们的标识行来自 {@code Figure} 里的最后一段文本，
     * 而那一段由 {@code restamp} 单独看守（{@code ChartExportGuardTest.stampIsLastText}
     * 断言最后一段文本逐字等于 {@code stamp.line()}）。
     * 两处查同一件事是冗余；这里查的是「CSV 首部」（唯一能被机器解析的口径），
     * 那里查的是「图元顺序」（唯一的视觉落点）。
     */
    private static void requireStamped(ChartExportService.Built built, String stampFp) {
        String csv = built.csv();
        if (csv == null || !csv.contains("# 计算指纹," + stampFp)) {
            throw new PackBuildException("stamp:" + built.key(),
                    "图表「" + built.key() + "」的数据表未带本包计算指纹（前 16 位 " + stampFp
                            + "），PRD §9.3 C11 在它身上不成立，不得入包。"
                            + "指纹行必须存在且值等于本包的 compute_fingerprint 前 16 位——"
                            + "仅「有一行指纹」不够：带错包的指纹比不带更难发现。", null);
        }
    }

    private void appendOneChart(Emitter out, String key,
                                ChartExportService.Built built, String stampFp) {
        appendOneChart(out, key, built, stampFp, "figures/" + key, PackFile.Kind.REUSED);
    }

    /**
     * 一张图 → 四格式。{@code basePath} 与 {@code kind} 由调用方给定：
     * 固定图走 {@code figures/<key>} + {@code REUSED}，
     * 附加图走 {@code figures/<fileBase>} + {@code GENERATED}。
     */
    private void appendOneChart(Emitter out, String key, ChartExportService.Built built,
                                String stampFp, String basePath, PackFile.Kind kind) {
        if (built == null) {
            throw new PackBuildException("render:" + key,
                    "图表「" + key + "」的取数结果为空，无法出包。"
                            + "缺件的包在形式上是合格的，故必须在此拦住。", null);
        }
        requireStamped(built, stampFp);

        // PNG 300dpi：期刊投稿的位图下限
        out.add(new PackFile(basePath + ".png", kind, true, renderPng(built, key)));
        // SVG 文本可编辑
        out.add(new PackFile(basePath + ".svg", kind, true, renderSvg(built, key)));
        // PDF 矢量印刷版（文字已转路径、不嵌字体）
        out.add(new PackFile(basePath + ".pdf", kind, true, renderPdf(built, key)));
        // 绘图数据：与图上柱高逐格一致
        out.add(new PackFile(basePath + "-data.csv", kind, true,
                PackTextWriter.utf8(built.csv())));
    }

    private static byte[] renderPng(ChartExportService.Built built, String key) {
        try {
            return PngBackend.render(built.figure(), PngBackend.TARGET_DPI);
        } catch (IOException e) {
            throw new PackBuildException("render:" + key + ".png",
                    "PNG 渲染失败（300dpi）：" + e.getMessage(), e);
        }
    }

    private static byte[] renderSvg(ChartExportService.Built built, String key) {
        try {
            return SvgBackend.render(built.figure(), built.title())
                    .getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            throw new PackBuildException("render:" + key + ".svg",
                    "SVG 渲染失败：" + e.getMessage(), e);
        }
    }

    private static byte[] renderPdf(ChartExportService.Built built, String key) {
        try {
            return PdfBackend.render(built.figure(), built.title());
        } catch (RuntimeException e) {
            throw new PackBuildException("render:" + key + ".pdf",
                    "PDF 渲染失败：" + e.getMessage(), e);
        }
    }

    /**
     * {@code analysis-config.json} 的输入装配。
     *
     * <p><b>{@code filter.raw} 取 {@code spec.filterJson()} 而不是
     * {@code snapshot.filter().describe()}：</b>前者是用户提交的原文，
     * 后者是系统重新拼的回显。回显用来给人看（系统认为我筛了什么），
     * 原文用来证明「提交的就是这一串」——重新序列化会改变键序与数字格式，
     * 而那份文本的全部价值就在于它是原文。
     */
    private static PackTextWriter.ConfigInput configInput(PackSnapshot snapshot,
                                                          PackSpec spec, String computeFp,
                                                          PackMeasures measures) {
        Map<String, String> scopes = new LinkedHashMap<>();
        scopes.put("los", scopeOf(snapshot.los()));
        scopes.put("outcome", scopeOf(snapshot.outcome()));
        scopes.put("score", scopeOf(snapshot.score()));

        Map<String, Long> dens = PackConsistencyChecker.denominators(measures);

        // describe() 只取一次：它要进 filter.described（人读回显），
        // 而 is_empty 的判据之一也是它。调用两次等于允许两次之间条件对象变了
        List<String> described = snapshot.filter().describe();

        return new PackTextWriter.ConfigInput(
                snapshot.datasetCode(), computeFp,
                fingerprintInputs(),
                // ---- filter 节：用户提交了什么 ----
                spec == null ? null : spec.filterJson(),
                described,
                // 判据是「两个条件同时成立」，见 PackTextWriter.isEmptyFilter
                PackTextWriter.isEmptyFilter(described, snapshot.whereClause()),
                // ---- compiled 节：编译出什么 ----
                snapshot.whereClause(), snapshot.params(),
                groupKeyOf(snapshot), groupLabelOf(snapshot), missingGroupLabelOf(snapshot),
                // db_engine 随快照走（取数阶段读一次连接元数据）。
                // **不在本类里读**：给本类一个 DataSource 就等于给「不取数」这条
                // 编译期保证开了后门，而下一个人在那里补的第一条 SELECT 没有任何东西拦住
                snapshot.dbEngine(),
                // ---- 其余各节 ----
                snapshot.manifest(), scopes, null, null,
                denominatorLedger(dens, measures),
                denominatorRelations(dens, measures));
    }

    /**
     * 分组变量的中文名。与 {@link #groupKeyOf} 同源（都取 {@code table1} 的回显），
     * <b>不读 {@code spec}</b>：用户提交的分组键与实际生效的分组可能不同
     * （未知变量会让 Table 1 报 {@code error}，而那时 {@code groupKey} 回显为空）。
     * 包里要写的是<b>实际生效</b>的那一个。
     */
    private static String groupLabelOf(PackSnapshot snapshot) {
        Object g = snapshot.table1() == null ? null : snapshot.table1().get("groupLabel");
        return g == null ? null : String.valueOf(g);
    }

    /**
     * 缺失组的字面量。
     *
     * <p><b>取自 {@code Table1Service.MISSING_GROUP}，不写字符串。</b>
     * 它是 Table 1 里那一列的实际标题；两处各写一份时，改一处后包里写的是
     * 「（缺失）」而表头是别的字——读者会把那一列当成一个真实取值得出临床结论。
     */
    private static String missingGroupLabelOf(PackSnapshot snapshot) {
        boolean grouped = snapshot.table1() != null
                && snapshot.table1().get("groupKey") != null;
        return grouped ? com.ccr.web.stats.Table1Service.MISSING_GROUP : null;
    }

    /**
     * 分母账本（PRD §3.4.1 的 {@code denominators[]}）。
     *
     * <p><b>逐项 13 个 id，不是十个、也不是 8 个键。</b>PRD §3.4.1 那张表是 10 行，
     * 但其中三行各挤着多个 id（{@code outcome_total / outcome_settled / outcome_unknown}、
     * {@code score_cohort_total / score_cohort_scored / score_scored_n}），
     * 合计 13 个。按「十项」实现会漏掉每行里第二、三个 id——而它们看起来像同一件事
     * 的三个侧面，实际是三个独立分母（架构设计 §5.5.1）。
     *
     * <p><b>每一项都必须是 {@code {id, label, value, definition, source_api}}，
     * 且 {@code definition} 必须能在代码里找到出处。</b>出处逐条标注在每个
     * {@code definition} 里，并写明方法名与行号：{@code base} 起自
     * {@code ResearchQueryService.funnel} 的 {@code from}（第 424–426 行），
     * {@code los_total} / {@code los_counted} 起自 {@code ChartService.losDistribution}
     * 的 {@code figBase}（第 201–204 行）与 {@code total/missing/nonPositive}（第 249–253 行），
     * {@code score_cohort_scored} 起自 {@code scoreCompare} 的 {@code EXISTS} 子查询
     * （第 532–539 行）。**找不到出处的那条不写**（宁可缺一项，不可编一句看似合理的定义）
     * ——它是写给「两年后复现的人」的，编出来的定义会让他按错误的 SQL 复现，
     * 然后得出「我复现不出来」的结论。
     *
     * <p><b>三处与 PRD 原表不同、以代码为准（已回报 team-lead）：</b>
     * ① PRD 写 {@code los_total} =「{@code cohort} + {@code los_hours IS NOT NULL}」，
     * 而代码的图前提是 {@code in_depart_time IS NOT NULL}（{@code los_hours} 为空的
     * 计入 {@code total} 但被 {@code missing} 扣掉），故本账本按代码写；
     * ② PRD 把 SOFA 写作「七项」，而 {@code SofaScore.ITEM_NAMES} 是六项
     * （呼吸/凝血/肝/循环/神经/肾），故写「六项」；
     * ③ PRD 的 {@code outcome_unknown} 说「从 {@code outcomeMix().get("unknown")} 取」，
     * 但该键不存在（{@code outcomeMix} 只 {@code put} 了 {@code settled}），
     * 故只能按 {@code settled = total − unknown} 移项派生，并把这个出处写进 {@code definition}。
     *
     * <p><b>{@code source_api} 只写相对路径</b>（PRD §3.4「不写项」表：不写接口 URL
     * 的完整 host）。取值直接沿用 {@code PackConsistencyChecker} 里那几处来源串的
     * 同一形态，不另拼一份——两份来源列分叉时，接收方按其中一个调不通，
     * 而他会以为「系统坏了」。
     */
    static List<Map<String, Object>> denominatorLedger(Map<String, Long> d, PackMeasures m) {
        List<Map<String, Object>> out = new ArrayList<>();
        // 顺序即 PRD §3.4.1 表的行序：读者逐行对照时不会跳行
        out.add(denom("base", "可用停留基数", d.get("base"),
                "del_flag='0' AND in_depart_time IS NOT NULL，未加任何纳排条件"
                        + "（ResearchQueryService.funnel 第 424–426 行）",
                PackConsistencyChecker.SRC_FUNNEL));
        out.add(denom("cohort", "队列停留数", d.get("cohort"),
                "上述 + 全部纳排条件；= 漏斗末步剩余 = 三图 cohortTotal"
                        + "（ResearchQueryService.funnel 第 443–456 行）",
                PackConsistencyChecker.SRC_FUNNEL));
        out.add(denom("table1_total", "Table 1 总体 n", d.get("table1"),
                "与 cohort 同条件但**不含** in_depart_time IS NOT NULL（分组 A）；"
                        + "= Table1Service.cohortWhere 的 WHERE（第 284–289 行），"
                        + "即 del_flag='0' + 筛选条件",
                PackConsistencyChecker.SRC_TABLE1));
        out.add(denom("dataset_row_count", "数据集宽表行数", m.datasetRowCount,
                "research_dataset.row_count，构建时物化（分组 A）"
                        + "（DatasetBuilderService 第 326 行 SET row_count = ?）",
                PackConsistencyChecker.SRC_MANIFEST));
        out.add(denom("los_total", "停留时长分布图分母", m.losTotal,
                "cohort + in_depart_time IS NOT NULL（图自身前提，不是筛选项）"
                        + "（ChartService.losDistribution 第 201–204 行的 figBase）",
                PackConsistencyChecker.SRC_LOS));
        out.add(denom("los_counted", "该图可判读者", m.losCounted,
                "los_total − missing − nonPositive（missing = los_hours IS NULL，"
                        + "nonPositive = los_hours <= 0；ChartService 第 249–253 行）。"
                        + ">90d 是 counted 内部一档、不是扣减项",
                PackConsistencyChecker.SRC_LOS));
        out.add(denom("outcome_total", "结局构成图分母", m.outcomeTotal,
                "cohort + in_depart_time IS NOT NULL；unknown 计入本项、不计入 settled"
                        + "（ChartService.outcomeMix 第 310–317 行的 figBase）",
                PackConsistencyChecker.SRC_OUTCOME));
        out.add(denom("outcome_settled", "结局构成分母（死亡率用这一项）", m.outcomeSettled,
                "settled = total − unknown；**死亡率分母用 settled，不用 total**"
                        + "（outcome='unknown' 未结算，并入存活会让死亡率偏低）"
                        + "（ChartService.outcomeMix 第 347–348 行）",
                PackConsistencyChecker.SRC_OUTCOME));
        // 【标签必须是「条停留」，不是「例数」】本条的值是 outcomeTotal − outcomeSettled，
        // 而两者的口径都是 cohort + in_depart_time IS NOT NULL，cohort 在本文件 :940
        // 叫「队列**停留**数」——即这是停留数。它进 analysis-config.json 的
        // denominators[].definition，是**发给外部机构**的定义文本：那边没有同屏的
        // 「条停留」可对照纠偏，一个贴错单位的标签会原样抄进论文。
        // 本仓口径：dim_stay 行数一律「条停留」，「例」只留给患者数。
        out.add(denom("outcome_unknown", "结局未结算条停留", m.outcomeTotal - m.outcomeSettled,
                "unknown = total − settled（上一条 settled = total − unknown 的移项）。"
                        + "**两种合并都是编造**：并入存活会让死亡率偏低、并入死亡会让偏高"
                        + "（ChartService 第 288–290 行注释即为此）",
                PackConsistencyChecker.SRC_OUTCOME));
        out.add(denom("score_cohort_total", "评分图队列分母", m.scoreCohortTotal,
                "与 los / outcome 同一口径：del_flag='0' + 全部纳排条件，"
                        + "**不带** in_depart_time 条件（ChartService.scoreCompare 第 522–525 行）",
                PackConsistencyChecker.SRC_SCORE));
        out.add(denom("score_cohort_scored", "队列内有 SOFA 评分者", m.scoreScored,
                "cohort 中存在一条未删除的 SOFA 评分记录者"
                        + "（EXISTS：stay_id 相等且该记录 del_flag='0'）。"
                        + "**只判有无记录，不判分项是否为空**——有一条记录即算「有评分」，"
                        + "哪怕六项全缺。（ChartService.scoreCompare 第 532–539 行）",
                PackConsistencyChecker.SRC_SCORE));
        // 【本条的 definition 只许写判据，不许写例数】
        // 曾在此处写「实测全库仅 41 例」，而 Table1Variables 的缺项分档表
        // （缺 1 项 145、2 项 1894、3 项 1010、4 项 197、5 项 52、6 项 3325，
        // 合计 6,623，且没有「0 项」这一档）推出的「六项齐全 = 0 例」。
        // 两个数在同一个仓库里互相矛盾，且本字段经 denominatorLedger() 进
        // analysis-config.json 的 denominators[].definition —— 是**会发给外部机构**的
        // 定义文本，读者无从判断该信哪一个。
        // 处置是删掉那半句，而不是换成动态值：那句话的唯一作用是举例说明
        // 「齐全 ≠ 可用」，而例子举错了；前半句「齐全要求缺项 = 0」本身正确且不依赖任何数。
        // ⚠️ 不许补 assertEquals(41, …) 或 assertEquals(0, …) 把它钉住 ——
        // 这个数**已经变过一次而没人发现**（41 与 0 的矛盾即证据），
        // 补断言会把它从「与事实脱钩的数」升级成「契约」。
        out.add(denom("score_scored_n", "其中缺项 ≤1、可判读者", d.get("scoreN"),
                "SOFA 六项（呼吸/凝血/肝/循环/神经/肾）中缺项数 ≤ 1，"
                        + "即 SofaScore.researchUsable() 的 missingItemCount() <= 1"
                        + "（SofaScore.java 第 107–109 行；ChartService.SOFA_USABLE_MISSING = 1，"
                        + "第 454 行据此过滤）。**不是「六项齐全」**——齐全要求缺项 = 0。",
                PackConsistencyChecker.SRC_SCORE));
        out.add(denom("dictionary_total", "字典条目总数", d.get("dictTotal"),
                "dim_item 全量（del_flag='0'），不经过页面 MAX_ITEMS_PER_MODULE 截断",
                PackConsistencyChecker.SRC_VARIABLES));
        return out;
    }

    /**
     * PRD §3.4.1 那段固定一句，<b>逐字</b>（含反引号）。
     *
     * <p><b>为什么提成常量：</b>这句话要能被整句摘抄进论文方法学章节，故它同时是
     * 本包对外的口径声明与守卫的比对基准。内联在 {@link #denominatorRelations} 里
     * 意味着守卫只能靠 {@code contains("三种统计单元")} 这种弱判据——而弱判据
     * 在被改成「三者不等是正常的」之后照样绿。提成常量后守卫比对的是同一份字面量，
     * 改一个字就必须改常量（会触发这段注释被读一遍）。
     */
    public static final String DENOMINATOR_RELATION_NOTE =
            "本包的分母不止一个，且有意不相等：`base`（可用停留基数，未加任何纳排条件）> "
                    + "`cohort`（按当前条件纳排后）≥ 该图分母（该图可计算者）≥ 该图可判读者。"
                    + "**三者不相等不是数据错误，是三种统计单元。**";

    /**
     * 分母关系（PRD §3.4.1 的 {@code relations[]}）。
     *
     * <p><b>必须同时写「必须相等」与「允许不等」两组。</b>只写前者，读者看到
     * 两个不等就会当成缺陷去查数据；只写后者，读者会以为任何不等都正常。
     *
     * <p><b>逐条覆盖架构设计 §5.5.1 点名的全部关系</b>：必须相等三条
     * （{@code cohort = table1_total}、{@code cohort = dataset_row_count}、
     * {@code cohort = 三图 cohortTotal}），允许不等六条（{@code los_total ≤ cohort}、
     * {@code los_counted ≤ los_total}、{@code outcome_settled ≤ outcome_total}、
     * {@code score_cohort_scored ≤ score_cohort_total}、
     * {@code score_scored_n ≤ score_cohort_scored}、
     * {@code dictionary_total ≠ dataset_column_count}）。漏一条的后果不是报错，
     * 而是读者按缺的那条去「修数据」。
     */
    static List<Map<String, Object>> denominatorRelations(Map<String, Long> d, PackMeasures m) {
        List<Map<String, Object>> out = new ArrayList<>();

        // ---------------- 必须相等 ----------------
        out.add(relation("must_equal", "cohort = table1_total",
                "两者口径差一条 in_depart_time IS NOT NULL（分组 A / 分组 B，§6.1），"
                        + "本平台把它定为必须相等：当前实测相等（纯因此这批数据里没有"
                        + "缺入科时间的停留），一旦出现一条就会差 1。"
                        + "**不等的处置是拒绝出包**，平台已知缺陷 P-001，"
                        + "需由系统管理员修复口径后重试。",
                List.of("cohort", "table1_total")));
        out.add(relation("must_equal", "cohort = dataset_row_count",
                "宽表按同一筛选条件物化，故行数必须等于出包时的队列 n。"
                        + "不等说明数据集不是用这份条件建的，或构建后 dim_stay 变了。",
                List.of("cohort", "dataset_row_count")));
        out.add(relation("must_equal", "cohort = 三图 cohortTotal",
                "三张图各自独立实现取数、没有共用模板。不逐一比对，"
                        + "同类问题必然复发（T5.3b 实测已踩到：两张有 scope、一张忘了）。",
                List.of("cohort", "los_total", "outcome_total", "score_cohort_total")));

        // ---------------- 允许不等（每条都必须给出原因） ----------------
        out.add(relation("may_differ", "los_total ≤ cohort",
                "差额 = 缺入科时间、无法进入本图的停留数。差额 > 0 时包内图注必须"
                        + "写出这一层；差额 = 0 时不得写——凭空暗示有一批人被排除"
                        + "（实测已因此修过一处）。",
                List.of("los_total", "cohort")));
        out.add(relation("may_differ", "los_counted ≤ los_total",
                "counted = total − missing − nonPositive。实测空条件 6,623 / 6,515，"
                        + "差额 108 = 103（los_hours 为空，已入科未出科）+ 5（时长≤0）。"
                        + "「>90d」档（实测 118 例）是 counted 内部的一档，不是扣减项。",
                List.of("los_counted", "los_total")));
        out.add(relation("may_differ", "outcome_settled ≤ outcome_total",
                "settled = total − unknown。unknown 单列而不并入存活或死亡——"
                        + "两种合并都是编造；死亡率的分母用 settled，含进 total 会"
                        + "系统性低估死亡率。",
                List.of("outcome_settled", "outcome_total")));
        out.add(relation("may_differ", "score_cohort_scored ≤ score_cohort_total",
                "差额 = 该队列内无 SOFA 评分者。",
                List.of("score_cohort_scored", "score_cohort_total")));
        out.add(relation("may_differ", "score_scored_n ≤ score_cohort_scored",
                "实测「停留≥3天」为 3,849 / 3,849 / 94。94 远小于 3,849 是正常现象"
                        + "（六项中缺项 ≤1 才可判读，齐全要求缺项 = 0），"
                        + "但必须写出来，否则读者会拿 94 当分母。",
                List.of("score_scored_n", "score_cohort_scored")));
        out.add(relation("may_differ", "dictionary_total ≠ dataset_column_count",
                "字典为 dim_item 全量条目数（一个变量一行，摊平后 " + fmtNum(d.get("dictTotal"))
                        + " 项），宽表为派生列（" + m.datasetColumnCount + " 列），"
                        + "两者维度不同，**这条每次都不等**，不是数据缺失。",
                List.of("dictionary_total")));

        // ---------------- 那句固定一句 ----------------
        // 归到 may_differ 组内：它与上面六条讲的是同一件事（为什么不等是设计），
        // 单独成条会让 kind 出现第三种值，而读者按 kind 分派时只期望两种
        out.add(relation("may_differ", "三种统计单元（总纲）", DENOMINATOR_RELATION_NOTE,
                List.of("base", "cohort", "los_total", "los_counted",
                        "outcome_settled", "score_cohort_scored", "score_scored_n")));
        return out;
    }

    /** 千分位，只用于分母文案。null 写「(未取到)」而不是 0 */
    private static String fmtNum(Long v) {
        return v == null ? "(未取到)" : String.format(java.util.Locale.ROOT, "%,d", v);
    }

    private static Map<String, Object> denom(String id, String label, Long value,
                                             String definition, String sourceApi) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("label", label);
        // 值为 null 时写 null：与「0」是两件事，而读者会去算
        r.put("value", value);
        r.put("definition", definition);
        r.put("source_api", sourceApi);
        return r;
    }

    private static Map<String, Object> relation(String kind, String rule,
                                                String explain, List<String> ids) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("kind", kind);
        r.put("rule", rule);
        r.put("explain", explain);
        r.put("applies_to", ids);
        return r;
    }

    /** 取数原文里的 scope 回显。缺失写「(未取到)」，不猜 */
    private static String scopeOf(ChartExportService.Built built) {
        if (built == null || built.source() == null) {
            return "(未取到)";
        }
        Object s = built.source().get("scope");
        return s == null ? "(未取到)" : String.valueOf(s);
    }

    /**
     * 指纹参与计算的输入清单（逐项）。
     *
     * <p><b>必须与 {@code PackConsistencyChecker.fingerprintOf} 的串接顺序逐项一致。</b>
     * 两份清单分叉时，接收方拿着 {@code fingerprint_inputs} 自己复算会得到另一个值，
     * 而他无法判断是「作者写错了清单」还是「数据变了」。
     * 本清单是**说明用**（给人读），真正的算法在 {@code fingerprintOf} 一处。
     */
    public static List<String> fingerprintInputs() {
        return List.of(
                "where_clause（编译后 WHERE，只含 ? 占位符）",
                "params_json（绑定参数，ManifestService.paramsJson 序列化）",
                "algorithm_versions（manifest）",
                "dictionary_version（manifest）",
                "app_version（manifest）",
                "base_available（未加条件的可用停留数）",
                "cohort（本次队列 n）",
                "table1.total（Table 1 取数行数）",
                "table1.rows（Table 1 变量行数）",
                "los.total（停留时长图分母）",
                "los.counted（停留时长图进图数）",
                "outcome.total（结局构成图分母）",
                "outcome.settled（结局构成图已结算数）",
                "score.cohort_total（评分图队列分母）",
                "score.cohort_scored（评分图队列中有评分数）",
                "score.n（评分图可判读 n）");
    }

    // ================================================================
    // 从 items 派生的一个映射
    // ================================================================

    /**
     * 允许出包但必须标注的缺口（{@code INDEX.md} 的缺口声明区）。
     *
     * <p><b>判据是 {@link ConsistencyItem#softGap()}，不是 {@code verdict == UNKNOWN}：</b>
     * 「UNKNOWN 是否允许出包」取决于它属分母类还是证据类，而那条规则只写在
     * {@code ConsistencyItem#blocks()} 一处。在这里重算会得到第二份规则，
     * 两份在某人只改一处时必然不同——表现为「INDEX 把某个缺口当正常、
     * 校验记录把它当阻断」，而同一份包里两种说法。
     *
     * <p>文案形态取 {@code 项名：说明}，与 {@code PrecheckResult.of} 里的拼法一致：
     * 诊断页与包内两处并列阅读时，读者不该看到同一件事有两种说法。
     */
    static List<String> softGapsOf(List<ConsistencyItem> items) {
        List<String> gaps = new ArrayList<>();
        for (ConsistencyItem it : items) {
            if (it.softGap()) {
                gaps.add(it.name() + "：" + it.explain());
            }
        }
        return gaps;
    }

    // ================================================================
    // 三个身份
    // ================================================================

    /**
     * {@code pack_fingerprint} = SHA-256 over 21 个 {@code path:hash}，按 path 字典序。
     *
     * <p><b>为什么排除 {@code INDEX.md}：</b>见类注释。一句话：它是最下游
     * （对照表依赖其余所有人的哈希），纳进来就成环。
     *
     * <p><b>为什么用 {@code path:hash} 而不是只 hash：</b>只串 hash 时，
     * 两个文件互换名字会得到同一个 {@code pack_fingerprint}——
     * 而「los.png 与 outcome.png 内容互换」正是最需要被发现的错误。
     *
     * <p><b>串接用 {@code \n} 分隔并逐行：</b>与 {@code SHA256SUMS.txt} 的行结构一致，
     * 接收方可以「去掉 sha256sum 的两个空格换成冒号」自行复算，
     * 而不需要任何额外工具。这是本值唯一能被外部独立验证的形态。
     */
    static String packFingerprint(List<PackFile> files) {
        return packFingerprint(files, FINGERPRINT_COVERED);
    }

    /** 含附加图时的指纹覆盖校验；基础数仍只有 {@link #FINGERPRINT_COVERED} 一处 */
    static String packFingerprint(List<PackFile> files, int expectedCovered) {
        List<PackFile> covered = new ArrayList<>();
        for (PackFile f : files) {
            // 被校验、且不是 INDEX.md
            if (f.verified() && !P_INDEX.equals(f.path())) {
                covered.add(f);
            }
        }
        if (covered.size() != expectedCovered) {
            throw new PackBuildException("packFingerprint",
                    "pack_fingerprint 覆盖 " + covered.size() + " 项，必须为 "
                            + expectedCovered + " 项（= " + (expectedCovered + 1)
                            + " 被校验 − INDEX.md）。写成 " + (expectedCovered - 1)
                            + " 会漏掉 manifest.csv，而它承载全部证据项。", null);
        }
        covered.sort(Comparator.comparing(PackFile::path));

        StringBuilder sb = new StringBuilder(covered.size() * 90);
        for (PackFile f : covered) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(f.path()).append(':').append(PackTextWriter.sha256Hex(f.bytes()));
        }
        // 走 ManifestService 的同一实现：包侧另写一份 MessageDigest 会让
        // 大小写或填充差异导致「同一份内容算出两个指纹」
        return com.ccr.web.ManifestService.sha256(sb.toString());
    }

    /** 逐件 SHA-256，供 INDEX.md 的对照表用。键是路径 */
    private static Map<String, String> indexHashes(List<PackFile> files) {
        Map<String, String> m = new LinkedHashMap<>();
        for (PackFile f : files) {
            m.put(f.path(), PackTextWriter.sha256Hex(f.bytes()));
        }
        return m;
    }

    /**
     * {@code SHA256SUMS.txt} 的实际覆盖行数（不含注释与空行）。
     *
     * <p>不数 {@code files} 里 {@code verified} 的个数：那是「我以为写了几行」，
     * 而这里要的是「文件里真的有几行」。两者不等时，错的一定是序列化那一步。
     */
    private static int countSumLines(List<PackFile> files) {
        for (PackFile f : files) {
            if (P_SUMS.equals(f.path())) {
                String text = new String(f.bytes(), StandardCharsets.UTF_8);
                int n = 0;
                for (String line : text.split("\n", -1)) {
                    if (line.isBlank() || line.startsWith("#")) {
                        continue;
                    }
                    n++;
                }
                return n;
            }
        }
        return 0;
    }

    // ================================================================
    // selfCheckIndex
    // ================================================================

    /**
     * 自我校验：{@code INDEX.md} 对照表列出的路径集合 == 其余 21 个被校验文件的路径集合。
     *
     * <p><b>为什么必须有这一条，而不是「生成时自然会列全」：</b>
     * 漏列一件的失败模式是<b>接收方以为拿到了完整的包，而清单里也没提</b>——
     * 那比报错危险得多，因为它不会引发任何追问。
     * 反过来说，多列一件同样糟：接收方按索引找不到那个文件，会以为包在传输中丢了。
     *
     * <p><b>为什么方法名带 {@code selfCheck} 且是 {@code private}：</b>
     * 它不是对外能力，只是本类的一条自检。测试通过反射调用并传入残缺列表来反证它真的会抛
     * （见 {@code PackDeterminismGuardTest}）——「守卫本身没被写坏」只能这样证明。
     *
     * @param files 已产出的文件列表，<b>必须含 {@code INDEX.md}</b>
     * @throws PackBuildException 列出多列或漏列的每一个具体路径
     */
    private void selfCheckIndex(List<PackFile> files) {
        selfCheckIndex(files, allPaths());
    }

    /** 含附加图时的索引自检：路径基准由调用方按实际规格给出 */
    private void selfCheckIndex(List<PackFile> files, List<String> expectedPaths) {
        PackFile index = null;
        Set<String> actual = new LinkedHashSet<>();
        for (PackFile f : files) {
            if (P_INDEX.equals(f.path())) {
                index = f;
            } else if (f.verified()) {
                actual.add(f.path());
            }
        }
        if (index == null) {
            throw new PackBuildException("selfCheckIndex",
                    "文件列表里没有 " + P_INDEX + "，无法自检对照表。", null);
        }
        int expectedVerified = expectedPaths.size() - UNVERIFIED_PATHS.size();
        if (actual.size() != expectedVerified - 1) {
            throw new PackBuildException("selfCheckIndex",
                    "被校验文件（除 " + P_INDEX + "）共 " + actual.size() + " 件，必须为 "
                            + (expectedVerified - 1) + " 件。", null);
        }

        Map<String, Boolean> listed = parseIndexRows(
                new String(index.bytes(), StandardCharsets.UTF_8));

        // 【先查「差了哪几件」，再查行数】顺序不能反：先查行数只会得到
        // 「24 行里有 23 行」这种不含名字的报文，而 PRD §7.1 第 8 条要求
        // 拒绝报文必须列出缺哪几个具体文件。行数不符只是那几件缺失的必然推论
        List<String> missing = new ArrayList<>();
        List<String> extra = new ArrayList<>();
        for (String p : expectedPaths) {
            if (!listed.containsKey(p)) {
                missing.add(p);
            }
        }
        for (String p : listed.keySet()) {
            if (!expectedPaths.contains(p)) {
                extra.add(p);
            }
        }

        // 【被校验列必须与 PackFile.verified 一致】
        // 路径齐备但标记错的索引，形式上完全合格：若把某件被校验文件标成「否」，
        // 接收方就不会去核对它——文件被改过也无人发现
        Map<String, Boolean> expectVerified = new LinkedHashMap<>();
        for (PackFile f : files) {
            expectVerified.put(f.path(), f.verified());
        }
        for (Map.Entry<String, Boolean> e : expectVerified.entrySet()) {
            Boolean got = listed.get(e.getKey());
            if (got == null) {
                continue;   // 已进 missing
            }
            if (got != e.getValue()) {
                extra.add(e.getKey() + "（被校验列应为「"
                        + (e.getValue() ? "是" : "否") + "」）");
            }
        }

        if (!missing.isEmpty() || !extra.isEmpty() || listed.size() != expectedPaths.size()) {
            StringBuilder msg = new StringBuilder("INDEX.md 对照表与实际文件不符（")
                    .append("对照表 ").append(listed.size()).append(" 行，应为 ")
                    .append(expectedPaths.size()).append(" 行）：");
            if (!missing.isEmpty()) {
                msg.append("漏列 ").append(missing.size()).append(" 件（")
                        .append(String.join("、", missing))
                        .append("）；");
            }
            if (!extra.isEmpty()) {
                msg.append("多列或标记错 ").append(extra.size()).append(" 件（")
                        .append(String.join("、", extra))
                        .append("）；");
            }
            msg.append("接收方会按对照表判断包是否完整，故漏列与多列都不允许。");
            throw new PackBuildException("selfCheckIndex", msg.toString(), null);
        }
    }

    /**
     * 从 {@code INDEX.md} 正文里解析出对照表的每一行：路径 → 是否被校验。
     *
     * <p><b>必须用标记块定位，不能「找第一个以 | 开头的行」：</b>{@code INDEX.md}
     * 里「分母」那段也是表格（{@code | 分母 | 值 | 含义 |}），
     * 用「第一个表格」会把分母表当成文件清单，于是「漏一件」永远查不出来——
     * 而这条守卫的存在理由正是抓漏件。<b>标记块写在 {@code PackTextWriter.indexMd} 里</b>，
     * 两处的字面量 {@code <!-- files:begin -->} / {@code <!-- files:end -->} 必须一致。
     *
     * <p><b>「被校验」列也要解析，不能只看路径在不在：</b>若索引把某件被校验文件
     * 标成「否」，接收方就不会去核对它——文件被改过也无人发现。
     * 路径齐备但标记错的索引，形式上完全合格。
     *
     * @return 路径 → 被校验（{@code 是} 为 true）。标记缺失时返回空 Map，
     *         由调用方报「行数不足」——那个报文本身指出了标记块丢了
     */
    static Map<String, Boolean> parseIndexRows(String md) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        if (md == null) {
            return out;
        }
        final String begin = "<!-- files:begin -->";
        final String end = "<!-- files:end -->";
        int b = md.indexOf(begin);
        int e = md.indexOf(end);
        if (b < 0 || e < 0 || e < b) {
            return out;
        }
        String block = md.substring(b + begin.length(), e);
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("|")) {
                continue;
            }
            // 表头分隔行（|---|---|...）不是数据行
            if (t.startsWith("|---") || t.startsWith("| ---")) {
                continue;
            }
            String[] cells = t.split("\\|", -1);
            // t 以 | 开头，cells[0] 为空串；列序：路径|用途|字节数|SHA-256|被校验
            if (cells.length < 6) {
                continue;
            }
            String path = cells[1].trim();
            if (path.isEmpty() || "路径".equals(path)) {
                continue;
            }
            out.put(path, "是".equals(cells[5].trim()));
        }
        return out;
    }

    /**
     * 断言 {@code INDEX.md} 内不含 {@code pack_fingerprint} / {@code pack_id}。
     *
     * <p><b>为什么这一条要写在构建流程里，而不只写在测试里：</b>
     * 测试只能覆盖被写出来的那条路径。将来若有第二个入口产出索引
     * （比如「重生成时复用旧索引」），测试不覆盖它，而这条断言会。
     * 两者都保留：测试是回归，这里是不变量。
     */
    private static void assertNoPackIdentityIn(List<PackFile> files, String path,
                                               String packFp) {
        for (PackFile f : files) {
            if (!path.equals(f.path())) {
                continue;
            }
            String text = new String(f.bytes(), StandardCharsets.UTF_8);
            String packId = PACK_ID_PREFIX + packFp.substring(0,
                    Math.min(PACK_ID_CHARS, packFp.length()));
            if (text.contains("pack_fingerprint") || text.contains("pack_id")
                    || text.contains(packFp) || text.contains(packId)) {
                throw new PackBuildException("selfCheckIndex",
                        "INDEX.md 内出现了 pack_fingerprint / pack_id。"
                                + "这两个值只允许进 SHA256SUMS.txt 首行注释与 PACK-LOG.txt——"
                                + "写进索引会让「索引 → 指纹 → pack_id → PACK-LOG」这条链"
                                + "多出一条回边，而回边会让两次出包的索引无法逐字节相同。", null);
            }
        }
    }

    // ================================================================
    // 小工具
    // ================================================================

    /**
     * 件数断言。
     *
     * <p><b>为什么每一步都断言，而不是最后只查一次总数：</b>
     * 最后查一次只能说明「总数是 24」，而「总数对但其中两件互换了位置」
     * （如 strobe 少一件、figures 多一件）同样能凑出 24。
     * 分段断言让「哪一段少/多了」立即暴露。
     */
    private static void requireCount(List<PackFile> files, int expected, String what) {
        if (files.size() == expected) {
            return;
        }
        List<String> present = new ArrayList<>();
        for (PackFile f : files) {
            present.add(f.path());
        }
        List<String> missing = PackFile.missingPaths(files, VERIFIED_PATHS);
        String detail = missing.isEmpty()
                ? "多了：" + String.join("、", diff(present, VERIFIED_PATHS))
                : "缺少：" + String.join("、", missing);
        throw new PackBuildException("assemble",
                what + "共 " + files.size() + " 件，必须为 " + expected + " 件。" + detail,
                null);
    }

    /** 找出 {@code present} 里不在 {@code expected} 里的路径 */
    private static List<String> diff(List<String> present, List<String> expected) {
        List<String> out = new ArrayList<>();
        for (String p : present) {
            if (!expected.contains(p)) {
                out.add(p);
            }
        }
        return out.isEmpty() ? List.of("（无）") : out;
    }

    /** 一件「包内新建序列化」产物。被校验，来源 {@code GENERATED} */
    private static PackFile generated(String path, byte[] bytes) {
        return new PackFile(path, PackFile.Kind.GENERATED, true, bytes);
    }

    private static String firstOr(List<String> list, String fallback) {
        return list == null || list.isEmpty() ? fallback : list.get(0);
    }
}

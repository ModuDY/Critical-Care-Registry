package com.ccr.web.stats.pack;

import com.ccr.stats.EffectSize;
import com.ccr.stats.HypothesisTest;
import com.ccr.web.ManifestService;
import com.ccr.web.cohort.MetricRegistry;
import com.ccr.web.stats.ChartService;
import com.ccr.web.stats.Table1Service;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * 包内文本产物的序列化（T7.2c）。
 *
 * <p><b>本类只有静态方法、没有字段。</b>理由不是风格，而是「同一份输入必须产出同一份字节」：
 * 一旦这里持有什么可变状态（缓存、计数器、最近一次的输出路径），
 * 两次出包就可能因为该状态不同而写出不同字节，而确定性守卫测的正是这一点。
 * 无状态让「不确定」在结构上不可能发生，而不是靠人记得别用。
 *
 * <p><b>为什么序列化集中在一个类，而不是每件产物各写一处：</b>
 * 三条硬约束（BOM 只给 {@code table1.csv}、字典行数必须等于源行数、
 * {@code analysis-config.json} 不得泄露部署拓扑）都是「一处写错就要重发整包」的级别，
 * 而它们分散在五个类里时，没有任何一个地方能同时看到它们。
 *
 * <p><b>与 {@code /api/packs/precheck.csv} 的关系：</b>
 * {@link #consistencyCsv} 是<b>包内校验记录与预检下载共用的唯一实现</b>。
 * 若让端点自己拼一份，两份 CSV 会在某人只改一处时静默分叉——
 * 用户会拿到「预检说 PASS、包内说 FAIL」的同一个数据集，而两边都自称权威。
 * 故本方法只接受 {@link PrecheckResult}，不接受「已经摊平的行」。
 */
public final class PackTextWriter {

    /** 统一换行符。用 {@code \n} 而不是平台分隔符：接收方在 Linux 上跑 {@code sha256sum -c} */
    static final String NL = "\n";

    /**
     * UTF-8 BOM 三字节。
     *
     * <p><b>只加在 {@code table1/table1.csv}。</b>Excel 双击打开无 BOM 的 UTF-8 CSV
     * 会把中文显示成乱码，而 Table 1 最常见的用法正是「编辑直接打开看一眼」；
     * 反过来 {@code table1.md} 带 BOM 时，部分 Markdown 解析器把 BOM 当正文首字符，
     * 首行标题前面多一个不可见字符，渲染成乱码方块。两处都加是常见错法，
     * 故这两条写在同一个类里、写成两个方法名互不相同的方法，避免复制粘贴拿错。
     */
    static final byte[] BOM = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    /** JSON 序列化器。只用于 {@code analysis-config.json}，靠 {@link LinkedHashMap} 保键序 */
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 包内 24 件的中文用途。**键必须与 {@link PackBuilder} 的路径常量逐字一致**。
     *
     * <p>用途写在 INDEX.md 的对照表里，是 PRD §3.1「砍掉会怎样」那一列的浓缩版：
     * 没有它，22 个 ASCII 文件名的 ZIP 打开是一堆缩写，
     * 接收方最典型的后果是把 A 批次的图配 B 批次的表。
     */
    static final Map<String, String> PURPOSE = Map.ofEntries(
            Map.entry("INDEX.md", "包的身份证与目录：指纹、绑定声明、分母、逐文件对照表、缺口声明"),
            Map.entry("manifest.csv", "数据集快照证据（两列标签/值）：证明用的是哪批数据、哪版算法"),
            Map.entry("analysis-config.json", "分析配置：条件原文、编译后 WHERE、绑定参数、统计口径与各版本"),
            Map.entry("consistency-check.csv", "包内一致性校验记录（含两侧数字与来源接口，可自行复核）"),
            Map.entry("strobe/strobe-flow.csv", "STROBE 纳排数据：每步剩余/排除/累计排除，方法学段落可直接引用"),
            Map.entry("strobe/strobe-flow.svg", "STROBE 纳排图（矢量）：期刊要求的纳排流程"),
            Map.entry("strobe/strobe-flow.png", "STROBE 纳排图（300dpi 位图）：投稿系统与 PPT 用"),
            Map.entry("table1/table1.csv", "Table 1 全量（UTF-8 BOM，可直接进 Excel/统计软件）"),
            Map.entry("table1/table1.md", "Table 1 人读版（Markdown，含单位与缺失说明）"),
            Map.entry("figures/los.png", "停留时长分布（300dpi 位图）"),
            Map.entry("figures/los.svg", "停留时长分布（矢量，可编辑）"),
            Map.entry("figures/los.pdf", "停留时长分布（矢量印刷版，文字已转路径）"),
            Map.entry("figures/los-data.csv", "停留时长分布的绘图数据（与图上柱高逐格一致）"),
            Map.entry("figures/outcome.png", "结局构成（300dpi 位图）"),
            Map.entry("figures/outcome.svg", "结局构成（矢量，可编辑）"),
            Map.entry("figures/outcome.pdf", "结局构成（矢量印刷版，文字已转路径）"),
            Map.entry("figures/outcome-data.csv", "结局构成的绘图数据（与图上柱高逐格一致）"),
            Map.entry("figures/score.png", "SOFA 器官功能分项（300dpi 位图）"),
            Map.entry("figures/score.svg", "SOFA 器官功能分项（矢量，可编辑）"),
            Map.entry("figures/score.pdf", "SOFA 器官功能分项（矢量印刷版，文字已转路径）"),
            Map.entry("figures/score-data.csv", "SOFA 器官功能分项的绘图数据（与图上柱高逐格一致）"),
            Map.entry("dictionary/variable-dictionary.csv", "变量字典全量（逐模块摊平，证明未截断）"),
            Map.entry("PACK-LOG.txt", "出包留痕：包标识、时间、人、接收方、用途（每次必然不同）"),
            Map.entry("SHA256SUMS.txt", "22 件逐文件 SHA-256，可直接 sha256sum -c；首行注释给包级指纹"));

    /**
     * PRD §4.1.1 原文，<b>逐字</b>，其中两处 {@code DS-xxx} 是占位符（{@code %s}）。
     *
     * <p><b>为什么在代码里写死整段而不是从文档读：</b>这段是包对外唯一的诚实边界声明。
     * 从文档读意味着「文档改了、包里的声明跟着改」，而这句话的价值恰恰在于
     * 它是一份<b>冻结的承诺</b>——三年后打开包的人看到的必须是当时说的话。
     * 改动它必须是一次有意识的代码修改（并触发本条注释被读一遍）。
     *
     * <p><b>为什么是模板而不是成品，且做成 {@code static final} 常量：</b>
     * 这段字同时进 {@code INDEX.md} 首段与 {@code analysis-config.json} 的
     * {@code binding.note}。若两处各抄一遍，交接时必然有一处被顺手改写
     * （最典型的改法是把三个限定省掉、写成「本包绑定了数据集版本，结果可复现」——
     * 读起来更顺，也正是最危险的一句）。两处都只能从
     * {@link #bindingNote(String)} 取，于是「说法不一致」在结构上不可能发生。
     *
     * <p><b>占位符替换后仍须逐字相同</b>：守卫 {@code PackDeterminismGuardTest}
     * 断言 {@code indexMd} 与 {@code analysisConfig} 的输出都<b>包含</b>
     * 同一个替换结果（PRD §9 E4 要求「{@code assertEquals} 级别，不是意思相近」）。
     */
    public static final String BINDING_NOTE_TEMPLATE =
            "本包的 Table 1、STROBE 纳排、三张图与绘图数据，均为出包时刻在科研库活表上按筛选条件"
                    + "实时计算，**不是从数据集 `%1$s` 的冻结宽表读出**。`dataset_version`"
                    + "（= 数据集编码 `%1$s`）回答「哪一版分析」，`compute_fingerprint` 回答"
                    + "「这一刻算出了什么」——两者构成包的身份。若源数据或派生算法被重算，"
                    + "重出包会得到新的 `compute_fingerprint`：那说明**数据变了，不是包坏了**。"
                    + "本包能证明「这批数字是在这一版上、用这套算法与字典、在这一刻算出来的，"
                    + "且包内数字自洽」；不能证明「从源库重跑可复现」，因为源抽取水位与源码提交"
                    + "当前缺失（见缺失证据清单）。";

    /**
     * PRD §4.1.1 的实际文本：把模板里的 {@code DS-xxx} 换成真实数据集编码。
     *
     * <p><b>这是 {@code binding.note} 与 {@code INDEX.md} 首段唯一的生产入口。</b>
     * 两处都不许自行 {@code String.format}，更不许写字面量——
     * 一旦有两份拼装代码，它们在某人只改一处时会静默分叉，而分叉的表现是
     * 「{@code INDEX.md} 与 {@code analysis-config.json} 说法不一致」，
     * 接收方会以为两个文件来自不同的包。
     */
    public static String bindingNote(String datasetCode) {
        String code = datasetCode == null || datasetCode.isBlank() ? "DS-xxx" : datasetCode;
        // Locale.ROOT：这段文本会进字节哈希，任何区域设置影响数字/排序都会改字节
        return String.format(Locale.ROOT, BINDING_NOTE_TEMPLATE, code);
    }

    /** PRD §4.1.2 原文：给接收方的操作指引。与 §4.1.1 并列，两句都要有 */
    public static final String RECIPIENT_NOTE =
            "若两份包的 `compute_fingerprint` 不同，请先比对 `analysis-config.json` 里的 "
                    + "`algorithm_versions`、`dictionary_version`、`app_version` 三项——"
                    + "它们通常是差异来源。若三项完全相同而指纹不同，说明是数据本身变了，"
                    + "此时两份包的数字**不应混用**。";

    /** 指纹边界声明。PRD §4.1 末段，必须原样进 {@code INDEX.md} */
    public static final String FINGERPRINT_BOUNDARY =
            "`app_version` 在「代码改了但没升版本号」时不变，故 `compute_fingerprint` "
                    + "变化不足以证明代码变了，也不足以证明代码没变。";

    /**
     * {@code statistics.p_correction} 的取值：<b>字面量三字符 {@code "none"}</b>。
     *
     * <p><b>为什么必须是字面量、且必须与 {@link #P_CORRECTION_NOTE} 分成两个键：</b>
     * 把「值」与「整段中文声明」塞进同一个字符串时，任何想断言「本包未校正」的检查
     * 都只能做<b>子串匹配</b>，而子串匹配在一句话被改成「未校正（除亚组分析外）」后
     * 照样绿——那正是本类反复在防的弱判据形态。拆开后这里可以
     * {@code assertEquals("none", ...)} 级别地判等：值变了就红，措辞怎么改都不影响。
     *
     * <p><b>为什么不是布尔 {@code false}：</b>将来若做了校正（{@code "holm"} /
     * {@code "bh"}），一个字符串能直接说「用哪种」，布尔只能再开一个键——
     * 而「再开一个键」正是本 PRD 一直在避免的「同一口径两份」。
     */
    public static final String P_CORRECTION_NONE = "none";

    /**
     * {@code statistics.p_correction_note}：那句完整中文声明。
     *
     * <p><b>措辞为什么不能随实现漂移：</b>它是本包<b>唯一一句接收方会直接抄进论文
     * Limitations 的话</b>。两次投稿之间措辞一变，同一课题的两篇论文就会对同一件事
     * 有两种说法。故它是常量，且有守卫按常量判等（不是「意思相近」）。
     *
     * <p><b>为什么不必与 {@code INDEX.md} 缺口声明第 5 句逐字相同：</b>两者受众不同——
     * 本条是「这份分析配置的口径」（写给读 JSON 的人），第 5 句是「本表的统计局限」
     * （写给抄 Limitations 的人），后者还要带 {@code N}。**两者不得互相矛盾**，
     * 但也不许合并成一句：合并后 JSON 侧就得带一个与它无关的 N。
     */
    public static final String P_CORRECTION_NOTE =
            "**未做多重比较校正**。本表 p 值为逐项双侧检验的原始值，"
                    + "不作为确证性结论使用。此声明必须与 Table 1 表头一致。";

    /**
     * {@code statistics.continuous_summary}：正态/偏态各报什么统计量。
     *
     * <p><b>它与 {@code normality_rule} 不是重复，不许合并：</b>
     * 前者说「表里这个数长什么样」，后者说「凭什么判它正态」。合并成一个键时，
     * 读者看到「正态时给 mean±SD」会以为这里也定义了正态判据——而实际没有，
     * 那正是「你按 SW 判、我按偏度判」的起点。
     *
     * <p><b>提成常量的理由：</b>{@code statistics.continuous} 的后半句与本节说的是
     * 同一件事。两处各写一遍时，某人改一处而漏另一处，包里就是
     * 「continuous 说 mean±SD、continuous_summary 说 median[IQR]」——
     * 两份都在、都读得通、互相矛盾。用同一个常量取，改一处必然改两处。
     *
     * <p><b>为什么拆成 {@link #CONTINUOUS_SHAPE} + 一句百分比说明：</b>
     * {@code continuous} 只需要「形态」那半句，把整段（含百分比那句）拼进去会
     * 让连续变量的口径里混进一句讲百分比的话。故拆开：{@code continuous} 引用
     * {@code CONTINUOUS_SHAPE}，本节 = {@code CONTINUOUS_SHAPE} + 百分比说明。
     * <b>两个产物都由同一个子串拼出，矛盾在结构上不可能发生。</b>
     * （此前 {@code CONTINUOUS_SUMMARY} 虽已提出，但 {@code continuous} 仍是手写的
     * 逐字副本——注释写着「两处从同一个常量取」，而代码并没有，注释在撒谎。）
     */
    public static final String CONTINUOUS_SHAPE =
            "正态时给「均值 ± 标准差」，否则给「中位数 [Q1, Q3]」";

    public static final String CONTINUOUS_SUMMARY =
            CONTINUOUS_SHAPE + "；百分比的非缺失分母，不含缺失。";

    // ================================================================
    // 缺口声明的固定文案（PRD §4.2.1）
    // ================================================================
    //
    // 【为什么这五句必须是常量，而不是在 indexMd 里拼】
    // 动态拼出来的中文会随实现改动而漂移，而漂移在这类文本上没有任何症状——
    // 它不报错，只让一年后的两份包对同一件事有两种说法。而第 5 句是
    // **接收方唯一会直接抄进论文 Limitations 的那一句**：它一旦漂移，
    // 同一课题两次投稿的 Limitations 就不一致。
    // 常量让守卫能按「包含该常量原文」断言（不是「意思相近」）。
    //
    // 【计数口径：五句叫法保留，实现里是 6 个常量、任一份包恰好出现 5 个】
    // 第 5 与 5b 互斥：`N > 0 ? GAP_5(N) : GAP_5B(原因)`。
    // 不写成「一句带条件的文案」：压成一句时唯一可行的写法是让 N 处留空或写「若干」，
    // 而那样它就失去了「带上 N 才有量」的全部价值。

    /** 第 1 句：包的**能力边界**。缺了它，「包内自洽」会被读成「结果可复现」。 */
    public static final String GAP_1 =
            "本包不能证明「从源库重跑可复现」。源抽取水位与源码提交当前缺失，"
                    + "故本包只证明「这批数字是用这一版代码/算法/字典/条件算出来的，且包内数字自洽」。";

    /** 第 2 句：自我否证式的坦白。**后半句「也不足以证明代码没变」一个字都不能删**—— */
    /** 只留前半句会读成「指纹可能变，但代码没变」，正好读反。 */
    public static final String GAP_2 =
            "代码版本由应用版本号承担；应用版本号在「代码改动但未升版本号」时不会变。"
                    + "故 compute_fingerprint 变化不足以证明代码变了，也不足以证明代码没变。";

    /**
     * 第 3 句：字典与宽表的维度差（模板，两个 {@code %d}）。
     *
     * <p><b>为什么这条必须每份包都写：</b>它<b>每次都不等，且看起来像 bug</b>。
     * 不写，读者第一反应是「字典和表对不上，这份材料不可信」。
     */
    public static final String GAP_3_TEMPLATE =
            "本包的字典为 dim_item 全量（%d 条），宽表为派生列（%d 列），"
                    + "两者维度不同，此处数量不等属预期，不是数据缺失。";

    /** 第 4 句：唯一一条「不写就会被投诉、而投诉修不了」的声明（离线构建不引 PDF 库）。 */
    public static final String GAP_4 =
            "PDF 图件的文字已转为路径、未嵌入字体，故 PDF 内文字不可检索、不可复制；"
                    + "需要可编辑文字请用 SVG 或对应 -data.csv。";

    /**
     * 第 5 句：`N > 0` 时使用。**这是接收方会直接抄进论文 Limitations 的那一句。**
     *
     * <p>{@code N} 是占位符，取 {@code test.computed == true} 的行数（PRD §3.4.3）。
     * <b>不许从 CSV 数 p 列</b>：{@code formatP()} 在 {@code pValue == null} 时返回
     * {@code "—"}，数非空会恒等于总行数；数可 parse 的会漏掉 {@code p<0.001} 的转义文本。
     */
    public static final String GAP_5_TEMPLATE =
            "Table 1 各变量 p 值均为未校正的原始 p 值；同一批病例上共进行 %d 次组间比较，"
                    + "未做多重比较校正。按 0.05 水平逐项解读时假阳性风险高于名义水平；"
                    + "SMD 与样本量无关，建议与 p 值并列解读。";

    /**
     * 第 5b 句：`N = 0` 时**替代**第 5 句。{@code %s} 是原因。
     *
     * <p><b>为什么必须有替代句：</b>{@code N = 0} 是可达状态。此时照发第 5 句，
     * 包里会写「共进行 0 次组间比较，未做多重比较校正」——一句自相矛盾的声明，
     * 而它正是接收方会抄进论文的那一句。
     */
    public static final String GAP_5B_TEMPLATE =
            "本表未进行组间假设检验（N = 0）：%s。"
                    + "本表 p 列各格为「—」或空，属预期，不是计算失败。";

    /**
     * 5b 原因之一：多组比较未实现（{@code %d} 是组数）。
     *
     * <p>PRD §4.2.1 只列了两种，「措辞固定为两种」。实测可达的拒算路径有七条，
     * 因此本类给出<b>三个</b>原因常量（见 {@link #GAP_5B_REASON_OTHER} 的注释）。
     */
    public static final String GAP_5B_REASON_MULTI =
            "按该分组变量共 %d 组，多组比较需方差分析或 Kruskal-Wallis，本版未实现";

    /** 5b 原因之二：每组例数不足阈值（{@code %d} 是 `MIN_GROUP_N`）。 */
    public static final String GAP_5B_REASON_SMALL =
            "各组例数不足 %d，p 值不稳定故不计算";

    /**
     * 5b 原因之三：**这条 PRD 没写，但不可省**（已回报 team-lead，待裁）。
     *
     * <p><b>为什么必须加：</b>措辞固定为两种时会出现「假 5b」——
     * {@code Table1Service} 在 {@code descriptiveOnly} 行（{@code sofaMissing} /
     * {@code outcome}）与「分组只有一个取值」时不计算检验，此时 {@code N = 0}
     * 但<b>既非多组、也非小样本</b>。照发「各组例数不足 10」会把一句
     * <b>与事实不符的原因</b>写进包里——而那正是会被抄进论文 Limitations 的一行。
     * 故宁可多一个常量，也不能让包里的原因说假话。
     */
    public static final String GAP_5B_REASON_OTHER =
            "本表各行均为描述性指标（数据质量指标或与分组变量同义），"
                    + "或本次分组不足以构成两组，故不做组间检验";

    /**
     * 包生成规则版本。改任一件产物的格式都必须改这个值。
     *
     * <p><b>为什么它必须存在：</b>接收方拿到两个包、指纹不同时，除了「数据变了」
     * 还有一种可能——「包格式改版了」。没有这个字段，两者无法区分，
     * 而处置完全不同（前者要重写论文数字，后者只需换工具重读）。
     *
     * <p><b>1.1：{@code table1.csv} / {@code table1.md} 各增一列 {@code n}</b>
     * （该行非缺失例数），并新增「评分口径」注释。仅凭 {@code 6.6 ± 1.3}
     * 无法判断它基于 21 例还是 6,000 例，而 SOFA 行正是那种「n 远小于总体 N」的行。
     * 列数变化属于格式变更，按本常量的规则必须升版。
     */
    public static final String PACK_FORMAT_VERSION = "1.1";

    /**
     * 包内字段规则版本（整数）。进 {@code analysis-config.json} 的 {@code schema} 节。
     *
     * <p><b>与 {@link #PACK_FORMAT_VERSION} 同源，但形态不同：</b>PRD §3.4 要求
     * {@code pack_rule_version / schema_version} 是「随包格式变更递增」的整数；
     * 而 {@code pack_format_version} 是给人读的字符串，进 {@code PACK-LOG} 与 {@code INDEX}。
     * 两值必须一起改（{@link #PACK_RULE_VERSION} 由 {@link #PACK_FORMAT_VERSION} 的
     * 主版本号解析得出，不另写一份数字），否则会出现「JSON 说第 2 版、PACK-LOG 说 1.0」。
     */
    public static final int PACK_RULE_VERSION =
            Integer.parseInt(PACK_FORMAT_VERSION.split("\\.")[0]);

    /** 科研库的称呼。**包内一律用这个词，不出现任何 schema 名** */
    static final String DB_ALIAS = "科研库";

    /**
     * {@code compiled.db_engine} 的 JSON 形态：{@code {family, major}}。
     *
     * <p><b>只两键，且不许再多。</b>加 {@code host} / {@code port} / {@code user} /
     * {@code schema} 任一个，包就直接指认了部署拓扑，而包是发给外部机构的。
     * 这里用白名单式装配（只 put 这两个），而不是「从 {@code DbEngine} 反射出去」——
     * 后者在 {@code DbEngine} 加了字段时会自动泄漏出去，无人在那一刻会想到「包里多了一个字段」。
     *
     * @param engine {@code null} 直接抛：缺它时包读起来像「本包不需要声明方言」，
     *               而复现者会把自己在两族库上算出的差异当成数据问题
     */
    static Map<String, Object> engineJson(DbEngine engine) {
        if (engine == null) {
            throw new IllegalArgumentException(
                    "db_engine 为空，无法写 compiled 节：没有它，复现者无法解释"
                            + "「条件相同而数字略差」——losDaysExpr 与 nextDay 在两族库上"
                            + "编译出的 SQL 不同。应让取数阶段失败，而不是写 null 进包。");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("family", engine.family());
        m.put("major", engine.major());
        return m;
    }

    /**
     * {@code filter.is_empty} 的判据：<b>两个条件同时成立</b>。
     *
     * <p>① {@code described} 为空 —— 系统没有回显任何条件；
     * ② {@code where_sql} 是恒真式（空，或 {@code 1=1} / {@code 1 = 1} 这类）。
     *
     * <p><b>为什么必须两个条件都看：</b>
     * <ul>
     *   <li><b>只看 ①</b> 会在「有人手写了 {@code WHERE 1=1}」时判反——
     *       那时 {@code described} 是空的，但过滤条件在语义上确实是「无条件」，
     *       <b>必须判 {@code is_empty=true}</b>；</li>
     *   <li><b>只看 ②</b> 会在「描述写了但 where 为空」时判成 {@code true}，
     *       而那种情况实际该报错——它是「筛选非空却编译不出条件」的情形，
     *       {@code WhereCheck} 有专门的 fail 路径，<b>而包里拿不到这个信号
     *       正是因为缺 {@code is_empty}</b>。</li>
     * </ul>
     * 两个条件缺一都会在一种真实可达的状态上判反。这正是「一个布尔字段承载了两个
     * 独立的判断」时的典型形态：不是字段写错了，是判据少了一半。
     *
     * @param described {@code CohortFilter.describe()} 的结果
     * @param whereSql  编译后的 WHERE（只含 {@code ?}）
     */
    public static boolean isEmptyFilter(List<String> described, String whereSql) {
        boolean noDescribe = described == null || described.isEmpty();
        return noDescribe && isTautology(whereSql);
    }

    /**
     * 判断一段 WHERE 是否恒真式。
     *
     * <p>只认三种形态：<b>空串</b>（最常见）、{@code 1=1}、{@code 1 = 1}。
     * 不做更聪明的解析（比如识别 {@code a=a} 或括号套括号）——<b>认不出来的就返回
     * {@code false}</b>，让 {@code is_empty} 保守地为假。方向是刻意的：
     * 把一个真实的筛选判成「无条件」，会让读者以为这批人没筛过（而后面的分母
     * 全都对不上）；把「无条件」判成「有筛选」只会让读者多查一次。
     */
    static boolean isTautology(String whereSql) {
        if (whereSql == null) {
            return true;
        }
        String s = whereSql.trim();
        if (s.isEmpty()) {
            return true;
        }
        // 去空格后比较，避免 " 1 = 1 " / "1=1" 两种写法漏掉一种
        return s.replace(" ", "").equals("1=1");
    }

    private PackTextWriter() {
    }

    // ================================================================
    // INDEX.md
    // ================================================================

    /**
     * {@code INDEX.md} 的输入。
     *
     * <p><b>为什么用一个 record 而不是长参数列表：</b>这里有 10 个参数、
     * 其中 4 个是「另一个名字很像的字符串」（datasetCode / fingerprint16 /
     * computeFingerprint / packFingerprint）。长参数列表下把它们传错位置
     * 是编译器抓不到的错，而症状是「包里写了一个别人的指纹」——
     * 包看起来完全正常，只有比对时才发现。
     *
     * <p><b>注意这里<b>没有</b> {@code packFingerprint} / {@code packId}：</b>
     * {@code INDEX.md} 内不得出现这两个值（PRD §7.3 E4 与架构判断 5）。
     * 不给它，就不用靠「记得别写」。
     *
     * @param listed 逐行对照表的数据源，**必须含全部 24 件**（含本文件自身、
     *               {@code PACK-LOG.txt}、{@code SHA256SUMS.txt}）。
     *               {@code INDEX.md} 自身与后两件的 {@code sha256} 可为 {@code null}
     *               ——它们在本文件之后生成，写进哈希就是自指环
     */
    public record IndexInput(String datasetCode, String tableName,
                             String computeFingerprint,
                             String filterText, List<String> filterEcho,
                             Map<String, Long> denominators,
                             String includeN,
                             List<String> softGaps,
                             Map<String, Object> manifest,
                             List<IndexRow> listed,
                             int testComputedCount,
                             String gap5bReason) {
    }

    /**
     * 对照表的一行。
     *
     * @param sha256 完整 64 位十六进制；{@code null} = 「本文件之后才生成，无法预知」
     */
    public record IndexRow(String path, int byteSize, String sha256, boolean verified,
                           boolean generatedLater) {
    }

    /**
     * {@code INDEX.md}。
     *
     * <p><b>段落顺序有一条硬约束：§4.1.1 绑定声明必须是标题之后的<b>第一段正文</b></b>
     * （PRD §4.2 第 2 条：「位置在抬头的第一段」，不是脚注、不是文末；PRD §9 E4 同）。
     * 故顺序是「标题 → 绑定声明 → 一句话身份 → 分母 → 缺口 → 对照表 → 复核对法」。
     * 把它放到文末会让读者先读完全部数字、最后才读到那句边界声明——
     * 而那句话的作用恰恰是先立规矩再让人看数。
     *
     * <p><b>它必须最后生成于全部内容文件之后</b>（PRD §4.2）：对照表要逐行列大小与 SHA-256，
     * 早一步生成就只能写「待定」。而它又必须<b>先于</b> {@code SHA256SUMS.txt}
     * 与 {@code PACK-LOG.txt} 生成——后两者需要 {@code INDEX.md} 的哈希（前者覆盖它、
     * 后者要用 {@code pack_fingerprint}）。故三者的相对顺序是唯一的一条链，不能换。
     *
     * <p><b>{@code PACK-LOG.txt} 与 {@code SHA256SUMS.txt} 这两行的大小与哈希写「—」：</b>
     * 它们在本文之后生成，写任何具体值都是编造。表头明写这一点，
     * 接收方看到「—」不会以为是缺失，而知道是「顺序决定的」。
     */
    /**
     * 对照表里的用途列。固定件取 {@link #PURPOSE}；附加图按来源标注 GENERATED；
     * SHA256SUMS.txt 的「22 件」随实际被校验件数走——默认包仍是原字面量，
     * 带附加图的包不会声称一个不存在的 22。
     */
    private static String purposeOf(IndexRow row, int listedVerified) {
        String known = PURPOSE.get(row.path());
        if (PackBuilder.P_SUMS.equals(row.path())) {
            return listedVerified + " 件逐文件 SHA-256，可直接 sha256sum -c；首行注释给包级指纹";
        }
        if (known != null) {
            return known;
        }
        if (row.path() != null && row.path().startsWith("figures/")) {
            return "自助可视化附加图（GENERATED，口径见同名 data.csv 首部）";
        }
        return "（用途未登记）";
    }

    public static byte[] indexMd(IndexInput in) {
        StringBuilder sb = new StringBuilder(4096);
        // 件数从实际对照表派生，不在文案里另写一份 24/22/21：
        // 默认包算出的仍是 24/22/21，故逐字节不变；带附加图时文案随件数走
        List<IndexRow> listedRows = in.listed() == null ? List.of() : in.listed();
        int listedTotal = listedRows.size();
        int listedVerified = 0;
        for (IndexRow r : listedRows) {
            if (r.verified()) {
                listedVerified++;
            }
        }

        sb.append("# 研究包索引：").append(packTitle(in.datasetCode())).append('\n').append(NL);

        // ---------------- 绑定声明（抬头的第一段正文，PRD §4.2 第 2 条） ----------------
        // 走 bindingNote() 而不是直接拼模板：数据集编码的替换只有这一处入口。
        // 直接 String.format 会让「INDEX.md 与 analysis-config.json 说法分叉」
        // 重新变得可能（两条拼装路径必然在某人只改一处时不同）
        sb.append("> ").append(bindingNote(in.datasetCode())).append('\n').append(NL);

        // §4.1.2 紧接着 §4.1.1（PRD 原文「放在 INDEX.md 紧接 §4.1.1 之后」）
        sb.append("### 如果你拿到两份包").append('\n').append(NL);
        sb.append("> ").append(RECIPIENT_NOTE).append('\n').append(NL);

        sb.append("**指纹边界：** ").append(FINGERPRINT_BOUNDARY).append('\n').append(NL);

        // ---------------- 一句话身份 ----------------
        sb.append("## 一句话身份").append('\n').append(NL);
        sb.append("- 包名：`research-pack_").append(in.datasetCode()).append("`").append('\n');
        sb.append("- 数据集：`").append(in.datasetCode()).append("`");
        if (in.manifest() != null && in.manifest().get("tableName") != null) {
            sb.append("（物化宽表 `").append(in.manifest().get("tableName")).append("`）");
        }
        sb.append('\n');
        sb.append("- 队列口径：").append(in.filterEcho() == null || in.filterEcho().isEmpty()
                ? "未加任何筛选条件（全院口径）"
                : String.join("；", in.filterEcho())).append('\n');
        sb.append("- 纳入 n：").append(in.includeN() == null ? "(未取到)" : in.includeN()).append('\n');
        sb.append("- `compute_fingerprint`（完整值）：`")
                .append(in.computeFingerprint() == null ? "(未计算)" : in.computeFingerprint())
                .append("`").append('\n').append(NL);

        // ---------------- 四个分母 ----------------
        sb.append("## 分母").append('\n').append(NL);
        sb.append("| 分母 | 值 | 含义 |").append('\n');
        sb.append("|---|---|---|").append('\n');
        sb.append("| 基数 | ").append(fmtNum(in.denominators(), "base"))
                .append(" | 未加任何条件的可用 ICU 停留 |").append('\n');
        sb.append("| 队列 n | ").append(fmtNum(in.denominators(), "cohort"))
                .append(" | 按本次条件筛出的停留 |").append('\n');
        sb.append("| 停留时长图 | ").append(fmtNum(in.denominators(), "los"))
                .append(" | 该图分母 |").append('\n');
        sb.append("| 结局构成图 | ").append(fmtNum(in.denominators(), "outcome"))
                .append(" | 该图分母 |").append('\n');
        sb.append("| 评分分项图 | ").append(fmtNum(in.denominators(), "score"))
                .append(" | 该图可判读 n（缺项 ≤1） |").append('\n');
        sb.append(NL);
        sb.append("**为什么这几个数不同：** 基数与队列 n 差的是纳排条件；三张图的图分母")
                .append("与队列 n 相同，但各自「可判读 n」又更小——停留时长缺失、结局未结算、")
                .append("评分缺项都会让该图分母小于队列 n。这不是数据丢失，是各图的判读前提。")
                .append('\n').append(NL);

        // ---------------- 缺口声明 ----------------
        // 分区原则（PRD §4.2.1）：固定文案是「本产品的结构事实」（每份包都一样、可被引用），
        // 动态条目是「本次出包的执行状态」（每份包不同）。两者不能混排，且固定在前——
        // 读者从上往下读，最先要看到的是「这份材料能证明什么、不能证明什么」。
        sb.append("## 缺口声明").append('\n').append(NL);
        sb.append("以下五句是**本产品的结构性质**，每份包都一样，可整句摘抄进方法学章节。")
                .append('\n').append(NL);
        sb.append("1. ").append(GAP_1).append('\n').append(NL);
        sb.append("2. ").append(GAP_2).append('\n').append(NL);
        // 第 3 句的两个数字都从实际产物取，不写字面量：
        // 写死会让「字典加了一个模块」时包里仍写旧条数，而那句话正是用来
        // 解释「为什么两处数量不等」的——数字错了，解释就无效
        sb.append("3. ").append(String.format(Locale.ROOT, GAP_3_TEMPLATE,
                        num(in.denominators() == null ? null : in.denominators().get("dictTotal")),
                        MetricRegistry.all().size()))
                .append('\n').append(NL);
        sb.append("4. ").append(GAP_4).append('\n').append(NL);
        // 第 5 / 5b 互斥：`N > 0 ? 第5句 : 第5b句`，恰好一个出现。
        // **不许两个都写**：读者会看到两段互相否定的声明，并被告知都成立。
        if (in.testComputedCount() > 0) {
            sb.append("5. ").append(String.format(Locale.ROOT, GAP_5_TEMPLATE,
                    in.testComputedCount())).append('\n').append(NL);
        } else {
            // 原因不给时退回「描述性指标」那句：宁可写一句保守的真话，
            // 也不许因为缺参数就写一句与事实不符的「各组例数不足 10」
            String reason = in.gap5bReason() == null || in.gap5bReason().isBlank()
                    ? GAP_5B_REASON_OTHER : in.gap5bReason();
            sb.append("5b. ").append(String.format(Locale.ROOT, GAP_5B_TEMPLATE, reason))
                    .append('\n').append(NL);
        }

        // ---------------- 本次出包的缺口项（动态，固定五句之后） ----------------
        // 单独一节、独立标题，不合并进上面那段。理由：固定五句要能被整句摘抄，
        // 动态条目含本次特有的数字与原因，摘进去没有意义；混排时作者要么连带动到
        // 动态条目，要么干脆不摘。且混排会让「断言包含某常量原文」这条守卫失去着力点
        // （动态条目只能用「非空」断言）。
        sb.append("## 本次出包的缺口项").append('\n').append(NL);
        List<String> gaps = in.softGaps() == null ? List.of() : in.softGaps();
        if (gaps.isEmpty()) {
            sb.append("本次预检未发现需要标注的缺口（全部校验项均为 PASS）。").append('\n').append(NL);
        } else {
            sb.append("以下缺口**允许出包但必须标注**（PRD §6.2.1 第③层）。")
                    .append("它们不影响包内数字自洽，但会影响「从源库重跑可复现」这句话的成立。")
                    .append('\n').append(NL);
            for (String g : gaps) {
                sb.append("- ").append(g).append('\n');
            }
            sb.append(NL);
        }
        // manifest 的缺失证据项必须**两处都写**（PRD §4.2 第 5 条：INDEX.md 与 manifest.csv 顶部）
        Object missing = in.manifest() == null ? null : in.manifest().get("missingEvidence");
        if (missing != null && !String.valueOf(missing).isBlank()
                && !"null".equals(String.valueOf(missing))) {
            sb.append("manifest 记录的缺失证据项：`").append(missing).append('`')
                    .append("（同一清单见 `manifest.csv` 顶部「证据状态」与「缺失证据项」两行）。")
                    .append('\n').append(NL);
        }

        // ---------------- 文件对照表 ----------------
        sb.append("## 文件对照表（").append(listedTotal).append(" 件）").append('\n').append(NL);
        sb.append("表头说明：`SHA-256` 一列为**完整 64 位十六进制**；`—` 表示该文件在")
                .append("本索引之后才生成，其校验值见 `SHA256SUMS.txt`。")
                .append("`被校验` = 是否进 `SHA256SUMS.txt`。").append('\n').append(NL);
        sb.append("| 路径 | 中文用途 | 字节数 | SHA-256 | 被校验 |").append('\n');
        sb.append("|---|---|---|---|---|").append('\n');
        // 标记块：selfCheckIndex 以它为锚解析本表。**不能用「找第一个 | 开头的行」**——
        // 上面「分母」表也是 | 开头，那样会把它当文件清单，于是「少一件」永远查不出来
        sb.append("<!-- files:begin -->").append('\n');
        for (IndexRow r : in.listed()) {
            sb.append("| ").append(r.path()).append(" | ")
                    .append(purposeOf(r, listedVerified)).append(" | ")
                    .append(r.generatedLater() ? "—" : String.valueOf(r.byteSize())).append(" | ")
                    .append(r.sha256() == null ? "—" : r.sha256()).append(" | ")
                    .append(r.verified() ? "是" : "否").append(" |").append('\n');
        }
        sb.append("<!-- files:end -->").append('\n').append(NL);

        // ---------------- 复核方法 ----------------
        sb.append("## 复核方法").append('\n').append(NL);
        sb.append("解压后进入包目录，执行一条命令即可逐件核对：").append('\n').append(NL);
        sb.append("```sh").append('\n');
        sb.append("cd research-pack_").append(in.datasetCode()).append('\n');
        sb.append("sha256sum -c SHA256SUMS.txt").append('\n');
        sb.append("```").append('\n').append(NL);
        sb.append("全部 `OK` 表示 ").append(listedVerified)
                .append(" 个被校验文件与出包时逐字节相同。")
                .append("`SHA256SUMS.txt` 首行注释给出一个包级指纹——")
                .append("它是对其中 ").append(listedVerified - 1)
                .append(" 个文件（除本索引之外）的路径与哈希再取一次 SHA-256，")
                .append("用于用一个值回答「两次出包是否同一份」。")
                .append("该值的名称与取值只在那一份文件的注释里：")
                .append("本索引刻意不重复它，否则索引与它互相依赖而成环。").append('\n').append(NL);
        sb.append("**关于 PDF：** `figures/*.pdf` 为矢量但文字已转路径、不嵌字体，")
                .append("故 PDF 内文字不可检索、不可复制。这是刻意的取舍（离线构建不引 PDF 库，")
                .append("且嵌入字体涉授权），不是导出缺陷。").append('\n').append(NL);
        sb.append("**关于 ZIP 哈希：** 本包的 ZIP 字节不作复现判据——`PACK-LOG.txt` 含时间与人，")
                .append("每次必然不同。判复现请看 `SHA256SUMS.txt` 首行注释里的包级指纹，")
                .append("以及 ").append(listedVerified).append(" 件的逐件哈希。")
                .append('\n');

        return utf8(sb.toString());
    }

    // ================================================================
    // analysis-config.json
    // ================================================================

    /**
     * {@code analysis-config.json} 的输入。
     *
     * <p><b>这里没有 connection / host / port / user / password / schema 任何字段，</b>
     * 且 {@code whereClause} 必须是<b>只含 {@code ?} 占位符</b>的编译结果
     * （已核实 {@code CohortFilterSql.Compiled} 如此）。实际值全走 {@code params} 数组。
     * 不给它字段，就不用靠「记得别写」——这是本类唯一能真正挡住部署拓扑泄露的做法。
     *
     * <p><b>字段按「两节」分组，分组本身就是层级契约：</b>
     * <ul>
     *   <li>{@code filterJson} / {@code filterDescribed} / {@code filterIsEmpty} ——
     *       <b>用户提交了什么</b>，进 {@code filter} 节；</li>
     *   <li>{@code whereClause} / {@code params} / {@code groupKey} /
     *       {@code groupLabel} / {@code missingGroupLabel} / {@code dbEngine} ——
     *       <b>编译出什么</b>，进 {@code compiled} 节。</li>
     * </ul>
     * 两节必须分开：{@code filter.raw} 含<b>实际取值</b>，{@code compiled.where_sql} 只含
     * {@code ?}。混在一节里时，读者无法判断某个 {@code where} 是原文还是编译结果——
     * 而这两者恰好<b>必须不同</b>，混起来后「把原文当编译结果抄进方法学」与
     * 「把 {@code ?} 版当条件原文去复现」都会发生。
     *
     * @param filterDescribed {@code CohortFilter.describe()} 的逐条中文回显。
     *                        <b>方法学段落唯一能整句抄的中文</b>：让读者从
     *                        {@code {"losDaysMin":3}} 反推「≥3 天且不含入科当天」是做不到的
     * @param filterIsEmpty   是否空条件。<b>判据必须是「两个条件同时成立」</b>
     *                        （见 {@link #isEmptyFilter}）：只看
     *                        {@code described} 会在「有人手写了 {@code WHERE 1=1}」时判错，
     *                        只看 {@code where_sql} 会在「描述写了但 where 为空」时判错，
     *                        而后者正是「筛选非空却编译不出条件」这个矛盾的唯一可判据
     * @param dbEngine        数据库族与大版本。<b>不许写死字符串</b>：本项目双方言，
     *                        写死会让另一族的包指认错方言，而它读起来完全正常
     */
    public record ConfigInput(String datasetCode, String computeFingerprint,
                              List<String> fingerprintInputs,
                              // ---- filter 节：用户提交了什么 ----
                              String filterJson, List<String> filterDescribed,
                              boolean filterIsEmpty,
                              // ---- compiled 节：编译出什么 ----
                              String whereClause, List<Object> params,
                              String groupKey, String groupLabel, String missingGroupLabel,
                              DbEngine dbEngine,
                              // ---- 其余各节 ----
                              Map<String, Object> manifest,
                              Map<String, String> chartScopes,
                              String appVersionOverride, String gitCommit,
                              List<Map<String, Object>> denominatorLedger,
                              List<Map<String, Object>> denominatorRelations) {

        public ConfigInput {
            filterDescribed = filterDescribed == null ? List.of() : List.copyOf(filterDescribed);
            params = params == null ? List.of() : List.copyOf(params);
            whereClause = whereClause == null ? "" : whereClause;
        }
    }

    /**
     * {@code analysis-config.json}。
     *
     * <p><b>必写字段与取舍：</b>
     * <ul>
     *   <li>{@code binding} —— §4.1.1 原文 + {@code dataset_code} + {@code compute_fingerprint}
     *       + {@code fingerprint_inputs} 逐项。缺 {@code fingerprint_inputs} 时，
     *       接收方拿到两个不同指纹也无法知道「哪些输入参与了计算」，
     *       只能猜——而猜出来的结论不该进论文；</li>
     *   <li>{@code filter} —— <b>用户提交的原文</b>，不是重新序列化一遍的结果。
     *       重新序列化会改变键序与数字格式，而这份文本正是要证明「用的是这组条件」；</li>
     *   <li>{@code where} —— 只含 {@code ?}；值在 {@code params}；</li>
     *   <li>{@code statistics} —— 检验选择规则 / SMD 算法 / p 值未校正声明。
     *       这三条是本平台与其他工具出包时最容易「各说各话」的地方；</li>
     *   <li>{@code git_commit} —— 结构性恒为 null，**必须带缺失原因**。
     *       只写 {@code null} 会让接收方以为「作者偷懒没填」，而实际是 pom 未接入版本注入。</li>
     * </ul>
     *
     * <p><b>不写 schema 名：</b>{@code zing_ccr_db_prod} 暴露部署拓扑（库名含环境标识），
     * 而包是发给外部机构的。库一律称「科研库」——这条写在这里，不是靠调用方自觉。
     */
    public static byte[] analysisConfig(ConfigInput in) {
        Map<String, Object> root = new LinkedHashMap<>();

        // ---------------- schema：包生成规则版本（PRD §3.4 第一行） ----------------
        // 为什么整数而不是 "1.0"：PRD 原文要求「随包格式变更递增」的整数。
        // 字符串版本号会引出「1.10 与 1.9 谁大」这类比较问题，而这里只需要
        // 「读到 1 就是第一版」的判断。pack_format_version 字符串仍保留在
        // 顶层的 versions 节里，因为 PACK-LOG 与 INDEX 复用它；两者同源
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("pack_rule_version", PACK_RULE_VERSION);
        schema.put("schema_version", PACK_RULE_VERSION);
        schema.put("note",
                "包内字段规则版本（整数，随包格式变更递增）。两年后包格式可能已变；"
                        + "没有版本号，读 JSON 的人无法判断「缺某个字段」是格式旧还是包坏了。"
                        // 【行号的免责声明：不加这句，接收方会把行号当成契约去核对】
                        // denominators[] 的 definition 里挂着形如「第 424–426 行」的代码位置，
                        // 那是出包时刻的凭证（证明这条定义是对着代码核过的，不是从文档抄的），
                        // 但行号必然随代码改动失效，而失效时没有任何测试会红。
                        // 写着不说明，接收方会去核、核不到就怀疑「这份包坏了」——
                        // 而他其实该核的是同一条定义里的 SQL 片段（那个才是可独立验证的）。
                        + "分母定义中括号内的代码行号（如「第 424–426 行」）指向出包时刻的"
                        + "代码位置，供维护者追溯，**不构成对外契约**；复现时应以同条定义里的"
                        + "判定条件与 SQL 片段为准，而不是行号。");
        root.put("schema", schema);

        // ---------------- binding ----------------
        Map<String, Object> binding = new LinkedHashMap<>();
        // 【与 INDEX.md 首段同一段逐字原文，同一个生产入口 bindingNote()】
        // PRD §9 E4：两处必须是 assertEquals 级别的相同，不是「意思相近」。
        // 由两处各写一遍字面量必然分叉，那时接收方会以为两个文件来自不同的包
        binding.put("note", bindingNote(in.datasetCode()));
        binding.put("dataset_code", in.datasetCode());
        // dataset_version ≡ dataset_code（PRD §3.4 决定 1）：两个键都必须出现，
        // 即使值相同——只写一个会让读者以为另一个缺失
        binding.put("dataset_version", in.datasetCode());
        binding.put("compute_fingerprint", in.computeFingerprint());
        binding.put("fingerprint_inputs", in.fingerprintInputs() == null
                ? List.of() : in.fingerprintInputs());
        // 输入顺序本身就是算法的一部分：改顺序等于改指纹定义
        binding.put("fingerprint_inputs_order_note",
                "上列输入按此顺序以分隔符串接后取 SHA-256；顺序改变等价于更换指纹定义。"
                        + "不含 git_commit（结构性恒空），不含任何产物字节。");
        binding.put("fingerprint_boundary", FINGERPRINT_BOUNDARY);
        binding.put("recipient_note", RECIPIENT_NOTE);
        root.put("binding", binding);

        // ---------------- filter：用户提交了什么 ----------------
        // 【两节的边界：filter 是输入、compiled 是输出】
        // 混在一节时读者无法判断某个 where 是原文还是编译结果，而这两者**必须不同**
        // （原文含实际取值、编译结果只含 ?）。混起来后两种误读都会发生：
        // 把原文当编译结果抄进方法学（把病历号写进论文），
        // 或把 ? 版当条件原文去复现（复现不出来）。
        Map<String, Object> filter = new LinkedHashMap<>();
        // 原文原样存字符串，不解析再序列化：解析一次就会改变键序与数字格式
        filter.put("raw", in.filterJson() == null ? "" : in.filterJson());
        // 人读回显。**这是方法学段落唯一能整句抄的中文**：
        // 让读者从 {"losDaysMin":3} 反推「≥3 天且不含入科当天」是做不到的，
        // 而「含不含入科当天」会改变 n，n 改了所有图表都要改
        filter.put("described", in.filterDescribed());
        // 是否空条件。判据见 isEmptyFilter()：**两个条件同时成立**，
        // 只看一个都会在一种真实可达的状态上判反
        filter.put("is_empty", in.filterIsEmpty());
        // 【database_alias 不在这里】它既不是「用户提交了什么」，也不是「编译出什么」，
        // 而是**构建环境**，故只在 environment 节写一次（PRD §3.4 的 environment 行）。
        // 曾同时在 filter 与 environment 各写一份：两处同值，改一处后包里就有两个
        // 「库叫什么」的答案，而两份都读得通、都不报错
        root.put("filter", filter);

        // ---------------- compiled：编译出什么 ----------------
        Map<String, Object> compiled = new LinkedHashMap<>();
        compiled.put("where_sql", in.whereClause());
        // 数组形态而非字符串：天然规避 [3.0] vs [3] 的序列化陷阱，
        // 读者也不必自己解析 JSON 字符串
        compiled.put("params", in.params());
        compiled.put("params_note",
                "where_sql 只含 ? 占位符，实际值在本数组，按出现顺序一一对应。"
                        + "故本文件的 where_sql 可安全外发——它不含任何具体取值。");
        // 【db_engine 必须在本节，不许放 filter 下】
        // 现实现的 compiled_where / params 都曾在 filter 下，故「顺手跟过去」
        // 是最自然的写法——而这正是 C14′②b 那两条反向断言要拦的
        compiled.put("db_engine", engineJson(in.dbEngine()));
        // group_* 三键也在本节的理由：它们描述「这段 SQL 按什么分组」，
        // 与 where_sql 是同一件事的两面。放顶层时读者按 compiled 找、找不到，
        // 会得出「这个包没声明分组」的结论——那是关于**内容**的错结论
        compiled.put("group_key", in.groupKey());
        compiled.put("group_label", in.groupLabel());
        // 缺失组单列不丢弃（§6.4），读者必须知道那一列是什么：
        // 「（缺失）」这一列会被当成一个真实的取值得出临床结论
        compiled.put("missing_group_label", in.missingGroupLabel());
        root.put("compiled", compiled);

        // ---------------- 图表回显 ----------------
        Map<String, Object> charts = new LinkedHashMap<>();
        if (in.chartScopes() != null) {
            for (Map.Entry<String, String> e : in.chartScopes().entrySet()) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("key", e.getKey());
                c.put("scope", e.getValue());
                charts.put(e.getKey(), c);
            }
        }
        root.put("charts", charts);

        // ---------------- 分母账本（PRD §3.4.1） ----------------
        // 这是本 JSON 最容易被漏掉、而漏掉后最不可挽回的一节：
        // 「6,623」在包里的不同位置指三件不同的事——可用停留基数、按条件纳排后的队列、
        // 某张图能画出来的分母。若只有一个 dataset_code + filter，两年后的人
        // 复现出 6,623 或 5,000 都无法判断对不对，因为没有一个可对照的账本。
        if (in.denominatorLedger() != null && !in.denominatorLedger().isEmpty()) {
            root.put("denominators", in.denominatorLedger());
        }
        // relations[] 与那句固定一句必须一起进，理由见 PRD §3.4.1：
        // consistency-check.csv 是判定材料（读者读它是为核对系统有没有算错），
        // 本 JSON 是分析配置（读者读它是为写方法学）。两年前的人若只能从审计 CSV 里
        // 找到 6,623，他会把它当成一个校验中间值，而不是研究人群数——
        // 而写进论文的必须是后者
        if (in.denominatorRelations() != null && !in.denominatorRelations().isEmpty()) {
            root.put("denominator_relations", in.denominatorRelations());
        }

        // ---------------- 统计口径 ----------------
        Map<String, Object> stats = new LinkedHashMap<>();
        // 【为什么每个阈值都写成「键 + 数字」而不是散文】
        // 读者写方法学时要抄的是判据，不是一段描述。散文里读不出 0.05、
        // 读不出「n < 8 判非正态」，于是他按通行做法（Shapiro-Wilk）判，
        // 得到的表与包里的表不是同一张——而两份都能发表，只是不同。
        stats.put("alpha", HypothesisTest.ALPHA);
        // min_group_n 只写数字（PRD §3.4 要求「= 10」），说明另起一键：
        // 「低于该组例数不发布 p 值」是本平台的**口径选择**，不是通行做法——
        // 只给 10 而不说后果，读者会以为那是「样本量够不够」的门槛，
        // 而它其实是「报不报 p」的门槛。
        stats.put("min_group_n", HypothesisTest.MIN_GROUP_N);
        stats.put("min_group_n_rule",
                "任一组的例数少于 min_group_n（= " + HypothesisTest.MIN_GROUP_N
                        + "）时**报表层不发布 p 值**（标注为「样本量不足」），SMD 照给。"
                        + "这是本平台的口径选择，不是通行做法：不写这句，"
                        + "读者会以为 10 是「样本量够不够」的门槛，而不是「报不报 p」的门槛。");
        stats.put("smd_balanced", EffectSize.SMD_BALANCED);
        // 【这两个阈值直接引用源常量，不写字面量、也不走反射】
        // 写 90 / 1 是被禁止的：DDL 侧改阈值时包里仍写旧值，于是
        // 「复现者按 90 判、平台按新值算」，两份结果都对、只是不同——这是最难查的一类错。
        //
        // 【本处曾用反射，现已改为直接引用，改的理由值得留一句】
        // 反射当初是为了绕开「常量是 package-private」：包级可见性跨包取不到，
        // 而当时两个常量确实是 `static final`（无 public）。现在它们是
        // `public static final`，反射的前提不存在了，故整段删掉。
        //
        // 删掉而不留着做兜底，理由是反射与直接引用**在功能上不等价**：
        //   • 直接引用：字段改名 → **编译期**失败，mvn 第一次跑就红；
        //   • 反射：字段改名 → **运行期** NoSuchFieldException，要走到组装第十几件
        //     产物时才崩，而那时前面十几件已算完。
        // 更关键的是：`assertEquals(90, statistics.los_bucket_max_days)` 在两种做法下
        // **都绿**——值对不代表做法对，故唯一能分辨它们的是“实参形态”的结构断言
        // （§15 C14 要求实参必须是 `ChartService.` 开头的字段引用）。
        // 若把反射路径留着当兜底，那条结构断言就永远有第二条合法路可走，
        // 兜底也就永远“可用”，于是主路径会一直走反射。
        stats.put("los_bucket_max_days", ChartService.LOS_MAX_DAYS);
        stats.put("sofa_usable_missing", ChartService.SOFA_USABLE_MISSING);
        // 正态判据。**必须显式否定 Shapiro-Wilk**：那是通行做法，
        // 不说「不用 SW」时读者会默认 SW，然后得到不同的分组。
        // 数值对着 Descriptive.looksNormal 写：n<8 判非正态、偏度限 1.0（整型 1.5）、
        // 峰度限 3.0、全部同值视为正态。四处缺任何一处都会让读者算出不同的表。
        stats.put("normality_rule",
                "**不用 Shapiro-Wilk**。判据为：偏度绝对值 ≤ 1（整型变量放宽至 1.5）"
                        + "且峰度绝对值 ≤ 3；样本量 n < 8 一律判非正态；"
                        + "全部取值相同时视为正态（常数序列，避免偏度爆炸）。"
                        + "判据决定「mean±SD 还是 median[IQR]」，也决定用 t 还是 U 检验。");
        // 舍入位数。读者算到 0.0001 的差异会被误判为「复现失败」，
        // 而实际只是这里多舍了一位。
        //
        // 【这几个数必须与真正写表格的方法一致，不许「按惯例写」】
        // 实测过两处不一致（下文的写法已按实现改正，两处都改错过）：
        // ① 原写「p 保留 4 位」，而表里的 p 来自 TestResult.formatP()，它是 %.3f；
        //    pValue < 0.001 时它输出**字面量** <0.001，不是 0.000。复现者按 4 位复算，
        //    看到 0.0123 与 0.012 的差会判「复现失败」——而两份都「看起来对」。
        // ② 原写「连续变量…及最值均保留 2 位」，而表内单元格来自
        //    Descriptive.Line.format()，它是 %.1f。2 位只存在于 map 的原始字段里，
        //    **不随本包发出**——故这句话在包内无法兑现。
        // 判据：PackDeterminismGuardTest$RoundingClaimMatchesTable
        // （它同时钉住「格式化器真的输出几位」与「本段文字写的是几位」，两边互锁）。
        stats.put("rounding",
                "p 保留 3 位；pValue < 0.001 时写字面量 `<0.001`（不写 0.000）；"
                        + "SMD 3 位；百分比与缺失率 1 位；"
                        + "连续变量在表内按 1 位小数显示（`Descriptive.Line.format()`："
                        + "正态时「均值 ± 标准差」，否则「中位数 [Q1, Q3]」）；"
                        + "检验统计量与自由度不进本包（Table 1 只有 p 与检验方法两列）。");
        // `date_range_semantics` **不在这里**，在 `environment` 节（PRD §3.4 末段与 C14′①）。
        // 理由：它与 `build_timezone` 是同一件事的两面——时区决定边界落在哪、
        // 语义决定边界开闭，改一边就得改另一边。拆到两节会让读者只改一处。
        // 而「按 environment 找它」的读者在 statistics 下找不到它，只在 environment 下找；
        // 两处都写更糟：两条断言全绿，而读者只会看到自己那一节的那一份。
        // `continuous` 是「两键并一键」，不是「删掉一半以符合键数」（PRD §3.4）。
        // 旧实现拆成 `continuous_test_rule`（用哪个检验）与 `continuous_summary`
        // （报什么统计量）两个键，而**两个半句缺任何一个都会让复现者算出别的表**：
        // 只留检验选择，读者不知表里写 mean±SD 还是 median[IQR]；
        // 只留统计量形态，读者不知用 t 还是 U。故并进同一个键，两半都写全。
        // 判据「两半都在」由 PackDeterminismGuardTest$EvidenceAndStatisticsArePresent
        // 的 continuousCarriesBothHalves 断言（其 DisplayName 以 C14 开头）。
        // 原注释只写「由 C14 断言」——在 PackTextWriter 里 grep「C14」找不到指向哪条用例，
        // 故此处写明类名与方法名。
        // 另有 continuousShapeIsSharedWithSummary 断言两处形态句是**同一个字符串**
        // （前者查「两半都在」，后者查「两处不可能各说各的」，两者不重复：
        //  逐字副本时前者全绿、后者会红）。
        stats.put("continuous",
                "**检验选择**：两组均判为正态 → Welch t（不假设等方差）；"
                        + "任一组判为非正态 → Mann-Whitney U。"
                        + "组数 ≥3 时不退化为两两 t 检验，显式标注「不支持」"
                        + "（多组比较需方差分析或 Kruskal-Wallis，本版未实现）。 "
                        + "**统计量形态**：" + CONTINUOUS_SHAPE + "。");
        // 分类变量的期望频数阈值**从常量插值，不写死 5**（§15 C14‴ 结构断言）。
        // 写死 5 的后果：某人把 EXPECTED_MIN 调成 10（部分期刊要求）后，
        // 包里方法学仍声明「< 5 用 Fisher」，而实际判据已是 10——
        // 两份都对、只是不同，且没有任何症状。
        // 故这里直接引用 `HypothesisTest.EXPECTED_MIN`（而非「在别处拼好后传进来」）：
        // 结构断言扫的是本方法的源码文本，间接引用会被判不合格。
        stats.put("categorical",
                "分类变量：`n (%)`。任一单元格期望频数 < "
                        + trimNumber(HypothesisTest.EXPECTED_MIN)
                        + " → Fisher 精确检验（仅 2×2）；否则 → 卡方"
                        + "（2×2 时带 Yates 连续性校正）。");
        // 【比较符必须写出来，不能只给一个数】
        // smd_balanced 是数值 0.1，光看这个数分不清是 < 还是 ≤。
        // 实现是 **严格小于**（EffectSize.Smd.balanced()：value < SMD_BALANCED），
        // 恰好等于 0.1 不算平衡。这类分歧在小样本亚组里会正好卡在边界上，
        // 而两边都能自圆其说。
        // 【null 语义也必须写】SMD 未计算时 value 为 null、表内显示「—」，
        // 而「—」被读成 0 就会得出「该变量完全平衡」的结论。
        stats.put("smd",
                "连续变量：|均值差| / **合并**标准差（Austin 2011）；"
                        + "二分类：用比例的标准差形式；"
                        + "多分类：取各「该类 vs 其余」二分类 SMD 的最大值。"
                        + "**SMD 与样本量无关**。判「平衡」的比较符是**严格小于**："
                        + "`|SMD| < smd_balanced`（= 0.1），**等于 0.1 不算平衡**。"
                        + "未计算时 SMD 为 `null`、表内显示「—」，**「—」不得读作 0**。");
        // 【p_correction 与 p_correction_note 是两个键，不许合成一个】（PRD §3.4）
        // 合成一个（把整段中文塞进 p_correction）时，任何想断言「本包未校正」的检查
        // 都只能做**子串匹配**，而子串匹配在一句话被改成「未校正（除亚组分析外）」后
        // 照样绿——那正是本类反复在防的弱判据形态。拆开后 p_correction 是
        // 三字符字面量，可以 `assertEquals` 级别地判等。
        stats.put("p_correction", P_CORRECTION_NONE);
        stats.put("p_correction_note", P_CORRECTION_NOTE);
        // 【这一条不是 normality_rule 的重复，不许合并】
        // normality_rule 说的是「凭什么判它正态」，本条说的是「正态之后表里写什么」。
        // 合并成一个键时，读者看到「正态时给 mean±SD」会以为这里也定义了正态判据，
        // 而实际没有——那正是「你按 SW 判、我按偏度判」的起点。
        // PRD §3.4 明示 `continuous_summary` 是**合法补充键**（不在删除清单内），
        // 但它与 `continuous` 的后半句**不得互相矛盾**——故两处从同一个常量取。
        stats.put("continuous_summary", CONTINUOUS_SUMMARY);
        root.put("statistics", stats);

        // ---------------- 缺失证据（PRD §3.4.2，P0 必填） ----------------
        // 【为什么这一节不能只留在 manifest.csv 与 INDEX.md】
        // 接收方若只读 JSON 去写方法学，就会整段漏掉这个缺口——
        // 而方法学章节正是这个缺口必须出现的地方（PRD §7.2 第 1 条原文就写着
        // 「论文方法学章节须声明该缺口」）。CSV 是给「核对数字」的人看的，
        // JSON 是给「写论文」的人看的；两拨人不一定是同一个人。
        Map<String, Object> m = in.manifest() == null ? Map.of() : in.manifest();
        Map<String, Object> ev = new LinkedHashMap<>();
        Object status = m.get("evidenceStatus");
        // missingEvidence 在 manifest 里是「逗号分隔的字符串」，
        // 而 PRD 要求这里是数组。拆成数组不是为了好看：读者要逐项核对，
        // 一个整串会让他自己 split，而 split 的规则（中英文逗号？空格？）
        // 他猜的方式与作者写的方式不一定相同。
        ev.put("status", status == null ? "unknown" : String.valueOf(status));
        ev.put("missing", splitEvidence(m.get("missingEvidence")));
        // usable_for_publication：**只在 status 恰好是 complete 时为 true**。
        // 不用「missing 为空」判：那两种状态在库里可能同时出现，
        // 而 PRD 的原判据就是 status（取自 manifest/summary，不另算）。
        ev.put("usable_for_publication", "complete".equals(String.valueOf(status)));
        Object note = m.get("evidenceNote");
        if (note != null && !String.valueOf(note).isBlank()
                && !"null".equals(String.valueOf(note))) {
            ev.put("note", String.valueOf(note));
        } else {
            // 【status != complete 时 note 不得为空】
            // 空 note 会被读成「没有缺口」，而实际是「有缺口但没写说明」。
            // 这句兜底不许临时拼——它是常量，这样守卫能比对同一个字面量。
            ev.put("note", "complete".equals(String.valueOf(status))
                    ? EVIDENCE_NOTE_COMPLETE
                    : EVIDENCE_NOTE_MISSING);
        }
        root.put("evidence", ev);

        // ---------------- 版本 ----------------
        Map<String, Object> versions = new LinkedHashMap<>();
        versions.put("algorithm_versions", m.get("algorithmVersions"));
        versions.put("dictionary_version", m.get("dictionaryVersion"));
        versions.put("app_version", in.appVersionOverride() != null
                ? in.appVersionOverride() : m.get("appVersion"));
        // 【versions 节只有一个源码提交键：`git_commit`，不写 `source_commit`】（§15 C14″）
        // 曾同时写 `git_commit` 与 `source_commit`（理由是「新旧包的脚本都能读」）。
        // 那个理由不成立：本仓没有任何已固化基线，兼容保护的是**空集合**；
        // 而多一个键的代价是永久的——将来有人补上 `git_commit` 却忘了 `source_commit`，
        // 包里就是「一个说 null 一个说真值」，而两个键都不在点名清单里，
        // **没有任何断言能发现它**。同一份 JSON 里两个字段说同一件事、内容不同，
        // 正是本类反复在消灭的「两份都对、只是不同」。
        // 正确的兼容手段是已存在的 `pack_rule_version`（它存在的理由就是
        // 「两年后能判断缺某字段是格式旧还是包坏了」）——不要对同一个问题加第二个答案。
        // 键名之所以是 `git_commit` 而不是 PRD 早期版本写的 `source_commit`：
        // manifest 列名就是 `git_commit`，读者对读两份时不必先做一次名字映射。
        Object commit = in.gitCommit() != null ? in.gitCommit() : m.get("gitCommit");
        boolean commitAbsent = commit == null
                || "null".equals(String.valueOf(commit)) || "".equals(commit);
        if (commitAbsent) {
            versions.put("git_commit", null);
            // 【写 null 必须配原因】只写 null 会被读成「取数时忘了填」，
            // 而实际是 pom 未接入 git-commit-id 插件、当前构建方式产不出。
            // 这两件事的处置完全不同：前者去补代码，后者去补构建配置。
            versions.put("git_commit_missing_reason", GIT_COMMIT_MISSING_REASON);
        } else {
            versions.put("git_commit", commit);
        }
        versions.put("pack_format_version", PACK_FORMAT_VERSION);
        root.put("versions", versions);

        // ---------------- 构建环境 ----------------
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("build_timezone", m.get("buildTimezone"));
        env.put("build_time", m.get("buildTime"));
        env.put("build_by", m.get("buildBy"));
        env.put("database_alias", DB_ALIAS);
        // `date_range_semantics` 归本节，不归 `statistics`（PRD §3.4 末段 / §15 C14′①）。
        // **与 `build_timezone` 同节是刻意的**：两者是同一件事的两面——
        // 时区决定 DATE 边界落在哪一天，语义决定边界开闭；改一边就得改另一边。
        // 按 `environment` 找它的读者在 `statistics` 下找不到它；
        // 若两处都写，两条断言全绿，而读者只看到自己那一节的一份，改一处漏另一处。
        // 也不另立 `time` 节：`build_timezone` 已在本节，新增第二套节名只会让
        // 「它到底落哪」出现两个都说得通的答案。
        env.put("date_range_semantics",
                "入科日期区间**左闭右开**：含起始日当天、**含结束日当天**"
                        + "（实现为上界写成 `< 次日 00:00`，不是 `<= 当日 23:59:59`）。"
                        + "换写法会在边界日多筛或少筛一批人，而 n 一改，全套图表都要改。");
        env.put("timezone_note",
                "build_timezone 决定 DATE 边界如何解释（如「入 ICU 日期」的当天起止）。"
                        + "**不同时区的包不可比**：同一条件会筛出不同的人。");
        root.put("environment", env);

        // ---------------- 派生列 ----------------
        List<Map<String, Object>> derived = new ArrayList<>();
        for (MetricRegistry.Metric metric : MetricRegistry.all()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("key", metric.key());
            d.put("label", metric.label());
            d.put("table", metric.table());
            d.put("column", metric.column());
            d.put("min_value", metric.floor());
            d.put("max_value", metric.ceil());
            d.put("integral", metric.integral());
            d.put("unit", metric.unit());
            d.put("note", metric.note());
            derived.add(d);
        }
        root.put("derived_columns", derived);

        return utf8(writeJson(root));
    }

    // ================================================================
    // consistency-check.csv
    // ================================================================

    /**
     * 内容哈希项的固定免责语（PRD §6.9 末段要求必须写进 {@code 说明} 列）。
     *
     * <p><b>为什么这条要单独提成常量、并在序列化时兜一次：</b>校验项来自
     * {@code PackConsistencyChecker}，其中 PASS 分支已带这句话，但
     * <b>UNKNOWN 分支（manifest 未记哈希 / 出包侧未重算）不带</b>——而 UNKNOWN
     * 属证据类、允许出包，于是「包里有一条内容哈希 UNKNOWN、却没有任何
     * 免责语」是完全可达的状态。此时接收方最容易做的外推是
     * 「哈希这项没通过，说明图表与宽表对不上」——方向正好相反。
     * 故在序列化处兜一次：缺就补。补固定免责语不是编造，是履行 §6.9 的标注义务。
     */
    static final String CONTENT_HASH_DISCLAIMER =
            "本项 PASS 只证明宽表未被改过，不证明包内图表与宽表一致";

    /**
     * 内容哈希那一项的 {@code key}。
     *
     * <p><b>为什么把 key 也提成常量：</b>{@link #explainOf} 按 key 判断「要不要补免责语」，
     * 而 key 的唯一生产点在 {@code PackConsistencyChecker.contentHashItem}。
     * 两边各写一个字面量时，某人改 key 会让补免责语<b>静默失效</b>——
     * 不发散、不报错，只是那句话不再出现在包里。故两处引用同一个常量。
     */
    public static final String CONTENT_HASH_ITEM_KEY = "contentHash";

    /**
     * {@code evidence.note} 的两句兜底文案（PRD §3.4.2）。
     *
     * <p><b>为什么必须有兜底：</b>{@code evidenceStatus != complete} 时
     * {@code note} <b>不得为空</b>——空 note 会被读成「没有缺口」，
     * 而实际是「有缺口、只是没人写说明」。这两种状态在纸质材料上后果完全不同：
     * 前者让方法学章节整段漏掉缺口声明，而审稿人问的就是那一段。
     *
     * <p><b>为什么是常量而不是临时拼字符串：</b>临时拼的话，守卫只能断言
     * 「note 非空」，而「非空」可以由一句「暂无说明」满足——那句话比空更糟，
     * 因为它看起来像填过了。常量让守卫能比对同一份字面量。
     */
    public static final String EVIDENCE_NOTE_COMPLETE =
            "构建时的证据采集完整（无结构性缺失项），本包可用于投稿；"
                    + "方法与口径以本文件 statistics 节为准。";

    public static final String EVIDENCE_NOTE_MISSING =
            "构建时的证据采集**不完整**（见 evidence.missing）。"
                    + "这影响「从源库重跑可复现」这句话的成立，但不影响包内数字自洽。"
                    + "**论文方法学章节须声明该缺口**（PRD §7.2 第 1 条），"
                    + "否则读者会以为本包能证明「重跑可复现」。";

    /**
     * 源码提交缺失的原因。配 {@code versions.git_commit = null} 使用。
     *
     * <p><b>为什么写 null 必须配这句：</b>只写 {@code null} 会被读成「取数时忘了填」，
     * 而实际是当前构建方式<b>产不出</b>——两件事的处置完全不同（前者去补代码，
     * 后者去补构建配置）。缺了这句，接收方会按前者去查，然后报一个不存在的缺陷。
     *
     * <p>历史说明（勿据此改回去）：本条曾同时用于 {@code source_commit} 与
     * {@code git_commit} 两个键。现在只有 {@code git_commit} 一个键（§15 C14″），
     * 故「两个键共用一份文案」这个说法不再成立——但**保留单键 + 单原因**这件事本身
     * 不变：一个字段一个原因，不许因为「反正都是空的」而省掉。
     */
    public static final String GIT_COMMIT_MISSING_REASON =
            "pom 未接入 git-commit-id 插件，构建不注入版本信息，故本字段结构性为空；"
                    + "这不是「作者未填」，而是当前构建方式产不出。"
                    + "补齐需改构建配置，届时本字段与缺失原因同时消失。";

    /**
     * 把 manifest 的 {@code missingEvidence}（逗号分隔字符串）拆成数组。
     *
     * <p><b>中英文逗号都要认：</b>该串由 {@code ManifestService} 拼装，
     * 而拼装时用的是英文逗号 + 空格；但人工补录过的记录里出现过中文逗号。
     * 只认一种时，读者会看到一项长 40 字的「缺失证据」，而它其实是四项。
     */
    static List<String> splitEvidence(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (s.isEmpty() || "null".equals(s)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : s.split("[,，]")) {
            String p = part.trim();
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * {@code consistency-check.csv}：<b>包内与 {@code /api/packs/precheck.csv} 共用本实现</b>。
     *
     * <p><b>这是给「预检端点」的入口。</b>包内走
     * {@link #consistencyCsv(List, Map, Map, String, String, String)}——两者最终都进同一个
     * {@code writeConsistency(...)}，故不会出现「端点下载的报告与包内报告不一致」。
     * 接收方会拿两份比对，发现不同就会怀疑整个包。
     */
    public static byte[] consistencyCsv(PrecheckResult r,
                                        String datasetCode, String fingerprint16,
                                        String filterText) {
        return consistencyCsv(r == null ? List.of() : r.items(),
                r == null ? Map.of() : r.denominators(),
                r == null ? Map.of() : r.dictionaryCounts(),
                datasetCode, fingerprint16, filterText);
    }

    /**
     * {@code consistency-check.csv}：<b>本次任务自己算出来的 items</b>。
     *
     * <p><b>为什么不复用预检那份 {@code PrecheckResult}：</b>预检与生成之间隔着
     * 用户读差异表、改分组、犹豫的几分钟，期间可能有人重建数据集或补数据。
     * 拿旧结果进包等于把「N 个数字算两次都对但两次不同」这条唯一不可接受的形态
     * 反向实现。故包内每一行都必须来自<b>同一次取数</b>（同一个 {@code PackSnapshot}）。
     *
     * <p><b>列定义取 PRD §6.8 的 11 列，顺序逐字照原文：</b>
     * 校验项 / 分组 / 数字A_标签 / 数字A_值 / 数字A_来源 / 数字B_标签 / 数字B_值 /
     * 数字B_来源 / 判定 / 差额 / 说明。
     * 架构文档写「10 列」是笔误（逐项数得 11）。
     * <b>不再追加任何列</b>：接收方若按列序号解析，多一列会让第 12 列起全部错位。
     *
     * <p><b>为什么 CSV 里不需要「类型」列（分母类/证据类）：</b>包里出现的
     * {@code UNKNOWN} <b>按定义只能是证据类</b>——分母类 UNKNOWN 视同 FAIL，
     * 会使预检不通过、根本走不到构建（{@code PackBuilder#build} 会拒绝）。
     * 故「这条 UNKNOWN 是否本该拦住出包」这个问题在本文件内恒为「否」，
     * 不需要一位来回答；它需要的是 {@code 说明} 列把原因讲清。
     *
     * <p><b>A/B 两侧的值为 {@code null} 时写「未取到」而不是留空：</b>
     * 留空会被读成 0 或「无所谓」，而 {@code null} 的语义是「这一侧根本没取到」——
     * 那正是 UNKNOWN 的来源，接收方必须看到它。
     */
    public static byte[] consistencyCsv(List<ConsistencyItem> items,
                                        Map<String, Long> denominators,
                                        Map<String, Long> dictionaryCounts,
                                        String datasetCode, String fingerprint16,
                                        String filterText) {
        return writeConsistency(items, dictionaryCounts, datasetCode, fingerprint16, filterText);
    }

    private static byte[] writeConsistency(List<ConsistencyItem> items,
                                           Map<String, Long> dictionaryCounts,
                                           String datasetCode, String fingerprint16,
                                           String filterText) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("# 包内一致性校验记录（").append(datasetCode).append("）").append('\n');
        sb.append("# 计算指纹（前 16 位）,").append(csv(fingerprint16)).append('\n');
        sb.append("# 队列条件原文,").append(csv(filterText)).append('\n');
        sb.append("# 说明,本表每一行都同时给出两侧数字与来源接口，可自行复调核对。")
                .append("「未取到」表示该侧无值（与「取到 0」是两件事）。").append('\n');
        // 结论由 items 自身推导，不另收一个 verdict 参数：两个来源必然在某人
        // 只改一处时不同，而「表头说 PASS、行里有一条 FAIL」是最刺眼的自相矛盾
        int blocks = 0;
        for (ConsistencyItem it : items == null ? List.<ConsistencyItem>of() : items) {
            if (it.blocks()) {
                blocks++;
            }
        }
        sb.append("# 结论,").append(blocks == 0 ? "PASS（无阻断项）"
                : "FAIL（阻断项 " + blocks + " 条）").append('\n');
        sb.append("# 关于 UNKNOWN,本包内出现的 UNKNOWN 按定义只能是证据类——")
                .append("分母类 UNKNOWN 视同 FAIL，会使预检不通过、根本走不到构建，")
                .append("故不会出现在这里。")
                .append('\n');
        sb.append('\n');

        sb.append("校验项,分组,数字A_标签,数字A_值,数字A_来源,数字B_标签,数字B_值,数字B_来源,")
                .append("判定,差额,说明").append('\n');

        for (ConsistencyItem it : items == null ? List.<ConsistencyItem>of() : items) {
            sb.append(csv(it.name())).append(',')
                    .append(csv(it.group())).append(',')
                    .append(csv(it.aLabel())).append(',')
                    .append(csv(valueTextExplicit(it.aValue()))).append(',')
                    .append(csv(it.aSource())).append(',')
                    .append(csv(it.bLabel())).append(',')
                    .append(csv(valueTextExplicit(it.bValue()))).append(',')
                    .append(csv(it.bSource())).append(',')
                    .append(it.verdict().name()).append(',')
                    // 差额为 null 时留空（不是写 0）：0 与「本项不适用差额」在 CSV 里看起来一样
                    .append(it.gap() == null ? "" : String.valueOf(it.gap())).append(',')
                    .append(csv(explainOf(it)))
                    .append('\n');
        }

        // ---------------- 末尾：逐模块字典条目数 ----------------
        sb.append('\n');
        sb.append("# ==== 逐模块字典条目数（证明字典是全量而非截断，PRD §6.5.1） ====")
                .append('\n');
        Map<String, Long> counts = dictionaryCounts == null ? Map.of() : dictionaryCounts;
        if (counts.isEmpty()) {
            sb.append("# 未取到逐模块计数").append('\n');
        } else {
            long sum = 0;
            // 键排序：Map.copyOf / LinkedHashMap 的迭代序不保证跨 JVM 稳定，
            // 而这里要的是「同一份输入 → 同一份字节」
            for (String key : new TreeSet<>(counts.keySet())) {
                Long n = counts.get(key);
                long v = n == null ? 0L : n;
                sum += v;
                sb.append("# ").append(key).append(" = ").append(v).append('\n');
            }
            sb.append("# 合计 = ").append(sum).append('\n');
            sb.append("# 对照行数: variable-dictionary.csv 的数据行数必须等于上列合计")
                    .append("（模块条目数之和），不等即说明字典被静默截断。").append('\n');
        }

        return utf8(sb.toString());
    }

    /**
     * 说明列：内容哈希项缺免责语时补上（理由见 {@link #CONTENT_HASH_DISCLAIMER}）。
     *
     * <p>判据是<b>项 key</b>（{@code contentHash}）而不是文本匹配：按文本猜
     * 会在某次文案微调后静默失效，而这条免责语恰恰不能失效。
     */
    private static String explainOf(ConsistencyItem it) {
        String explain = it.explain();
        if (!CONTENT_HASH_ITEM_KEY.equals(it.key())
                || explain.contains(CONTENT_HASH_DISCLAIMER)) {
            return explain;
        }
        return explain + "（" + CONTENT_HASH_DISCLAIMER + "。）";
    }

    // ================================================================
    // manifest.csv
    // ================================================================

    /**
     * {@code manifest.csv}：两列「标签,值」。
     *
     * <p>数据来自 {@code ExportService.manifestRows()}（已把 {@code null} 换成
     * {@code (未取到)}）。这里只做 CSV 转义与加注释头，<b>不重排、不过滤</b>：
     * 重排会让「包里的 manifest」与「页面上看到的 manifest」不同序，
     * 而核对的人会按位置比，一次错位就全错。
     */
    public static byte[] manifestCsv(List<String[]> rows,
                                     String datasetCode, String fingerprint16) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("# 数据集快照证据（").append(datasetCode).append("）").append('\n');
        sb.append("# 计算指纹（前 16 位）,").append(csv(fingerprint16)).append('\n');
        sb.append("# 说明,缺失项一律显示「(未取到)」——它与「值恰好为空」不是一回事。")
                .append('\n');
        sb.append('\n');
        sb.append("标签,值").append('\n');
        if (rows != null) {
            for (String[] r : rows) {
                sb.append(csv(r.length > 0 ? r[0] : "")).append(',')
                        .append(csv(r.length > 1 ? r[1] : "")).append('\n');
            }
        }
        return utf8(sb.toString());
    }

    // ================================================================
    // 变量字典
    // ================================================================

    /**
     * 模块中文名。
     *
     * <p><b>与 {@code VariableCatalog.label()} 同源复制，改一处必须改两处。</b>
     * 不直接调用它：它是包内可见（{@code static} 无修饰），从
     * {@code com.ccr.web.stats.pack} 访问不到。复制而非把它的可见性放开，
     * 是因为「为了打印一个中文名而扩大既有类的可见性」会让后来的人以为
     * 那是对外契约。{@code PackDictionaryGuardTest} 不在本段范围内，
     * 故这条一致性由本节注释承担——它是本包已知的一处重复。
     */
    static String moduleLabel(String module) {
        if (module == null) {
            return "未分类";
        }
        return switch (module) {
            case "lab" -> "实验室";
            case "abs" -> "血气";
            case "obs", "observation", "observe" -> "观测";
            case "io" -> "出入量";
            case "measure" -> "测量";
            case "doc" -> "文书评分";
            case "crrt" -> "CRRT";
            case "ecmo" -> "ECMO";
            case "drug" -> "药品";
            default -> module;
        };
    }

    /**
     * {@code dictionary/variable-dictionary.csv}：变量字典全量摊平，<b>11 列</b>（PRD §3.1 第 22 件）。
     *
     * <p><b>行数必须等于 {@code rows.size()}，且必须等于 {@code counts} 之和。</b>
     * 源数据只能来自 {@code VariableService.listRowsUncapped()}——
     * 那条实现没有 {@code MAX_ITEMS_PER_MODULE=1000} 的上限。
     * 若改用 {@code list()}，drug(8,745) 与 io(1,725) 会被各截到 1,000，
     * 产出 2,202 行而不是 10,672 行，而那份文件<b>形式完全合格</b>：
     * 存在、被清单列出、校验值通过——只缺 79% 的条目。这是本特性最危险的失败形态。
     *
     * <p><b>11 列的来源（逐列都有原始出处，无一列是反推或补零）：</b>
     * <ul>
     *   <li>{@code module} —— {@code dim_item.source_module}（摊平后唯一的模块线索）</li>
     *   <li>{@code 模块中文名} —— {@link #moduleLabel} 的静态映射；无映射时写模块码本身
     *       并在首部注释说明（不猜、不写「未知」）</li>
     *   <li>{@code item_code / item_name / item_unit / io_type} —— 源表同名列</li>
     *   <li>{@code is_number / val_min / val_max / risk_min / risk_max} —— <b>源表原始五列</b>，
     *       由 {@code VariableService.listRowsUncapped()} 单独补进每行（见该处注释）。
     *       <b>不可从 {@code type} 与 {@code referenceRange} 反推</b>：
     *       那是把「给人读的区间描述串」还原成结构化边界，反推必然有损，
     *       而损失方向不可知——写进包里的字典会被读成「原始值就是这样」</li>
     * </ul>
     *
     * <p><b>为什么不复用页面字典的 {@code type / referenceRange} 两列：</b>那两列是
     * 「装配后的三态与描述串」，是为页面显示设计的。包里要的是可核对的原始值——
     * 审稿人问「肌酐参考区间哪来的」时，答案必须是源表的 {@code risk_min/risk_max}，
     * 而不是一句拼出来的「正常 0 ~ 10；危急 0 ~ 1」。
     */
    public static byte[] dictionaryCsv(List<Map<String, Object>> rows,
                                       Map<String, Long> counts,
                                       String datasetCode, String fingerprint16,
                                       Object dictionaryVersion) {
        StringBuilder sb = new StringBuilder(1024 * 1024);
        sb.append("# 变量字典（全量摊平）,").append(datasetCode).append('\n');
        sb.append("# 计算指纹（前 16 位）,").append(csv(fingerprint16)).append('\n');
        sb.append("# 字典版本,").append(csv(valueText(dictionaryVersion))).append('\n');
        sb.append("# 数据行数,").append(rows == null ? 0 : rows.size())
                .append("（必须等于下列逐模块条目数之和）").append('\n');
        sb.append("# 列说明,").append(csv(
                        "is_number / val_min / val_max / risk_min / risk_max 五列为 dim_item 的原始值，"
                                + "原样输出不做折叠；空单元格表示该列在源表为 NULL（如未设危急值），"
                                + "与「0」不是一回事。io_type 仅出入量模块有值。"
                                + "「模块中文名」由模块码查静态映射，无映射的模块直接写模块码。"))
                .append('\n');
        if (counts != null && !counts.isEmpty()) {
            long sum = 0;
            StringBuilder perModule = new StringBuilder();
            for (String key : new TreeSet<>(counts.keySet())) {
                Long n = counts.get(key);
                long v = n == null ? 0L : n;
                sum += v;
                if (!perModule.isEmpty()) {
                    perModule.append(' ');
                }
                perModule.append(key).append('=').append(v);
            }
            sb.append("# 逐模块条目数,").append(perModule).append('\n');
            sb.append("# 逐模块合计,").append(sum).append('\n');
        }
        sb.append('\n');
        sb.append("模块,模块中文名,item_code,item_name,item_unit,is_number,val_min,val_max,")
                .append("risk_min,risk_max,io_type").append('\n');

        if (rows != null) {
            for (Map<String, Object> r : rows) {
                String module = valueText(r.get("module"));
                sb.append(csv(module)).append(',')
                        .append(csv(moduleLabel(module))).append(',')
                        .append(csv(valueText(r.get("code")))).append(',')
                        .append(csv(valueText(r.get("name")))).append(',')
                        .append(csv(valueText(r.get("unit")))).append(',')
                        // 五个原始列：null 写空（不是 0）——空与 0 在字典里是两件事
                        .append(csv(valueText(r.get("isNumber")))).append(',')
                        .append(csv(valueText(r.get("valMin")))).append(',')
                        .append(csv(valueText(r.get("valMax")))).append(',')
                        .append(csv(valueText(r.get("riskMin")))).append(',')
                        .append(csv(valueText(r.get("riskMax")))).append(',')
                        .append(csv(valueText(r.get("ioType")))).append('\n');
            }
        }
        return utf8(sb.toString());
    }

    // ================================================================
    // STROBE 纳排数据
    // ================================================================

    /**
     * {@code strobe/strobe-flow.csv}：纳排**数据**，不是图。
     *
     * <p><b>与图件分开的理由（PRD §3.2）：</b>图回答「这批人怎么被筛出来的」（一眼看懂），
     * 数据回答「每一步排除多少」（可引用、可复算）。方法学段落要引用
     * 「第 2 步排除了 214 例」，那句话只能来自这张表。
     *
     * <p><b>condition 列必须是未截断原文：</b>图内 label 有宽度上限会被截断
     * （{@code fitLabel}），而 CSV 是完整 label 的唯一出处。若两处都截，
     * 被截掉的那半句就彻底丢了。
     *
     * <p><b>排除率相对「上一步剩余」而不是基数：</b>相对基数会让后面几步看起来
     * 排除得很少，掩盖它才是真凶的那一步。
     */
    public static byte[] strobeCsv(Map<String, Object> funnel,
                                   String datasetCode, String fingerprint16,
                                   List<String> filterEcho) {
        long base = num(funnel == null ? null : funnel.get("baseAvailable"));
        long finalCount = num(funnel == null ? null : funnel.get("finalCount"));
        List<Map<String, Object>> steps = maps(funnel == null ? null : funnel.get("steps"));

        StringBuilder sb = new StringBuilder(1024);
        sb.append("# STROBE 纳排数据（").append(datasetCode).append("）").append('\n');
        sb.append("# 计算指纹（前 16 位）,").append(csv(fingerprint16)).append('\n');
        sb.append("# 队列口径,").append(csv(filterEcho == null || filterEcho.isEmpty()
                ? "未加任何筛选条件（全院口径）" : String.join("；", filterEcho))).append('\n');
        sb.append("# 说明,本表是数据不是图。每步 SQL 都包含前面所有条件，")
                .append("故「本步排除」是边际量；排除率相对上一步剩余，不是相对基数。")
                .append('\n');
        sb.append("# 自洽判据,基数 − 各步排除之和 = 最终纳入").append('\n');
        sb.append('\n');
        sb.append("步骤号,纳排条件,剩余n,本步排除n,排除率,累计已排除n").append('\n');

        // 首行基线：它不是一个「步骤」，但没有它就无法看出第一个条件排掉了多少
        sb.append(0).append(',')
                .append(csv("基线：可用 ICU 停留（del_flag=0 且已入科）")).append(',')
                .append(base).append(',')
                .append(0).append(',')
                .append("—").append(',')
                .append(0).append('\n');

        long prev = base;
        long accumulated = 0;
        int i = 1;
        for (Map<String, Object> s : steps) {
            long remaining = num(s.get("remaining"));
            long excluded = s.get("excluded") == null ? prev - remaining : num(s.get("excluded"));
            accumulated += excluded;
            sb.append(i++).append(',')
                    .append(csv(valueText(s.get("label")))).append(',')
                    .append(remaining).append(',')
                    .append(excluded).append(',')
                    // 排除率：相对上一步剩余。上一步为 0 时不可计算，写「—」而不是 0%
                    .append(prev <= 0 ? "—"
                            : String.format(Locale.ROOT, "%.2f%%", excluded * 100.0 / prev))
                    .append(',')
                    .append(accumulated).append('\n');
            prev = remaining;
        }

        // 末行最终纳入：与「最后一步的剩余」必须相等，不等即漏斗不自洽
        sb.append(i).append(',')
                .append(csv("最终纳入分析")).append(',')
                .append(finalCount).append(',')
                .append(0).append(',')
                .append("—").append(',')
                .append(accumulated).append('\n');

        return utf8(sb.toString());
    }

    // ================================================================
    // 表 1
    // ================================================================

    /**
     * {@code table1/table1.csv} —— <b>带 UTF-8 BOM</b>。
     *
     * <p>Excel 双击打开无 BOM 的 UTF-8 CSV 会把中文显示成乱码，而 Table 1
     * 最常见的用法正是「编辑直接打开看一眼」。{@code table1.md} 则相反，
     * 见 {@link #table1Md}。
     */
    public static byte[] table1Csv(Map<String, Object> table1,
                                   String datasetCode, String fingerprint16,
                                   String groupKey, String filterText) {
        StringBuilder sb = new StringBuilder(8192);
        List<Map<String, Object>> rows = maps(table1 == null ? null : table1.get("rows"));
        long total = num(table1 == null ? null : table1.get("total"));
        List<String> groupValues = strings(table1 == null ? null : table1.get("groupValues"));
        String groupLabel = valueText(table1 == null ? null : table1.get("groupLabel"));

        sb.append("# Table 1（").append(datasetCode).append("）").append('\n');
        sb.append("# 计算指纹（前 16 位）,").append(csv(fingerprint16)).append('\n');
        sb.append("# 队列条件原文,").append(csv(filterText)).append('\n');
        sb.append("# 分组变量,").append(csv(groupKey))
                .append(",各组: ").append(csv(String.join(" / ", groupValues))).append('\n');
        sb.append("# 总体 N,").append(total).append('\n');
        sb.append("# p 值说明,逐项双侧检验的原始 p 值，**未做多重比较校正**；")
                .append("每组少于 10 例时不发布 p 值（标注为样本量不足），SMD 照给。")
                .append('\n');
        // 【缺失组标签必须取 Table1Service.MISSING_GROUP，不许手写】
        // 这个标签在包里出现三次：table1.csv 的说明行、table1.md 的第 4 条脚注、
        // 以及 compiled.missing_group_label（与真实表头同源）。曾有两处手写成
        // 半角「(缺失)」而另一处是全角「（缺失）」—— 三件产物里有两个答案，
        // 而**接收方按半角去 grep 表头会 0 命中**，进而得出「本包没有缺失组」的结论，
        // 而那个组里的例数会被当成一个真实取值。
        // 按两种拼写分别 grep 各得 1，故「命中一次」这件事本身就是自证，
        // 谁也没发现两边不一致。取常量后改一处即全改。
        sb.append("# 缺失说明,百分比的分母是非缺失数，不含缺失；「")
                .append(Table1Service.MISSING_GROUP)
                .append("」组单列不并入任何类别。")
                .append('\n');
        // 【评分口径必须随包外发，且其中例数来自本批】
        // Table 1 的 SOFA 行 n 远小于总体 N。若不写这一条，接收方第一反应是
        // 「出包时取数漏了」——而真实原因是完整度过滤（总分是「已知项之和」，
        // 不同完整度不可比）。这段文字取自 Table1Service.scoreCaliberNote，
        // 与页面脚注<b>同源</b>：在包里另抄一份必然漂移，而漂移后的形态是
        // 「页面说缺项 ≤1 才计入、包里的表却列了全部」，接收方无从判断该信哪个。
        sb.append("# 评分口径,")
                .append(csv(Table1Service.scoreCaliberNote(total, sofaUsable(table1))))
                .append('\n');
        sb.append("# 临床变量口径,")
                .append(csv(Table1Service.clinicalVariableNote()))
                .append('\n');
        sb.append("# n 列说明,")
                .append("该行实际参与计算的例数（非缺失数）；连续变量为均值/中位数所用的 n，")
                .append("分类变量为百分比的分母。")
                .append('\n');
        sb.append('\n');

        // 表头：变量 + n + 总体 + 各组 + p + 检验方法 + SMD
        // 【n 列为什么必须进包】只有「6.6 ± 1.3」时读者无法知道它基于 21 例
        // 还是 6,000 例；而这个差别决定这张表能不能用来做样本量说明。
        sb.append("变量,单位,n,总体(n=").append(total).append(')');
        for (String g : groupValues) {
            sb.append(',').append(csv(g));
        }
        sb.append(",p,检验方法,SMD").append('\n');

        for (Map<String, Object> r : rows) {
            String label = valueText(r.get("label"));
            String unit = valueText(r.get("unit"));
            String kind = valueText(r.get("kind"));
            Map<String, Object> overall = mapOf(r.get("overall"));

            if ("continuous".equals(kind)) {
                appendContinuousRow(sb, label, unit, overall, r, groupValues);
            } else {
                appendCategoricalRow(sb, label, unit, overall, r, groupValues);
            }
        }

        byte[] body = utf8(sb.toString());
        return withBom(body);
    }

    /**
     * {@code table1/table1.md} —— <b>不带 BOM</b>。
     *
     * <p>同一份 {@code build()} 结果的第二次序列化，不重算。
     * 带 BOM 会让部分 Markdown 解析器把 BOM 当正文首字符，
     * 首行标题渲染成乱码方块——两处都加 BOM 是常见错法。
     */
    public static byte[] table1Md(Map<String, Object> table1,
                                  String datasetCode, String fingerprint16,
                                  String groupKey, String filterText) {
        StringBuilder sb = new StringBuilder(8192);
        List<Map<String, Object>> rows = maps(table1 == null ? null : table1.get("rows"));
        long total = num(table1 == null ? null : table1.get("total"));
        List<String> groupValues = strings(table1 == null ? null : table1.get("groupValues"));
        String groupLabel = valueText(table1 == null ? null : table1.get("groupLabel"));

        sb.append("# Table 1：").append(datasetCode).append('\n').append(NL);
        sb.append("> 计算指纹 `").append(fingerprint16).append("` · 数据集 `")
                .append(datasetCode).append('`').append("  \n");
        sb.append("> 队列口径：").append(filterText == null || filterText.isBlank()
                ? "未加任何筛选条件" : filterText).append("  \n");
        sb.append("> 分组变量：").append(groupKey).append("（")
                .append(groupLabel == null ? "—" : groupLabel).append("）")
                .append(" · 总体 N = ").append(total).append('\n').append(NL);

        sb.append("| 变量 | 单位 | n | 总体 (n=").append(total).append(") | ");
        for (String g : groupValues) {
            sb.append(escapeMd(g)).append(" | ");
        }
        sb.append("p | 检验方法 | SMD |").append('\n');
        // 分隔行必须与表头格子数相同：变量/单位/n/总体 + 各组 + p/检验方法/SMD
        // = 4 + g + 3。原先写的是 1 + (g + 4) = g + 5，比表头少一格——
        // 少的那一格在多数渲染器里被补成空列，表格看起来是歪的而无任何报错。
        sb.append("|---|");
        for (int i = 0; i < groupValues.size() + 6; i++) {
            sb.append("---|");
        }
        sb.append('\n');

        for (Map<String, Object> r : rows) {
            String label = valueText(r.get("label"));
            String unit = valueText(r.get("unit"));
            String kind = valueText(r.get("kind"));
            Map<String, Object> overall = mapOf(r.get("overall"));
            String test = testP(r.get("test"));
            String smd = smdDisplay(r.get("smd"));

            if ("continuous".equals(kind)) {
                String overallText = valueText(overall.get("display"));
                sb.append("| ").append(escapeMd(label)).append(" | ")
                        .append(escapeMd(unit == null ? "" : unit)).append(" | ")
                        .append(valueText(overall.get("n"))).append(" | ")
                        .append(overallText).append(" | ");
                for (String g : groupValues) {
                    sb.append(valueText(mapOf(mapOf(r.get("byGroup")).get(g))
                            .get("display"))).append(" | ");
                }
                sb.append(test).append(" | ").append(testMethod(r.get("test")))
                        .append(" | ").append(smd).append(" |").append('\n');
            } else {
                sb.append("| ").append(escapeMd(label)).append(" | ")
                        .append(escapeMd(unit == null ? "" : unit)).append(" | ")
                        .append(nonMissing(overall)).append(" | ")
                        .append(valueText(overall.get("total"))).append(" | ");
                for (String g : groupValues) {
                    sb.append(valueText(mapOf(mapOf(r.get("byGroup")).get(g))
                            .get("total"))).append(" | ");
                }
                sb.append(test).append(" | ").append(testMethod(r.get("test")))
                        .append(" | ").append(smd).append(" |").append('\n');
                appendCategoryLines(sb, r, groupValues);
            }
        }

        sb.append(NL);
        sb.append("**注释**").append('\n').append(NL);
        sb.append("1. p 值为逐项双侧检验的原始值，**未做多重比较校正**，不作为确证性结论使用。")
                .append('\n');
        sb.append("2. 连续变量正态时给「均值 ± 标准差」，否则给「中位数 [Q1, Q3]」；").append('\n');
        sb.append("   两组都判为正态用 Welch t，否则用 Mann-Whitney U；").append('\n');
        sb.append("   分类变量期望频数 < 5 用 Fisher 精确（仅 2×2），否则用卡方（2×2 带 Yates 校正）。")
                .append('\n');
        sb.append("3. SMD 连续变量为 |均值差| / 合并标准差；多分类取各「该类 vs 其余」的最大值。")
                .append('\n');
        // 同 table1.csv 说明行：标签取常量，理由见那边的注释（三件产物两个答案）
        sb.append("4. 百分比的分母是非缺失数，不含缺失；缺失单列为「")
                .append(Table1Service.MISSING_GROUP)
                .append("」，不并入任何类别。")
                .append('\n');
        sb.append("5. 整体列与各分组列来自同一次查询，故「整体 n = 各组 n 之和」恒成立；")
                .append("表中 n 列是该行实际参与计算的例数（非缺失数），")
                .append("连续行是均值/中位数所用的 n，分类行是百分比的分母。")
                .append('\n');
        // 【评分口径与页面同源】正文的 SOFA 行 n 远小于总体 N，不解释就成「取数漏了」。
        // 取自 Table1Service.scoreCaliberNote(...)，例数由本批结果算出——不许在这里写死。
        sb.append("6. ").append(Table1Service.scoreCaliberNote(total, sofaUsable(table1)))
                .append('\n');
        sb.append("7. ").append(Table1Service.clinicalVariableNote()).append('\n');

        return utf8(sb.toString());
    }

    private static void appendContinuousRow(StringBuilder sb, String label, String unit,
                                            Map<String, Object> overall,
                                            Map<String, Object> row, List<String> groupValues) {
        sb.append(csv(label)).append(',')
                .append(csv(unit)).append(',')
                .append(valueText(overall.get("n"))).append(',')
                .append(csv(valueText(overall.get("display")))).append(',');
        Map<String, Object> byGroup = mapOf(row.get("byGroup"));
        for (String g : groupValues) {
            sb.append(csv(valueText(mapOf(byGroup.get(g)).get("display")))).append(',');
        }
        sb.append(csv(testP(row.get("test")))).append(',')
                .append(csv(testMethod(row.get("test")))).append(',')
                .append(csv(smdDisplay(row.get("smd")))).append('\n');
    }

    private static void appendCategoricalRow(StringBuilder sb, String label, String unit,
                                             Map<String, Object> overall,
                                             Map<String, Object> row, List<String> groupValues) {
        // 分类变量的「一行」是「变量 + 每个类别一行」：表里人读时就是这么排的。
        // 只写一个合计会让读者无法看到分布，而分布正是这类变量唯一的表达方式
        //
        // 【合计格不再追加「(100.0%)」】那一格是非缺失例数（百分比的分母），
        // 写「1255 (100.0%)」等于宣称「这一行 100% 都是某一类」，
        // 而真相是「有 1255 例的取值已知」。md 版从来没有这个后缀，
        // 两件产物因此在同一格上说了两句不同的话。
        sb.append(csv(label)).append(',')
                .append(csv(unit)).append(',')
                .append(nonMissing(overall)).append(',')
                .append(valueText(overall.get("total"))).append(',');
        Map<String, Object> byGroup = mapOf(row.get("byGroup"));
        for (String g : groupValues) {
            String total = valueText(mapOf(byGroup.get(g)).get("total"));
            sb.append(csv(total.isEmpty() ? "" : total)).append(',');
        }
        sb.append(csv(testP(row.get("test")))).append(',')
                .append(csv(testMethod(row.get("test")))).append(',')
                .append(csv(smdDisplay(row.get("smd")))).append('\n');

        // 各分类别：缩进两格，方便在 Excel 里看出层级
        // 前三列为空（变量名占第一列，单位与 n 留空），故是三个逗号
        for (Map<String, Object> cat : maps(overall.get("categories"))) {
            sb.append("  ").append(csv(valueText(cat.get("label")))).append(",,,")
                    .append(csv(valueText(cat.get("display")))).append(',');
            for (String g : groupValues) {
                sb.append(csv(categoryDisplay(byGroup.get(g), valueText(cat.get("label")))))
                        .append(',');
            }
            sb.append(",,").append('\n');
        }
    }

    private static void appendCategoryLines(StringBuilder sb, Map<String, Object> row,
                                            List<String> groupValues) {
        // md 版：分类别写成子行，用缩进表达层级
        Map<String, Object> overall = mapOf(row.get("overall"));
        for (Map<String, Object> cat : maps(overall.get("categories"))) {
            String name = valueText(cat.get("label"));
            // 单位与 n 两列留空，故是连续两个空单元格
            sb.append("| &nbsp;&nbsp;").append(escapeMd(name)).append(" | | | ")
                    .append(csv(valueText(cat.get("display")))).append(" | ");
            Map<String, Object> byGroup = mapOf(row.get("byGroup"));
            for (String g : groupValues) {
                sb.append(escapeMd(categoryDisplay(byGroup.get(g), name))).append(" | ");
            }
            sb.append(" | | |").append('\n');
        }
    }

    /** 从一组的分类描述里取某个类别。缺该类别时写 0 (0.0%)——「本组 0 例」是确定事实，不是缺失 */
    private static String categoryDisplay(Object groupCat, String label) {
        Map<String, Object> g = mapOf(groupCat);
        for (Map<String, Object> c : maps(g.get("categories"))) {
            if (label.equals(valueText(c.get("label")))) {
                return valueText(c.get("display"));
            }
        }
        return "0 (0.0%)";
    }

    /**
     * 一行的非缺失例数——也就是它百分比 / 均值所用的分母。
     *
     * <p><b>为什么要单独给一列：</b>分类行给的是 {@code n(%)}，但「n」是分子、
     * 「%」的分母是非缺失数，两者都不是总体 N。只有一个百分比的表在
     * 「这批人 45% 男性」与「这批人有 45% 的人性别已知且为男」之间
     * 无法区分，而后者才是这批数据的真实含义。
     *
     * <p><b>【曾经算成负数】</b>本方法原先写 {@code total - missing}。连续行的
     * {@code overall.total} 不存在（只有 {@code n}），分类行的 {@code total}
     * <b>本身就已经是非缺失数</b>——于是「入科病区」这种有 67% 缺失的行
     * 输出 {@code 1255 - 2594 = -1339}，负 n 直接进了交付包。
     * 之所以一直没被看见，是因为开发和自测用的行（性别、出科结局）恰好没有缺失。
     * 现在改成直接取 {@code n}（{@code Table1Service} 已让分类行也带这一项），
     * 回退到 {@code total}，<b>不再做任何减法</b>。
     *
     * <p>{@code n} 与 {@code total} 都不存在时返回空串（不是 0）：
     * 该变量在这批人里根本没有任何取值，写 0 会被读成「一个都没有」。
     */
    private static String nonMissing(Map<String, Object> overall) {
        long n = num(overall.get("n"));
        if (n > 0) {
            return String.valueOf(n);
        }
        long total = num(overall.get("total"));
        if (total > 0) {
            return String.valueOf(total);
        }
        return "";
    }

    /**
     * 本批「缺项 ≤ {@link ChartService#SOFA_USABLE_MISSING}」的可判读例数。
     *
     * <p><b>从 {@code table1} 结果里读，不重新查库。</b>包里的脚注与包里的表
     * 必须讲同一批人：再查一次就可能落在两次装载之间，于是「脚注说 38 例、
     * 表里只有 21 例」——而这种矛盾在 sha256 校验上完全看不出来。
     *
     * <p>没有 {@code sofa} 行时返回 0，脚注相应退化为只讲口径、不给例数。
     */
    private static long sofaUsable(Map<String, Object> table1) {
        for (Map<String, Object> r : maps(table1 == null ? null : table1.get("rows"))) {
            if (!"sofa".equals(valueText(r.get("key")))) {
                continue;
            }
            return num(mapOf(r.get("overall")).get("n"));
        }
        return 0L;
    }

    // ================================================================
    // PACK-LOG.txt
    // ================================================================

    /**
     * {@code PACK-LOG.txt}：包内<b>唯一</b>含时间与人的文件。
     *
     * <p><b>它必然每次不同，故既不进 {@code SHA256SUMS.txt} 也不进
     * {@code pack_fingerprint}。</b>放进去等于让「两次出包逐字节相同」这条验收永远不成立，
     * 而真正该被发现的差异会被这条噪声淹掉。
     *
     * <p><b>{@code pack_id} 来源是 {@code pack_fingerprint} 的前 12 位，不是
     * {@code compute_fingerprint}：</b>后者只反映「算的是同一件事」，
     * 两次出包只要有一个人的名字不同就仍是两个 {@code pack_id}。
     *
     * <p><b>时间与 {@code export_code} 都由调用方传入，本方法不读时钟。</b>
     * 读取时钟会让本方法在被单测时引入不可控输入——而「不读时钟」这件事
     * 一旦写进签名，就无法被悄悄改回去。
     */
    public static byte[] packLog(String packId, String computedAt, PackSpec spec,
                                 String exportCode, String datasetCode,
                                 String computeFingerprint, int fileCount, int verifiedCount) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("研究包出包留痕（PACK-LOG）").append('\n');
        sb.append("======================================").append('\n').append(NL);

        // 声明必须放在最前面：接收方先看到「这份文件不参与比对」，才不会拿它去比
        sb.append("【声明】本文件每次生成必然不同（含时间、操作人、批次号），")
                .append("**不参与内容一致性比对，也不进 SHA256SUMS.txt**。")
                .append("判断两次出包是否同一份，请看 SHA256SUMS.txt 首行的 pack_fingerprint，")
                .append("或逐件比对 ").append(verifiedCount)
                .append(" 个被校验文件的 SHA-256。ZIP 自身哈希同样不作复现判据。")
                .append('\n').append(NL);

        sb.append("pack_id: ").append(packId).append('\n');
        sb.append("pack_id 说明: 由 pack_fingerprint 前 12 位派生，只反映文件内容，不含时间成分")
                .append('\n');
        sb.append("生成时间: ").append(computedAt == null ? "(未记录)" : computedAt).append('\n');
        sb.append("数据集编码: ").append(datasetCode).append('\n');
        sb.append("计算指纹: ").append(computeFingerprint == null ? "(未计算)" : computeFingerprint)
                .append("（完整值；前 16 位已写进 ").append(verifiedCount)
                .append(" 个被校验文件）").append('\n');
        sb.append("导出批次号: ").append(exportCode == null || exportCode.isBlank()
                ? "(未分配)" : exportCode).append('\n');
        if (exportCode == null || exportCode.isBlank()) {
            sb.append("导出批次号说明: 由编排层在创建任务时生成；本包构建时未传入，")
                    .append("故此处为空。审计表中的 export_code 列才是权威值。").append('\n');
        }
        sb.append("操作人: ").append(spec == null || spec.user() == null
                ? "(未记录)" : spec.user()).append('\n');
        sb.append("来源 IP: ").append(spec == null || spec.ip() == null
                ? "(未记录)" : spec.ip()).append('\n');
        sb.append("接收方: ").append(spec == null || spec.recipient() == null
                ? "(未填写)" : spec.recipient()).append('\n');
        sb.append("用途: ").append(spec == null || spec.purpose() == null
                ? "(未填写)" : spec.purpose()).append('\n');
        sb.append("备注: ").append(spec == null || spec.note() == null
                ? "(无)" : spec.note()).append('\n').append(NL);

        sb.append("包内文件数: ").append(fileCount).append('\n');
        sb.append("被校验文件数: ").append(verifiedCount).append('\n');
        sb.append("包生成规则版本: ").append(PACK_FORMAT_VERSION).append('\n');
        sb.append(NL);
        sb.append("注：pack_id 与 export_code 是两个不同的身份——").append('\n');
        sb.append("    pack_id 答「这是哪一份内容」（可复现身份，同快照两次出包相同）；").append('\n');
        sb.append("    export_code 答「这是哪一次外发」（审计批次，每次都不同）。").append('\n');
        return utf8(sb.toString());
    }

    // ================================================================
    // SHA256SUMS.txt
    // ================================================================

    /**
     * {@code SHA256SUMS.txt}：<b>覆盖 22 件</b>，格式 {@code hash<两个空格>path}，
     * 可直接 {@code sha256sum -c}。
     *
     * <p><b>首行注释给 {@code pack_fingerprint}</b>（架构判断 5）。
     * GNU coreutils 的 {@code sha256sum -c} 忽略以 {@code #} 开头的行，故注释行不影响校验。
     *
     * <p><b>覆盖 22 而不是 24：</b>{@code PACK-LOG.txt} 每次不同（放进来永不通过），
     * {@code SHA256SUMS.txt} 校验自身是自指环（它写自己的哈希时文件还没写完）。
     * 两条都是结构性的，不是「暂时不做」。
     *
     * <p><b>行序按 path 字典序</b>（不是按 {@code files} 的构造序）：
     * 不同平台的文件系统枚举顺序不同，按构造序写会让同一份内容在不同机器上
     * 产出不同的 {@code SHA256SUMS.txt}——那会让 {@code pack_fingerprint} 失去可比性。
     */
    public static byte[] sha256Sums(List<PackFile> files, String packFingerprint,
                                    int fingerprintCovered) {
        StringBuilder sb = new StringBuilder(2048);
        // 首行注释：pack_fingerprint。它覆盖 21 件（22 被校验 − INDEX.md），理由见 PackBuilder
        sb.append("# pack_fingerprint ").append(packFingerprint == null ? "(未计算)" : packFingerprint)
                .append('\n');
        sb.append("# 说明: 上值为 SHA-256，输入是按 path 字典序排列的 \"path:hash\" 逐行串接，")
                .append("覆盖 ").append(fingerprintCovered)
                .append(" 件（").append(fingerprintCovered + 1)
                .append(" 个被校验文件中除 INDEX.md 之外的全部）。")
                .append("排除 INDEX.md 是为了避免自指环（它的对照表要列其余文件的哈希）。")
                .append('\n');
        sb.append("# 本清单覆盖 ").append(files == null ? 0 : files.stream()
                        .filter(PackFile::verified).count())
                .append(" 件，不含 PACK-LOG.txt（每次不同）与自身（自指）。")
                .append('\n');

        List<PackFile> sorted = new ArrayList<>();
        if (files != null) {
            for (PackFile f : files) {
                if (f.verified()) {
                    sorted.add(f);
                }
            }
        }
        // 按 path 字典序：String.compareTo 是码位序，与 shell 的 LC_ALL=C 排序一致。
        // 不能用 String.CASE_INSENSITIVE_ORDER——包内路径全 ASCII 小写，两种排法一致，
        // 但将来若出现大写，两种排法会分叉
        sorted.sort((a, b) -> a.path().compareTo(b.path()));

        for (PackFile f : sorted) {
            sb.append(sha256Hex(f.bytes())).append("  ").append(f.path()).append('\n');
        }
        return utf8(sb.toString());
    }

    // ================================================================
    // 工具
    // ================================================================

    /**
     * UTF-8 编码。
     *
     * <p><b>所有文本产物都必须走这里</b>：直接用平台默认编码会让同一份内容
     * 在 Windows（GBK）与 Linux（UTF-8）上产出不同字节，
     * 而 {@code SHA256SUMS.txt} 里写的是字节哈希——两边的校验值永不相同。
     */
    static byte[] utf8(String s) {
        return (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
    }

    /** 前置 BOM。**只给 {@code table1.csv} 用**，理由见 {@link #BOM} */
    static byte[] withBom(byte[] body) {
        byte[] out = new byte[BOM.length + (body == null ? 0 : body.length)];
        System.arraycopy(BOM, 0, out, 0, BOM.length);
        if (body != null) {
            System.arraycopy(body, 0, out, BOM.length, body.length);
        }
        return out;
    }

    /**
     * 文件字节的 SHA-256，小写十六进制。
     *
     * <p><b>为什么不能复用 {@code ManifestService.sha256(String)}：</b>
     * 那个是<b>内容哈希</b>——对「规范化后的文本」取指纹，用于证明宽表没被改过。
     * 这里是<b>文件字节哈希</b>——对产出的 PNG/PDF 二进制取指纹，用于证明
     * 「这个文件在传输中没变」。两者的输入域不同，混用会让 PNG 无法被哈希。
     * 相同点是都用 SHA-256 与小写十六进制，故两者的值形式可比。
     */
    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(bytes == null ? new byte[0] : bytes);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 是 JDK 必备算法。取不到说明 JVM 已损坏，
            // 此时抛错而不是返回 null：null 会被上层写进 SHA256SUMS.txt 变成一列空值，
            // 而那份清单仍能通过 sha256sum 的格式检查——一个「看起来合格」的坏清单
            throw new PackBuildException("hash", "SHA-256 不可用，无法为包内文件生成校验值", e);
        }
    }

    /** CSV 字段转义。含逗号、引号、换行时用双引号包裹并把引号翻倍（RFC 4180） */
    static String csv(String s) {
        if (s == null) {
            return "";
        }
        boolean needQuote = s.indexOf(',') >= 0 || s.indexOf('"') >= 0
                || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0;
        if (!needQuote) {
            return s;
        }
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    /** Markdown 单元格转义。{@code |} 会截断表格行，必须转义 */
    private static String escapeMd(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\n", " ");
    }

    /** 值的显示形态。{@code null} 写「未取到」——空值会被读成 0 或「无所谓」 */
    static String valueText(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }

    /** 空值显式写「未取到」（用于 CSV 的数值列，那里空值语义是「没取到」而非「空」） */
    static String valueTextExplicit(Object v) {
        String s = valueText(v);
        return s.isEmpty() ? "未取到" : s;
    }

    private static String testP(Object test) {
        Map<String, Object> t = mapOf(test);
        if (t.isEmpty()) {
            return "";
        }
        Object p = t.get("pDisplay");
        if (p != null && !valueText(p).isEmpty()) {
            return valueText(p);
        }
        // 未做检验时 pDisplay 为「不适用」之类的文字（来自 HypothesisTest.TestResult.format）
        return valueText(p);
    }

    private static String testMethod(Object test) {
        Map<String, Object> t = mapOf(test);
        Object method = t.get("method");
        return method == null ? "" : valueText(method);
    }

    private static String smdDisplay(Object smd) {
        Map<String, Object> s = mapOf(smd);
        return valueText(s.get("display"));
    }

    /**
     * {@code N}：Table 1 里<b>真的做了检验</b>的行数（PRD §3.4.3 第 5 句的占位符）。
     *
     * <p><b>为什么数 {@code test.computed}，而不是数 CSV 里的 p 列：</b>
     * 三种「看起来更简单」的数法都错，且错法各不相同：
     * <ul>
     *   <li>数 p 列<b>非空</b> → 恒等于总行数。因为 {@code TestResult.formatP()}
     *       在 {@code pValue == null} 时返回 {@code "—"}，未检验的行也有文本；</li>
     *   <li>数 p 列<b>可 parse 为数字</b> → 漏掉 {@code p < 0.001} 的转义文本
     *       （那一格写的是 {@code "<0.001"}，不是一个可 parse 的数）；</li>
     *   <li>数 {@code test} 键<b>是否存在</b> → 单组／无分组时该键根本不存在，
     *       于是数出来的 N 与「做了几次检验」无关。</li>
     * </ul>
     * <p>{@code computed} 是 {@code HypothesisTest.TestResult.computed()} 的直传
     * （{@code !NONE.equals(method)}），不受 p 值四种文本形态影响——故它是唯一的主判据。
     *
     * <p><b>为什么口径是「行」不是「次」：</b>Table 1 是逐变量一行、检验挂在那一行上。
     * 一个变量只做一次检验（分组数是 2 时），故行数即次数。
     * 分组数 ≥3 时不发 p 值（{@code computed=false}），也不会被数进来。
     */
    static int computedTestCount(Map<String, Object> table1) {
        int n = 0;
        for (Map<String, Object> r : maps(table1 == null ? null : table1.get("rows"))) {
            Map<String, Object> t = mapOf(r.get("test"));
            Object computed = t.get("computed");
            if (computed instanceof Boolean b && b) {
                n++;
            }
        }
        return n;
    }

    /**
     * {@code N = 0} 时第 5b 句的「原因」（PRD §4.2.1 第 5b 行的 {@code <原因>}）。
     *
     * <p><b>为什么不能只按「两种措辞」二分：</b>PRD 原文说措辞固定为两种
     * （多组未实现 / 每组例数不足），但实测可达的拒算路径有七条。其中
     * {@code Table1Service} 的 {@code descriptiveOnly} 行（{@code sofaMissing} /
     * {@code outcome}）与「本次分组只有一个取值」时，{@code N = 0} 而<b>既非多组、
     * 也非小样本</b>。此时照发「各组例数不足 10」等于在包里写一句与事实不符的原因，
     * 而那行会被抄进论文 Limitations——故宁可多第三个措辞，也不让原因说假话。
     *
     * <p>判定次序按「包内容易看出的证据」排，不看自由文本：
     * ① 分组取值数 &gt; 2 → 多组未实现；② 有任何一行的 {@code test.note}
     * 提到阈值（{@code HypothesisTest} 的小样本拒算文案带「阈值」二字）→ 例数不足；
     * ③ 其余 → 描述性指标／分组不足。三者互斥且覆盖全部情形，故不会写出假原因。
     */
    static String gap5bReason(Map<String, Object> table1) {
        List<String> groupValues = strings(table1 == null ? null : table1.get("groupValues"));
        if (groupValues.size() > 2) {
            return String.format(Locale.ROOT, GAP_5B_REASON_MULTI, groupValues.size());
        }
        for (Map<String, Object> r : maps(table1 == null ? null : table1.get("rows"))) {
            String note = valueText(mapOf(r.get("test")).get("note"));
            if (note.contains("阈值")) {
                return String.format(Locale.ROOT, GAP_5B_REASON_SMALL, HypothesisTest.MIN_GROUP_N);
            }
        }
        return GAP_5B_REASON_OTHER;
    }

    static long num(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }

    /**
     * 把阈值常量渲染成「不带多余小数位」的文本，供方法学陈述插值。
     *
     * <p><b>为什么不用 {@code String.format("%s", d)} 或 {@code Double.toString}：</b>
     * {@code 5.0} 会被渲染成 {@code "5.0"}，而 PRD §3.4 与 Table 1 表头都写「< 5」。
     * 包里出现「期望频数 < 5.0」时，读者会以为判据是「< 5.0 即严格小于 5.0」——
     * 与「< 5」等价，但读起来像另一条规则；更要紧的是守卫若按 {@code "5"} 断言就找不到。
     *
     * <p><b>为什么不用 {@code String.format} 的本地化格式：</b>{@code Locale} 会影响
     * 小数点字符（部分区域用逗号），而这段文本进字节哈希——区域设置改变输出字节，
     * 就在「同一份输入、不同机器」上造出不同包。
     *
     * <p>整数值 → {@code "5"}；非整数 → 最多两位并去尾零（{@code 5.5} → {@code "5.5"}）。
     * 阈值只有 {@code EXPECTED_MIN = 5.0} 一处用它，但写成通用形式，
     * 免得下一个人加阈值时又写一遍 {@code if (v == Math.floor(v))}。
     */
    static String trimNumber(double v) {
        if (v == Math.floor(v) && !Double.isInfinite(v)) {
            return Long.toString((long) v);
        }
        String s = String.format(Locale.ROOT, "%.2f", v);
        // 去掉尾部的 0 与小数点：5.50 → 5.5，5.00 已被上面的整数分支处理
        while (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOf(Object o) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> maps(Object o) {
        if (o instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object e : list) {
                if (e instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        return List.of();
    }

    static List<String> strings(Object o) {
        if (o instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object e : list) {
                if (e != null) {
                    out.add(String.valueOf(e));
                }
            }
            return out;
        }
        return List.of();
    }

    /** 分母回显。缺失写「(未取到)」——写 0 会被读成「这批人是 0 个」 */
    private static String fmtNum(Map<String, Long> m, String key) {
        if (m == null) {
            return "(未取到)";
        }
        Long v = m.get(key);
        return v == null ? "(未取到)" : String.format(Locale.ROOT, "%,d", v);
    }

    /** 包标题。{@code research-pack_<code>}，与解压后的顶层目录同名 */
    private static String packTitle(String datasetCode) {
        return "research-pack_" + datasetCode;
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new PackBuildException("json", "分析配置序列化失败", e);
        }
    }
}

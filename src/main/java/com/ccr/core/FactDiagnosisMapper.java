package com.ccr.core;

import com.ccr.config.DiagnosisProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * STG 诊断行 → {@code fact_diagnosis} 的映射。
 *
 * <p><b>行粒度是「一次住院」，不是「一次 ICU 停留」。</b>
 * 源表 {@code patient_info_diagnosis} 用 {@code patient_info.id} 做关联，
 * 看起来像停留级，实测却是「住院级甚至患者级的档案被塞进了停留字段」：
 * 全表 69,974 条诊断只对应 1,969 个不同的 {@code patient_info.id}，平均每个 id
 * 下挂 35 条 —— 同一个 id 下堆的是该患者<b>历次住院</b>的诊断。
 * 因此本表的归属单位取 {@code encounter_id}，不取 {@code stay_id}。
 *
 * <p><b>【两个时间窗必须分清，这是本表最容易搞错的一处】</b>
 * <pre>
 *   ✗ ICU 停留窗 [in_depart_time, out_depart_time]
 *     按它过滤只剩 619 条停留（9.3%）。出院诊断、他科会诊、门诊诊断全在窗之外，
 *     而那 90.7% 是真实诊断，不是噪声 —— 这一刀绝不能切。
 *   ✓ 住院窗 [admit_time, discharge_time + 1 天]
 *     按它过滤剩 1,941 条停留（29.3%），且内容干净。
 * </pre>
 *
 * <p><b>【两个口径的实测数字不同，引用时别混（A 院，批号 20261109）】</b>
 * <ul>
 *   <li><b>全量行口径</b>（装载对账，本表的正式数字）：
 *       源 69,973 行 = 入仓 33,332 + 过滤 35,508 + 隔离 1,133。
 *       过滤占 <b>50.7%</b>，其中 35,507 行是「早于入院」、1 行是「晚于出院后 1 天」。</li>
 *   <li><b>(停留, 主要诊断) 配对口径</b>（勘查脚本
 *       {@code tools/dm-probe/DiagEncounterWindow.java}）：
 *       不加窗时 4,532 个配对里有 2,670 条（<b>59%</b>）的 {@code diag_time}
 *       早于入院时间。59% 是<b>这个子集</b>的比例，不是行级比例——
 *       写成「59% 的行被过滤」是错的，行级是 50.7%。</li>
 * </ul>
 * 本类因此<b>按住院窗过滤</b>（{@link EncounterWindow}），<b>不按停留窗过滤</b>。
 * 二者的差别不是严格程度，而是「过滤掉的到底是不是本次住院的东西」。
 * 把那批早于入院的诊断挂到本次住院的后果是把「股骨粗隆间骨折」写成这次因脓毒症入院的
 * 主要诊断——比留空更糟：留空医生知道没数据，填错了他会写进论文。
 *
 * <p><b>为什么按 {@code src_patient_id} → {@code dim_stay.src_stay_id} 关联，
 * 而不是 {@code in_hospital_no}：</b>
 * A 院的 {@code in_hospital_no} 是<b>病案号，跨住院不变</b>，同一患者多次入院共用一个号。
 * 按它关联会把不同住院的诊断串到一起——那种错误在结果里看不出来（诊断都真实存在），
 * 只是被挂到了错误的住院上，于是同一份病历出现两次入院各一份同样的出院诊断。
 *
 * <p><b>两个主要诊断标志：语义不同，且不是冗余（2026-12 口径改造后重写）</b>
 * <ul>
 *   <li><b>{@code is_primary}</b> = 「<b>这一行的类型在本次口径认定的候选类型列表内</b>」，
 *       判据是 {@code DiagnosisProperties#rankOf(diagTypeName, diagTypeCode) > 0}。
 *       一次住院可能有多条（出院诊断、补充诊断、修正诊断各若干条）。</li>
 *   <li><b>{@code is_primary_final}</b> = 「本次住院在这些候选里按四键挑出的<b>唯一</b> winner」，
 *       每次住院至多一行。挑选顺序
 *       {@code (type_rank ASC, diag_time DESC, src_sort_no ASC, src_record_id DESC)}，
 *       由 {@link FactDiagnosisLoader#pickFinalPrimary} 预先算好传进来。</li>
 * </ul>
 * <b>【为什么必须分开，不能合成一个】</b>加住院窗后实测仍有 29 个住院有 2 条主要诊断
 * （同一窗内多重修正；A 院批号 20261109：1 条 1,803 个住院 / 2 条 29 个），
 * 所以「类型是候选」与「本次住院挑了哪一条」是两件事。
 * 落成列而不是查询时现算，是因为 DM8 不支持 {@code LIMIT}，
 * 而 MySQL 相关子查询里的 {@code LIMIT} 极易写成扇出。
 *
 * <p><b>【{@code is_primary} 不是「源侧声明了主要诊断」了，这一条最容易读错】</b>
 * 改造前它是 {@code diag_type_name='主要诊断'} 的照搬；改造后它是「候选标记」。
 * 改这一点的理由是<b>失效信号必须可查</b>：
 * <pre>
 *   SELECT SUM(CASE WHEN is_primary='1'       THEN 1 ELSE 0 END) AS candidate_rows,
 *          SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS final_rows
 *   FROM fact_diagnosis WHERE del_flag='0';
 * </pre>
 * <ul>
 *   <li>{@code candidate_rows = 0} → <b>配置的类型一条都没命中</b>
 *       （2026-12 B 院现场就是这个形态：0 / 0）；</li>
 *   <li>{@code candidate_rows > 0 && final_rows = 0} → 窗过滤或停留解析把候选全吃掉了
 *       （另一类 bug）。</li>
 * </ul>
 * 改造前这两种成因在页面上<b>完全同形</b>（都是「—」+ 覆盖率 0），只能靠人读 ETL 日志。
 *
 * <p><b>【硬不变式：{@code is_primary_final ⊆ is_primary}】** 两个 flag 的判定必须<b>同源</b>——
 * 都只问 {@link DiagnosisProperties#rankOf}。任一处在别处另写一份类型比较逻辑，
 * 都会让 winner 落在一条 {@code is_primary='0'} 的行上，而页面上看不出问题
 * （诊断列有内容），属于「看起来对、升级判据红」的形态，排查方向极易被带偏。
 *
 * <p><b>为什么不按 {@code diag_level} 判主要诊断：</b>
 * 源注释写「01主要/02次要」，实测 69,974 行<b>无一非空</b>，按它判会得到 0 条主要诊断。
 * {@code diag_level} 仍然搬进事实表，是为了让「源确实为空」这件事可验证——
 * 若在这里就丢掉，将来会有人以为是本平台没映射。
 * <b>同理也不按 {@code diag_type}（TINYINT 1/2）判</b>：实测它是西医/中医体系标记
 * （{@code =1→西医} 95,670 行 / {@code =2→中医} 4,478 行，且 {@code =2} 覆盖全部类型），
 * 不是主/次标志。
 */
public final class FactDiagnosisMapper {

    private static final Logger log = LoggerFactory.getLogger(FactDiagnosisMapper.class);

    /**
     * A 院源 {@code diag_type_name} 里表示「主要诊断」的取值（实测 4,613 条）。
     *
     * <p><b>【已不是判据，本常量不参与任何判定】** 判据移至
     * {@link DiagnosisProperties#rankOf}——把它写死成判据正是 B 院命中 0 行、
     * 也就是 2026-12 那次「队列页主要诊断覆盖 0/148、诊断列整列「—」」的根因。
     * 本文件内已<b>没有任何</b> {@code TYPE_NAME_PRIMARY.equals(...)} 形式的比较，
     * 由 {@code FactDiagnosisMapperTest#primaryJudgementHasSingleSource} 静态守住。
     *
     * <p><b>【为什么还留着】** A 院的这个取值需要一个具名出处：文档、升级作业单、
     * 探针都按名字引用它，比在三处各抄一遍中文字符串安全（抄错一个字符就静默 0 行）。
     *
     * <p><b>【为什么配置类没有反过来引用本常量】** 依赖方向是
     * {@code core → config}（{@code core} 里多个装载器都 import {@code config}）；
     * 让 {@code DiagnosisProperties} import {@code FactDiagnosisMapper} 会形成
     * {@code config ⇄ core} 的反向环。故默认值第一条的字符串在
     * {@code DiagnosisProperties#defaultPriority()} 里另写了一份——<b>那才是判据</b>，
     * 这一份只是同名的说明性常量。两处一致由
     * {@code DiagnosisPropertiesTest} 的「默认 17 条」用例与升级作业单的判据 4 共同守住。
     */
    public static final String TYPE_NAME_PRIMARY = "主要诊断";

    /** 布尔标志列的取值域，与 026 的 CHECK 约束逐字对齐 */
    public static final String FLAG_YES = "1";
    public static final String FLAG_NO = "0";

    /**
     * {@code del_flag} 的取值。
     *
     * <p>本表写恒为 {@code '0'}：{@code del_flag} 是<b>本平台的</b>逻辑删除标记，
     * 不是源侧 {@code src_del_flag}。把源侧的删除状态抄进这一列，
     * 会让「院方删了这条诊断」和「平台标记这行失效」变成同一个值，
     * 而两者的处置方式完全不同（前者该保留历史，后者该隐藏）。
     */
    public static final String DEL_FLAG_ACTIVE = "0";

    /** 与 026 的列宽逐字对齐；超长一律隔离，禁止静默截断 */
    private static final int MAX_SRC_RECORD_ID_LENGTH = 96;
    private static final int MAX_DIAG_CODE_LENGTH = 60;
    private static final int MAX_DIAG_NAME_LENGTH = 150;
    private static final int MAX_DIAG_TYPE_LENGTH = 150;
    private static final int MAX_DIAG_KIND_NAME_LENGTH = 30;
    private static final int MAX_DIAG_LEVEL_LENGTH = 30;
    private static final int MAX_SRC_STATUS_LENGTH = 16;

    private final Map<Long, StayRef> staysBySrcStayId;
    private final Map<Long, EncounterWindow> windowsByEncounter;
    private final Map<Long, String> finalPrimaryByEncounter;
    private final String loadBatch;
    /** 类型优先级的<b>唯一</b>判定来源；与 {@code FactDiagnosisLoader} 同源 */
    private final DiagnosisProperties diagnosis;

    /**
     * @param staysBySrcStayId        {@code dim_stay.src_stay_id} → 该停留的代理键与住院归属。
     *                                <b>包含逻辑删除的停留</b>：一条被标删的停留仍然是
     *                                真实发生过的住院，把它排除只会让本来能归属的诊断
     *                                变成隔离。
     * @param windowsByEncounter      encounter_id → 住院时间窗（{@code dim_encounter}
     *                                的 {@code admit_time} / {@code discharge_time}）。
     *                                缺失表示该住院维表行不存在，见 {@link #map} 的处置。
     * @param finalPrimaryByEncounter encounter_id → 该次住院挑出的那一条主要诊断的
     *                                {@code src_record_id}。缺失表示该次住院本批无主要诊断，
     *                                此时全部行的 {@code is_primary_final} 都是 {@code '0'}。
     *                                <b>这不是「装载丢了一行」</b>：本类对窗内的行<b>不按类别取舍</b>
     *                                （见 {@code FactDiagnosisMapperTest#windowAppliesToAllDiagnosisTypes}），
     *                                所以「窗内只有门诊诊断／入院初诊／其它诊断、没有候选类型」
     *                                的那次住院<b>照样有行、但一行 {@code '1'} 都没有</b>，
     *                                页面上「主要诊断」列因此为空 —— 那是源侧这次住院没给
     *                                优先级列表里的任何类型，不是装载丢行。
     *                                <b>【别拿这个现象去解释「整列都是空」】</b>一次住院在事实表里
     *                                一条行都没有，只可能是窗外的行被过滤、或停留不在
     *                                {@code dim_stay} 被隔离 —— 那两种情况根本进不了本类
     *                                （分别落在 FILTERED / QUARANTINED），所以「有行无 '1'」
     *                                与「一行都没有」是两回事，量级也差得远，不能互相解释。
     *                                判 {@code '1'} 的口径见 {@code FactDiagnosisLoader#readFinalPrimary}。
     * @param loadBatch               本批标识
     * @param diagnosis               类型优先级配置。<b>必填</b>：做成可选就意味着有一条
     *                                路径会用「没有配置」的状态跑，而那个状态正是本 bug 的形态
     *                                （{@code is_primary} 全 {@code '0'}）。
     */
    public FactDiagnosisMapper(Map<Long, StayRef> staysBySrcStayId,
                               Map<Long, EncounterWindow> windowsByEncounter,
                               Map<Long, String> finalPrimaryByEncounter,
                               String loadBatch,
                               DiagnosisProperties diagnosis) {
        Objects.requireNonNull(staysBySrcStayId, "staysBySrcStayId");
        Objects.requireNonNull(windowsByEncounter, "windowsByEncounter");
        Objects.requireNonNull(finalPrimaryByEncounter, "finalPrimaryByEncounter");
        Objects.requireNonNull(diagnosis, "diagnosis（类型优先级配置不可为空，"
                + "否则 is_primary 会全为 '0'）");
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        this.staysBySrcStayId = Map.copyOf(new LinkedHashMap<>(staysBySrcStayId));
        this.windowsByEncounter = Map.copyOf(new LinkedHashMap<>(windowsByEncounter));
        this.finalPrimaryByEncounter =
                Map.copyOf(new LinkedHashMap<>(finalPrimaryByEncounter));
        this.loadBatch = loadBatch;
        this.diagnosis = diagnosis;
    }

    /**
     * 兼容构造：{@link DiagnosisProperties} 取默认值（17 条优先级）。
     *
     * <p><b>【为什么保留这个 4 参构造】** 它不给生产路径用（生产只有
     * {@code FactDiagnosisLoader} 一个构造点，走 5 参版本）。保留它是因为
     * {@code FactDiagnosisMapperTest} 有若干处既有调用点在验证
     * 「窗口过滤 / 归属解析 / 字符串归一」—— 那些用例与被测的<b>类型口径无关</b>，
     * 让它们为了一个构造参数全改一遍，只会把不相关的改动混进口径改造的 diff 里。
     *
     * <p>⚠ 默认值意味着「A 院 + B 院共用的那一份 17 条」，不是「不判」。
     * 任何需要自定义优先级的场景（例如换第三套命名的新院）都必须走 5 参版本。
     */
    public FactDiagnosisMapper(Map<Long, StayRef> staysBySrcStayId,
                               Map<Long, EncounterWindow> windowsByEncounter,
                               Map<Long, String> finalPrimaryByEncounter,
                               String loadBatch) {
        this(staysBySrcStayId, windowsByEncounter, finalPrimaryByEncounter, loadBatch,
                new DiagnosisProperties());
    }

    /**
     * 建档停留解析结果。
     *
     * <p>只带三个代理键，<b>不带停留的入出科时间</b>：本表按<b>住院窗</b>过滤，
     * 不按 ICU 停留窗过滤（见类注释）。把停留时间带进来只会诱使后来的人顺手
     * 加一个「在停留窗内才收」的判断——那正是把 90.7% 真实诊断当噪声扔掉的那一刀。
     * 时间窗信息全部来自 {@link EncounterWindow}，两者不可混用。
     *
     * @param stayId      {@code dim_stay.id}，仅作溯源，可空
     * @param patientId   {@code dim_patient.id}
     * @param encounterId {@code dim_encounter.id}，本表真正的归属单位
     */
    public record StayRef(long stayId, long patientId, long encounterId) {
    }

    /**
     * 住院时间窗：{@code [admit_time, discharge_time + 1 天]}，两端都<b>闭</b>。
     *
     * <p><b>为什么上界要 +1 天而不是就取 discharge_time：</b>
     * 出院诊断、死亡记录、出院当日补录的诊断，{@code diag_time} 常晚于
     * {@code discharge_time} 几个小时到半天。卡死在 discharge_time 会把这批
     * 「这次住院的最终结论」全部滤掉——而它们恰恰是最该留下的那几条。
     *
     * <p><b>为什么两侧都允许 NULL：</b>实测 {@code dim_encounter} 存在
     * {@code admit_time} 或 {@code discharge_time} 为空的行。空值表示
     * <b>该侧不设界</b>（而不是「窗口不存在」），否则一次没有出院时间的在院
     * 记录会把本次住院的全部诊断判成窗外。
     *
     * <p>这个口径与勘查脚本 {@code tools/dm-probe/DiagEncounterWindow.java}
     * 第 3 段的 {@code win_strict} 完全一致，两侧数字才可比。
     */
    public record EncounterWindow(Instant admitTime, Instant dischargeTime) {

        /** 出院后容差：出院诊断与迟录诊断落在这个尾巴里 */
        public static final java.time.Duration DISCHARGE_GRACE = java.time.Duration.ofDays(1);

        /**
         * 两端都不设界的窗：用于「该住院在 {@code dim_encounter} 里没有记录」。
         *
         * <p>选它而不是「判过滤」，是因为缺 window 行属于<b>维表缺口</b>，
         * 不是源侧诊断有问题；把它当主动不收，会把一整次住院的真实诊断抹掉，
         * 且原因记成「无窗可判」——没人会因此去修维表。缺口由装载器 warn 计数暴露。
         */
        public static final EncounterWindow OPEN_ENDED = new EncounterWindow(null, null);

        /**
         * 该诊断时间是否落在住院窗内。
         *
         * <p>{@code diagTime} 为空一律返回 {@code false}：没有时间就无法证明它属于
         * 本次住院，而本表的承诺是「只存住院窗内的诊断」（026 表头）。
         * 调用方必须把它计入<b>过滤</b>并给出「时间为空」这一独立原因，
         * 否则「时间为空」会被算进「早于入院」，让院方修数据时找不到方向。
         */
        public boolean contains(Instant diagTime) {
            if (diagTime == null) {
                return false;
            }
            if (admitTime != null && diagTime.isBefore(admitTime)) {
                return false;
            }
            if (dischargeTime != null && diagTime.isAfter(dischargeTime.plus(DISCHARGE_GRACE))) {
                return false;
            }
            return true;
        }

        /**
         * 窗外时的原因文案；调用方只在 {@link #contains} 为 false 时使用。
         *
         * <p>【文案里刻意不带具体时间戳】原因字符串是 {@code Tally} 的<b>分组键</b>，
         * 拼上行级时间戳会让每行都成为独立原因，撞上 20 种原因上限后
         * 「早于入院 35,507 行」这种汇总量就再也出不来，只剩一句「另有 N 行未展开」。
         * 需要定位具体行时按 {@code src_record_id} 回查，不要靠日志文案。
         */
        String missReason(Instant diagTime) {
            if (admitTime != null && diagTime.isBefore(admitTime)) {
                return "诊断时间早于本次住院入院时间（属历次住院档案）";
            }
            return "诊断时间晚于出院后 1 天";
        }
    }

    /**
     * STG 诊断的一行。
     *
     * @param srcRecordId  源 {@code patient_info_diagnosis.id}
     * @param srcPatientId 源 {@code patient_info_id}（= {@code patient_info.id}
     *                     = 一次 ICU 停留）；可空、可能是 UUID 形态
     * @param diagCode     诊断编码（院内码或 ICD-10，实测长度 ≤ 12）
     * @param diagName     诊断名称
     * @param diagTypeName 诊断类别名称；与 {@code diagTypeCode} 一起交给
     *                     {@link DiagnosisProperties#rankOf} 判定候选资格
     *                     （<b>不再单独是判据</b>：写死名称在 B 院命中 0 行）
     * @param diagTypeCode 诊断类别代码（B 院的稳定编码：{@code 2}出院 / {@code 4}死亡 …）
     * @param diagKindName 诊断方式名称（西医 / 中医）
     * @param diagLevel    源 {@code diag_level}，实测 100% 为 NULL，仅作可验证性保留
     * @param diagTime     诊断时间；<b>可空，空值会被过滤</b>——没有时间就无法证明它
     *                     属于本次住院，而本表的承诺是「只存住院窗内的诊断」
     * @param srcStatus    源 {@code status}（1 正常 / 0 不启用），原样保留
     */
    public record SourceRow(String srcRecordId, String srcPatientId, String diagCode,
                            String diagName, String diagTypeName, String diagTypeCode,
                            String diagKindName, String diagLevel, Instant diagTime,
                            String srcStatus) {
    }

    /**
     * 一条 {@code fact_diagnosis} 行。字段顺序与 026 的列顺序一一对应，
     * 让「绑定时错一位」这类错误在读代码时就看得出来。
     */
    public record FactRow(long encounterId, long patientId, Long stayId, String diagCode,
                          String diagName, String diagTypeName, String diagTypeCode,
                          String diagKindName, String diagLevel, Instant diagTime,
                          String isPrimary, String isPrimaryFinal, String srcStatus,
                          String delFlag, String srcRecordId, String loadBatch,
                          Instant createTime) {
    }

    /** 映射结论状态 */
    public enum Status {
        ACCEPTED,
        FILTERED,
        QUARANTINED
    }

    /** 映射结论。{@code fact} 仅在 {@link Status#ACCEPTED} 时非空。 */
    public record Outcome(Status status, FactRow fact, String reason) {
    }

    /**
     * 映射一行。
     *
     * <p><b>三种去向，只有一处 FILTERED：</b>
     * <ul>
     *   <li><b>ACCEPTED</b> —— 能定位住院，且诊断时间落在住院窗内。
     *       <b>不含「住院窗缺失」</b>：那属于维表缺口，按
     *       {@link EncounterWindow#OPEN_ENDED} 放开（见下方注释）；</li>
     *   <li><b>FILTERED</b> —— <b>主动不收</b>：诊断时间为空，或诊断时间在住院窗之外
     *       （上一次住院、入院前门诊、出院很久之后的迟录）。这三种原因文案固定、
     *       分开计数，理由见 {@link EncounterWindow#missReason}。
     *       实测 A 院批号 20261109：过滤 35,508 行占 <b>50.7%</b>
     *       （35,507 行早于入院 + 1 行晚于出院后 1 天），是<b>正常形态而不是缺陷</b>：
     *       源表把该患者历次住院的
     *       诊断全堆在一个 {@code patient_info.id} 下，不按住院窗切就会把上一次住院的
     *       「股骨粗隆间骨折」写成这次因脓毒症入院的主要诊断；</li>
     *   <li><b>QUARANTINED</b> —— 源数据缺陷（{@code src_patient_id} 失效、列超宽），
     *       需人工核对，不是本平台的取舍。</li>
     * </ul>
     * 两者的区别必须保住：「主动不收」不需要院方修数据，「隔离」需要。
     * 混算会让院方要修的源问题永远看不见。
     *
     * @param row      STG 原始行，允许包含脏数据
     * @param loadedAt 本次入库时间，写入 {@code create_time}
     */
    public Outcome map(SourceRow row, Instant loadedAt) {
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(loadedAt, "loadedAt");

        String srcRecordId = trim(row.srcRecordId());
        if (srcRecordId == null || srcRecordId.isEmpty()) {
            return quarantined("src_record_id 为空，无法形成事实表主键");
        }
        if (srcRecordId.length() > MAX_SRC_RECORD_ID_LENGTH) {
            return quarantined("src_record_id 超过 " + MAX_SRC_RECORD_ID_LENGTH
                    + " 字符（实际 " + srcRecordId.length() + "），禁止静默截断");
        }

        // ---------- 建档停留 → 住院。这是本表唯一的归属路径 ----------
        String patientRaw = trim(row.srcPatientId());
        if (patientRaw == null || patientRaw.isEmpty()) {
            return quarantined("src_patient_id 为空，源系统未写入建档停留，无法定位住院");
        }
        Long stayKey = FactScoreMapper.parseStayKey(patientRaw);
        if (stayKey == null) {
            // 与 fact_score 同一实测口径：源库 patient_id 两种形态混存，
            // 19 位雪花可关联 patient_info.id，32 位 UUID 是结构性不可匹配
            return quarantined("src_patient_id 为 UUID 形态（" + patientRaw
                    + "），与 patient_info.id 的雪花形态不同域，无法定位建档停留");
        }
        StayRef stay = staysBySrcStayId.get(stayKey);
        if (stay == null) {
            // 【不静默丢弃，也不塞进「过滤」】
            //
            // 026 的 stay_id 列注释曾设想「停留查不到仍保留行，stay_id 留空，
            // 靠 in_hospital_no 人工追溯」。这条路在 026 的约束下走不通：
            // encounter_id 是 NOT NULL，而没有 dim_stay 就拿不到 encounter_id，
            // 硬造一个占位值会让诊断挂到不存在的住院上——比缺失更难发现。
            // 故计为隔离（源数据缺陷，需人工核对停留入维）。
            return quarantined("src_patient_id=" + stayKey
                    + "：建档停留不存在于 dim_stay，无法定位住院");
        }

        // ---------- 住院窗过滤：本表只存「本次住院期间」的诊断 ----------
        //
        // 这是本类唯一的一处「主动不收」，也是 filtered 在本表占五成的原因。
        // 判据是住院窗而非 ICU 停留窗（见类注释）：
        //   住院窗  → 滤掉的是「上一次住院」的诊断（行级实测 50.7%），必须滤；
        //   停留窗  → 滤掉的是出院诊断、会诊、门诊诊断（90.7%），绝不能滤。
        Instant diagTime = row.diagTime();
        if (diagTime == null) {
            return filtered("诊断时间为空，无法判断归属住院");
        }
        // 该住院没有时间窗记录 → 视为「两端都不限」，即不加限制。
        //
        // 【为什么是「放开」而不是「过滤」，这是团队明确裁决过的】
        // 缺 window 行是维表缺口（dim_encounter 没同步到这次住院），
        // 它不是源侧的诊断有问题，按「主动不收」处理会把一整次住院的真实诊断
        // 从表里抹掉，而且原因会被记成「无窗可判」——没人会想到去修维表。
        // 装载器会统计这类 encounter 的数目并 warn 一次（不逐行刷日志），
        // 让缺口可见；可见 + 不丢数据，优于静默地少一半病人。
        EncounterWindow window = windowsByEncounter.getOrDefault(
                stay.encounterId(), EncounterWindow.OPEN_ENDED);
        if (!window.contains(diagTime)) {
            return filtered(window.missReason(diagTime));
        }

        // ---------- 列宽校验：超长隔离，不靠数据库截断 ----------
        String diagCode = trim(row.diagCode());
        if (diagCode != null && diagCode.length() > MAX_DIAG_CODE_LENGTH) {
            return quarantined("diag_code 超过 " + MAX_DIAG_CODE_LENGTH
                    + " 字符，禁止静默截断: " + diagCode);
        }
        // 空串归 null，不是洁癖：下游消费者不止一个，各自设防就会漂。
        //   · 队列页取到 '' 会渲染成「(%)」两个空括号，读者不知道那是什么；
        //   · Table 1 按诊断分组时 '' 会变成一个空标签的分组——
        //     不报错、安静地出现在基线表里，写论文时才发现有一行没有名字。
        // 「有编码、没名称」是合法存在的行：名称显示「—」，编码照旧可用。
        String diagName = emptyToNull(row.diagName());
        if (diagName != null && diagName.length() > MAX_DIAG_NAME_LENGTH) {
            return quarantined("diag_name 超过 " + MAX_DIAG_NAME_LENGTH
                    + " 字符，禁止静默截断: " + diagName);
        }
        // diag_type_name 必须先 trim 再判 is_primary：源侧存在 ' 主要诊断 ' 这种
        // 带空白的形式，不 trim 会落成 '0'，主要诊断静默消失且无处可查
        String diagTypeName = trim(row.diagTypeName());
        if (diagTypeName != null && diagTypeName.length() > MAX_DIAG_TYPE_LENGTH) {
            return quarantined("diag_type_name 超过 " + MAX_DIAG_TYPE_LENGTH
                    + " 字符，禁止静默截断: " + diagTypeName);
        }
        String diagTypeCode = trim(row.diagTypeCode());
        if (diagTypeCode != null && diagTypeCode.length() > MAX_DIAG_TYPE_LENGTH) {
            return quarantined("diag_type_code 超过 " + MAX_DIAG_TYPE_LENGTH
                    + " 字符，禁止静默截断: " + diagTypeCode);
        }
        String diagKindName = trim(row.diagKindName());
        if (diagKindName != null && diagKindName.length() > MAX_DIAG_KIND_NAME_LENGTH) {
            return quarantined("diag_kind_name 超过 " + MAX_DIAG_KIND_NAME_LENGTH
                    + " 字符，禁止静默截断: " + diagKindName);
        }
        String diagLevel = trim(row.diagLevel());
        if (diagLevel != null && diagLevel.length() > MAX_DIAG_LEVEL_LENGTH) {
            return quarantined("diag_level 超过 " + MAX_DIAG_LEVEL_LENGTH
                    + " 字符，禁止静默截断: " + diagLevel);
        }
        String srcStatus = trim(row.srcStatus());
        if (srcStatus != null && srcStatus.length() > MAX_SRC_STATUS_LENGTH) {
            return quarantined("src_status 超过 " + MAX_SRC_STATUS_LENGTH
                    + " 字符，禁止静默截断: " + srcStatus);
        }

        // ---------- 主要诊断标志 ----------
        //
        // 【判据只有一处：DiagnosisProperties.rankOf】> 0 即「该行属于本次口径认定的
        // 候选类型」。**这里不许再出现任何类型字符串比较**——候选 SQL 的成员判定
        // （FactDiagnosisLoader#readFinalPrimary）也调同一个方法，两者必须同源。
        // 若各写一份（例如 SQL 里 IN 了「初步诊断」而 rankOf 返回 0），会出现
        // 「winner 落在一条 is_primary='0' 的行上」，is_primary_final ⊆ is_primary
        // 这条硬不变式破裂，而页面看不出问题（诊断列有内容），排查方向被完全带偏。
        //
        // null 走 UNRANKED 分支：不抛异常也不借用 diag_level（实测全 NULL，
        // 按它判会得到 0 条主要诊断）。
        int typeRank = diagnosis.rankOf(diagTypeName, diagTypeCode);
        String isPrimary = typeRank > DiagnosisProperties.UNRANKED ? FLAG_YES : FLAG_NO;

        // 【不变式自检：final 必须也是 candidate】winner 由装载器按同一套配置挑出，
        // 正常不可能违反。真违反了说明两处判定已分叉（例如有人把 pickFinalPrimary
        // 改成不查 rankOf，或用 else-999 兜底把非候选行挑成 winner）——
        // 那时页面看起来完全正常，只有判据 5 会红，必须在这里当场喊出来。
        String winner = finalPrimaryByEncounter.get(stay.encounterId());
        boolean isWinner = srcRecordId.equals(winner);
        if (isWinner && typeRank == DiagnosisProperties.UNRANKED) {
            log.error("is_primary_final 落在非候选行上（encounter={}, src_record_id={}, "
                            + "diag_type_name={}, diag_type_code={}）："
                            + "is_primary_final ⊆ is_primary 已破裂，"
                            + "说明类型判定的两处实现已分叉，请核对 diagnosis.primary-type-priority",
                    stay.encounterId(), srcRecordId, diagTypeName, diagTypeCode);
        }
        String isPrimaryFinal = isWinner ? FLAG_YES : FLAG_NO;

        FactRow factRow = new FactRow(stay.encounterId(), stay.patientId(), stay.stayId(),
                diagCode, diagName, diagTypeName, diagTypeCode, diagKindName, diagLevel,
                diagTime, isPrimary, isPrimaryFinal, srcStatus, DEL_FLAG_ACTIVE,
                srcRecordId, loadBatch, loadedAt);
        return accepted(factRow);
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    /**
     * trim 之后把空串归成 {@code null}。
     *
     * <p><b>为什么必须在源头归一，而不是各查询自设防：</b>下游不止一个消费者
     * （队列页显示、按诊断名反查、Table 1 按诊断分组），每处各加一次
     * {@code NULLIF(TRIM(...))} 迟早会漂；而 {@code ''} 的后果都不报错却都难看：
     * 页面渲染成「(%)」两个空括号、基线表里多出一个没有名字的分组。
     * 归一后「有编码没名称」仍然是一行合法数据：编码照旧可用，名称显示「—」。
     */
    private static String emptyToNull(String s) {
        String trimmed = trim(s);
        return trimmed == null || trimmed.isEmpty() ? null : trimmed;
    }

    private Outcome accepted(FactRow row) {
        return new Outcome(Status.ACCEPTED, row, null);
    }

    private Outcome filtered(String reason) {
        return new Outcome(Status.FILTERED, null, reason);
    }

    private Outcome quarantined(String reason) {
        return new Outcome(Status.QUARANTINED, null, reason);
    }
}

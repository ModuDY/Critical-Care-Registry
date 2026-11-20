package com.ccr.web.stats.pack;

import com.ccr.web.cohort.CohortFilter;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 一次出包的输入（T7.2a 的共享模型）。
 *
 * <p><b>为什么 {@code filterJson} 保留原文、而 {@code filter} 同时存已有解析结果：</b>
 * 两者用途不同，缺任何一个都会出错：
 * <ul>
 *   <li>原文要进审计行、进包内回显、进指纹输入。若在出包时再「序列化一遍」，
 *       键序与数字格式会与原请求不同——而这份文本正是要证明「用的是这组条件」，
 *       重新拼装的文本无法证明它与用户当时提交的是同一串。</li>
 *   <li>已解析结果供取数使用。中途重新解析原文会在两次解析之间引入
 *       「解析器版本/白名单变了」的窗口，使同一份原文解析出两套条件。</li>
 * </ul>
 *
 * <p><b>为什么这个 record 由创建接口一次性构造、之后只从库里的三列还原：</b>
 * {@code runTask} 拿不到 {@code HttpServletRequest}，也不重拼 filter。
 * 若重跑一次跑成另一套条件，两次结论不同而无人发现——架构文档把这称作
 * 「比不重跑更糟」。库里的 {@code dataset_code / filter_json / group_key}
 * 三列就是这条纪律的落地形态（{@code research_pack_task}）。
 *
 * @param datasetCode 数据集编码（裸编码，不带 {@code pack:} 前缀）
 * @param filterJson  原始条件 JSON 原文；审计、回显、指纹都用它
 * @param filter      已解析的条件对象；取数用它，不重解析原文
 * @param groupKey    分组键，取值域必须与 {@code Table1Service} 完全一致
 *                    （{@code gender / ward / kdigo / deceased}；{@code plannedAdmission}
 *                    已随 is_planned 恒为默认值一并移除，见 {@code Table1Variables}）
 * @param recipient   数据接收方（外发审计必填）
 * @param purpose     数据用途（外发审计必填）
 * @param note        用户备注；可为 null
 * @param user        发起人账号；列表按它过滤
 * @param ip          来源 IP；追责定位依据
 * @param extraFigureSpecs 可选附加图件规格（P4：自助可视化图入包）。空 List 是默认形态，
     *                   产出的包仍是 24 件且逐字节与旧版一致；非空时每件额外产出
     *                   png/svg/pdf/csv 四件（见 {@link PackFile#EXTRA_FIGURE_FORMATS}）。
     *                   <b>这里只放「画哪张图」的规格，不放取数结果也不放另一份条件</b>：
     *                   筛选条件永远取 {@link PackSnapshot#filter()} 那一个对象。
 */
public record PackSpec(String datasetCode, String filterJson, CohortFilter filter,
                       String groupKey, String recipient, String purpose,
                       String note, String user, String ip,
                       List<ExtraFigureSpec> extraFigureSpecs) {

    /**
     * 一张附加图件的规格。
     *
     * <p><b>为什么把 filter 摘要作为一个字段却不拿它取数：</b>它是「用户当时说要画什么」
     * 的说明，随图写进 CSV 供人核对；真正的筛选条件是 {@code PackSnapshot.filter}。
     * 校验器会比对 CSV 里回显的那一段与快照的 {@code filter().describe()}，
     * 而不是重新解析这段摘要——后者会让同一份包出现两套条件。
     *
     * @param key           图件标识，用于校验项键与错误定位；包内唯一
     * @param module        字段所属模块（如 {@code lab}），只作说明
     * @param code          字段编码（如 {@code sofa}），只作说明
     * @param chartType     图型（如 {@code bar}），只作说明
     * @param filterSummary 用户提交的绘图条件摘要；可空，空时写「(未指定)」
     * @param fileBase      包内文件基名（不含目录与扩展名），必须是
     *                      {@code [A-Za-z0-9_-]+} 且不与 los/outcome/score 冲突
     */
    public record ExtraFigureSpec(String key, String module, String code,
                                  String chartType, String filterSummary, String fileBase) {

        /** 三张固定图占用的文件名，附加图不得覆盖它们 */
        private static final Set<String> RESERVED = Set.of("los", "outcome", "score");

        public ExtraFigureSpec {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("附加图规格 key 不能为空");
            }
            if (fileBase == null || !fileBase.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException(
                        "附加图 fileBase 只能是 [A-Za-z0-9_-]+，收到：" + fileBase);
            }
            if (RESERVED.contains(fileBase)) {
                throw new IllegalArgumentException(
                        "附加图 fileBase 不得与固定图重名（los/outcome/score）：" + fileBase);
            }
            key = key.trim();
            module = module == null || module.isBlank() ? "(未指定)" : module.trim();
            code = code == null || code.isBlank() ? "(未指定)" : code.trim();
            chartType = chartType == null || chartType.isBlank() ? "(未指定)" : chartType.trim();
            filterSummary = filterSummary == null || filterSummary.isBlank()
                    ? "(未指定)" : filterSummary.trim();
        }
    }

    /** 默认无附加图：保持旧包逐字节不变 */
    public PackSpec(String datasetCode, String filterJson, CohortFilter filter,
                    String groupKey, String recipient, String purpose,
                    String note, String user, String ip) {
        this(datasetCode, filterJson, filter, groupKey, recipient, purpose,
                note, user, ip, List.of());
    }

    /**
     * 分组键默认值：{@code deceased}（住院死亡），与页面默认一致。
     *
     * <p><b>为什么不取 {@code gender}：</b>PRD 已决事项 4 明写默认 {@code deceased}。
     * 这条「不做第二套」是硬线——包的分组能力若超出页面，包里就会出现
     * 一张页面渲染不出来的表，而那张表的数字没有人能核对。
     */
    public static final String DEFAULT_GROUP_KEY = "deceased";

    public PackSpec {
        if (datasetCode == null || datasetCode.isBlank()) {
            throw new IllegalArgumentException("PackSpec.datasetCode 不能为空");
        }
        datasetCode = datasetCode.trim();
        // 空分组键回落默认值而不是报错：分组键是「怎么排表1」，
        // 不是出包前提。为空时报错会让一个只想出包的用户卡在一个他看不懂的错误上
        groupKey = groupKey == null || groupKey.isBlank() ? DEFAULT_GROUP_KEY : groupKey.trim();
        // filter 为空是合法的（= 不筛选），此时 filterJson 必须是空条件的 JSON 原文。
        // 这里不替它生成 "{}"：那会让「用户没传条件」与「用户传了 {}」变得不可区分，
        // 而审计要回答的恰是「他到底传了什么」
        filter = filter == null ? CohortFilter.empty() : filter;
        note = note == null || note.isBlank() ? null : note.trim();
        user = user == null ? null : user.trim();
        ip = ip == null ? null : ip.trim();
        extraFigureSpecs = extraFigureSpecs == null ? List.of() : List.copyOf(extraFigureSpecs);
        // 重名会在包里产生同名 ZIP entry：后者覆盖前者，SHA256SUMS 里却只有一行——
        // 那是一份「校验全通过但少了一张图」的包，故必须在入口处拒绝
        Set<String> keys = new HashSet<>();
        Set<String> bases = new HashSet<>();
        for (ExtraFigureSpec f : extraFigureSpecs) {
            if (f == null) {
                throw new IllegalArgumentException("附加图规格列表不得含 null");
            }
            if (!keys.add(f.key()) || !bases.add(f.fileBase())) {
                throw new IllegalArgumentException(
                        "附加图规格的 key / fileBase 必须唯一，重复的规格：" + f.key());
            }
        }
    }

    /** 是否为空条件（不筛选）。预检页要据此说明「本次未加任何条件」 */
    public boolean filterEmpty() {
        return filter.isEmpty();
    }

    /**
     * 是否可用于写审计：接收方与用途都必填。
     *
     * <p><b>为什么这条判定放在模型上：</b>「必填」是外发审计的前提
     * （{@code research_export.recipient/purpose} 均为 NOT NULL）。
     * 判定散在控制器与编排层两处时，必有一处先放行，然后再由数据库
     * 抛出 value too long / not null——那时的错误信息指向「审计写入失败」，
     * 而真实原因（用户没填接收方）已经丢了。
     */
    public boolean auditable() {
        return recipient != null && !recipient.isBlank()
                && purpose != null && !purpose.isBlank();
    }
}

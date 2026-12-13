package com.ccr.web.cohort;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 队列筛选条件（T5.2）。
 *
 * <p><b>为什么是「结构化条件」而不是让前端传 SQL 片段或任意表达式：</b>
 * 方案 §14.6 明令「仅生成受控 {@code filter_json}，禁止自由 SQL」。
 * 这不只是安全要求，更是可复现要求——队列定义必须能被原样保存、
 * 第二天用同一份定义跑出同一批人。自由 SQL 既无法比较两份定义是否等价，
 * 也无法在换院后确认「是不是同一个队列」。
 *
 * <p><b>本类只负责「解析 + 校验」，不生成 SQL。</b>
 * 拆分理由：校验错与 SQL 拼错是两类完全不同的故障。混在一起时，
 * 一个越界年龄值（例如 -5）可能表现为「SQL 执行报错」，
 * 排查方向会跑到数据库层；而实际上它应该在进入 SQL 之前就被明确拒绝。
 *
 * <p><b>所有字段的取值域都是封闭的。</b>没有「传什么就拼什么」的入口：
 * <ul>
 *   <li>性别只认 男/女（以及 M/F/1/2 等别名，统一归一化）；</li>
 *   <li>数值一律要求有限、非 NaN，且落在该字段的合理区间；</li>
 *   <li>时间必须是 ISO-8601 日期或日期时间；</li>
 *   <li>排序字段只认白名单里的几列，其余一律报错——不静默回退到默认值，
 *       否则「我明明按 SOFA 排序」与「实际按入科时间排」会被混为一谈。</li>
 * </ul>
 *
 * <p><b>空条件等于不筛选，不是等于「筛出 0 条」。</b>这一点必须明确：
 * 前后端对「空」的理解不一致时，用户会看到「查询结果为空」却不知道为什么。
 */
public record CohortFilter(
        String keyword,
        Integer ageMin,
        Integer ageMax,
        Set<String> genders,
        Double sofaMin,
        Double sofaMax,
        Double apache2Min,
        Double apache2Max,
        Integer kdigoMin,
        Integer kdigoMax,
        String inDepartFrom,
        String inDepartTo,
        Double losDaysMin,
        Double losDaysMax,
        boolean onlyDeceased,
        String sortBy,
        boolean sortDesc,
        /**
         * 药物名称关键词。
         *
         * <p><b>为什么是名称而不是编码</b>：医生记得住「万古霉素」，记不住
         * {@code 2201210254}。编码留给将来的精确多选（那时前端要药品选择器），
         * 关键词解决「我现在就要找用过这个药的人」。
         *
         * <p><b>为什么追加在末尾</b>：本 record 靠位置构造，历史上有 12 处
         * {@code new CohortFilter(...)}。插在中间会让之后每个参数整体错一位，
         * 而编译器只在类型不匹配时才报错——两个同为 {@code Integer} 的字段
         * 换位是静默的。追加到末尾，错位只会表现为「少传一个参数」这种必然报错。
         */
        String drugKeyword,
        /**
         * 诊断名称关键词（<b>不是</b>编码）。
         *
         * <p><b>为什么是名称而不是编码</b>：医生记得住「脓毒症」，记不住 ICD 编码
         * 目录里那一串 {@code A41.900}。编码留给将来的精确多选（那时前端要诊断选择器），
         * 关键词解决「我现在就要找诊断过这个病的病人」。这与 {@code drugKeyword}
         * 的理由同源——两个字段都遵循「医生按记得住的东西检索」。
         *
         * <p><b>匹配范围是该住院的<b>全部</b>诊断类型</b>，不是只匹配主要诊断。
         * 源侧的诊断类别至少有 主要诊断 / 其它诊断 / 门诊诊断 / 入院初诊 四种，
         * 而「查用过某诊断的病人」与「看这个病人主要诊断是什么」是两个不同的问题：
         * 前者要覆盖全部，后者只要那一条。若这里限定主要诊断，
         * 「查糖尿病患者的 ICU 队列」会漏掉所有把糖尿病写在「其它诊断」里的病人——
         * 而这恰恰是多数——漏得毫无迹象，队列人数看起来完全正常。
         *
         * <p><b>行粒度是住院（{@code encounter_id}），不是停留。</b>
         * 诊断是住院级概念：实测源侧 69,974 条诊断里只有 16,880 条（24.5%）
         * 落在该次 ICU 停留的时间窗内，其余是出院诊断、他科会诊、入院前门诊诊断。
         * 按停留关联只能覆盖 9.3% 的停留，那不是「更严谨的子集」，
         * 是把 91% 的真实诊断当噪声扔掉。
         *
         * <p><b>为什么是列表而不是单个关键词</b>：真实研究问题大多是合并症——
         * 「脓毒症合并急性肾损伤」这种队列用单个关键词提不出来：要么只提脓毒症、
         * 把肾功能正常的一起带进来，要么分两次查再手工求交。而手工求交在论文
         * 方法学里没法交代——交集的产生过程不在可复现链路上。
         *
         * <p><b>顺序本身是语义的一部分</b>：去重时保留用户输入顺序，因为
         * {@link #describe()} 会按这个顺序拼进研究包的 filter 回显
         * （{@code PackBuilder} 的 filterEcho / manifest）。顺序若来自
         * {@code HashSet} 的迭代顺序，同一份条件在不同 JVM 上会产出字节不同的包——
         * 而「同一快照重建出相同的包」正是本模块存在的理由。
         */
        List<String> diagnosisKeywords,
        /**
         * 多个诊断之间的连接方式，缺省 {@link MatchMode#ALL}（且）。
         *
         * <p><b>默认「且」</b>：本页其余每个条件都是「加一条就更窄」。若默认「或」，
         * 研究者填了第二个诊断却发现人数变多，第一反应会是「筛选坏了」——
         * 而这个怀疑一旦产生，他之后看到的任何一个数都不可信。
         *
         * <p><b>追加在末尾</b>，理由同 {@code drugKeyword}：本 record 靠位置构造。
         * 用枚举而不是 {@code String}，是因为在本类这种「同类型字段挨着排」的
         * record 里，两个 {@code String} 换位编译器不会报错；换成枚举后
         * 一旦有人插错位置就是编译错误。
         */
        MatchMode diagnosisMode,
        /**
         * 观察项条件（{@code fact_observation}）。
         *
         * <p><b>关联粒度是 ICU 停留（{@code stay_id}）。</b>实测源侧
         * 2,652,361 行观察项<b>全部</b>落在 {@code [in_depart_time, out_depart_time]}
         * 窗内，故按 stay_id 关联一条不丢。这与诊断恰好相反——诊断只有 24.5%
         * 落在 ICU 窗内，必须按 encounter_id 关联。两张表看着同构，
         * 关联粒度却相反，照抄会静默丢掉数据。
         *
         * <p><b>为什么是列表而不是单个条件：</b>临床问题几乎总是复合的——
         * 「心率 &lt;50 且 收缩压 &lt;90」。用单条件只能分两次查再手工求交，
         * 而手工求交不在可复现链路上。
         */
        List<ItemFilter> observations,
        /** 多个观察项之间的连接方式，缺省「且」。理由同 {@code diagnosisMode} */
        MatchMode observationMatch,
        /**
         * 检验条件（{@code fact_lab}）。
         *
         * <p><b>关联粒度是住院（{@code encounter_id}），因为该表根本没有
         * {@code stay_id}。</b>这不是偷懒：把「入 ICU 前的基线检验」强行
         * 摊到某个停留上，会让基线肌酐归属错人，而基线肌酐正是 KDIGO 分期
         * 最敏感的一步。所以「不填时间窗」= 该次住院期间的全部检验，
         * <b>含入 ICU 之前</b>；要限定到 ICU 早期，就填 `withinHours`。
         *
         * <p><b>两个边界都为空时表示「做过这个项目」</b>——这正是
         * 「做了什么项目的检验患者」这个问题的答案，不需要任何数值条件。
         */
        List<ItemFilter> labs,
        /** 多个检验之间的连接方式，缺省「且」。理由同 {@code diagnosisMode} */
        MatchMode labMatch,
        /**
         * 分析单位（2026-12-08 新增）：决定分母是「例患者」「次住院」还是「条停留」。
         *
         * <p><b>为什么它是筛选条件的一部分，而不是另一套口径：</b>
         * 它编译成 WHERE 谓词（见 {@code CohortFilterSql}），与临床条件在同一条 SQL 里，
         * 因此 {@code compile} 的 9 个调用点（数据集 / Table 1 / 图表 / 变量 / 研究包 /
         * 队列 / 漏斗）自动贯通——不需要给 {@code research_project} 或
         * {@code research_dataset} 各加一列。
         * 加列会制造「条件一处、口径另一处」的分叉，而那正是 032 注释里
         * 记下的教训（批号无法靠 cohort_filter 自带，就是因为它不是 WHERE 的一部分）。
         *
         * <p><b>追加在末尾，且必须是末尾。</b>本 record 靠位置构造，
         * 插在中间会让之后每个参数整体错一位，而编译器只在类型不匹配时才报错——
         * 两个同为枚举的字段换位是静默的。
         */
        AnalysisUnit analysisUnit,
        /**
         * 索引病例（2026-12-08 新增）：同一分析单位下如何取代表行。
         *
         * <p><b>「先取索引再筛条件」与「先筛条件再取索引」是两个不同的研究设计</b>
         * （见 {@link IndexCase#FIRST_STAY} 与 {@link IndexCase#FIRST_ELIGIBLE}），
         * 人数不同。必须做成两个显式选项，不许合成一个、也不许由单位推断：
         * 系统替用户猜，猜错的表现是「分母少了 30%」，而页面上没有任何迹象能让人发现。
         */
        IndexCase indexCase,
        Double hospitalDaysMin,
        Double hospitalDaysMax,
        List<String> excludedDiagnosisKeywords,
        LogicGroup logicGroup
) {
    public record LogicGroup(MatchMode mode, List<CohortFilter> rules) {
        public LogicGroup {
            rules = List.copyOf(rules);
            if (mode == null || rules.isEmpty() || rules.stream().anyMatch(CohortFilter::isEmpty)) {
                throw new IllegalArgumentException("组合条件不能为空");
            }
        }

        public String describe() {
            List<String> parts = rules.stream().map(r -> String.join(" 且 ", r.describe())).toList();
            return "（" + String.join(" " + mode.label() + " ", parts) + "）";
        }
    }

    public CohortFilter(String keyword, Integer ageMin, Integer ageMax, Set<String> genders,
                        Double sofaMin, Double sofaMax, Double apache2Min, Double apache2Max,
                        Integer kdigoMin, Integer kdigoMax, String inDepartFrom, String inDepartTo,
                        Double losDaysMin, Double losDaysMax, boolean onlyDeceased, String sortBy,
                        boolean sortDesc, String drugKeyword, List<String> diagnosisKeywords,
                        MatchMode diagnosisMode, List<ItemFilter> observations, MatchMode observationMatch,
                        List<ItemFilter> labs, MatchMode labMatch, AnalysisUnit analysisUnit, IndexCase indexCase,
                        Double hospitalDaysMin, Double hospitalDaysMax, List<String> excludedDiagnosisKeywords) {
        this(keyword, ageMin, ageMax, genders, sofaMin, sofaMax, apache2Min, apache2Max,
                kdigoMin, kdigoMax, inDepartFrom, inDepartTo, losDaysMin, losDaysMax, onlyDeceased,
                sortBy, sortDesc, drugKeyword, diagnosisKeywords, diagnosisMode, observations,
                observationMatch, labs, labMatch, analysisUnit, indexCase, hospitalDaysMin, hospitalDaysMax,
                excludedDiagnosisKeywords, null);
    }

    /** 兼容没有诊断排除条件的调用方。 */
    public CohortFilter(String keyword, Integer ageMin, Integer ageMax, Set<String> genders,
                        Double sofaMin, Double sofaMax, Double apache2Min, Double apache2Max,
                        Integer kdigoMin, Integer kdigoMax, String inDepartFrom, String inDepartTo,
                        Double losDaysMin, Double losDaysMax, boolean onlyDeceased, String sortBy,
                        boolean sortDesc, String drugKeyword, List<String> diagnosisKeywords,
                        MatchMode diagnosisMode, List<ItemFilter> observations, MatchMode observationMatch,
                        List<ItemFilter> labs, MatchMode labMatch, AnalysisUnit analysisUnit, IndexCase indexCase,
                        Double hospitalDaysMin, Double hospitalDaysMax) {
        this(keyword, ageMin, ageMax, genders, sofaMin, sofaMax, apache2Min, apache2Max,
                kdigoMin, kdigoMax, inDepartFrom, inDepartTo, losDaysMin, losDaysMax, onlyDeceased,
                sortBy, sortDesc, drugKeyword, diagnosisKeywords, diagnosisMode, observations,
                observationMatch, labs, labMatch, analysisUnit, indexCase, hospitalDaysMin, hospitalDaysMax, List.of());
    }

    public CohortFilter(String keyword, Integer ageMin, Integer ageMax, Set<String> genders,
                        Double sofaMin, Double sofaMax, Double apache2Min, Double apache2Max,
                        Integer kdigoMin, Integer kdigoMax, String inDepartFrom, String inDepartTo,
                        Double losDaysMin, Double losDaysMax, boolean onlyDeceased, String sortBy,
                        boolean sortDesc, String drugKeyword, List<String> diagnosisKeywords,
                        MatchMode diagnosisMode, List<ItemFilter> observations, MatchMode observationMatch,
                        List<ItemFilter> labs, MatchMode labMatch, AnalysisUnit analysisUnit, IndexCase indexCase) {
        this(keyword, ageMin, ageMax, genders, sofaMin, sofaMax, apache2Min, apache2Max,
                kdigoMin, kdigoMax, inDepartFrom, inDepartTo, losDaysMin, losDaysMax, onlyDeceased,
                sortBy, sortDesc, drugKeyword, diagnosisKeywords, diagnosisMode, observations,
                observationMatch, labs, labMatch, analysisUnit, indexCase, null, null);
    }

    /**
     * 年龄合理区间。
     *
     * <p>上限 130 是「不可能活着」的界；下限 0 允许新生儿（重症科确实收治）。
     * 超出这个范围的值不是「筛选条件写宽了」，而是录入错误或攻击尝试，
     * 直接拒绝比默默查出一堆 0 更诚实。
     */
    private static final int AGE_FLOOR = 0;
    private static final int AGE_CEIL = 130;

    /** 允许的排序字段白名单。键是前端传的名字，值是 SQL 列（由编译器使用） */
    public static final Set<String> SORTABLE = new LinkedHashSet<>(List.of(
            "inDepart", "losDays", "age", "sofa", "apache2", "kdigo"));

    public static final String DEFAULT_SORT = "inDepart";

    /**
     * 多个条件之间的连接方式（且 / 或）。
     *
     * <p><b>为什么一个枚举被三处共用</b>（诊断 / 观察项 / 检验）：这是同一个问题
     * ——「若干个同类条件怎么合起来」。各写一个枚举就有分叉的可能：
     * 某处把「或」译成 {@code OR}、另一处译成「取并集后去重」，两边都对，
     * 但人数会不一样。共用之后只有一种语义，而且 {@link #label()}
     * 也是同源的——回显里写的「且」与实际拼进 SQL 的那个连接词，来自同一个字符串。
     */
    public enum MatchMode {
        /** 且：几个条件必须同时成立（允许来自不同的行，见 CohortFilterSql 的说明） */
        ALL("且"),
        /** 或：命中其中任意一个即可 */
        ANY("或");

        private final String label;

        MatchMode(String label) {
            this.label = label;
        }

        /** 中文连接词，用于条件回显 */
        public String label() {
            return label;
        }
    }

    /**
     * 分析单位：决定队列的<b>分母</b>是什么。
     *
     * <p><b>为什么默认是 {@link #STAY} 而不是 {@link #PATIENT}：</b>
     * 现有 {@code total} 就是停留数、漏斗分母也是停留数、三条覆盖率的分母还是停留数。
     * 默认值若改成 patient，所有存量课题、已出包、历史数字会在升级当天集体变样，
     * 而它们各自都「看起来正常」。本轮是补缺口，不是改口径。
     */
    public enum AnalysisUnit {
        /** ICU 停留：不去重，分母 = dim_stay 行数 */
        STAY("stay", "条停留", "ICU 停留", "s.id"),
        /** 住院次：按 encounter_id 去重，分母 = 住院次数 */
        ADMISSION("admission", "次住院", "住院次", "s.encounter_id"),
        /** 患者：按 patient_id 去重，分母 = 人数 */
        PATIENT("patient", "例患者", "患者", "s.patient_id");

        private final String wire;
        private final String label;
        /** 单位名（不带量词），用于「分析单位：患者」这类句子里 */
        private final String name;
        /** 该单位对应的去重列（只用于编译，不接受外部输入） */
        private final String column;

        AnalysisUnit(String wire, String label, String name, String column) {
            this.wire = wire;
            this.label = label;
            this.name = name;
            this.column = column;
        }

        /** filter_json 里用的字面量（小写） */
        public String wire() {
            return wire;
        }

        /**
         * 计数单位的中文名（<b>带量词</b>），用于前端「N 例患者」与覆盖率文案。
         *
         * <p><b>它不能用来拼「分析单位：X」这样的句子</b>：
         * 拼出来是「分析单位：例患者」，而「例」是量词不是单位名。
         * 句子里要用 {@link #unitName()}（「分析单位：患者」）。
         * 这正是本类同时提供两个取值的原因——只有一个时，两者必然有一个用错。
         */
        public String label() {
            return label;
        }

        /**
         * 单位名（<b>不带量词</b>），用于「分析单位：患者」「每次住院」这类句子。
         *
         * <p><b>为什么不能叫 {@code name()}：</b>{@link Enum#name()} 是 final，
         * 同名会编译失败。这个撞名本身是个好提醒——{@code name()} 在枚举里
         * 已经被占用给「枚举常量名」了，再要一个中文单位名就该换名字。
         */
        public String unitName() {
            return name;
        }

        /** 去重列的 SQL 表达式；常量，故可安全内联 */
        public String column() {
            return column;
        }

        /** 按字面量反查；未知值返回 null，由调用方报错（不静默回退默认值） */
        public static AnalysisUnit ofWire(String v) {
            if (v == null) {
                return null;
            }
            for (AnalysisUnit u : values()) {
                if (u.wire.equalsIgnoreCase(v.trim())) {
                    return u;
                }
            }
            return null;
        }
    }

    /**
     * 索引病例：同一分析单位下如何取代表行。
     *
     * <p><b>本枚举最要紧的一句：{@link #FIRST_STAY} 与 {@link #FIRST_ELIGIBLE}
     * 是两个不同的研究设计，不是同一个开关的两种说法。</b>
     *
     * <p>设某患者 3 次 ICU 停留，条件为 SOFA ≥ 8：
     * <pre>
     *   S1 2024-01  SOFA=4   不命中
     *   S2 2024-06  SOFA=11  命中
     *   S3 2025-03  SOFA=9   命中
     * </pre>
     * <ul>
     *   <li>{@link #FIRST_STAY}（先取索引再筛）：索引 = S1，SOFA=4 不命中 → <b>该患者不入组</b></li>
     *   <li>{@link #FIRST_ELIGIBLE}（先筛条件再取索引）：命中者中最早 = S2 → <b>该患者入组</b></li>
     * </ul>
     * 两者相差一个人。这不是 bug，是「首次 ICU 暴露」与「首次发病事件」两个研究问题。
     */
    public enum IndexCase {
        /** 不取索引：每条符合条件的记录各算一行（仅 STAY / ADMISSION 单位可用） */
        NONE("none"),
        /** 该单位下按入科时间最早的停留（先取索引，再判条件） */
        FIRST_STAY("first_stay"),
        /** 该单位下符合条件者中最早的停留（先筛条件，再取索引） */
        FIRST_ELIGIBLE("first_eligible"),
        /**
         * 每次住院内最早的一条，再在患者层面合并。
         *
         * <p><b>【本轮不提供，parser 一律 400 —— 这不是「暂未实现」，是拒绝给错分母】</b>
         *
         * <p>它的定义在两处互相矛盾：产出是<b>住院粒度</b>（每住院留一行），
         * 而 {@link AnalysisUnit#PATIENT} 声明的分母是<b>人数</b>。
         * 「再在患者层面合并」若真合并成一人，取「最早住院的最早停留」就与
         * {@link #FIRST_STAY} 完全等价——这个选项就失去存在意义；
         * 若不合并（保留每住院一行），分母就是住院数，与所选单位不符。
         *
         * <p>而 {@link #combinationProblem} 拦 {@code admission + first_per_admission}
         * 的理由是「住院次单位本身就是一次住院算一行，再声明每次住院取首次没有额外含义」
         * ——<b>这句理由本身就证明了它的产出是住院粒度</b>。
         *
         * <p>实现它必然产出「单位写患者、分母是住院数」的队列，而那正是本轮要消灭的
         * 那类错分母，且页面上没有任何迹象能让人发现。故：拒绝，而不是给一个错的。
         * 保留枚举常量只为 {@code filter_json} 向前兼容（老条件重建时能给出
         * 一句可读的拒绝原因，而不是「未知的筛选字段」）。
         */
        FIRST_PER_ADMISSION("first_per_admission");

        private final String wire;

        IndexCase(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /** 按字面量反查；未知值返回 null，由调用方报错 */
        public static IndexCase ofWire(String v) {
            if (v == null) {
                return null;
            }
            for (IndexCase c : values()) {
                if (c.wire.equalsIgnoreCase(v.trim())) {
                    return c;
                }
            }
            return null;
        }
    }

    /**
     * 校验单位与索引的组合是否成立。
     *
     * <p><b>为什么非法组合必须 400 而不是静默忽略：</b>
     * 静默忽略会让用户以为「每住院只算一次」生效了，而实际是「每个住院都算了」；
     * 或让用户以为「每位患者只保留一次」生效了，而实际保留了全部。
     * 两种都是分母错，而分母错在页面上没有任何迹象。
     *
     * @return 组合非法时的中文原因；合法返回 null
     */
    public static String combinationProblem(AnalysisUnit unit, IndexCase index) {
        if (unit == null || index == null) {
            return null;
        }
        // 【first_per_admission 一律拒绝，理由见该枚举常量的注释】
        // 它的产出是住院粒度，与任何单位都对不上；给不出正确分母的选项
        // 必须当场拒绝，不能「实现了再说」。
        if (index == IndexCase.FIRST_PER_ADMISSION) {
            return "索引病例「每次住院首次」暂不提供：它的产出是住院粒度"
                    + "（每次住院留一行），与「患者」单位声明的人数分母对不上，"
                    + "而真正按患者合并后与「最早一次停留」完全等价，没有独立含义。"
                    + "请改用「最早一次停留」或「最早一次符合条件」";
        }
        if (unit == AnalysisUnit.STAY && index != IndexCase.NONE) {
            return "分析单位选「ICU 停留」时不能再指定索引病例：停留已是最细粒度，"
                    + "每条记录各自成行，无需去重。请把索引病例改回「不限」";
        }
        if (unit == AnalysisUnit.PATIENT && index == IndexCase.NONE) {
            return "分析单位选「患者」时必须指定索引病例：分母是人数，就必须声明"
                    + "「同一患者有多次停留时保留哪一条」。不指定的话分母实际是停留数，"
                    + "与所选的分析单位不符。请选择「最早一次停留」或「最早一次符合条件」";
        }
        return null;
    }

    public CohortFilter {
        genders = genders == null ? Set.of() : Set.copyOf(genders);
        sortBy = sortBy == null || sortBy.isBlank() ? DEFAULT_SORT : sortBy.trim();
        keyword = keyword == null || keyword.isBlank() ? null : keyword.trim();
        drugKeyword = drugKeyword == null || drugKeyword.isBlank() ? null : drugKeyword.trim();
        // 【诊断关键词在构造器里归一，不在 parser 里归一】
        // CohortFilter 有三个入口：parser、empty()、withKeyword()，还有测试直接 new。
        // 只在 parser 里做 trim/去重，其余入口就会把带空白的、重复的关键词
        // 一路带进 describe()，再带进研究包的 filter 回显——包里写「脓毒症 且 脓毒症」
        // 而实际条件只有一个，复核的人按它重跑会开始怀疑自己的实现。
        // 归一放在唯一的必经之路（紧凑构造器）上，才对所有入口成立。
        diagnosisKeywords = normalizeDiagKeywords(diagnosisKeywords);
        excludedDiagnosisKeywords = normalizeDiagKeywords(excludedDiagnosisKeywords);
        // 列表为空时这个字段无害；但为 null 会让 describe() / 研究包回显里出现 null，
        // 所以一律落到 ALL，让「没有诊断条件」只有一种表示。
        diagnosisMode = diagnosisMode == null ? MatchMode.ALL : diagnosisMode;
        // 观察项与检验同上一行：null 一律落到 ALL
        observations = normalizeItemFilters(observations);
        observationMatch = observationMatch == null ? MatchMode.ALL : observationMatch;
        labs = normalizeItemFilters(labs);
        labMatch = labMatch == null ? MatchMode.ALL : labMatch;
        // 单位与索引：null 一律落到默认值，使「没有指定」只有一种表示。
        // 默认 STAY + NONE 与改动前的行为逐字节相同，存量 filter_json 零影响。
        analysisUnit = analysisUnit == null ? AnalysisUnit.STAY : analysisUnit;
        indexCase = indexCase == null ? IndexCase.NONE : indexCase;
    }

    /**
     * 项目条件列表归一：丢空、返回不可变列表。
     *
     * <p><b>刻意不去重。</b>同一个项目写两条条件是<b>有意义</b>的：
     * 「CVP ≥10 且 CVP ≤3」在当前 EXISTS 语义下表示「这个病人既出现过 &gt;10
     * 也出现过 &lt;3」——那是一个真实的临床问题（血压大幅波动）。
     * 若在这里按 itemCode 去重，后一条会被静默丢掉，队列人数变大而无人知晓。
     *
     * <p><b>丢空项</b>而不是抛异常：没有项目编码的条件无法生成任何 SQL，
     * 留着只会在拼装时拼出一个恒真或恒假的条件。真正该报错的地方是 parser
     * （那里有中文报文可写），本类作为最后一道归一，只保证「没有残缺条件流出去」。
     */
    private static List<ItemFilter> normalizeItemFilters(List<ItemFilter> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<ItemFilter> out = new ArrayList<>(raw.size());
        for (ItemFilter f : raw) {
            if (f != null && f.isUsable()) {
                out.add(f);
            }
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    /**
     * 诊断关键词归一：trim、丢空、去重（保序）、返回不可变列表。
     *
     * <p><b>为什么去重而不是原样保留</b>：用户把「脓毒症，脓毒症」粘两遍是常事。
     * 不去重时 describe() 会写出「脓毒症 且 脓毒症」，物理上等价于一个条件，
     * 但读的人会以为漏了一半逻辑；更麻烦的是研究包里的 filter 回显会与
     * 别人的同一队列不一致——两份包看起来筛的不一样，实际一样。
     *
     * <p><b>为什么保序</b>：见 {@link #describe()} 的说明，顺序会进产物的字节。
     * 用 {@link LinkedHashSet} 而不是 {@code HashSet}，正是为了让顺序
     * 只取决于用户输入，而不取决于哈希。
     */
    private static List<String> normalizeDiagKeywords(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null) {
                continue;
            }
            String t = s.trim();
            if (!t.isEmpty()) {
                seen.add(t);
            }
        }
        return seen.isEmpty() ? List.of() : List.copyOf(seen);
    }

    /** 全空条件：不筛选 */
    public static CohortFilter empty() {
        // 末尾六个 null 依次是 diagnosisKeywords / diagnosisMode /
        // observations / observationMatch / labs / labMatch。
        // 构造器把它们归一成「空列表 + ALL」，即「没有这些条件」——
        // 于是「没有任何条件」只有一种表示，而不是「null」与「空列表」两种。
        //
        // 【末尾两个 null 是 analysisUnit / indexCase】
        // 构造器把它们归一成 STAY + NONE，即「不改口径」——与改动前逐字节相同。
        return new CohortFilter(null, null, null, Set.of(), null, null, null, null,
                null, null, null, null, null, null, false, DEFAULT_SORT, true, null,
                null, null, null, null, null, null, null, null);
    }

    /**
     * 把自由文本关键词并入条件。
     *
     * <p><b>为什么单独成方法：</b>这段逻辑此前手写在控制器里，用逐位参数
     * 重排 {@code new CohortFilter(...)}。漏一处不会报错，
     * 只会让某个条件静默丢失。队列接口与漏斗接口都要用它，
     * 两处各写一遍则「同一组条件在漏斗里的人数与列表里不一致」。
     *
     * <p>已存在 {@code keyword} 时以条件内的为准：结构化条件比 URL 上的
     * 自由文本更明确，后者的用途只是快速定位。
     */
    public CohortFilter withKeyword(String q) {
        if (q == null || q.isBlank() || keyword != null) {
            return this;
        }
        return new CohortFilter(q.trim(), ageMin, ageMax, genders,
                sofaMin, sofaMax, apache2Min, apache2Max,
                kdigoMin, kdigoMax, inDepartFrom, inDepartTo,
                losDaysMin, losDaysMax, onlyDeceased, sortBy, sortDesc, drugKeyword,
                // 【后面这几个必须原样带上】withKeyword 是重排整个参数表的地方，
                // 漏一个字段不会报错（编译器只查 arity），只会让「按诊断/观察项/检验筛」
                // 的条件在带 URL 关键词时静默消失——而那正是本方法注释里
                // 说过的、把它从控制器里提出来要防的事。
                diagnosisKeywords, diagnosisMode,
                observations, observationMatch, labs, labMatch,
                // 【单位与索引也必须原样带上】理由与上面几个字段同源：
                // withKeyword 是重排整个参数表的地方，漏一个字段不会报错
                // （编译器只查 arity），只会让「按患者去重」的口径在带 URL 关键词时
                // 静默消失——而那正是分母错，且页面上看不出来。
                analysisUnit, indexCase, hospitalDaysMin, hospitalDaysMax, excludedDiagnosisKeywords, logicGroup);
    }

    /** 条件是否全部为空——用于区分「没筛选」与「筛出 0 条」 */
    public boolean isEmpty() {
        return keyword == null && ageMin == null && ageMax == null && genders.isEmpty()
                && sofaMin == null && sofaMax == null && apache2Min == null && apache2Max == null
                && kdigoMin == null && kdigoMax == null
                && inDepartFrom == null && inDepartTo == null
                && losDaysMin == null && losDaysMax == null
                && hospitalDaysMin == null && hospitalDaysMax == null && !onlyDeceased
                // drugKeyword 也要算进来：漏了它，只按药筛的查询会被 isEmpty()
                // 判成「没筛选」，某些按空条件短路取全量的路径就会绕开这个条件
                && drugKeyword == null
                // 同理：只按诊断筛的查询若被 isEmpty() 判成「没筛选」，
                // 返回的会是全部停留，而页面看不出任何异常
                && diagnosisKeywords.isEmpty() && excludedDiagnosisKeywords.isEmpty() && logicGroup == null
                // 观察项与检验同理。这里漏一条，就有一条筛选被静默绕开：
                // 某些按空条件短路取全量的路径会直接返回 6,623 条，
                // 而用户以为自己筛过了——人数还很大，正好「看起来合理」。
                && observations.isEmpty()
                && labs.isEmpty()
                // 【分析单位与索引必须算进来，这是 2026-12-08 补的一个真实缺陷】
                // 单位/索引是「有没有附加口径」的判据，而不只是描述信息。
                // 若漏掉这一条，`unit=patient, index=first_stay` 且无任何临床条件时
                // isEmpty() 仍为 true，于是：
                //   · VariableService.Scope.of()（:600）直接返回 Compiled("", List.of())，
                //     即**空 WHERE = 全库**——「每位患者取首次」被整条丢掉，
                //     分母退回全部停留，而页面显示「全库口径」；
                //   · WhereCheck（:116）走空条件分支，会把「按患者去重的包」
                //     与「全库包」判成一致。
                // 两个接口都返回 200、都自洽，只有并排看才矛盾——
                // 这正是本类注释里反复警告的「返回的会是全部停留，而用户以为自己筛过了」，
                // 而且「人数还很大，正好看起来合理」。
                // 任何一项非默认即视为「有口径」，必须让 isEmpty() 返回 false。
                && analysisUnit == AnalysisUnit.STAY
                && indexCase == IndexCase.NONE;
    }

    /**
     * 按指标 key 取筛选区间，供内核按 {@link MetricRegistry} 循环。
     *
     * <p><b>这是把「新增指标要改四处」降为「改两处」的关键一跳。</b>
     * 此前 SQL 编译器、宽表构建、条件回显各有三到六行 if，
     * 每加一个指标就要在三处各抄一遍——漏抄不会报错，
     * 只会让新指标「填了但不生效」或「筛得进去、导不出来」。
     *
     * <p>有了这个访问器，上述三处都改成 {@code for (Metric m : MetricRegistry.all())}，
     * 新增指标时它们自动跟随，无需重写。
     *
     * <p><b>仍存的局限必须说清楚：</b>record 的六个命名字段没有被替换成通用容器。
     * 因此新增指标仍要改 record 签名与构造点。之所以不一次换掉，
     * 是因为 {@code kdigoMin} 是 {@code Integer} 而其余是 {@code Double}，
     * 换成统一的 {@code Double} 会改变已发布接口的类型，
     * 并让「KDIGO 分期填 2.5」这类非法输入从「解析期拒绝」退化为「运行期取整」。
     * 当前取舍是：先消除重复逻辑（收益确定、风险可控），
     * record 泛化留待第二个专科真正落地时连同契约一起改。
     *
     * @param key 指标 key，如 {@code sofa}
     * @param min true 取下限，false 取上限
     * @return 该指标的边界值；指标不存在或未设置时返回 {@code null}
     */
    public Double metricRange(String key, boolean min) {
        MetricRegistry.Metric m = MetricRegistry.byKey(key);
        if (m == null) {
            return null;
        }
        // 临时换成 Double 仅用于统一出口；未设置的边界仍是 null，
        // 不能补 0——「不限」与「下限为 0」在纳排上是两件事
        Number v = switch (key) {
            case "sofa" -> min ? sofaMin : sofaMax;
            case "apache2" -> min ? apache2Min : apache2Max;
            case "kdigo" -> min ? kdigoMin : kdigoMax;
            default -> null;
        };
        return v == null ? null : v.doubleValue();
    }

    /** 该指标是否设置了任一边界 */
    public boolean hasMetric(String key) {
        return metricRange(key, true) != null || metricRange(key, false) != null;
    }

    /**
     * 本次实际生效的条件，供界面回显。
     *
     * <p>回显不是装饰：用户需要看到「系统认为我筛了什么」，
     * 才能发现「我填了 18–65 岁，但页面显示只筛了下限」这类静默丢失。
     */
    public List<String> describe() {
        List<String> out = new ArrayList<>();
        if (keyword != null) {
            out.add("关键词：" + keyword);
        }
        // 【这里补的是两个既有缺陷，不是新功能】
        // 此前 describe() 只回显 keyword，用药与诊断两个条件各在 CohortFilterSql 里
        // 编进了 WHERE，却在回显里一行都没有。回显漏项的后果与「条件丢失」完全一样：
        // 用户看到「系统认为我筛了什么」少了一条，唯一的合理解释就是系统没筛它。
        // 于是他会把条件再填一遍、或者干脆认为这个筛选坏了——而实际一直是生效的。
        // 用药与诊断同属「加了筛选但回显漏了」，故一并补上。
        if (drugKeyword != null) {
            out.add("用药：" + drugKeyword);
        }
        // 【单项不写「且/或」】只有一个诊断时，「诊断：脓毒症 且 …」里那个连接词
        // 后面什么都没有，读起来像漏了一项；而单项本来也不存在连接方式。
        // 所以只在 ≥2 项时才出现连接词，且用的就是 SQL 编译器用的那个 label()，
        // 保证「回显怎么写」与「实际怎么筛」同源。
        if (diagnosisKeywords.size() == 1) {
            out.add("诊断：" + diagnosisKeywords.get(0));
        } else if (!diagnosisKeywords.isEmpty()) {
            out.add("诊断：" + String.join(" " + diagnosisMode.label() + " ", diagnosisKeywords));
        }
        if (!excludedDiagnosisKeywords.isEmpty()) {
            out.add("排除本次住院诊断含：" + String.join(" 或 ", excludedDiagnosisKeywords)
                    + "（无诊断记录时保留）");
        }
        // 【观察项与检验：回显里最不能省的是「时间口径」】
        // 同一个数值配不同的时间窗就是不同的队列，而页面上除了这一行
        // 没有别处能让人核对当初填的是哪一种。两者的「全程」含义不同：
        // 观察项按 stay_id 关联（停留全程），检验按 encounter_id 关联（住院全程，
        // 含入 ICU 之前）——共用一个词会让回显说一件它没做的事。
        if (!observations.isEmpty()) {
            out.add("观察项：" + joinItems(observations, observationMatch, "停留全程"));
        }
        if (!labs.isEmpty()) {
            out.add("检验：" + joinItems(labs, labMatch, "住院全程"));
        }
        if (ageMin != null || ageMax != null) {
            // 与评分区间用同一套口径：只填一侧就只说那一侧。
            // 「不限–80 岁」读起来像一个区间，实际是「≤80 岁」的单一约束。
            out.add("年龄 " + range(ageMin, ageMax) + " 岁");
        }
        if (!genders.isEmpty()) {
            out.add("性别：" + String.join("、", genders.stream().sorted().toList()));
        }
        // 按注册表回显：新指标自动出现，不必在这里补一行
        for (MetricRegistry.Metric m : MetricRegistry.all()) {
            Double lo = metricRange(m.key(), true);
            Double hi = metricRange(m.key(), false);
            if (lo != null || hi != null) {
                out.add(m.label() + "：" + range(lo, hi) + m.unit());
            }
        }
        if (inDepartFrom != null || inDepartTo != null) {
            out.add("入 ICU 日期：" + (inDepartFrom == null ? "不限" : inDepartFrom)
                    + " 至 " + (inDepartTo == null ? "不限" : inDepartTo));
        }
        if (losDaysMin != null || losDaysMax != null) {
            out.add("停留天数：" + range(losDaysMin, losDaysMax));
        }
        if (hospitalDaysMin != null || hospitalDaysMax != null) {
            out.add("住院天数（已出院）：" + range(hospitalDaysMin, hospitalDaysMax));
        }
        if (onlyDeceased) {
            out.add("仅已故患者");
        }
        // 【单位与索引的回显必须自解释：它们会原样进 STROBE 流程图与研究包】
        // 漏斗标签若只写「去重」，读者无法判断是「按患者」还是「按住院」、
        // 更无法判断是「先取索引再筛」还是「先筛再取索引」——
        // 而这两者人数不同，正是研究者最需要当场核对的地方。
        if (logicGroup != null) out.add(logicGroup.describe());
        if (analysisUnit != AnalysisUnit.STAY || indexCase != IndexCase.NONE) {
            out.add(unitNote());
        }
        return out;
    }

    /**
     * 分析单位与索引病例的完整说明（长句）。
     *
     * <p><b>为什么方法名是 {@code unitNote} 而不是 {@code unitLabel}：</b>
     * 响应契约（冻结）里 {@code unitLabel} 是<b>短单位名</b>（「例患者」/「次住院」/「条停留」），
     * 由 {@link AnalysisUnit#label()} 提供；本方法返回的是<b>完整口径说明</b>，
     * 对应契约里的 {@code unitNote}。两者同名会让后来者把长句塞进 {@code unitLabel}，
     * 页面上的单位小字就会变成一整段话——而那是 T04 按短标签排版的地方。
     *
     * <p><b>为什么每个组合各写一句，而不是「单位 X；索引 Y」两段拼起来：</b>
     * 拼起来读不出「先取索引再筛」与「先筛再取索引」的差别，而那正是
     * {@link IndexCase#FIRST_STAY} 与 {@link IndexCase#FIRST_ELIGIBLE} 的全部区别。
     * 这段文字会被原样抄进标书与 STROBE 流程图，必须自带完整语义。
     */
    public String unitNote() {
        return switch (indexCase) {
            // 【NONE 必须按单位分两种说法，不能只写一句】
            // STAY + NONE 不产生任何步骤（addUnitStep 直接返回），describe() 也不会
            // 走到这里；而 ADMISSION + NONE **会去重**——它保留每次住院最早的一条，
            // 并不是「每条记录各算一行」。若这里统一写「不取索引，每条记录各算一行」，
            // 用户选「住院次 + 不限」时会被告知分母是停留数，而实际拿到的是住院数。
            // 这正是本轮要消灭的那类错分母，且它出现在最容易被信任的回显文字里。
            //
            // 【ADMISSION + NONE 与 ADMISSION + FIRST_STAY 目前结果相同】
            // 因为「按住院次去重」必须挑一行，挑法只有「最早」这一种确定性选择。
            // 两者并存是一个冗余选项（详见 IndexCase.FIRST_PER_ADMISSION 的注释
            // 与交付说明），本轮按已批准的设计保留，但回显必须如实写出它做了什么。
            case NONE -> analysisUnit == AnalysisUnit.ADMISSION
                    ? "分析单位：住院次；每次住院保留一条（取该次住院最早的一次 ICU 停留）"
                    : "分析单位：" + analysisUnit.unitName() + "；不取索引，每条符合条件的记录各算一行";
            case FIRST_STAY -> "分析单位：" + analysisUnit.unitName() + "；"
                    + (analysisUnit == AnalysisUnit.PATIENT
                    ? "每位患者仅保留最早一次 ICU 停留（先取最早停留，再判纳排条件）"
                    : "每次住院仅保留最早一次 ICU 停留（先取最早停留，再判纳排条件）");
            case FIRST_ELIGIBLE -> "分析单位：" + analysisUnit.unitName() + "；"
                    + (analysisUnit == AnalysisUnit.PATIENT
                    ? "每位患者仅保留最早一次符合纳排条件的 ICU 停留（先筛条件，再取最早）"
                    : "每次住院仅保留最早一次符合纳排条件的 ICU 停留（先筛条件，再取最早）");
            // first_per_admission 已在 parser 拦下，走不到这里。
            // 仍给一句可读文本而不是抛异常：describe() 的调用方（研究包回显、
            // 漏斗标签）不该因为一个非法组合而整页失败。
            case FIRST_PER_ADMISSION -> "分析单位：" + analysisUnit.unitName()
                    + "；每次住院取最早一次 ICU 停留（该组合已被拒绝，不应出现在此处）";
        };
    }

    /**
     * 把若干项目条件拼成一句回显。
     *
     * <p>单项不写连接词：只有一个条件时，「心率 ≤50 且 …」里那个连接词后面
     * 什么都没有，读起来像漏了一项；而单项本来也不存在连接方式。
     */
    private static String joinItems(List<ItemFilter> items, MatchMode mode, String wholeScope) {
        List<String> parts = new ArrayList<>(items.size());
        for (ItemFilter i : items) {
            parts.add(i.describe(wholeScope));
        }
        return parts.size() == 1
                ? parts.get(0)
                : String.join(" " + mode.label() + " ", parts);
    }

    private static String range(Object min, Object max) {
        // 只有一侧有限制时，不说「且 ≤不限」。
        // 「≥2.0 且 ≤不限」等于「≥2.0」，多出来的那半句会让读者以为系统
        // 还加了某个上限——回显的意义是让用户核对系统到底筛了什么，
        // 多说一句就等于多给一个可能被误信的约束。
        if (min == null && max != null) {
            return "≤" + numText(max);
        }
        if (min != null && max == null) {
            return "≥" + numText(min);
        }
        if (min == null) {
            return "不限";
        }
        return numText(min) + "–" + numText(max);
    }

    /** 整数不带小数位：JSON 数字反序列化后是 Double，直拼会出现「2.0」 */
    private static String numText(Object v) {
        if (v == null) {
            return "不限";
        }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                return String.valueOf((long) d);
            }
            return String.valueOf(Math.round(d * 100) / 100.0);
        }
        return String.valueOf(v);
    }

    /**
     * 宽松解析性别：把常见的写法归一化成「男」「女」。
     *
     * <p>不认识的写法返回 null 并<b>由调用方报错</b>，而不是当作「其他」放行——
     * 一旦允许未知值进入条件，筛选结果会变成「查到了但没查到全部」，
     * 而用户看到的是一个非零结果，不会怀疑条件被吃掉了。
     */
    public static String normalizeGender(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "1", "M", "MALE", "男" -> "男";
            case "2", "F", "FEMALE", "女" -> "女";
            default -> null;
        };
    }

    static int ageFloor() {
        return AGE_FLOOR;
    }

    static int ageCeil() {
        return AGE_CEIL;
    }
}

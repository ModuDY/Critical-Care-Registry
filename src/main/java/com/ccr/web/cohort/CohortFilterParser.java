package com.ccr.web.cohort;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code filter_json} → {@link CohortFilter} 的解析器（T5.2）。
 *
 * <p><b>为什么单独一个类而不是塞进 Controller：</b>
 * 这段逻辑的失败模式是「静默忽略某些条件」——用户填了 6 个条件，
 * 系统悄悄只用了 4 个，查询照样返回结果，用户看不出少了什么。
 * 一旦这种静默丢失存在，所有队列结论都不可信，而且没有任何迹象可追。
 * 所以它必须能被逐条单测覆盖，不能藏在 Controller 里靠手工点页面验证。
 *
 * <p><b>原则：任何看不懂的输入一律报错，绝不猜测。</b>
 * <ul>
 *   <li>未知字段名 → 报错（而不是忽略）。否则前端改名后，
 *       后端会「成功」返回未筛选的结果；</li>
 *   <li>类型不对（如年龄传成 {@code "abc"}）→ 报错；</li>
 *   <li>取值越界（如年龄 -5、KDIGO 分期 99）→ 报错；</li>
 *   <li>区间颠倒（min &gt; max）→ 报错。静默交换两者等于替用户改条件。</li>
 * </ul>
 *
 * <p>报错信息必须点名<b>哪个字段、什么值、允许范围</b>，
 * 因为使用者是研究者而不是开发者，只说「参数错误」等于没说。
 *
 * <h3>JSON 重复键：刻意取后者，不报错（2026-12-08 明确决定）</h3>
 *
 * <p>{@code {"sofaMin":2,"sofaMin":8}} 这种写法，本类<b>不检测</b>，
 * Jackson 默认取<b>后者</b>。这是一条明确的选择，不是遗漏。
 *
 * <p><b>为什么不像 {@code diagnosisKeyword}/{@code diagnosisKeywords} 那样报错：</b>
 * 那两个是<b>两个不同的键名</b>（旧写法与新写法），能同时出现正是「调用方自己
 * 不知道该用哪个」的信号，报错才拦得住一个真实的歧义。
 * 而重复键是<b>同一个键出现两次</b>——JSON 的 RFC 8259 只说「行为不可预测」，
 * 没有规定它错，JavaScript 的 {@code JSON.parse} 也取后者。
 *
 * <p><b>更关键的是这个判据无法在两条入口上一致地实现。</b>
 * 本类有两个入口：{@link #parse(String)}（{@code ?filter=} 查询参数）与
 * {@link #fromBody(Object)}（{@code @RequestBody} 里嵌套的 filter）。
 * 后者拿到的是 Spring 已经反序列化完的 {@code Map}，
 * <b>重复键在那个阶段就已经被合并掉了</b> —— 除非给 ObjectMapper 配
 * {@code FAIL_ON_READING_DUP_TREE_KEY}，而那会影响整个应用的 JSON 读取，
 * 代价与收益完全不成比例。
 * 于是只能给 {@code parse(String)} 单加判据，结果是
 * 「同一个重复键，走查询参数报错、走请求体不报错」——
 * 那比两边都取后者更糟：报错与否取决于调用方选了哪个入口。
 *
 * <p><b>现实风险为零：</b>前端由 {@code collect()} 组装对象后序列化，
 * 不可能发出重复键；能发出重复键的只有手写 curl 的人，而他看到的是「取后者」
 * 这个 JSON 标准行为，不会误判成「两个条件都生效了」。
 * 真正需要防守的歧义（同义不同名的两个字段）已经有 {@code diagnosisKeyword} 那条判据了。
 */
public final class CohortFilterParser {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 已知字段：不在这张表里的一律报错，见类注释第一条 */
    private static final Set<String> KNOWN_FIELDS = Set.of(
            "keyword", "ageMin", "ageMax", "genders",
            "sofaMin", "sofaMax", "apache2Min", "apache2Max",
            "kdigoMin", "kdigoMax",
            "inDepartFrom", "inDepartTo", "losDaysMin", "losDaysMax", "hospitalDaysMin", "hospitalDaysMax",
            "onlyDeceased", "sortBy", "sortDesc", "drugKeyword",
            // 【diagnosisKeyword 是旧写法，必须继续认】
            // filter_json 会被原样存进 research_dataset（DatasetBuilderService:109），
            // 老数据集重建时会原样拿它再过一次 parser。若不认这个字段，
            // 那些数据集在重建时直接 400 —— 数据一行没坏，却从此打不开。
            "diagnosisKeyword", "diagnosisKeywords", "diagnosisMode", "excludedDiagnosisKeywords",
            // 观察项与检验：结构与诊断不同——它们不是「一串词」，而是
            // 「若干个 {项目编码, 数值区间, 时间窗}」。名称、单位、参考区间
            // 都在 dim_item 里，条件本身只带编码与显示名。
            "observations", "observationMatch", "labs", "labMatch",
            // 【分析单位与索引病例（2026-12-08）】
            // 不加这两个字段，旧前端/旧数据集的 filter_json 不会受影响
            //（它们本来就不带这两个键），但新前端一旦传了就会撞
            // 「未知的筛选字段」400 —— 那正是本类要的硬报错行为：
            // 拼错的字段名必须当场拒绝，而不是被静默跳过。
            "analysisUnit", "indexCase", "logicGroup");

    /**
     * 单个列表的条数上限（诊断 / 观察项 / 检验各自独立计）。
     *
     * <p><b>为什么要有上限：</b>一个研究队列的纳排条件设到第 9 个，
     * 通常意味着研究者真正想要的是「这几个的合集」，那应该用 ANY 或换一种
     * 分组方式，而不是继续叠 AND。不设上限还有一层现实风险：
     * 每个条件一个 EXISTS 子查询，几十个叠上去的 SQL 不会报错，只会变慢，
     * 而「慢了」在页面上表现为超时，排查方向会跑到数据库负载上。
     */
    private static final int MAX_LIST_ITEMS = 8;

    /**
     * 项目条件对象内允许的键。
     *
     * <p>用 {@link LinkedHashSet} 而不是 {@code Set.of}：这份集合会被拼进
     * 「可用键：…」的报文里，{@code Set.of} 的迭代顺序在不同 JVM 上不保证一致，
     * 同一条错误在不同机器上会给出不同顺序的提示——测试也无法稳定断言它。
     */
    private static final Set<String> ITEM_FIELDS = new LinkedHashSet<>(
            List.of("itemCode", "itemName", "min", "max", "withinHours"));

    /** 明确的拒绝原因，供 Controller 转成 400 */
    public static class InvalidFilterException extends RuntimeException {
        public InvalidFilterException(String message) {
            super(message);
        }
    }

    private CohortFilterParser() {
    }

    /**
     * 解析筛选条件（字符串形态，供 {@code ?filter=} 查询参数使用）。
     *
     * @param raw {@code filter_json} 原文；空串 / {@code null} / {@code "{}"} 均表示不筛选
     */
    public static CohortFilter parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return CohortFilter.empty();
        }
        JsonNode root;
        try {
            root = JSON.readTree(raw);
        } catch (Exception e) {
            throw new InvalidFilterException("筛选条件不是合法 JSON：" + brief(e.getMessage()));
        }
        return fromNode(root);
    }

    /**
     * 解析筛选条件（对象形态，供 {@code @RequestBody} 里嵌套的 filter 使用）。
     *
     * <p><b>为什么不让调用方自己序列化成字符串再 parse：</b>
     * 那等于让每个调用点各自决定「怎么把对象变成 JSON」，其中一处用了
     * 不同的 ObjectMapper 配置（例如把 null 字段写成 "null" 字面量），
     * 就会出现「同一个 filter 对象在 A 接口有效、在 B 接口报未知字段」的怪事。
     * 只有这一个入口，语义才唯一。
     *
     * @param raw 已反序列化的对象（Map / null）；null 表示不筛选
     */
    public static CohortFilter fromBody(Object raw) {
        if (raw == null) {
            return CohortFilter.empty();
        }
        // 已经是 Map（Jackson 反序列化 @RequestBody 的结果）就转树，其余转 JSON 文本再读
        if (raw instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                return CohortFilter.empty();
            }
            return fromNode(JSON.valueToTree(map));
        }
        if (raw instanceof String s) {
            return parse(s);
        }
        throw new InvalidFilterException(
                "筛选条件必须是 JSON 对象，实际是 " + raw.getClass().getSimpleName());
    }

    /**
     * 统一的树处理：字段白名单校验 + 逐字段取值。
     *
     * <p>两条入口（字符串 / 对象）汇到这里，保证<b>校验与取值只有一份实现</b>。
     * 分成两份的话，将来加一个字段时很容易只改一处，于是某个入口悄悄认了
     * 未知字段却没报错 —— 而「拼错的字段名被静默跳过」正是本类开头
     * 列出的头号危险。
     */
    private static CohortFilter fromNode(JsonNode root) {
        return fromNode(root, 0, new RuleLimit());
    }

    private static final class RuleLimit {
        int leaves;
    }

    private static final List<Set<String>> RULE_FIELDS = List.of(
            Set.of("diagnosisKeywords"), Set.of("excludedDiagnosisKeywords"), Set.of("drugKeyword"),
            Set.of("genders"), Set.of("ageMin", "ageMax"), Set.of("sofaMin", "sofaMax"),
            Set.of("apache2Min", "apache2Max"), Set.of("kdigoMin", "kdigoMax"),
            Set.of("losDaysMin", "losDaysMax"), Set.of("hospitalDaysMin", "hospitalDaysMax"),
            Set.of("observations"), Set.of("labs"));

    private static CohortFilter.LogicGroup group(JsonNode group, int depth, RuleLimit limit) {
        if (group == null) return null;
        if (depth >= 3 || !group.isObject() || group.size() != 2
                || !Set.of("ALL", "ANY").contains(group.path("mode").asText(""))
                || !group.path("rules").isArray() || group.path("rules").isEmpty()
                || group.path("rules").size() > MAX_LIST_ITEMS) {
            throw new InvalidFilterException("每组须指定 ALL 或 ANY，最多 3 层、共 1 至 8 条规则");
        }
        List<CohortFilter> children = new ArrayList<>();
        for (JsonNode rule : group.get("rules")) {
            if (!rule.isObject() || rule.isEmpty()) throw new InvalidFilterException("组合条件中有空规则");
            if (rule.has("logicGroup")) {
                if (rule.size() != 1) throw new InvalidFilterException("子组不能与单条规则混写");
            } else {
                Set<String> fields = new LinkedHashSet<>();
                rule.fieldNames().forEachRemaining(fields::add);
                if (++limit.leaves > MAX_LIST_ITEMS || RULE_FIELDS.stream().noneMatch(f -> f.containsAll(fields))) {
                    throw new InvalidFilterException("组合最多 8 条，每条只允许一种筛选条件");
                }
                for (String field : fields) {
                    JsonNode value = rule.get(field);
                    if (value.isNull() || (value.isArray() && value.size() != 1)) {
                        throw new InvalidFilterException("每条组合规则只能选一个值或项目");
                    }
                }
            }
            CohortFilter child = fromNode(rule, depth + 1, limit);
            if (child.isEmpty()) throw new InvalidFilterException("请补全组合条件中的每条规则");
            children.add(child);
        }
        return new CohortFilter.LogicGroup(matchMode(group, "mode"), children);
    }

    private static CohortFilter fromNode(JsonNode root, int depth, RuleLimit limit) {
        if (root == null || root.isNull()) {
            return CohortFilter.empty();
        }
        if (!root.isObject()) {
            throw new InvalidFilterException("筛选条件必须是 JSON 对象，实际是 "
                    + root.getNodeType());
        }

        // 未知字段先查：否则下面逐个取值时，拼错的字段名会被当成「没填」静默跳过
        root.fieldNames().forEachRemaining(name -> {
            if (!KNOWN_FIELDS.contains(name)) {
                throw new InvalidFilterException("未知的筛选字段「" + name + "」，"
                        + "可用字段：" + String.join(", ", KNOWN_FIELDS.stream().sorted().toList()));
            }
        });

        Integer ageMin = intField(root, "ageMin");
        Integer ageMax = intField(root, "ageMax");
        requireRange(ageMin, ageMax, "年龄", CohortFilter.ageFloor(),
                (double) CohortFilter.ageCeil(), "");

        // 指标取值域由注册表提供，不再为每个指标手写一套边界。
        // 此前 0–24 / 0–71 / 0–3 三套上限与各自的解释话术散落在这里，
        // 加第四个指标时最容易漏的就是这一处——而漏了不会报错，
        // 只会让「SOFA 填 30」这类明显录错的输入查出一片空白。
        //
        // 类型也按注册表判断：integral 的指标走整数解析，填 2.5 当场拒绝；
        // 其余走数值解析。这样新增整数指标不必回来补分支。
        Map<String, Double> bounds = readMetricBounds(root);

        Double sofaMin = bounds.get("sofaMin");
        Double sofaMax = bounds.get("sofaMax");
        Double apacheMin = bounds.get("apache2Min");
        Double apacheMax = bounds.get("apache2Max");
        // KDIGO 在 record 里是 Integer（分期本就是整数），
        // 校验已保证取值为整，此处转换不会丢精度
        Integer kdigoMin = intOf(bounds.get("kdigoMin"));
        Integer kdigoMax = intOf(bounds.get("kdigoMax"));

        Double losMin = doubleField(root, "losDaysMin");
        Double losMax = doubleField(root, "losDaysMax");
        requireRange(losMin, losMax, "停留天数", 0);
        Double hospitalMin = doubleField(root, "hospitalDaysMin");
        Double hospitalMax = doubleField(root, "hospitalDaysMax");
        requireRange(hospitalMin, hospitalMax, "住院天数", 0);

        Set<String> genders = genders(root);
        String from = dateField(root, "inDepartFrom");
        String to = dateField(root, "inDepartTo");
        if (from != null && to != null && from.compareTo(to) > 0) {
            // 日期是 ISO 格式，字典序即时间序，可以直接比字符串
            throw new InvalidFilterException(
                    "入 ICU 起始日期 " + from + " 晚于结束日期 " + to + "，请检查");
        }

        boolean onlyDeceased = boolField(root, "onlyDeceased");

        String sortBy = textField(root, "sortBy");
        if (sortBy != null && !CohortFilter.SORTABLE.contains(sortBy)) {
            throw new InvalidFilterException("不支持的排序字段「" + sortBy + "」，"
                    + "可用：" + String.join(", ", CohortFilter.SORTABLE));
        }
        // sortDesc 缺省为 true（最近的在前），与页面默认一致
        Boolean sortDesc = root.hasNonNull("sortDesc") ? boolField(root, "sortDesc") : Boolean.TRUE;

        // 药名关键词：医生记得住「万古霉素」，记不住药品编码。
        // 与 keyword 分开两个字段，是因为它们的语义和匹配目标完全不同——
        // keyword 找的是「这次停留」，drugKeyword 找的是「用过这个药的停留」，
        // 合进一个框会让用户无法表达「找用过万古霉素的张三」。
        String drugKeyword = textField(root, "drugKeyword");
        if (drugKeyword != null && drugKeyword.length() < 2) {
            // 单个字符能匹配上近千种药（「素」「酸」「钠」遍地都是），
            // 查出来的队列等于没筛，而用户会以为筛过了
            throw new InvalidFilterException(
                    "药名关键词至少 2 个字符：「" + drugKeyword + "」会匹配过多药品");
        }

        // 诊断名关键词：与 drugKeyword 同一族（按名称反查病人），但**刻意不设最短长度**。
        // drugKeyword 拒绝单字符，是因为「素」「酸」「钠」能匹配近千种药，
        // 查出来等于没筛；诊断名不同：单字诊断「癌」是有意义的检索，
        // 设下限会让合法查询被拒——而研究者拿到的是一句「关键词太短」的 400，
        // 他无从知道该补什么字。
        List<String> diagnosisKeywords = diagnosisKeywords(root);
        CohortFilter.MatchMode diagnosisMode = matchMode(root, "diagnosisMode");

        // 观察项与检验：三块条件共用同一套「项目 + 区间 + 时间窗」解析。
        // 只传表名与粒度名，语法与校验只有一份——两份实现迟早会在
        // 「min>max 该不该拦」这类细节上分叉，而分叉的表现是「同一组数字
        // 填进两块位置，一块报错一块不报」，用户无从判断该信哪个。
        List<ItemFilter> observations = itemFilters(root, "observations", "观察项");
        List<ItemFilter> labs = itemFilters(root, "labs", "检验");

        // 【分析单位与索引病例】
        // 缺省 = STAY + NONE，与改动前逐字节相同（存量 filter_json 零影响）。
        // 取值不认识一律报错并列出全部合法值——静默回退到默认会让
        // 「我明明选了患者」与「实际按停留算」混为一谈，而分母不同。
        CohortFilter.AnalysisUnit unit = CohortFilter.AnalysisUnit.ofWire(
                textField(root, "analysisUnit"));
        if (root.hasNonNull("analysisUnit") && unit == null) {
            // 文案里用**原始文本**而不是 textField 的归一结果：textField 把空串
            // 归一成 null，拼出来是「实际「null」」—— 用户传的是空串不是 null，
            // 看到 null 会以为是后端读丢了字段，转而去查网络请求。
            throw new InvalidFilterException("字段「analysisUnit」只能是 stay（ICU 停留）/ "
                    + "admission（住院次）/ patient（患者），实际「"
                    + rawText(root, "analysisUnit") + "」");
        }
        CohortFilter.IndexCase index = CohortFilter.IndexCase.ofWire(
                textField(root, "indexCase"));
        if (root.hasNonNull("indexCase") && index == null) {
            throw new InvalidFilterException("字段「indexCase」只能是 none（不限）/ "
                    + "first_stay（最早一次停留）/ first_eligible（最早一次符合条件），"
                    + "实际「" + rawText(root, "indexCase") + "」");
        }
        // 【必须先归一默认值、再校验组合 —— 顺序反了会漏拦一种真实输入】
        // combinationProblem(unit, index) 对 unit == null 一律返回 null（它假定
        // 「没传单位」等于「不校验组合」）。若只传 indexCase 而漏传 analysisUnit，
        // 构造器会把 unit 归一成 STAY，于是 STAY + first_stay 这个非法组合
        // 在解析期畅通无阻，直到编译期 addUnitStep 才抛 IllegalStateException ——
        // 用户看到的是 500 而不是一句「停留单位不能再指定索引病例」。
        // 先归一再校验，让漏传与显式传 STAY 得到同一个结论。
        CohortFilter.AnalysisUnit unitEff = unit == null ? CohortFilter.AnalysisUnit.STAY : unit;
        CohortFilter.IndexCase indexEff = index == null ? CohortFilter.IndexCase.NONE : index;
        String combo = CohortFilter.combinationProblem(unitEff, indexEff);
        if (combo != null) {
            throw new InvalidFilterException(combo);
        }

        return new CohortFilter(textField(root, "keyword"), ageMin, ageMax, genders,
                sofaMin, sofaMax, apacheMin, apacheMax, kdigoMin, kdigoMax,
                from, to, losMin, losMax, onlyDeceased,
                sortBy, Boolean.TRUE.equals(sortDesc), drugKeyword,
                diagnosisKeywords, diagnosisMode,
                observations, matchMode(root, "observationMatch"),
                labs, matchMode(root, "labMatch"),
                unitEff, indexEff, hospitalMin, hospitalMax,
                diagnosisList(root.get("excludedDiagnosisKeywords"), "excludedDiagnosisKeywords"),
                group(root.get("logicGroup"), depth, limit));
    }

    /**
     * 读多诊断关键词：新字段 {@code diagnosisKeywords} 优先，旧字段作兼容。
     *
     * <p><b>两个字段同时出现时报错，不猜。</b>旧客户端只会发单数、新客户端只会发复数，
     * 两个一起发意味着某处客户端有 bug。此时若静默取其一，用户会看到一份
     * 「筛出来的队列」，而他并不知道系统选了哪个条件——本类开篇第一条
     * 「任何看不懂的输入一律报错，绝不猜测」正是为此。
     *
     * <p><b>空项与重复项交给 {@link CohortFilter} 的紧凑构造器处理</b>，
     * 不在这里 trim/去重：本类有三个入口（parser / empty / withKeyword），
     * 只在 parser 里归一，另外两个入口就会把「脓毒症 且 脓毒症」这种
     * 重复项一路带进研究包的 filter 回显。
     */
    private static List<String> diagnosisKeywords(JsonNode root) {
        JsonNode n = root.get("diagnosisKeywords");
        boolean hasNew = n != null && !n.isNull();
        boolean hasOld = root.hasNonNull("diagnosisKeyword");
        if (hasNew && hasOld) {
            throw new InvalidFilterException("字段「diagnosisKeyword」与「diagnosisKeywords」"
                    + "不能同时出现：前者是单个关键词的旧写法，后者是数组。"
                    + "请只传「diagnosisKeywords」——系统无法判断该听哪一个");
        }
        if (!hasNew) {
            // 旧写法：一个字符串即一项；空串由 textField 归一成 null，等于不筛选
            String single = textField(root, "diagnosisKeyword");
            return single == null ? List.of() : List.of(single);
        }
        return diagnosisList(n, "diagnosisKeywords");
    }

    private static List<String> diagnosisList(JsonNode n, String field) {
        if (n == null || n.isNull()) return List.of();
        if (!n.isArray()) {
            throw new InvalidFilterException("字段「" + field + "」应为字符串数组"
                    + "（只筛一个诊断也请传数组，如 [\"脓毒症\"]），实际是 " + n.getNodeType());
        }
        // 上限先于遍历判断：一是报文可预测（说清「最多 8 个」而不是只说参数错），
        // 二是别让人用一个十万元素的数组先把内存撑起来，再被告知「太多了」
        if (n.size() > MAX_LIST_ITEMS) {
            throw new InvalidFilterException("诊断最多 " + MAX_LIST_ITEMS + " 个，实际 "
                    + n.size() + " 个，请减少「" + field + "」中的关键词");
        }
        List<String> out = new ArrayList<>(n.size());
        for (JsonNode e : n) {
            if (!e.isTextual()) {
                throw new InvalidFilterException("字段「" + field + "」的元素应为字符串，实际是 "
                        + e.getNodeType());
            }
            out.add(e.asText());
        }
        return out;
    }

    /**
     * 读连接方式：{@code ALL}（且）或 {@code ANY}（或），缺省「且」。
     *
     * <p><b>由枚举的 {@code name()} 反查，不在本类里另写一份字符串常量。</b>
     * 两份常量就有分叉的可能：将来枚举加一个 {@code NOT}，
     * 这里若没跟着加，用户传 {@code NOT} 会被报「不支持」——而它在别处是支持的。
     *
     * <p>诊断 / 观察项 / 检验三处共用本方法，只是字段名不同。
     *
     * @param field 字段名（{@code diagnosisMode} / {@code observationMatch} / {@code labMatch}）
     */
    private static CohortFilter.MatchMode matchMode(JsonNode root, String field) {
        String v = textField(root, field);
        if (v == null) {
            return CohortFilter.MatchMode.ALL;
        }
        for (CohortFilter.MatchMode m : CohortFilter.MatchMode.values()) {
            if (m.name().equalsIgnoreCase(v)) {
                return m;
            }
        }
        // 报错时把两个取值连同它们的中文含义一起给出：
        // 「且」与「或」的差别会让队列人数一增一减，用户必须当场看懂自己选了什么
        throw new InvalidFilterException("字段「" + field + "」只能是 ALL（且，全部命中）"
                + "或 ANY（或，命中任一），实际「" + v + "」");
    }

    /**
     * 读一组项目条件（观察项或检验）。
     *
     * <p><b>结构与 {@code diagnosisKeywords} 不同，必须分开解析：</b>
     * 诊断条件是「一串词」，而项目条件是「若干个对象」——每个对象带
     * 项目编码、数值区间、时间窗。把两者硬塞进同一套解析，
     * 就会在「诊断能不能带数值」这种问题上留下一个没人回答的洞。
     *
     * <p><b>对象内出现未知键一律报错。</b>理由同本类开篇：前端把
     * {@code itemCode} 拼成 {@code itemcode} 时，若静默跳过，
     * 用户会得到一个「没有任何项目条件、却返回全部病人」的队列，
     * 而页面显示「共 6,623 条」，看起来完全正常。
     *
     * @param field 字段名（{@code observations} / {@code labs}）
     * @param label 中文名，用于报文（「观察项」/「检验」）
     */
    private static List<ItemFilter> itemFilters(JsonNode root, String field, String label) {
        JsonNode n = root.get(field);
        if (n == null || n.isNull()) {
            return List.of();
        }
        if (!n.isArray()) {
            throw new InvalidFilterException("字段「" + field + "」应为对象数组"
                    + "（每个元素形如 {\"itemCode\":\"oi_cvp\",\"min\":10}），实际是 "
                    + n.getNodeType());
        }
        if (n.size() > MAX_LIST_ITEMS) {
            throw new InvalidFilterException(label + "条件最多 " + MAX_LIST_ITEMS + " 条，实际 "
                    + n.size() + " 条。若要查「这几个项目任意一个」，请把连接方式改成「或」");
        }
        List<ItemFilter> out = new ArrayList<>(n.size());
        for (JsonNode e : n) {
            out.add(itemFilter(e, field, label));
        }
        return out;
    }

    /** 单个项目条件对象 → {@link ItemFilter} */
    private static ItemFilter itemFilter(JsonNode e, String field, String label) {
        if (!e.isObject()) {
            throw new InvalidFilterException("字段「" + field + "」的元素应为对象"
                    + "（形如 {\"itemCode\":\"oi_cvp\",\"min\":10}），实际是 " + e.getNodeType());
        }
        e.fieldNames().forEachRemaining(k -> {
            if (!ITEM_FIELDS.contains(k)) {
                throw new InvalidFilterException("字段「" + field + "」的元素里有未知键「" + k
                        + "」，可用键：" + String.join(", ", ITEM_FIELDS));
            }
        });

        String code = textField(e, "itemCode");
        if (code == null) {
            // 没有编码的条件无法生成任何 SQL。若放过去，{@code CohortFilter} 会把它丢掉，
            // 于是用户「填了一条观察项条件」而系统一条都没加——人数看起来还很大，
            // 正好「合理」。必须在入口拦住。
            throw new InvalidFilterException("字段「" + field + "」的每条条件都必须有「itemCode」"
                    + "（项目编码，如观察项 oi_cvp、检验 502338）");
        }
        String name = textField(e, "itemName");
        Double min = doubleField(e, "min");
        Double max = doubleField(e, "max");
        if (min != null && max != null && min > max) {
            // 静默交换两者等于替用户改条件；而这种条件的查询结果恒为 0，
            // 用户会以为「没有病人同时满足」，实际是他把上下限填反了
            throw new InvalidFilterException(label + "「" + (name == null ? code : name)
                    + "」的下限 " + trimNum(min) + " 大于上限 " + trimNum(max) + "，请检查");
        }
        Integer within = intField(e, "withinHours");
        if (within != null) {
            // 0 会被理解成「入科那一刻」，而那个瞬间几乎不可能有检验结果 ——
            // 用户真正想要的「整个停留」应该留空，不该填 0。
            // 负数是笔误。两者都当场拒绝，并说清正确做法。
            if (within < 1 || within > ItemFilter.MAX_WITHIN_HOURS) {
                throw new InvalidFilterException(label + "「" + (name == null ? code : name)
                        + "」的时间窗应在 1–" + ItemFilter.MAX_WITHIN_HOURS
                        + " 小时之间，实际 " + within + "。要查整个期间请留空（不填即可）");
            }
        }
        return new ItemFilter(code, name, min, max, within);
    }

    // ---------- 取值辅助：类型与取值域统一在这里拒绝 ----------

    /**
     * 按注册表读取并校验所有指标边界。
     *
     * <p>返回以字段名（如 {@code sofaMin}）为键的映射；未设置的边界不入表。
     * 返回 Map 而不是六个变量，是为了让「新增指标」不再需要改本方法——
     * 这也是注册表存在的意义所在。
     *
     * <p><b>类型由注册表决定：</b>{@code integral} 的指标走整数解析。
     * 分期填 2.5、SOFA 填 3.7 这类输入必须在进入 SQL 之前拒绝，
     * 而不是让驱动悄悄截断成 2 或 3——那会让「我明明填了 3.7」
     * 与「系统按 3 筛的」成为无法解释的分歧。
     */
    private static Map<String, Double> readMetricBounds(JsonNode root) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (MetricRegistry.Metric m : MetricRegistry.all()) {
            Double lo = bound(root, m, true);
            Double hi = bound(root, m, false);
            if (lo != null || hi != null) {
                requireRange(lo, hi, m.label(), m.floor(), m.ceil(), m.note());
            }
            if (lo != null) {
                out.put(m.minField(), lo);
            }
            if (hi != null) {
                out.put(m.maxField(), hi);
            }
        }
        return out;
    }

    /** 读单个边界，按指标的 integral 决定整数/数值解析 */
    private static Double bound(JsonNode root, MetricRegistry.Metric m, boolean min) {
        String field = min ? m.minField() : m.maxField();
        if (m.integral()) {
            Integer v = intField(root, field);
            return v == null ? null : v.doubleValue();
        }
        return doubleField(root, field);
    }

    /** 校验通过的整数值转 Integer；null 原样返回 */
    private static Integer intOf(Double v) {
        return v == null ? null : Integer.valueOf(v.intValue());
    }

    private static String textField(JsonNode root, String name) {
        JsonNode n = root.get(name);
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isTextual()) {
            throw new InvalidFilterException("字段「" + name + "」应为字符串，实际是 "
                    + n.getNodeType());
        }
        String v = n.asText().trim();
        return v.isEmpty() ? null : v;
    }

    /**
     * 取字段的<b>原始文本</b>，专供报错文案。
     *
     * <p><b>与 {@link #textField} 的区别就是本方法存在的全部理由：</b>
     * {@code textField} 把空串归一成 {@code null}（那是「空 = 不筛选」的语义需要），
     * 但报错文案里写「实际「null」」会误导 —— 用户传的是空串，
     * 看到 null 会以为是后端把字段读丢了，转而去查网络请求与后端日志，
     * 而真正的原因是他自己传了个空值。
     *
     * <p>只用于「已经确定要报错」的分支：类型检查与归一都由 {@code textField} 做过了，
     * 这里只负责把用户实际写了什么如实拼进文案。
     */
    private static String rawText(JsonNode root, String name) {
        JsonNode n = root.get(name);
        if (n == null || n.isNull()) {
            return "null";
        }
        String v = n.isTextual() ? n.asText() : n.toString();
        // 全空白也要如实显示出来，但用引号包住让「看起来是空的」这件事可见
        return v.isBlank() ? "（空字符串）" : v;
    }

    private static Integer intField(JsonNode root, String name) {
        JsonNode n = root.get(name);
        if (n == null || n.isNull()) {
            return null;
        }
        if (n.isIntegralNumber()) {
            return n.asInt();
        }
        // 允许 "18" 这种字符串形态：表单控件取到的值天然是字符串，
        // 强迫前端做类型转换只会让「填了但没生效」更难发现。
        if (n.isTextual()) {
            String v = n.asText().trim();
            if (v.isEmpty()) {
                return null;
            }
            try {
                return Integer.parseInt(v);
            } catch (NumberFormatException e) {
                throw new InvalidFilterException("字段「" + name + "」应为整数，实际「" + v + "」");
            }
        }
        throw new InvalidFilterException("字段「" + name + "」应为整数，实际是 "
                + n.getNodeType());
    }

    private static Double doubleField(JsonNode root, String name) {
        JsonNode n = root.get(name);
        if (n == null || n.isNull()) {
            return null;
        }
        double v;
        if (n.isNumber()) {
            v = n.asDouble();
        } else if (n.isTextual()) {
            String s = n.asText().trim();
            if (s.isEmpty()) {
                return null;
            }
            try {
                v = Double.parseDouble(s);
            } catch (NumberFormatException e) {
                throw new InvalidFilterException("字段「" + name + "」应为数值，实际「" + s + "」");
            }
        } else {
            throw new InvalidFilterException("字段「" + name + "」应为数值，实际是 "
                    + n.getNodeType());
        }
        // NaN / Infinity 能通过 parseDouble，但一旦进入 SQL 参数，
        // 不同驱动行为不一致（有的当 0，有的报错）。在这里就拒绝，不留到驱动层。
        if (!Double.isFinite(v)) {
            throw new InvalidFilterException("字段「" + name + "」不是有限数值：" + v);
        }
        return v;
    }

    private static boolean boolField(JsonNode root, String name) {
        JsonNode n = root.get(name);
        if (n == null || n.isNull()) {
            return false;
        }
        if (n.isBoolean()) {
            return n.asBoolean();
        }
        if (n.isTextual()) {
            String v = n.asText().trim();
            if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
                return true;
            }
            if ("false".equalsIgnoreCase(v) || "0".equals(v) || v.isEmpty()) {
                return false;
            }
            throw new InvalidFilterException("字段「" + name + "」应为布尔值，实际「" + v + "」");
        }
        throw new InvalidFilterException("字段「" + name + "」应为布尔值，实际是 "
                + n.getNodeType());
    }

    /** 日期只做格式校验，不做时区换算——日期是用户看到的「那一天」，不该被时区挪动 */
    private static String dateField(JsonNode root, String name) {
        String v = textField(root, name);
        if (v == null) {
            return null;
        }
        // 允许 yyyy-MM-dd 与 yyyy-MM-ddTHH:mm:ss 两种；后者截到日期
        String datePart = v.length() > 10 ? v.substring(0, 10) : v;
        if (!datePart.matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new InvalidFilterException("字段「" + name + "」应为 yyyy-MM-dd 格式，实际「"
                    + v + "」");
        }
        try {
            java.time.LocalDate.parse(datePart);
        } catch (java.time.format.DateTimeParseException e) {
            // 形如 2026-02-30 能过正则但不是真实日期
            throw new InvalidFilterException("字段「" + name + "」不是有效日期：「" + v + "」");
        }
        return datePart;
    }

    private static Set<String> genders(JsonNode root) {
        JsonNode n = root.get("genders");
        if (n == null || n.isNull()) {
            return Set.of();
        }
        if (!n.isArray()) {
            throw new InvalidFilterException("字段「genders」应为字符串数组");
        }
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode e : n) {
            if (!e.isTextual()) {
                throw new InvalidFilterException("字段「genders」的元素应为字符串，实际是 "
                        + e.getNodeType());
            }
            String g = CohortFilter.normalizeGender(e.asText());
            if (g == null) {
                throw new InvalidFilterException("字段「genders」含无法识别的取值「"
                        + e.asText() + "」，只接受 男/女（或 M/F/1/2）");
            }
            out.add(g);
        }
        return out;
    }

    /**
     * 区间校验：上下限各自合法，且下限不得大于上限。
     *
     * @param ceil 上限；{@code null} 表示不设上限
     * @param note 越界时的解释（如「SOFA 六项合计满分为 24」）。
     *             由指标自己声明，不在本方法里按标签名猜——
     *             此前写的是 {@code label.startsWith("APACHE")} 这种判断，
     *             加指标时必须回来改这里，漏改则超界提示缺一句话。
     */
    private static void requireRange(Number min, Number max, String label,
                                     double floor, Double ceil, String note) {
        requireRange0(min, max, label, floor, ceil, note);
    }

    /** 无上限的重载：停留天数没有天然上界（住 200 天是可能的） */
    private static void requireRange(Number min, Number max, String label, double floor) {
        requireRange0(min, max, label, floor, null, "");
    }

    private static void requireRange0(Number min, Number max, String label,
                                      double floor, Double ceil, String note) {
        for (Number v : new Number[]{min, max}) {
            if (v == null) {
                continue;
            }
            double d = v.doubleValue();
            if (d < floor) {
                throw new InvalidFilterException(label + " 不能小于 " + trimNum(floor)
                        + "，实际 " + trimNum(d));
            }
            if (ceil != null && d > ceil) {
                throw new InvalidFilterException(label + " 不能大于 " + trimNum(ceil)
                        + "，实际 " + trimNum(d)
                        + (note == null || note.isBlank() ? "" : "（" + note + "）"));
            }
        }
        if (min != null && max != null && min.doubleValue() > max.doubleValue()) {
            throw new InvalidFilterException(label + " 的下限 " + trimNum(min.doubleValue())
                    + " 大于上限 " + trimNum(max.doubleValue()) + "，请检查");
        }
    }

    /** 18.0 显示成 18，避免界面上出现一堆无意义的小数 */
    private static String trimNum(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 120 ? t.substring(0, 120) + "..." : t;
    }
}

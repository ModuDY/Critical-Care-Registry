package com.ccr.web.stats.pack;

import com.ccr.web.ManifestService;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 冻结条件比对：本次编译出来的 WHERE + 参数，与数据集物化时冻结在 manifest 里的那一份是否同一组。
 *
 * <p><b>为什么这一项不能简单地逐字比较（这是本节存在的全部理由）：</b>
 * manifest 里那两列是<b>被截断过</b>的。{@code ManifestService} 落库时对
 * {@code cohort_where_sql} / {@code cohort_params} 做了 {@code clip()}，
 * 历史上限是 900 字符（现已改为 8000）。<b>这两个值只出现在本注释里，不进产物文案</b>——
 * 理由见 {@code whereCheck} 里「不写具体的字符上限数」那段注释（私有的常量读不到、
 * 同值的 {@code CLIP_SHORT_COL} 属另一语义族、值一变文案就静默变成假话）。
 * 而「超 900 是常态」：
 * 三个指标各填上下限就是 708 字符的相关子查询，再叠加年龄、性别、入科日期、
 * 停留时长，以及<b>长度无上限的 keyword</b>（{@code CohortFilterParser.textField()}
 * 第 225 行没有任何长度检查），必然超。
 *
 * <p>若直接逐字比，结果是「条件选多了就出不来包，选少了能出」——
 * 用户完全无法理解，且会去怀疑自己的数据（重建数据集、换数据集，全都无效）。
 * 这正是 PRD §6.2.1 要消灭的「永久 FAIL」。故本类实现三层降级：
 * <ol>
 *   <li><b>前向修</b>（已落地在 {@code ManifestService}）：{@code cohort_*} 三列
 *       改用独立上限 8000，新数据集走<b>逐字比对</b>；</li>
 *   <li><b>老 manifest 降级</b>：侧值以 {@code ...} 结尾即判「被截断」，
 *       前缀比对。<b>前缀不同 → FAIL</b>（能证明不一致）；前缀相同 → <b>UNKNOWN</b>
 *       （不能证明全等）；</li>
 *   <li><b>UNKNOWN 归类为证据类</b>：{@code denominatorClass=false}，
 *       允许出包但必须在 {@code INDEX.md} 与 {@code consistency-check.csv} 标注。
 *       <b>这一层不写清，功能照样焊死</b>——按分母类处理则会变成「恒 UNKNOWN → 恒 FAIL」，
 *       症状与第一层的「恒 FAIL」一模一样。</li>
 * </ol>
 *
 * <p><b>为什么参数必须按数值归一后比（PRD §6.2.2）：</b>实测
 * {@code DS-20261107-001} 落库的 {@code cohort_params} 是 <b>{@code [3.0]}</b>，不是 {@code [3]}。
 * {@code paramsJson} 对 {@code Number} 直接拼接，而 {@code CohortFilter} 各字段的
 * 声明类型本来就不一致（{@code ageMin} 是 {@code Integer}，{@code losDaysMin} 是
 * {@code Double}，{@code kdigoMin} 是 {@code Integer} 但 {@code metricRange()}
 * 统一 {@code doubleValue()} 返回 {@code Double}）。今天两侧一致，靠的是
 * 「两侧都过 {@code CohortFilterParser}」这个<b>约定</b>，不是代码强制：
 * 一旦有人手工 {@code new CohortFilter(...)}，或走一次不经 parser 的 JSON 往返
 * （Jackson 原生反序列化会把所有数字读成 {@code Double}），就会得到
 * {@code [3]} vs {@code [3.0]} → 判「冻结条件不一致」→ 用户被要求重建数据集，
 * 而条件明明一样。
 *
 * <p><b>归一只能发生在比对侧，不能发生在写入侧。</b>{@code cohort_params} 是已落库的历史值，
 * 改 {@code paramsJson} 的输出格式会让新包侧输出 {@code 3} 而老 manifest 还是 {@code 3.0}，
 * <b>反而制造全员不一致</b>。
 *
 * <p><b>空条件判据必须从包侧来，不能从 manifest 反推。</b>{@code record()} 把空 WHERE 写成
 * 字面量 {@code "(无附加条件)"}、空参数写成 {@code "[]"}，manifest 里永远没有空串或 null；
 * 而 {@code where == null}（编译失败）也会落进<b>同一个字符串</b>——
 * 字符串层面不可区分。故判据用 {@code CohortFilter.isEmpty()} 与
 * {@code compiled.whereClause()} 是否为空。
 */
public record WhereCheck(String compiledWhere, String manifestWhere,
                         String compiledParams, String manifestParams,
                         ConsistencyItem.Verdict verdict,
                         boolean whereTruncated, boolean paramsTruncated,
                         String compareNote, List<String> differences) {

    /** manifest 里「空条件」的字面量（{@code ManifestService} 第 146 行） */
    public static final String NO_CONDITION = "(无附加条件)";

    /** manifest 里「空参数」的字面量（{@code ManifestService} 第 149 行） */
    public static final String EMPTY_PARAMS = "[]";

    /** 截断标记。{@code ManifestService.clip()} 用 {@code substring(0,max-3) + "..."} */
    private static final String TRUNCATION_MARK = "...";

    /** 只用于解析参数数组；与 {@code CohortFilterParser} 用同一份 Jackson 依赖，不额外引库 */
    private static final ObjectMapper JSON = new ObjectMapper();

    public WhereCheck {
        differences = differences == null ? List.of() : List.copyOf(differences);
        verdict = verdict == null ? ConsistencyItem.Verdict.UNKNOWN : verdict;
        compareNote = compareNote == null ? "" : compareNote;
    }

    /** 是否逐字/归一后完全一致。**只表示 PASS**，UNKNOWN 不算匹配 */
    public boolean match() {
        return verdict == ConsistencyItem.Verdict.PASS;
    }

    /** 是否阻断出包。**UNKNOWN 不阻断**——本项属证据类（比的是条件文本，不是两个分母） */
    public boolean blocks() {
        return verdict == ConsistencyItem.Verdict.FAIL;
    }

    /**
     * 比对。
     *
     * @param filter         包侧的条件对象。<b>用它判空，不用 manifest 的字符串判空</b>
     * @param compiled       包侧的编译结果（{@code CohortFilterSql.compile}）
     * @param manifestWhere  manifest 的 {@code cohortWhereSql}
     * @param manifestParams manifest 的 {@code cohortParams}
     */
    public static WhereCheck compare(CohortFilter filter, CohortFilterSql.Compiled compiled,
                                     String manifestWhere, String manifestParams) {
        CohortFilter f = filter == null ? CohortFilter.empty() : filter;
        String cw = compiled == null ? "" : compiled.whereClause();
        // 包侧参数必须走 ManifestService.paramsJson 同一实现（PRD §6.2.1 明文要求）。
        // 自拼一份的失败模式是「每次出包都报参数不一致」，与 §6.9 禁止的哈希分叉
        // 是同一种失败，只是换了个字段
        String cp = ManifestService.paramsJson(compiled == null ? List.of() : compiled.params());

        // ---------- 空条件分支（PRD §6.2.1 末段的三行判据） ----------
        //
        // 【判据是 f.isEmpty()，而它已把「分析单位与索引病例」算进去】
        // （CohortFilter.isEmpty()：unit=stay && index=none 之外一律 false）。
        // 于是「按患者去重但没有任何临床条件」不会走进这个分支，会继续走下面
        // 与 manifest 的逐字比对 —— 那正是必须的：
        // 它编得出 WHERE（NOT EXISTS 子查询），而 manifest 若记着同一个谓词就是一致、
        // 若记着「(无附加条件)」就会在下面的「数据集是按空条件物化的」分支判 FAIL。
        // 若这里不跟着 isEmpty() 走、仍按「临床条件全空」判空，
        // 「全库包」与「按患者去重的包」会被判成一致，而两者对应不同的人群。
        if (f.isEmpty()) {
            boolean whereOk = manifestWhere == null || NO_CONDITION.equals(manifestWhere.trim());
            boolean paramsOk = manifestParams == null || EMPTY_PARAMS.equals(manifestParams.trim());
            if (whereOk && paramsOk) {
                return pass(cw, cp, manifestWhere, manifestParams,
                        "本次未加任何筛选条件，manifest 亦按空条件物化，两者一致。");
            }
            // 本次按空条件出包，而数据集是按有条件的口径物化的：那是两个不同的人群
            return fail(cw, cp, manifestWhere, manifestParams,
                    "本次未加筛选条件，但数据集是按有附加条件的口径物化的"
                            + "（manifest 记录为「" + abbreviate(manifestWhere) + "」）。"
                            + "两者对应不同的人群，包内数字必然对不上。",
                    List.of("本次条件：空条件；manifest 条件：" + abbreviate(manifestWhere)));
        }

        // ---------- 筛选非空但编译不出条件（PRD §7.1 第 13 条） ----------
        if (cw == null || cw.isBlank()) {
            return fail(cw, cp, manifestWhere, manifestParams,
                    "筛选条件未能编译成查询条件（谓词为空），这不是筛选写得太宽，"
                            + "是编译环节异常。请重新设置筛选条件或联系系统管理员。",
                    List.of("compiled.whereClause() 为空，而 filter.isEmpty()==false"));
        }

        // ---------- 数据集是按空条件物化的 ----------
        if (manifestWhere != null && NO_CONDITION.equals(manifestWhere.trim())) {
            return fail(cw, cp, manifestWhere, manifestParams,
                    "本次带着筛选条件，但数据集是按空条件物化的——"
                            + "数据集里的每一行都是「未筛选」口径，与本包的条件口径不是同一批人。",
                    List.of("本次条件：" + abbreviate(cw) + "；manifest 条件：空条件"));
        }

        // ---------- 主路径：WHERE 文本 ----------
        String aWhereNorm = stripWhitespace(cw);
        String bWhereNorm = stripWhitespace(manifestWhere == null ? "" : manifestWhere);
        String bWhereCut = cutPrefix(bWhereNorm);
        boolean whereCut = bWhereCut != null;
        String whereVerdictText;   // 空串 = 无差异
        List<String> diffs = new ArrayList<>();

        if (bWhereNorm.isEmpty()) {
            // manifest 这一列为 NULL（旧数据或取证失败）：无从比对，
            // 但也不能因为「没记录」就放行——那是把缺口当成通过
            whereVerdictText = "UNKNOWN";
            diffs.add("manifest 未记录 cohort_where_sql（该数据集建于 021 之前或取证失败）");
        } else if (whereCut) {
            String bPrefix = stripWhitespace(bWhereCut);
            if (aWhereNorm.length() >= bPrefix.length()) {
                String aPrefix = aWhereNorm.substring(0, bPrefix.length());
                if (!aPrefix.equals(bPrefix)) {
                    whereVerdictText = "FAIL";
                    diffs.add("前 " + bPrefix.length() + " 字符即不同：本次「"
                            + abbreviate(aPrefix) + "」vs manifest「" + abbreviate(bPrefix) + "」");
                } else {
                    whereVerdictText = "UNKNOWN";
                }
            } else {
                // 本次的 WHERE 比 manifest 已存的前缀还短：它必然是 manifest 的前缀，
                // 而 manifest 被截断说明原文更长 → 两者不可能逐字相同。这是可证明的 FAIL
                whereVerdictText = "FAIL";
                diffs.add("本次 WHERE 只有 " + aWhereNorm.length()
                        + " 字符，短于 manifest 已存的 " + bPrefix.length() + " 字符前缀，"
                        + "不可能是同一条条件");
            }
        } else if (aWhereNorm.equals(bWhereNorm)) {
            whereVerdictText = "PASS";
        } else {
            whereVerdictText = "FAIL";
            diffs.addAll(diffPositions(aWhereNorm, bWhereNorm));
        }

        // ---------- 主路径：参数 ----------
        String aParamsNorm = stripWhitespace(cp == null ? "" : cp);
        String bParamsNorm = stripWhitespace(manifestParams == null ? "" : manifestParams);
        String bParamsCut = cutPrefix(bParamsNorm);
        boolean paramsCut = bParamsCut != null;
        String paramsVerdictText;

        if (bParamsNorm.isEmpty()) {
            paramsVerdictText = "UNKNOWN";
            diffs.add("manifest 未记录 cohort_params");
        } else if (paramsCut) {
            String bPrefix = stripWhitespace(bParamsCut);
            if (aParamsNorm.length() >= bPrefix.length()) {
                paramsVerdictText = aParamsNorm.substring(0, bPrefix.length()).equals(bPrefix)
                        ? "UNKNOWN" : "FAIL";
                if ("FAIL".equals(paramsVerdictText)) {
                    diffs.add("参数前 " + bPrefix.length() + " 字符不同（manifest 该列被截断）");
                }
            } else {
                paramsVerdictText = "FAIL";
                diffs.add("本次参数只有 " + aParamsNorm.length()
                        + " 字符，短于 manifest 已存的 " + bPrefix.length() + " 字符前缀");
            }
        } else {
            List<String> pDiff = compareParams(cp, manifestParams);
            if (pDiff.isEmpty()) {
                paramsVerdictText = "PASS";
            } else {
                paramsVerdictText = "FAIL";
                diffs.addAll(pDiff);
            }
        }

        // ---------- 合并 ----------
        // 任一 FAIL 即 FAIL：不一致是可证明的，证据比「另一侧判不了」更强
        ConsistencyItem.Verdict v = "FAIL".equals(whereVerdictText) || "FAIL".equals(paramsVerdictText)
                ? ConsistencyItem.Verdict.FAIL
                : ("UNKNOWN".equals(whereVerdictText) || "UNKNOWN".equals(paramsVerdictText)
                    ? ConsistencyItem.Verdict.UNKNOWN
                    : ConsistencyItem.Verdict.PASS);

        String note;
        if (v == ConsistencyItem.Verdict.PASS) {
            note = "本次编译出的 WHERE 文本与绑定参数，与 manifest 冻结的那一份逐字一致"
                    + "（WHERE 忽略空白，参数按数值归一后逐元素比对）。";
        } else if (v == ConsistencyItem.Verdict.FAIL) {
            note = "所选数据集的冻结条件与本次出包使用的条件不一致。"
                    + "你正在用一个「按 A 条件物化」的数据集，配「B 条件」的图表——"
                    + "这样的包内数字必然对不上。请改用与当前条件一致的数据集，"
                    + "或先按当前条件重建数据集。";
        } else {
            // 【这里不写具体的字符上限数】
            // 原写「该列历史上限 900 字符，现为 8000」。两个数都读不到出处：
            // ① ManifestService.CLIP_COHORT_TEXT 是 private，跨包读编译不过；
            // ② 而同一个类里的 CLIP_SHORT_COL 恰好也是 900 —— 那是**另一类列**的
            //    上限（hash_columns / algorithm_versions），其注释明写
            //    「两类语义不同，上限不能共用」。引用它等于把一个正确的数
            //    贴到错误的语义上，比写死更危险（写死至少不会有人以为它有出处）；
            // ③ 8000 一旦随平台版本改动，这里就静默变成假话，而产物里没有一个
            //    断言会发现——接收方读到的是「上限是 8000」，而实际早已不是。
            // 读者真正需要的是「为什么比对只到前缀」，不是那个数字。
            note = "manifest 的冻结条件在落库时被截断（截断上限随平台版本变过，"
                    + "本包不引用具体值），已存前缀与本次条件相同，但全等未能证明。"
                    + "重建该数据集后重出包可恢复逐字比对。";
        }

        return new WhereCheck(cw, manifestWhere, cp, manifestParams, v,
                whereCut, paramsCut, note, diffs);
    }

    // ---------------------------------------------------------------- 内部

    private static WhereCheck pass(String cw, String cp, String mw, String mp, String note) {
        return new WhereCheck(cw, mw, cp, mp, ConsistencyItem.Verdict.PASS,
                false, false, note, List.of());
    }

    private static WhereCheck fail(String cw, String cp, String mw, String mp,
                                   String note, List<String> diffs) {
        return new WhereCheck(cw, mw, cp, mp, ConsistencyItem.Verdict.FAIL,
                false, false, note, diffs);
    }

    /**
     * 去掉全部空白字符。
     *
     * <p>PRD §6.2 的口径是「WHERE 忽略空白」：同一份条件在不同版本的拼装代码里
     * 可能只在换行与缩进上不同，而那不改变语义。忽略空白的目的是让比对<b>只对语义敏感</b>，
     * 不是放宽到「差不多就行」——去掉空白之后仍然逐字符比，
     * 因为任何一处列名/运算符/字符量的变化都真的改变了结果集。
     */
    static String stripWhitespace(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!Character.isWhitespace(ch)) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * 若该值是被截断的，返回去掉 {@code ...} 之后的前缀；否则 {@code null}。
     *
     * <p><b>为什么判据是「以 ... 结尾」而不是「长度恰为 900」：</b>
     * PRD §6.2.1 第②层写的是后者，因为那时上限就是 900。<b>上限改为 8000 之后
     * 「长度恰为 900」就不再是截断的必要条件</b>，用它判断会把新截断的行漏掉。
     * 三种落点列都不会天然以 {@code ...} 结尾（WHERE 以列名或括号结尾、
     * 参数数组以 {@code ]} 结尾），故「以 ... 结尾」是可靠的截断标记。
     * 这条差异在交付说明里报备过：不是偏离 PRD 的意图，是 PRD 的写法绑定在旧常量上。
     */
    static String cutPrefix(String s) {
        if (s == null || s.length() < TRUNCATION_MARK.length() + 1) {
            return null;
        }
        return s.endsWith(TRUNCATION_MARK)
                ? s.substring(0, s.length() - TRUNCATION_MARK.length())
                : null;
    }

    /** 逐字符比对并给出第一处差异的上下文，让用户知道「差在哪里」而不是只知道「不一致」 */
    private static List<String> diffPositions(String a, String b) {
        int n = Math.min(a.length(), b.length());
        int i = 0;
        while (i < n && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        int from = Math.max(0, i - 40);
        String ctxA = a.substring(from, Math.min(a.length(), i + 40));
        String ctxB = b.substring(from, Math.min(b.length(), i + 40));
        return List.of("第 " + i + " 个字符起不同（已去空白）：本次「" + ctxA
                + "」vs manifest「" + ctxB + "」");
    }

    /**
     * 参数数组逐元素比对。
     *
     * <p><b>两侧都用 JSON 解析器读，不按逗号切分。</b>{@code paramsJson} 对字符串
     * 只转义 {@code \\} 与 {@code "}，<b>逗号不转义</b>：{@code keyword="a,b"}
     * 序列化成 {@code "a,b"}，按 {@code ,} 切分会得到两项，两边长度不同即误判 FAIL。
     * 解析器知道引号边界，从根上消除这类误判。
     *
     * <p><b>数值按 {@code BigDecimal} 比。</b>{@code 3.0} 与 {@code 3} 是同一个数，
     * 而 {@code 3.00001} 与 {@code 3} 不是。用字符串相等会把前者判成不一致
     * （见类注释的实测值 {@code [3.0]}），用 {@code double} 比会在极大/极小值上
     * 丢掉精度。
     *
     * @return 差异描述；空列表表示一致。<b>解析失败也返回差异</b>（即 FAIL），
     *         因为「读不懂 manifest 的参数」不能冒充「一致」
     */
    static List<String> compareParams(String compiledParams, String manifestParams) {
        JsonNode a = parse(compiledParams);
        JsonNode b = parse(manifestParams);
        if (a == null || b == null) {
            // 解析不出来通常意味着该列被截断（截断的 JSON 必然不合法）。
            // 但走到这里时「被截断」分支已在调用方拦下，故这里是真异常：
            // 宁可判不一致，也不能把「读不懂」当成「一致」
            return List.of("参数 JSON 无法解析（本次或 manifest 侧），未能比对");
        }
        if (!a.isArray() || !b.isArray()) {
            return List.of("参数不是 JSON 数组：本次 " + a.getNodeType()
                    + " vs manifest " + b.getNodeType());
        }
        if (a.size() != b.size()) {
            return List.of("参数个数不同：本次 " + a.size() + " 个 vs manifest " + b.size()
                    + " 个（" + brief(a) + " vs " + brief(b) + "）");
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) {
            String why = elementDiff(a.get(i), b.get(i));
            if (why != null) {
                out.add("第 " + (i + 1) + " 个参数不同（" + why + "）：本次 " + a.get(i)
                        + " vs manifest " + b.get(i));
            }
        }
        return out;
    }

    /**
     * 单个参数的差异说明；{@code null} 表示相等。
     *
     * <p>返回<b>原因</b>而不是布尔值，因为「不等」有两种完全不同的成因，
     * 用户的下一步动作也不同：
     * <ul>
     *   <li>数值不同（{@code 3.00001} vs {@code 3}）→ 他真的改过条件；</li>
     *   <li>一侧数值、一侧字符串（{@code 3} vs {@code "3"}）→ <b>两侧来自不同的
     *       解析路径</b>（如一侧过 {@code CohortFilterParser}、一侧走 Jackson 原生反序列化），
     *       条件本身可能一样。写成「数值不同」会让他去检查自己填了什么，白费时间。</li>
     * </ul>
     */
    private static String elementDiff(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b ? null : "一侧缺失";
        }
        if (a.isNull() || b.isNull()) {
            // null（「没有值」）与 "null"（字面量）判不等：SQL 里 IS NULL 与 = 'null'
            // 选出的是完全不同的人
            return a.isNull() == b.isNull() ? null : "一侧为 null、另一侧为字面量";
        }
        if (a.isNumber() && b.isNumber()) {
            // 【必须 compareTo 而不是 equals】new BigDecimal("3.0").equals(new BigDecimal("3"))
            // 是 false —— scale 不同也算不等。而 3.0 与 3 是同一个数。
            // 用错这个方法的表现是「所有带小数条件的队列都出不了包」
            BigDecimal x = decimal(a.asText());
            BigDecimal y = decimal(b.asText());
            if (x == null || y == null) {
                return a.asText().equals(b.asText()) ? null : "数值超出可解析范围";
            }
            return x.compareTo(y) == 0 ? null : "数值不同";
        }
        if (a.isBoolean() && b.isBoolean()) {
            return a.asBoolean() == b.asBoolean() ? null : "布尔值不同";
        }
        // 【一侧数值一侧字符串：判 FAIL，且不得试图 parse 后比较】
        // paramsJson 对 Number 输出裸数字、对 String 输出带引号，故 3 是数值、'3' 是字符串。
        // 强行 parse 会让 "3" 与 3 判等，但它们的语义不同：一个是需要模糊匹配的文本
        // （keyword 填 "3" 会匹配所有含 3 的 ID），一个是数值条件
        if (a.isNumber() != b.isNumber()) {
            return "一侧为数值、一侧为字符串，语义不同";
        }
        return a.asText().equals(b.asText()) ? null : "文本不同";
    }

    /** 文本转数值；超出可解析范围返回 {@code null}（不让一个坏值抛穿整个比对） */
    private static BigDecimal decimal(String s) {
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 单个参数的相等判定（保留给测试与调用方直接使用）。
     *
     * <p>规则见 {@link #elementDiff}。
     */
    static boolean sameElement(JsonNode a, JsonNode b) {
        return elementDiff(a, b) == null;
    }

    private static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static String brief(JsonNode arr) {
        String s = arr.toString();
        return abbreviate(s);
    }

    /** 长串截短用于诊断文案：诊断页一行显示不下 8000 字符，但用户需要看到「差在哪」 */
    private static String abbreviate(String s) {
        if (s == null) {
            return "未取到";
        }
        return s.length() <= 120 ? s : s.substring(0, 117) + "...";
    }
}

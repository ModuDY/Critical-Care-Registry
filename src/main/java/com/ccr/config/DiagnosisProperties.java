package com.ccr.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「什么算主要诊断」的判据配置（{@code diagnosis.primary-type-priority}）。
 *
 * <p><b>【为什么要有这个类，而不是一个常量】** {@code FactDiagnosisMapper} 曾把
 * {@code TYPE_NAME_PRIMARY = "主要诊断"} 写死为唯一判据，而 B 院（达梦那台）
 * {@code diag_type_name} 的 18 个取值里<b>根本没有「主要诊断」</b>
 * （初步诊断 40,535 / 出院诊断 28,058 / 入院诊断 14,359 …），于是
 * {@code is_primary} 与 {@code is_primary_final} 全表恒 {@code '0'}，
 * 队列页「主要诊断」覆盖 0/148、诊断列整列「—」。
 * <p>
 * 换成另一个写死的中文串（比如 {@code "出院诊断"}）能把这台库救活，但下一个院
 * 再换一套命名就又归零；而<b>归零的表现与「本院没采到诊断」外观完全一致</b>
 * （列是空的、覆盖率是 0、对账平衡），没有人会报上来。
 * 所以判据必须是<b>可配置的类型优先级列表</b>，并且配置错时启动就拒绝。
 *
 * <p><b>【为什么既有 name 又有 code】** 实测两院的可靠标识不同：
 * <ul>
 *   <li>A 院：{@code diag_type_name='主要诊断'}（4,613 条）显式声明，编码未知 → 只能按 name；</li>
 *   <li>B 院：{@code diag_type_code} 是稳定编码（{@code 2}出院 / {@code 4}死亡 /
 *       {@code 8}确定 / {@code 7}修正 / {@code 1}入院 …，实测 {@code code → name}
 *       一对一、零例外），名称各异 → 按 code 更稳。</li>
 * </ul>
 * 两条路径并存，同一份默认值在两家都成立：A 院命中第 1 条即停；B 院第 1 条命中 0 行，
 * 自然落到第 2 条 {@code code:"2"}（出院诊断 = 病案首页的最终结论）。
 *
 * <p><b>【为什么不把「初步诊断(code=6)」放进默认列表】** 它是入院第一印象、不是最终结论，
 * 却占源表 40,535 行（49%）、覆盖 2,697/2,735 个住院。一旦纳入且排在前面，
 * winner 会退化成「入院第一印象」——实测临床合理率仅 27/104，
 * 而<b>覆盖率会从 0 直接跳到 100%，看不出任何异常</b>。
 * 排除它之后覆盖率仍是 2,735，一分不差（它总是与其它类型并存）。
 * 这条取舍由 {@code validate()} 的语义边界 + 升级作业单判据 4（{@code code='6'} 必须缺席）共同守住。
 *
 * <p><b>【配置不热更新】** {@code @ConfigurationProperties} 在启动期绑定，改 yml 必须重启进程。
 * 刻意<b>不加</b> {@code @RefreshScope}：{@code FactDiagnosisLoader} 是单例 Bean，
 * 热刷新会让「这批用旧口径、下批用新口径」，而两份口径混在同一张表里，
 * 从外观上完全无法分辨。
 *
 * <p><b>【唯一入口是 {@link #rankOf}】** 候选 SQL 的成员判定与 {@code is_primary} 的判定
 * 必须同源（两处都只问本类）。若各写一份逻辑，会出现「winner 落在一条
 * {@code is_primary='0'} 的行上」——{@code is_primary_final ⊆ is_primary} 这条
 * 硬不变式破裂，而页面看不出问题（诊断列有内容），排查方向会被完全带偏。
 */
@ConfigurationProperties(prefix = "diagnosis")
public class DiagnosisProperties {

    /**
     * 「不在优先级列表内」的 rank 取值。
     *
     * <p>{@link #rankOf} 返回它表示<b>该行不参与主要诊断竞争</b>；
     * 调用方必须以 {@code > 0} 判定候选资格，不要写 {@code == 1}。
     */
    public static final int UNRANKED = 0;

    /** 与 {@code fact_diagnosis.diag_type_name} 的列宽对齐（{@code FactDiagnosisMapper} 的 MAX_DIAG_TYPE_LENGTH） */
    private static final int MAX_NAME_LENGTH = 150;

    /**
     * {@code diag_type_code} 的合理宽度上限。
     * <p>实测 1–2 字符（{@code 2} / {@code A} / {@code 55}）。放宽到 8 是给未见过的大类编码留余量；
     * 超过 8 几乎一定是把名称误填进了 code 字段，那种规则永不命中且不报错。
     */
    private static final int MAX_CODE_LENGTH = 8;

    private static final Logger log = LoggerFactory.getLogger(DiagnosisProperties.class);

    /**
     * 类型优先级：<b>下标即 rank</b>（0 起，越小越优先）。
     *
     * <p>默认 17 条，见 {@link #defaultPriority()}。第 1 条按 {@code name}、其余按 {@code code}。
     */
    private List<TypeRule> primaryTypePriority = defaultPriority();

    public List<TypeRule> getPrimaryTypePriority() {
        return primaryTypePriority;
    }

    public void setPrimaryTypePriority(List<TypeRule> primaryTypePriority) {
        this.primaryTypePriority = primaryTypePriority;
    }

    /**
     * 单条类型规则：{@code name} 与 {@code code} <b>二选一</b>。
     *
     * <p>同时写两个会被 {@link DiagnosisProperties#validate()} 拦下：
     * 同一个类型拿到两个 rank，优先级含义就不确定了。
     * 至于「同一个规则既按名又按码匹配」这种需求，正确做法是写两条规则（各占一个 rank），
     * 而不是让一条规则身兼两职——后者会让「我先命中哪个」取决于匹配顺序，
     * 而匹配顺序不是配置里能看见的东西。
     */
    public static class TypeRule {

        /** 源 {@code diag_type_name}，如「主要诊断」。与 {@code code} 二选一。 */
        private String name;

        /** 源 {@code diag_type_code}，如 "2"。与 {@code name} 二选一。 */
        private String code;

        public TypeRule() {
            // Spring 宽松绑定需要无参构造
        }

        public TypeRule(String name, String code) {
            this.name = name;
            this.code = code;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getCode() {
            return code;
        }

        public void setCode(String code) {
            this.code = code;
        }

        /**
         * 该行是否命中本规则。
         *
         * <p>两侧都先 {@code trim()}：源侧存在 {@code ' 主要诊断 '} 这种带空白的形式
         * （与 {@code FactDiagnosisMapper} 的归一化口径一致），不 trim 会落成
         * {@code '0'}，主要诊断<b>静默消失且无处可查</b>。
         * {@code code} 比较<b>忽略大小写</b>：实测存在 {@code 'A'} 这一个字母编码。
         */
        public boolean matches(String diagTypeName, String diagTypeCode) {
            String wantedName = trimToNull(name);
            String wantedCode = trimToNull(code);
            String actualName = trimToNull(diagTypeName);
            String actualCode = trimToNull(diagTypeCode);
            if (wantedName != null && wantedName.equals(actualName)) {
                return true;
            }
            return wantedCode != null && actualCode != null && wantedCode.equalsIgnoreCase(actualCode);
        }

        /**
         * 用于日志与作业单的短标签：{@code name:主要诊断} / {@code code:2}。
         *
         * <p>空规则返回 {@code (空规则)} —— 它会先被 validate 拦下，
         * 但日志里仍然要能看出「这条是坏的」，而不是印一个空串。
         */
        public String label() {
            String trimmedName = trimToNull(name);
            if (trimmedName != null) {
                return "name:" + trimmedName;
            }
            String trimmedCode = trimToNull(code);
            if (trimmedCode != null) {
                return "code:" + trimmedCode;
            }
            return "(空规则)";
        }

        @Override
        public String toString() {
            return label();
        }
    }

    /**
     * 默认的 17 条类型优先级（两家医院共用一份）。
     *
     * <p><b>为什么是这个顺序（逐条可答辩）</b>：
     * <ol>
     *   <li>{@code name:"主要诊断"} —— A 院的<b>显式声明</b>，最高优先。A 院命中即停，
     *       行为与改造前完全一致；</li>
     *   <li>{@code code:"2"} 出院诊断 —— 病案首页的<b>最终结论</b>，是「本次为什么住院」的
     *       正式答案。B 院实测占 winner 的 2,294/2,735（83.9%）；</li>
     *   <li>{@code code:"4"} 死亡诊断 —— 终局结论，但<b>不能排在出院之前</b>：
     *       死亡诊断是「根本死亡原因」，与「主要诊断」不是同一个概念
     *       （如「多发伤」死亡而主诊断是「失血性休克」）。它只在无出院诊断时兜底（实测 1 个住院）；</li>
     *   <li>{@code code:"8"} 确定诊断 —— 病理/检验已确证，比「入院印象」可靠；</li>
     *   <li>{@code code:"7"} 修正诊断 —— 后出的更正，比入院诊断更接近最终结论；</li>
     *   <li>{@code code:"1"} 入院诊断 —— 收治理由，通常与主诊断一致（实测兜底命中 378 个住院）；</li>
     *   <li>其余 11 条 —— 按「离最终结论的距离」递减。全部纳入是必要的：
     *       只用前 5 类会漏掉 21 个住院（2,714 vs 2,735）。</li>
     * </ol>
     *
     * <p><b>显式排除</b>（不在列表内 ⇒ 按设计永不参与竞争）：
     * 初步诊断(6) 见类注释；其它诊断(A) 实测仅 1 行、覆盖 0 个住院，配了也是死规则；
     * {@code null} 1,359 行类型为空，无可判。
     */
    private static List<TypeRule> defaultPriority() {
        List<TypeRule> rules = new ArrayList<>();
        rules.add(new TypeRule("主要诊断", null));   // 1  A 院
        rules.add(new TypeRule(null, "2"));          // 2  出院诊断
        rules.add(new TypeRule(null, "4"));          // 3  死亡诊断
        rules.add(new TypeRule(null, "8"));          // 4  确定诊断
        rules.add(new TypeRule(null, "7"));          // 5  修正诊断
        rules.add(new TypeRule(null, "1"));          // 6  入院诊断
        rules.add(new TypeRule(null, "13"));         // 7  当前诊断
        rules.add(new TypeRule(null, "9"));          // 8  补充诊断
        rules.add(new TypeRule(null, "3"));          // 9  门(急)诊诊断
        rules.add(new TypeRule(null, "5"));          // 10 病理诊断
        rules.add(new TypeRule(null, "11"));         // 11 损伤中毒诊断
        rules.add(new TypeRule(null, "10"));         // 12 鉴别诊断
        rules.add(new TypeRule(null, "12"));         // 13 术前诊断
        rules.add(new TypeRule(null, "14"));         // 14 术后诊断
        rules.add(new TypeRule(null, "55"));         // 15 补充诊断2
        rules.add(new TypeRule(null, "56"));         // 16 补充诊断3
        rules.add(new TypeRule(null, "52"));         // 17 结算诊断
        return rules;
    }

    /**
     * 求该行的类型优先级。
     *
     * <p><b>解析规则（本类唯一的判定入口）</b>：
     * <ol>
     *   <li>两侧先 {@code trim()}，与 {@code FactDiagnosisMapper} 的归一化口径一致；</li>
     *   <li>{@code code} 比较忽略大小写（实测存在 {@code 'A'}）；</li>
     *   <li>按列表顺序返回<b>第一个</b>命中的 rank（1 起）；都不命中返回 {@link #UNRANKED}；</li>
     *   <li>{@code name} 与 {@code code} 之间无先后：同一条目里二选一已由 {@link #validate()} 保证。</li>
     * </ol>
     *
     * @param diagTypeName 源 {@code diag_type_name}，可为 null（实测有 1,359 行）
     * @param diagTypeCode 源 {@code diag_type_code}，可为 null
     * @return 1 起的 rank；{@link #UNRANKED}（0）表示不在列表内 = 不参与竞争
     */
    public int rankOf(String diagTypeName, String diagTypeCode) {
        if (primaryTypePriority == null || primaryTypePriority.isEmpty()) {
            return UNRANKED;
        }
        int rank = 1;
        for (TypeRule rule : primaryTypePriority) {
            if (rule == null) {
                // 配置里写了空项（YAML 的 `- ` 后面什么都没有）：跳过但不打乱其它规则的 rank
                rank++;
                continue;
            }
            if (rule.matches(diagTypeName, diagTypeCode)) {
                return rank;
            }
            rank++;
        }
        return UNRANKED;
    }

    /**
     * 列表里所有 {@code name} 形式的取值，保序去重。
     *
     * <p>用于拼候选 SQL 的 {@code diag_type_name IN (…)}，与 {@link #rankOf} <b>同源</b>。
     */
    public List<String> configuredNames() {
        Set<String> names = new LinkedHashSet<>();
        if (primaryTypePriority != null) {
            for (TypeRule rule : primaryTypePriority) {
                if (rule == null) {
                    continue;
                }
                String trimmed = trimToNull(rule.getName());
                if (trimmed != null) {
                    names.add(trimmed);
                }
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * 列表里所有 {@code code} 形式的取值，保序去重。
     *
     * <p>用于拼候选 SQL 的 {@code diag_type_code IN (…)}，与 {@link #rankOf} <b>同源</b>。
     */
    public List<String> configuredCodes() {
        Set<String> codes = new LinkedHashSet<>();
        if (primaryTypePriority != null) {
            for (TypeRule rule : primaryTypePriority) {
                if (rule == null) {
                    continue;
                }
                String trimmed = trimToNull(rule.getCode());
                if (trimmed != null) {
                    codes.add(trimmed);
                }
            }
        }
        return new ArrayList<>(codes);
    }

    /**
     * 反查某个 rank 的标签，供「各 rank 命中住院数 top5」日志使用。
     *
     * @param rank 1 起的 rank
     * @return {@code 2=code:2} 这样的可读标签；越界或未命中返回 {@code rank=未知}
     */
    public String labelOf(int rank) {
        if (primaryTypePriority == null || rank < 1 || rank > primaryTypePriority.size()) {
            return rank + "=(未知)";
        }
        TypeRule rule = primaryTypePriority.get(rank - 1);
        return rank + "=" + (rule == null ? "(空规则)" : rule.label());
    }

    /**
     * 解析后的规则清单，供启动日志与现场对账。
     *
     * <p>格式：{@code diagnosis.primary-type-priority 共 17 条：1=name:主要诊断 2=code:2 …}
     * <p><b>这一行是「现场配的和实际生效的是不是同一份」的唯一凭据</b>——
     * 升级作业单要求现场在启动日志里核对它。
     */
    public String describe() {
        List<String> parts = new ArrayList<>();
        if (primaryTypePriority != null) {
            for (int i = 0; i < primaryTypePriority.size(); i++) {
                TypeRule rule = primaryTypePriority.get(i);
                parts.add((i + 1) + "=" + (rule == null ? "(空规则)" : rule.label()));
            }
        }
        return "diagnosis.primary-type-priority 共 " + parts.size() + " 条：" + String.join(" ", parts);
    }

    /**
     * 启动期校验。返回空列表表示通过。
     *
     * <p><b>【为什么必须在这里拦，而不是等 ETL 跑完看结果】** 本项配错的表现是
     * {@code is_primary_final} 恒 {@code '0'}——也就是<b>本次要修的那个形态</b>。
     * 允许空列表存在，等于把 bug 装进配置：页面覆盖率 0/148、诊断列全空、
     * 对账完全平衡，没有人会报上来。宁可拒绝启动。
     *
     * <p>七类问题（前五类与第七类阻断，第六类只 WARN）：
     * <ol>
     *   <li>列表为空或 null，或没有任何一条可用规则 —— <b>阻断</b>；</li>
     *   <li>条目同时给了 {@code name} 和 {@code code} —— <b>阻断</b>（同一类型两个 rank）；</li>
     *   <li>条目两者都为空白 —— <b>阻断</b>（一条永不命中的规则，只会让「我配了 5 条」变成实际 4 条）；</li>
     *   <li>{@code code} 含空白或长度 &gt; {@value #MAX_CODE_LENGTH} —— <b>阻断</b>
     *       （实测宽度 1–2 字符，超限几乎一定是手滑）；</li>
     *   <li>{@code name} 长度 &gt; {@value #MAX_NAME_LENGTH} —— <b>阻断</b>
     *       （超列宽 ⇒ 永远匹配不到）；</li>
     *   <li>列表内重复项 —— <b>仅 WARN</b>，以首个（最高 rank）为准。
     *       重复通常是复制粘贴，不影响正确性，不该阻断启动；</li>
     *   <li>二进制/不可打印字符（控制字符、零宽空格、NBSP、复古全角引号）—— <b>阻断</b>。
     *       从 Word 粘进来的零宽空格与全角引号是最常见的「看起来一模一样但匹配不到」。</li>
     * </ol>
     *
     * <p><b>每条错误消息都点名 {@code diagnosis.primary-type-priority}</b>：
     * 运维看报错就要知道改哪个键（与 {@code EtlProperties#validate} / {@code DqProperties#validate} 同一形态）。
     */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        String key = "diagnosis.primary-type-priority";

        if (primaryTypePriority == null || primaryTypePriority.isEmpty()) {
            errors.add(key + " 为空。它决定「哪些诊断类别算主要诊断」，"
                    + "为空会让 is_primary_final 恒为 '0'（队列页主要诊断覆盖 0/N、诊断列全空），"
                    + "且对账完全平衡、看不出异常。"
                    + "A 院至少配置「- name: 主要诊断」一条；B 院按编码配置（如 - code: \"2\"）");
            return errors;
        }

        if (configuredNames().isEmpty() && configuredCodes().isEmpty()) {
            errors.add(key + " 里没有任何一条可用规则（共 " + primaryTypePriority.size()
                    + " 条，但 name 与 code 全为空）。"
                    + "候选 SQL 的 IN 列表会退化成 IN ()，装载直接语法报错");
            return errors;
        }

        for (int i = 0; i < primaryTypePriority.size(); i++) {
            TypeRule rule = primaryTypePriority.get(i);
            String where = key + " 第 " + (i + 1) + " 条";

            if (rule == null) {
                errors.add(where + " 是空条目（YAML 里 `- ` 后面没有内容），"
                        + "它永不命中，却占掉一个 rank");
                continue;
            }

            String trimmedName = trimToNull(rule.getName());
            String trimmedCode = trimToNull(rule.getCode());

            if (trimmedName != null && trimmedCode != null) {
                errors.add(where + " 同时给了 name=\"" + trimmedName + "\" 与 code=\""
                        + trimmedCode + "\"。同一个类型会拿到两个 rank、优先级含义不确定；"
                        + "请二选一（跨院稳定优先用 code，只有 A 院那种「只有名称可靠」的情况才用 name）");
            } else if (trimmedName == null && trimmedCode == null) {
                errors.add(where + " 的 name 与 code 都为空白，是一条永不命中的规则。"
                        + "它不报错、不影响其它规则，只会让「我配了 N 条」变成实际 N-1 条");
            }

            if (trimmedCode != null) {
                if (containsWhitespace(trimmedCode)) {
                    errors.add(where + " 的 code=\"" + trimmedCode + "\" 含空白字符。"
                            + "code 是不含空白的短编码（实测 1–2 字符，如 2 / A / 55）");
                } else if (trimmedCode.length() > MAX_CODE_LENGTH) {
                    errors.add(where + " 的 code 长度 " + trimmedCode.length()
                            + " 超过 " + MAX_CODE_LENGTH + "，与 diag_type_code 的实际宽度"
                            + "（实测 1–2 字符）不符，几乎肯定是把名称误填进了 code");
                }
            }

            if (trimmedName != null && trimmedName.length() > MAX_NAME_LENGTH) {
                errors.add(where + " 的 name 长度 " + trimmedName.length()
                        + " 超过 fact_diagnosis.diag_type_name 的列宽 " + MAX_NAME_LENGTH
                        + "，永远匹配不到");
            }

            // 规则 7：不可打印 / 二进制字符。放在最后，因为它对 name 与 code 都适用
            String badName = firstBadCharacter(trimmedName);
            if (badName != null) {
                errors.add(where + " 的 name 含不可打印字符 " + badName
                        + "（常见来源：从 Word/网页复制时带进来的零宽空格、不换行空格、全角引号）。"
                        + "它看起来与正常字符一模一样，但永远匹配不到源数据");
            }
            String badCode = firstBadCharacter(trimmedCode);
            if (badCode != null) {
                errors.add(where + " 的 code 含不可打印字符 " + badCode
                        + "（常见来源：从 Word/网页复制时带进来的零宽空格、不换行空格、全角引号）");
            }
        }

        warnDuplicates();
        return errors;
    }

    /**
     * 重复项只 WARN，不阻断。
     *
     * <p>理由：重复通常是复制粘贴，且 {@link #rankOf} 取<b>首个</b>命中（最高 rank），
     * 结论仍然确定。为它拒绝启动，会让一次无害的手滑变成一次现场停机。
     */
    private void warnDuplicates() {
        Set<String> seenNames = new LinkedHashSet<>();
        Set<String> seenCodes = new LinkedHashSet<>();
        for (int i = 0; i < primaryTypePriority.size(); i++) {
            TypeRule rule = primaryTypePriority.get(i);
            if (rule == null) {
                continue;
            }
            String trimmedName = trimToNull(rule.getName());
            if (trimmedName != null && !seenNames.add(trimmedName)) {
                log.warn("diagnosis.primary-type-priority 第 {} 条的 name=\"{}\" 重复，"
                        + "以首次出现（更高 rank）为准", i + 1, trimmedName);
            }
            String trimmedCode = trimToNull(rule.getCode());
            if (trimmedCode != null && !seenCodes.add(trimmedCode.toUpperCase())) {
                log.warn("diagnosis.primary-type-priority 第 {} 条的 code=\"{}\" 重复（比较忽略大小写），"
                        + "以首次出现（更高 rank）为准", i + 1, trimmedCode);
            }
        }
    }

    /**
     * 找出第一个「看起来像内容、实际匹配不到」的字符。
     *
     * <p>覆盖三类真实来源：
     * <ul>
     *   <li>控制字符 / DEL —— 粘贴二进制内容；</li>
     *   <li>零宽与不换行空白（U+00A0 / U+200B–U+200F / U+2028–U+202F / U+FEFF）——
     *       {@code String.trim()} <b>不会</b>剥掉它们，于是配置看起来是
     *       {@code 主要诊断}、源侧也是 {@code 主要诊断}，就是匹配不到；</li>
     *   <li>复古全角引号 {@code “ ” ‘ ’} —— Word 自动替换的产物，
     *       配置里出现它们说明外面那层引号被一起粘了进来。</li>
     * </ul>
     *
     * @return 人类可读的字符描述；没有坏字符返回 null
     */
    private static String firstBadCharacter(String value) {
        if (value == null) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return String.format("U+%04X（控制字符）", (int) c);
            }
            if (c == '\u00A0') {
                return "U+00A0（不换行空格）";
            }
            if (c >= '\u200B' && c <= '\u200F') {
                return String.format("U+%04X（零宽字符）", (int) c);
            }
            if (c >= '\u2028' && c <= '\u202F') {
                return String.format("U+%04X（零宽/方向控制字符）", (int) c);
            }
            if (c == '\uFEFF') {
                return "U+FEFF（BOM）";
            }
            if (c == '\u201C' || c == '\u201D' || c == '\u2018' || c == '\u2019') {
                return String.format("U+%04X（全角引号）", (int) c);
            }
        }
        return null;
    }

    /** 是否含空白（含全角空格 U+3000） */
    private static boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '\u3000') {
                return true;
            }
        }
        return false;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

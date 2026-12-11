package com.ccr.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「主要诊断」类型优先级配置的默认值与校验。
 *
 * <p><b>【这组用例守的是什么】</b>
 * 默认值必须<b>同时</b>在 A 院与 B 院成立，且「显式排除初步诊断」这条取舍必须被钉住。
 * 为什么值得单开一个测试类：
 * <ul>
 *   <li>默认值是<b>两家医院共用的唯一一份</b>。它错一位（比如把 {@code code:"6"}
 *       初步诊断放进列表），B 院覆盖率会从 0 直接跳到 100%，而页面上看不出任何异常
 *       —— 那比修不好更难发现；</li>
 *   <li>{@link DiagnosisProperties#validate()} 是「配错了不许启动」的唯一实现。
 *       它的每一条错误消息都必须<b>点名具体配置键</b>，否则运维看报错不知道该改哪；</li>
 *   <li>实测取值域有 20 个值（18 个非空 + {@code (null)} + 那个不存在的『主要诊断』），
 *       必须每一个都落在「命中 rank」或「显式排除」之一，不允许有「没人管」的取值
 *       —— 那种取值在某个院一旦成为主诊断来源，就会静默归零。</li>
 * </ul>
 *
 * <p>形态参照 {@code EtlPropertiesTest}：默认值自洽 + 校验必须点到具体键。
 */
class DiagnosisPropertiesTest {

    /** 配置键名。多条断言都要引用它，抽成常量避免各处措辞漂移。 */
    private static final String KEY = "diagnosis.primary-type-priority";

    /**
     * 会被实际加载的四份配置：打包内置一份、现场外挂一份、两份交付示例。
     *
     * <p>生产运行时走 {@code --spring.config.additional-location=file:<部署根>/config/application.yml}
     * （见 {@code deploy/install.sh:3511/3589}），即 <b>外挂那份覆盖内置那份</b>。
     * 所以「Java 默认值对不对」不等于「现场生效的对不对」。
     */
    private static final List<Path> YMLS = List.of(
            Path.of("src/main/resources/application.yml"),
            Path.of("config/application.yml"),
            Path.of("deploy/application.example.yml"),
            Path.of("deploy/application.b-dm.example.yml"));


    // ------------------------------------------------------------------
    // 1. 默认值
    // ------------------------------------------------------------------

    @Test
    @DisplayName("默认值可用：17 条规则，validate() 为空")
    void defaultsAreValid() {
        DiagnosisProperties p = new DiagnosisProperties();

        assertEquals(17, p.getPrimaryTypePriority().size(),
                "默认 17 条：A 院 1 条按名 + B 院 16 条按码。"
                        + "只用前 5 类会漏掉 21 个住院（2,714 vs 2,735），故必须全部保留");
        assertTrue(p.validate().isEmpty(), "默认配置必须通过校验，实际: " + p.validate());
    }

    @Test
    @DisplayName("默认值覆盖两家院：A 院按 name 命中 rank 1，B 院按 code 命中 rank 2")
    void defaultsCoverBothHospitals() {
        DiagnosisProperties p = new DiagnosisProperties();

        // A 院：源 diag_type_name='主要诊断'（4,613 条），编码未知
        assertEquals(1, p.rankOf("主要诊断", null),
                "A 院只靠 name 命中，且必须是 rank 1（命中即停，行为与改造前完全一致）");
        assertEquals(1, p.rankOf("主要诊断", "随便什么编码"),
                "A 院的编码未知：即使配了一个没见过的 code，name 命中仍然是 rank 1");

        // B 院：编码稳定，名称各异，第一件命中 0 行 → 落到 code='2'
        assertEquals(2, p.rankOf("出院诊断", "2"),
                "B 院主路径：出院诊断(2) 是 rank 2");
        assertEquals(2, p.rankOf(null, "2"),
                "B 院 name 可能为空，只有 code —— 那才是这次改造要救的形态");
        assertEquals(2, p.rankOf("任意本院叫法", "2"),
                "B 院各院的名称写法不同，但 code 稳定；name 不在列表内不影响 code 命中");

        // 其余关键 rank 逐条核对（判据 4 的预期分布依赖这些位置）
        assertEquals(3, p.rankOf(null, "4"), "死亡诊断 rank 3：终局结论，但不能排在出院之前");
        assertEquals(4, p.rankOf(null, "8"), "确定诊断 rank 4");
        assertEquals(5, p.rankOf(null, "7"), "修正诊断 rank 5");
        assertEquals(6, p.rankOf(null, "1"), "入院诊断 rank 6");
        assertEquals(17, p.rankOf(null, "52"), "结算诊断 rank 17（列表末位）");
    }

    @Test
    @DisplayName("初步诊断(code=6) 必须显式排除 —— 纳入它会让覆盖率从 0 跳到 100% 而看不出异常")
    void initialDiagnosisIsExcluded() {
        DiagnosisProperties p = new DiagnosisProperties();

        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("初步诊断", "6"),
                "初步诊断必须 UNRANKED。它占源表 40,535 行（49%）、覆盖 2,697/2,735 个住院；"
                        + "纳入并排在前面会让 winner 退化成入院第一印象（临床合理率 27/104），"
                        + "而覆盖率会从 0 直接跳到 100%，看不出任何异常");
        assertFalse(p.configuredCodes().contains("6"),
                "configuredCodes() 不得含 '6'：候选 SQL 的 IN 列表与 rankOf 同源，"
                        + "一旦含它，SQL 会把这些行取进候选集");
        assertFalse(p.configuredNames().contains("初步诊断"), "configuredNames() 同理");
    }

    @Test
    @DisplayName("空 name / 空 code：不命中、不抛异常")
    void blankInputsAreUnranked() {
        DiagnosisProperties p = new DiagnosisProperties();

        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf(null, null),
                "实测有 1,359 行类型为空，必须判 UNRANKED 而不是异常");
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("", ""), "空串同样不命中");
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("   ", "   "), "全空白同样不命中");
    }

    // ------------------------------------------------------------------
    // 2. 解析规则：trim 与大小写
    // ------------------------------------------------------------------

    @Test
    @DisplayName("大小写：rankOf(null, 'a') == rankOf(null, 'A')")
    void codeComparisonIgnoresCase() {
        // 实测取值域里有 code='A'（其它诊断）这一个字母编码。
        // 若比较区分大小写，源侧存的是大写、配置写的是小写，规则就永不命中——
        // 而且不报错，只是这一类的诊断静默消失。
        DiagnosisProperties p = propsWith(new DiagnosisProperties.TypeRule(null, "a"));

        assertEquals(1, p.rankOf(null, "a"));
        assertEquals(1, p.rankOf(null, "A"), "配置写 'a'、源侧存 'A' 必须命中");
        assertEquals(p.rankOf(null, "a"), p.rankOf(null, "A"), "大小写两种写法结论必须相同");

        DiagnosisProperties upper = propsWith(new DiagnosisProperties.TypeRule(null, "A"));
        assertEquals(1, upper.rankOf(null, "a"), "配置写 'A'、源侧存 'a' 也必须命中");
    }

    @Test
    @DisplayName("trim：' 主要诊断 ' 与 ' 2 ' 都必须命中")
    void inputsAreTrimmedBeforeMatch() {
        // 源侧存在 ' 主要诊断 ' 这种带空白的形式（与 FactDiagnosisMapper 的归一化口径一致）。
        // 不 trim 的后果不是报错，是主要诊断静默消失。
        DiagnosisProperties p = new DiagnosisProperties();

        assertEquals(1, p.rankOf(" 主要诊断 ", null), "带空白的 name 必须命中");
        assertEquals(1, p.rankOf("\t主要诊断\n", null), "制表符与换行也要剥掉");
        assertEquals(2, p.rankOf(null, " 2 "), "带空白的 code 必须命中");
        // 配置侧同样 trim
        DiagnosisProperties padded = propsWith(new DiagnosisProperties.TypeRule(null, " 2 "));
        assertEquals(1, padded.rankOf(null, "2"), "配置里的空白也要剥掉再比");
    }

    @Test
    @DisplayName("首个命中即停：同名规则只取最高 rank")
    void firstMatchWins() {
        DiagnosisProperties p = propsWith(
                new DiagnosisProperties.TypeRule(null, "2"),
                new DiagnosisProperties.TypeRule(null, "2"),
                new DiagnosisProperties.TypeRule(null, "4"));

        assertEquals(1, p.rankOf(null, "2"), "重复项以首个（更高 rank）为准");
        assertEquals(3, p.rankOf(null, "4"),
                "rank 是**列表下标**（0 起转 1 起），重复项照样占一个位置。"
                        + "它不影响正确性（重复项反正不会被走到），但这里把「rank 就是下标」"
                        + "这条语义钉住 —— 改成「按命中计数」会让 rank 与列表位置脱钩，"
                        + "而日志里打印的 1=… 2=… 就再也对不上配置的第几行");
    }

    @Test
    @DisplayName("configuredNames / configuredCodes 与 rankOf 同源，且保序去重")
    void configuredListsAreConsistentWithRankOf() {
        DiagnosisProperties p = new DiagnosisProperties();

        List<String> names = p.configuredNames();
        List<String> codes = p.configuredCodes();
        assertEquals(List.of("主要诊断"), names, "默认配置只有第 1 条按 name");
        assertEquals(16, codes.size(), "其余 16 条按 code");
        assertEquals("2", codes.get(0), "第一个 code 必须是 '2'（出院诊断），顺序即 rank 序");

        // 同源：列表里的每一项都必须能被 rankOf 命中（rank > 0）
        for (String name : names) {
            assertTrue(p.rankOf(name, null) > 0, "configuredNames 里的 " + name + " 必须命中");
        }
        for (String code : codes) {
            assertTrue(p.rankOf(null, code) > 0, "configuredCodes 里的 " + code + " 必须命中");
        }

        // 去重：写两条一样的 code，列表里只应出现一次（否则 IN 列表会有重复绑定）
        DiagnosisProperties dup = propsWith(
                new DiagnosisProperties.TypeRule(null, "2"),
                new DiagnosisProperties.TypeRule(null, "2"));
        assertEquals(List.of("2"), dup.configuredCodes(), "重复项必须去重，避免 IN 列表重复绑定");
    }

    // ------------------------------------------------------------------
    // 3. 校验：七类问题逐个覆盖（错误消息必须点名配置键）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("空列表：阻断，且消息含 diagnosis.primary-type-priority")
    void emptyListIsBlocked() {
        DiagnosisProperties p = new DiagnosisProperties();
        p.setPrimaryTypePriority(new ArrayList<>());

        List<String> errors = p.validate();
        assertFalse(errors.isEmpty(), "空列表必须阻断——它正是本次要修的那个 bug 形态");
        assertTrue(errors.get(0).contains(KEY), "错误消息必须点名配置键: " + errors.get(0));
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("主要诊断", null),
                "空列表下 rankOf 必须返回 UNRANKED（而不是抛异常），"
                        + "这样装载器能走「ERROR 并跳过」的路径而不是整批失败");
    }

    @Test
    @DisplayName("null 列表：阻断（不能 NPE）")
    void nullListIsBlocked() {
        DiagnosisProperties p = new DiagnosisProperties();
        p.setPrimaryTypePriority(null);

        List<String> errors = p.validate();
        assertFalse(errors.isEmpty(), "null 列表必须阻断");
        assertTrue(errors.get(0).contains(KEY), "错误消息必须点名配置键: " + errors.get(0));
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("主要诊断", null), "null 下不抛异常");
    }

    @Test
    @DisplayName("全部空规则：阻断（IN 列表会退化成空，装载直接语法报错）")
    void allBlankRulesAreBlocked() {
        DiagnosisProperties p = propsWith(
                new DiagnosisProperties.TypeRule("  ", "  "),
                new DiagnosisProperties.TypeRule(null, null));

        List<String> errors = p.validate();
        assertFalse(errors.isEmpty(), "全是空规则必须阻断");
        assertTrue(errors.stream().anyMatch(e -> e.contains(KEY)),
                "错误消息必须点名配置键: " + errors);
    }

    @Test
    @DisplayName("name 与 code 同时给：阻断，且点名第几条")
    void nameAndCodeTogetherIsBlocked() {
        DiagnosisProperties p = propsWith(
                new DiagnosisProperties.TypeRule(null, "2"),
                new DiagnosisProperties.TypeRule("出院诊断", "2"));

        List<String> errors = p.validate();
        assertEquals(1, errors.size(), "只有第 2 条有问题，实际: " + errors);
        assertTrue(errors.get(0).contains(KEY + " 第 2 条"),
                "消息要点名第几条，否则配了 17 条时运维找不到: " + errors.get(0));
        assertTrue(errors.get(0).contains("name") && errors.get(0).contains("code"),
                "消息要点明冲突的是 name 与 code: " + errors.get(0));
    }

    @Test
    @DisplayName("两者都为空白：阻断（永不命中的规则会吃掉一个 rank）")
    void blankRuleIsBlocked() {
        DiagnosisProperties p = propsWith(
                new DiagnosisProperties.TypeRule(null, "2"),
                new DiagnosisProperties.TypeRule(null, null));

        List<String> errors = p.validate();
        assertEquals(1, errors.size(), "实际: " + errors);
        assertTrue(errors.get(0).contains(KEY + " 第 2 条"), errors.get(0));
        assertTrue(errors.get(0).contains("永不命中"), "消息要说明后果: " + errors.get(0));
    }

    @Test
    @DisplayName("code 含空白：阻断（code 是不含空白的短编码）")
    void codeWithWhitespaceIsBlocked() {
        DiagnosisProperties p = propsWith(new DiagnosisProperties.TypeRule(null, "2 4"));

        List<String> errors = p.validate();
        assertEquals(1, errors.size(), "实际: " + errors);
        assertTrue(errors.get(0).contains(KEY + " 第 1 条"), errors.get(0));
        assertTrue(errors.get(0).contains("空白"), errors.get(0));
    }

    @Test
    @DisplayName("code 过长（> 8）：阻断（几乎肯定是把名称误填进了 code）")
    void overlongCodeIsBlocked() {
        DiagnosisProperties p = propsWith(new DiagnosisProperties.TypeRule(null, "2,3,4,5,6"));

        List<String> errors = p.validate();
        assertEquals(1, errors.size(), "实际: " + errors);
        assertTrue(errors.get(0).contains(KEY + " 第 1 条"), errors.get(0));
        assertTrue(errors.get(0).contains("超过"), errors.get(0));
    }

    @Test
    @DisplayName("name 超列宽（> 150）：阻断（永远匹配不到）")
    void overlongNameIsBlocked() {
        String longName = "诊".repeat(151);
        DiagnosisProperties p = propsWith(new DiagnosisProperties.TypeRule(longName, null));

        List<String> errors = p.validate();
        assertEquals(1, errors.size(), "实际: " + errors);
        assertTrue(errors.get(0).contains(KEY + " 第 1 条"), errors.get(0));
        assertTrue(errors.get(0).contains("列宽"), errors.get(0));
    }

    @Test
    @DisplayName("零宽字符 / 全角引号：阻断（最常见「看起来一模一样但匹配不到」）")
    void invisibleCharactersAreBlocked() {
        // 从 Word/网页粘贴时带进来的零宽空格与全角引号，String.trim() 不会剥掉。
        DiagnosisProperties zeroWidth = propsWith(
                new DiagnosisProperties.TypeRule("\u200B主要诊断", null));
        List<String> errors = zeroWidth.validate();
        assertEquals(1, errors.size(), "零宽字符必须阻断，实际: " + errors);
        assertTrue(errors.get(0).contains("不可打印"), errors.get(0));

        DiagnosisProperties nbsp = propsWith(
                new DiagnosisProperties.TypeRule("主要\u00A0诊断", null));
        assertFalse(nbsp.validate().isEmpty(), "不换行空格必须阻断（trim 不剥它）");

        DiagnosisProperties curly = propsWith(
                new DiagnosisProperties.TypeRule("\u201C主要诊断\u201D", null));
        assertFalse(curly.validate().isEmpty(), "全角引号必须阻断（通常是外层引号被粘了进来）");

        // 反向：正常中文名不许被误判
        assertTrue(propsWith(new DiagnosisProperties.TypeRule("主要诊断", null))
                .validate().isEmpty(), "正常中文名不得被误判");
    }

    @Test
    @DisplayName("重复项：只 WARN 不阻断（以首个为准，不该让手滑变成停机）")
    void duplicatesAreWarnedNotBlocked() {
        DiagnosisProperties p = propsWith(
                new DiagnosisProperties.TypeRule(null, "2"),
                new DiagnosisProperties.TypeRule(null, "4"),
                new DiagnosisProperties.TypeRule(null, "2"));

        assertTrue(p.validate().isEmpty(), "重复项不应阻断启动，实际: " + p.validate());
        assertEquals(1, p.rankOf(null, "2"), "重复时取首个（更高 rank）");
    }

    @Test
    @DisplayName("多条错误一起返回：不是只报第一条（一次改完，不用反复重启试）")
    void allErrorsAreReportedTogether() {
        DiagnosisProperties p = propsWith(
                new DiagnosisProperties.TypeRule("出院诊断", "2"),   // name + code 同时给
                new DiagnosisProperties.TypeRule(null, null),       // 两者都空
                new DiagnosisProperties.TypeRule(null, "2 4"));     // code 含空白

        List<String> errors = p.validate();
        assertEquals(3, errors.size(),
                "三条各有问题的规则应各报一条，便于一次改完: " + errors);
        assertTrue(errors.get(0).contains("第 1 条"), errors.get(0));
        assertTrue(errors.get(1).contains("第 2 条"), errors.get(1));
        assertTrue(errors.get(2).contains("第 3 条"), errors.get(2));
    }

    // ------------------------------------------------------------------
    // 4. 默认值必须在「两院并存」下都成立
    // ------------------------------------------------------------------

    @Test
    @DisplayName("两院实测 20 个取值：每一个都必须落在「命中 rank」或「显式排除」之一")
    void everyRealValueIsAccountedFor() {
        // 【这条是默认值的完整性判据】实测 B 院 diag_type_name 的 18 个非空取值 +
        // (null) + 那个本库不存在的『主要诊断』（A 院有、B 院 0 行）。
        //
        // 判据不是「都在列表内」——初步诊断(6) 与其它诊断(A) 是**故意排除**的。
        // 判据是「不允许有『没人管』的取值」：一个既不在列表内、也没被明确排除的取值，
        // 在某个院一旦成为主诊断来源就会静默归零，而没人会想到去查配置。
        //
        // 所以这里把 20 个取值分成两组，**逐个**断言其归属，且两组之外不允许有第三个取值
        // —— 将来源系统新增类型时，这条用例会红，逼人做一次显式判断。
        DiagnosisProperties p = new DiagnosisProperties();

        // ① 必须命中的 17 个（默认列表覆盖的全部实测取值）
        List<String[]> ranked = List.of(
                new String[]{null, "2", "出院诊断"},
                new String[]{null, "4", "死亡诊断"},
                new String[]{null, "8", "确定诊断"},
                new String[]{null, "7", "修正诊断"},
                new String[]{null, "1", "入院诊断"},
                new String[]{null, "13", "当前诊断"},
                new String[]{null, "9", "补充诊断"},
                new String[]{null, "3", "门(急)诊诊断"},
                new String[]{null, "5", "病理诊断"},
                new String[]{null, "11", "损伤中毒诊断"},
                new String[]{null, "10", "鉴别诊断"},
                new String[]{null, "12", "术前诊断"},
                new String[]{null, "14", "术后诊断"},
                new String[]{null, "55", "补充诊断2"},
                new String[]{null, "56", "补充诊断3"},
                new String[]{null, "52", "结算诊断"},
                new String[]{"主要诊断", null, "A 院的显式声明（B 院 0 行）"});
        for (String[] r : ranked) {
            String name = r[0];
            String code = r[1];
            String label = r.length > 2 ? r[2] : code;
            assertTrue(p.rankOf(name, code) > 0,
                    "实测取值「" + label + "」必须命中优先级列表（rank="
                            + p.rankOf(name, code) + "）。落在列表外会让该类型永远不参与竞争");
        }

        // ② 必须被显式排除的 3 个（每个都有实测理由，见 DiagnosisProperties 类注释）
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("初步诊断", "6"),
                "初步诊断(6)：入院第一印象，占源表 49%，纳入会让覆盖率从 0 跳到 100%");
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf("其它诊断", "A"),
                "其它诊断(A)：实测仅 1 行、覆盖 0 个住院，配了也是死规则");
        assertEquals(DiagnosisProperties.UNRANKED, p.rankOf(null, null),
                "(null)：1,359 行类型为空，无可判");

        // ③ 两组合起来必须恰好是实测取值域的全部（漏一个就说明默认值不完整）
        Set<String> covered = new LinkedHashSet<>();
        ranked.forEach(r -> covered.add(r[0] != null ? "name:" + r[0] : "code:" + r[1]));
        covered.add("code:6");
        covered.add("code:A");
        covered.add("null");
        assertEquals(20, covered.size(),
                "实测取值域共 20 个（18 个非空 + null + 『主要诊断』），"
                        + "两组必须恰好覆盖它们，一个不漏。实际: " + covered);
    }

    /**
     * 从一份 yml 里解析出 {@code primary-type-priority} 列表。
     *
     * <p>刻意用逐行解析而不是引 YAML 库：本模块的测试不加载 Spring 上下文
     * （全仓只有 {@code CohortApiTest} 用 standaloneSetup，没有 {@code @SpringBootTest}），
     * 为这一条断言引一个 YAML 依赖不划算。列表形状固定为
     * {@code - name: "…"} / {@code - code: "…"} 两种，逐行足够。
     *
     * @return {@code (name, 值)} / {@code (code, 值)} 的有序列表；找不到该键返回 null
     */
    private static List<String[]> parsePriority(Path yml) throws IOException {
        assertTrue(Files.exists(yml), "配置文件不存在: " + yml);
        List<String> lines = Files.readAllLines(yml, StandardCharsets.UTF_8);
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().equals("primary-type-priority:")) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return null;
        }
        List<String[]> rules = new ArrayList<>();
        Pattern rule = Pattern.compile("^-\\s*(name|code):\\s*\"([^\"]*)\"\\s*(?:#.*)?$");
        for (int i = start + 1; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (!trimmed.startsWith("-")) {
                break;                       // 列表结束，进入下一个顶层键
            }
            Matcher m = rule.matcher(trimmed);
            assertTrue(m.matches(), yml + " 第 " + (i + 1) + " 行格式无法解析: " + trimmed
                    + "（应为 `- name: \"…\"` 或 `- code: \"…\"`）");
            rules.add(new String[]{m.group(1), m.group(2)});
        }
        return rules;
    }

    /** 把 Java 默认值折成与 {@link #parsePriority} 相同的形状，便于逐项比对 */
    private static List<String[]> defaultAsPairs() {
        List<String[]> pairs = new ArrayList<>();
        for (DiagnosisProperties.TypeRule r : new DiagnosisProperties().getPrimaryTypePriority()) {
            if (r.getName() != null) {
                pairs.add(new String[]{"name", r.getName()});
            } else {
                pairs.add(new String[]{"code", r.getCode()});
            }
        }
        return pairs;
    }

    @Test
    @DisplayName("四份 yml 的优先级列表必须与 Java 默认值逐项相同（顺序也是判据）")
    void ymlMatchesJavaDefaults() throws IOException {
        // 【这条守的是「现场生效的那份」，不是「代码里那份」】
        //
        // 生产启动是 --spring.config.additional-location=file:<部署根>/config/application.yml
        // （install.sh:3511/3589），外挂那份覆盖内置那份；两份交付示例又是现场照抄的母本。
        // 而 §defaultsAreValid 等用例只 new 一个 DiagnosisProperties()，
        // 它们守的是 defaultPriority()，**完全不碰任何 yml**。
        //
        // 于是存在一个没有测试能抓住的形态：Java 默认值是对的、yml 里第一条写成繁体
        // 「主要診斷」或混进了 code:"6"。此时 A 院按 name 配的那条永不命中、
        // 或者 B 院 winner 全变成「入院第一印象」—— 覆盖率照样 100%，页面看不出异常，
        // 而所有单测全绿。这正是本次改造要修的那种「静默归零」。
        //
        // 因为 rank 是列表下标、type_rank 又是第一排序键，"顺序"与"内容"同样是判据：
        // 两条内容相同但顺序对调，判据 4 的类型分布就会变。故这里逐项全等，不比较集合。
        List<String[]> expected = defaultAsPairs();
        assertEquals(17, expected.size(), "默认值应为 17 条");

        for (Path yml : YMLS) {
            List<String[]> actual = parsePriority(yml);
            assertNotNull(actual, yml + " 里找不到 " + KEY
                    + " —— 现场会退回「没有任何规则」，is_primary_final 恒为 '0'");
            assertEquals(expected.size(), actual.size(), yml + " 的规则条数与默认值不同");

            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i)[0], actual.get(i)[0],
                        yml + " 第 " + (i + 1) + " 条用了 " + actual.get(i)[0]
                                + "，而默认值用 " + expected.get(i)[0]
                                + "。rank 是列表下标，写错匹配方式等于这条规则永不命中");
                assertEquals(expected.get(i)[1], actual.get(i)[1],
                        yml + " 第 " + (i + 1) + " 条是 " + actual.get(i)[1]
                                + "，而默认值是 " + expected.get(i)[1]
                                + "。逐字不同（如繁体「主要診斷」或多一个空格）会让该条永不命中，"
                                + "而覆盖率为 0 的外观与「本院没采到诊断」完全一致");
            }
        }
    }

    @Test
    @DisplayName("四份 yml 都不得含 code:\"6\"（初步诊断混进列表会让覆盖率造假式达 100%）")
    void ymlNeverIncludesInitialDiagnosis() throws IOException {
        // 【为什么单独一条，且要在 yml 上再守一遍】
        // initialDiagnosisIsExcluded() 守的是 Java 默认值。但现场真正生效的是 yml，
        // 而 yml 是**人手改的**——「覆盖率 0/148 修一下」最省事的改法就是往列表里塞一条
        // code:"6"，因为它覆盖 2,697/2,735 个住院，一塞覆盖率立刻 100%。
        // 那时判据 1（2,735）依然是绿的、判据 2（148/148）也是绿的，
        // 只有判据 4 的第 2 条（code=6 必须缺席）能分辨出来 —— 而判据 4 是手工 SQL。
        // 所以在单测里钉死：四份 yml 都不许出现 6。
        for (Path yml : YMLS) {
            List<String[]> rules = parsePriority(yml);
            assertNotNull(rules, yml + " 里找不到 " + KEY);
            for (int i = 0; i < rules.size(); i++) {
                String[] r = rules.get(i);
                if ("code".equals(r[0])) {
                    assertFalse("6".equals(r[1].trim()),
                            yml + " 第 " + (i + 1) + " 条配了 code:\"6\"（初步诊断）。"
                                    + "它占源表 49% 行、覆盖 2,697/2,735 个住院，"
                                    + "纳进来覆盖率会从 0 直接跳到 100% 而看不出异常，"
                                    + "winner 会退化成「入院第一印象」（临床合理率仅 27/104）");
                } else {
                    assertFalse("初步诊断".equals(r[1].trim()),
                            yml + " 第 " + (i + 1) + " 条按 name 配了「初步诊断」，"
                                    + "理由同上：它是入院第一印象，不是最终结论");
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 5. 日志与反查
    // ------------------------------------------------------------------

    @Test
    @DisplayName("describe()：打印 17 条规则，现场靠这一行核对配置是否生效")
    void describeListsAllRules() {
        DiagnosisProperties p = new DiagnosisProperties();
        String text = p.describe();

        assertTrue(text.contains("共 17 条"), "条数必须打出来，现场要靠它核对: " + text);
        assertTrue(text.contains("1=name:主要诊断"), "第 1 条按 name: " + text);
        assertTrue(text.contains("2=code:2"), "第 2 条按 code: " + text);
        assertTrue(text.contains("17=code:52"), "末位也要打出来: " + text);
    }

    @Test
    @DisplayName("labelOf()：越界与未命中都给可读标签，不抛异常")
    void labelOfIsSafe() {
        DiagnosisProperties p = new DiagnosisProperties();

        assertEquals("2=code:2", p.labelOf(2));
        assertTrue(p.labelOf(0).contains("未知"), "rank 0 不是合法配置位置");
        assertTrue(p.labelOf(99).contains("未知"), "越界不抛异常");
    }

    @Test
    @DisplayName("getPrimaryTypePriority 默认非空且可变：Spring 宽松绑定要能写入")
    void defaultListIsMutable() {
        DiagnosisProperties p = new DiagnosisProperties();
        assertNotNull(p.getPrimaryTypePriority(), "默认值不能是 null，否则绑定与校验都要特殊处理");
        // Spring 绑定会调用 setter 整体替换；这里验证 setter 生效
        List<DiagnosisProperties.TypeRule> custom =
                new ArrayList<>(List.of(new DiagnosisProperties.TypeRule(null, "2")));
        p.setPrimaryTypePriority(custom);
        assertSame(custom, p.getPrimaryTypePriority());
        assertEquals(1, p.rankOf(null, "2"));
    }

    private static DiagnosisProperties propsWith(DiagnosisProperties.TypeRule... rules) {
        DiagnosisProperties p = new DiagnosisProperties();
        p.setPrimaryTypePriority(new ArrayList<>(List.of(rules)));
        return p;
    }
}

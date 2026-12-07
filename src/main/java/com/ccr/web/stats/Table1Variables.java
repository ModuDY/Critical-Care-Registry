package com.ccr.web.stats;

import com.ccr.derived.SofaItemCodes;
import com.ccr.derived.VentilationParams;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Table 1 的变量注册表：声明「基线表里有哪些行、每行怎么取数」。
 *
 * <p><b>为什么要有这张表，而不是在 SQL 里写死一批列。</b>
 * Table 1 的行集在不同课题里不同（ARDS 课题看氧合指数，脓毒症课题看乳酸），
 * 写死意味着每来一个课题就要改服务代码。而声明式的收益是确定的：
 * 新增一行只需在这里加一条，取数、格式、检验、SMD 全部自动跟随。
 *
 * <p>这与 {@link com.ccr.web.cohort.MetricRegistry} 的分工：
 * MetricRegistry 管「能筛选什么」，本类管「能展示什么」。
 * 两者刻意分开——筛选条件必须可编译成 WHERE（有 floor/ceil 与取值域），
 * 而展示变量可以是一个派生表达式（如 BMI），不必可筛选。
 * 合并成一张表会让「可展示」与「可筛选」两个能力互相牵制。
 *
 * <p><b>变量类型决定三件事，因此必须显式声明而不是从数据推断：</b>
 * <ol>
 *   <li>描述方式：连续 → mean±SD 或 median[IQR]；分类 → n(%)</li>
 *   <li>检验方法：连续 → t 或 U；分类 → 卡方或 Fisher</li>
 *   <li>缺失处理：连续变量缺失率要显示，分类变量缺失要单列一行</li>
 * </ol>
 * 从数据推断类型看似省事，但「KDIGO 分期」是连续的整数、
 * 「结局」是分类字符串——一旦某次查询恰好只有一类值，
 * 推断就会把分类变量当连续的算，而这种错误在报表上看不出来。
 *
 * <p><b>本类的 {@code note} 是用户可见文案，其中不得出现实测例数。</b>
 * 派生层按批次累积、每次重装都会改变可用样本（实测同一份 SOFA 口径
 * 在三个批次上的可用例数分别是 145 / 38 / 38），而文案是静态字符串——
 * 写进去的数字在下一次装载后必然与接口返回的 {@code n} 矛盾，
 * 且矛盾出现在<b>同一次响应里</b>：读者看到「实测 145 例」而表格只有 38 例。
 * 故文案只写口径，例数由 {@link Table1Service} 在运行时统计后附加。
 * 同理，代码注释里可以记历史实测值（作为设计与取舍的依据），
 * 但复制进 {@code note} 就违反了本条。
 */
public final class Table1Variables {

    /** 变量类型 */
    public enum Kind {
        /** 连续数值，可用均值/中位数描述 */
        CONTINUOUS,
        /** 分类（字符串或有限枚举），用 n(%) 描述 */
        CATEGORICAL,
        /** 二分类（是/否），单独一类以便用比例算 SMD */
        BINARY
    }

    /**
     * 一个 Table 1 变量。
     *
     * @param key        稳定标识（前端与导出用它对齐，不随 label 变）
     * @param label      中文展示名
     * @param kind       类型，决定描述与检验
     * @param sql        取数表达式（在源表或派生层子查询上可用，不含别名前缀）
     * @param unit       单位（"岁" / "天" / ""）
     * @param integer    连续变量是否只能取整数（影响正态判据）
     * @param note       口径说明（写进报表脚注，解释这个数字怎么来的）
     * @param group      报表分组（"人口学" / "入科情况" / "评分" / "结局"）
     * @param valueLabels 数据库原值 → 报表标签的映射；空 Map 表示原值即可读
     * @param descriptiveOnly 仅作描述、不做组间检验。
     *        <b>用于「数据质量指标」而不是「临床特征」的变量</b>——
     *        {@code sofaMissing}（六项里缺几项）就属于这类：它对两组做 t 检验
     *        会得到 p<0.001，但那个 p 的含义是「两组的测量强度不同」，
     *        不是「病人不同」。放在表上而未加说明，等于宣称一个不存在的发现。
     */
    public record Variable(
            String key,
            String label,
            Kind kind,
            String sql,
            String unit,
            boolean integer,
            String note,
            String group,
            Map<String, String> valueLabels,
            boolean descriptiveOnly
    ) {
        public Variable {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("变量 key 不能为空");
            }
            if (label == null || label.isBlank()) {
                throw new IllegalArgumentException("变量 " + key + " 缺少 label");
            }
            if (sql == null || sql.isBlank()) {
                throw new IllegalArgumentException("变量 " + key + " 缺少取数表达式");
            }
            unit = unit == null ? "" : unit;
            note = note == null ? "" : note;
            group = group == null ? "其他" : group;
            valueLabels = valueLabels == null ? Map.of() : orderedCopy(valueLabels);
        }

        /**
         * 保序复制。
         *
         * <p><b>{@code Map.copyOf} 不能用在这里。</b>它对「是否保序」
         * 没有任何承诺——实测传入 {@code LinkedHashMap} 后，
         * {@code values()} 给出的顺序是「死亡 → 存活」，与声明顺序相反，
         * 于是分组列标题变成「死亡 | 存活」。而这个错误不抛异常、
         * 不改任何数字，只是把列顺序换了一下，肉眼很容易接受。
         *
         * <p>用 {@code LinkedHashMap} 复制后包成不可修改视图，
         * 既保住插入顺序，也保住不可变性。
         */
        private static Map<String, String> orderedCopy(Map<String, String> src) {
            return java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(src));
        }

        /** 简化构造：无取值映射、可做检验 */
        public Variable(String key, String label, Kind kind, String sql,
                        String unit, boolean integer, String note, String group) {
            this(key, label, kind, sql, unit, integer, note, group, Map.of(), false);
        }

        /** 简化构造：有取值映射、可做检验 */
        public Variable(String key, String label, Kind kind, String sql,
                        String unit, boolean integer, String note, String group,
                        Map<String, String> valueLabels) {
            this(key, label, kind, sql, unit, integer, note, group, valueLabels, false);
        }

        /** 仅描述、不做检验的变量（数据质量指标） */
        public static Variable descriptive(String key, String label, Kind kind, String sql,
                                           String unit, boolean integer, String note,
                                           String group) {
            return new Variable(key, label, kind, sql, unit, integer, note, group,
                    Map.of(), true);
        }

        /**
         * 把数据库原值翻译成报表标签。
         *
         * <p><b>二分类变量必须映射。</b>库里存的是 {@code 0/1}，
         * 直接显示成「6623 (100.0%)」时读者不知道 0 代表「否」还是「是」，
         * 也不知道这行说的到底是哪个状态。而真实库的 {@code is_planned}
         * 全表都是 0——若不做映射，表上会出现「6623 (100.0%)」一个孤立数字，
         * 读者完全无法判断是「计划入科」还是「非计划入科」。
         *
         * <p>未登记映射时回退为原值，不让变量因为缺映射而消失。
         */
        public String displayLabel(String raw) {
            return valueLabels.getOrDefault(raw, raw);
        }

        /**
         * 该变量的类别显示顺序（已翻译），用于固定类别行序。
         *
         * <p><b>为什么类别顺序要声明，而不是让描述统计按标签排序。</b>
         * 映射成中文后按自然序排，「存活」与「死亡」的先后取决于
         * <b>Unicode 码点</b>（存 E5 AD 98 / 死 E6 AD BB → 存活在前），
         * 而「是/否」则可能反过来。换个字段、换个语言就变一次顺序，
         * 读者看到的两版报表行序不同，会以为数据结构变了。
         * 而临床报表的惯例是固定的：<b>「否/未发生」在前，「是/发生」在后</b>，
         * 结局类指标把「死亡」放在最后。
         *
         * <p>有映射时按 {@code valueLabels} 的<b>声明顺序</b>返回，
         * 保证与库值 0 → 1 一一对应；无映射时返回空列表，
         * 调用方回退到「按标签自然序」。
         */
        public List<String> orderedDisplayLabels() {
            if (valueLabels.isEmpty()) {
                return List.of();
            }
            return List.copyOf(valueLabels.values());
        }
    }

    /**
     * 构造<b>有序</b>的取值映射。
     *
     * <p><b>不能直接用 {@code Map.of}。</b>{@code Map.of} 返回的是
     * {@code ImmutableCollections$MapN}，其<b>迭代顺序在规范上是未定义的</b>
     * （实现里按哈希桶分布，且刻意在每次 JVM 启动时打乱以暴露依赖顺序的代码）。
     * 用它存「0=存活 / 1=死亡」，{@link Variable#orderedDisplayLabels()}
     * 返回的类别顺序每次启动都可能不同，报表行序随之漂移——
     * 而这种漂移不会报错，只能靠肉眼比对历史导出才发现。
     *
     * @param pairs 交替的「原值, 标签」，顺序即报表顺序
     */
    static Map<String, String> orderedPairs(String... pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException(
                    "orderedPairs 需要成对的「原值, 标签」，实际传入 " + pairs.length + " 个");
        }
        Map<String, String> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return m;
    }

    /** 二分类报表统一用「否 → 是」；无源记录仍由 SQL 返回 NULL，不在这里补 0。 */
    private static Map<String, String> yesNo() {
        return orderedPairs("0", "否", "1", "是");
    }

    private static Variable binary(String key, String label, String sql,
                                   String note, String group) {
        return new Variable(key, label, Kind.BINARY, sql, "", false,
                note, group, yesNo());
    }

    /**
     * 住院级诊断文本标志：命中为 1；有诊断但未命中为 0；一行诊断都没有为 NULL。
     *
     * <p>聚合子查询没有 GROUP BY，因此空输入也会返回一行，MAX 为 NULL。
     * 这一性质正是「无记录 ≠ 否」的实现依据。诊断按 encounter_id 关联，
     * 不按 stay_id：后者只覆盖少量停留，且会把出院诊断和他科会诊错误丢掉。
     */
    private static String diagnosisFlag(String... keywords) {
        return diagnosisFlagExcluding(null, keywords);
    }

    /** 同上，但可排除一类明确不该算作目标的文本（如「癌前病变」不是恶性肿瘤）。 */
    private static String diagnosisFlagExcluding(String exclusion, String... keywords) {
        String condition = likeAny("dg.diag_name", keywords);
        if (exclusion != null) {
            condition = "(" + condition + " AND dg.diag_name NOT LIKE '%" + exclusion + "%')";
        }
        return "(SELECT MAX(CASE WHEN " + condition
                + " THEN 1 ELSE 0 END) FROM {db}.fact_diagnosis dg"
                + " WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0')";
    }

    private static String diagnosisNote(String... keywords) {
        return "本次住院全部诊断名称命中关键词「" + String.join(" / ", keywords)
                + "」为是；有诊断记录但未命中为否；无任何诊断记录为缺失。"
                + "属诊断文本识别，不等同于既往史确认，「否」也不等于临床排除";
    }

    private static String likeAny(String column, String... keywords) {
        if (keywords.length == 0) {
            throw new IllegalArgumentException("诊断/治疗关键词不能为空");
        }
        List<String> likes = new java.util.ArrayList<>(keywords.length);
        for (String keyword : keywords) {
            if (keyword == null || keyword.isBlank() || keyword.contains("'")) {
                throw new IllegalArgumentException("关键词为空或含非法引号");
            }
            likes.add(column + " LIKE '%" + keyword + "%'");
        }
        return "(" + String.join(" OR ", likes) + ")";
    }

    /** 血管活性药只判「有执行记录」，不在查询层推算剂量当量。 */
    private static String vasoactiveFlag() {
        return "(SELECT MAX(CASE WHEN " + likeAny("m.drug_name",
                "去甲肾上腺素", "肾上腺素", "多巴胺", "多巴酚丁胺", "间羟胺",
                "血管加压素", "垂体后叶素")
                + " THEN 1 ELSE 0 END) FROM {db}.fact_medication m"
                + " WHERE m.stay_id = s.id AND m.del_flag = '0')";
    }

    /**
     * 机械通气按既有 VentilationParams.Snapshot 判据：PEEP 或 FiO2 设定值有值。
     * 数值 0 也算有记录；item_value 为 NULL 不算。无任何观察记录时 MAX 返回 NULL。
     */
    private static String ventilationFlag() {
        return "(SELECT MAX(CASE WHEN i.item_code IN ('" + VentilationParams.PEEP
                + "', '" + VentilationParams.FIO2_SET + "')"
                + " AND f.item_value IS NOT NULL THEN 1 ELSE 0 END)"
                + " FROM {db}.fact_observation f"
                + " JOIN {db}.dim_item i ON i.id = f.item_id"
                + " WHERE f.stay_id = s.id AND f.del_flag = '0')";
    }

    /** 入 ICU 后 24h 内、且不晚于出科的血气乳酸最大值；{in24h} 由服务层按方言展开。 */
    private static String lactate24hSql() {
        List<String> codes = SofaItemCodes.LACTATE_CODES.stream()
                .map(c -> "'" + c + "'").toList();
        return "(SELECT MAX(f.item_value) FROM {db}.fact_bloodgas f"
                + " JOIN {db}.dim_item i ON i.id = f.item_id"
                + " WHERE f.stay_id = s.id AND f.del_flag = '0'"
                + " AND i.item_code IN (" + String.join(",", codes) + ")"
                + " AND f.item_value IS NOT NULL"
                + " AND f.item_time >= s.in_depart_time AND f.item_time < {in24h}"
                + " AND (s.out_depart_time IS NULL OR f.item_time <= s.out_depart_time))";
    }

    /**
     * 感染部位：按住院级诊断文本归类，同一次住院命中多个部位时返回 multiple。
     * 无诊断行返回 NULL；有诊断但无感染词返回 none_recorded；有感染但未指明
     * 部位返回 other。脓毒症本身不推断为血流感染，只有明确血流/菌血症等词才归类。
     */
    private static String infectionSiteSql() {
        String pulmonary = likeAny("dg.diag_name", "肺炎", "肺部感染", "肺感染",
                "呼吸道感染", "肺脓肿", "支气管扩张伴感染");
        String urinary = likeAny("dg.diag_name", "尿路感染", "泌尿道感染",
                "泌尿系感染", "泌尿系统感染", "肾盂肾炎", "膀胱炎", "尿道炎", "尿管相关感染");
        String abdominal = likeAny("dg.diag_name", "腹腔感染", "腹部感染", "腹膜炎",
                "胆囊炎", "胆管炎", "肝脓肿", "腹腔脓肿", "肠源性感染", "阑尾炎",
                "憩室炎", "盆腔感染", "盆腔炎");
        String bloodstream = likeAny("dg.diag_name", "血流感染", "菌血症", "败血症",
                "脓毒血症", "感染性心内膜炎");
        String skin = likeAny("dg.diag_name", "皮肤感染", "软组织感染", "蜂窝织炎",
                "蜂窝组织炎", "创面感染", "伤口感染", "压疮感染", "褥疮感染");
        String cns = likeAny("dg.diag_name", "脑膜炎", "脑炎", "颅内感染", "脑脓肿", "脑室炎");
        String anyInfection = likeAny("dg.diag_name", "感染", "脓毒症", "肺炎", "败血症",
                "菌血症", "脑膜炎", "脑炎", "肾盂肾炎", "膀胱炎", "尿道炎", "蜂窝织炎",
                "蜂窝组织炎", "脓肿", "腹膜炎", "阑尾炎", "憩室炎");
        String siteCase = "CASE WHEN " + pulmonary + " THEN 'pulmonary'"
                + " WHEN " + urinary + " THEN 'urinary'"
                + " WHEN " + abdominal + " THEN 'abdominal'"
                + " WHEN " + bloodstream + " THEN 'bloodstream'"
                + " WHEN " + skin + " THEN 'skin'"
                + " WHEN " + cns + " THEN 'cns' ELSE NULL END";
        return "(SELECT CASE WHEN COUNT(*) = 0 THEN NULL"
                + " WHEN COUNT(DISTINCT " + siteCase + ") > 1 THEN 'multiple'"
                + " WHEN MAX(CASE WHEN " + pulmonary + " THEN 1 ELSE 0 END) = 1 THEN 'pulmonary'"
                + " WHEN MAX(CASE WHEN " + urinary + " THEN 1 ELSE 0 END) = 1 THEN 'urinary'"
                + " WHEN MAX(CASE WHEN " + abdominal + " THEN 1 ELSE 0 END) = 1 THEN 'abdominal'"
                + " WHEN MAX(CASE WHEN " + bloodstream + " THEN 1 ELSE 0 END) = 1 THEN 'bloodstream'"
                + " WHEN MAX(CASE WHEN " + skin + " THEN 1 ELSE 0 END) = 1 THEN 'skin'"
                + " WHEN MAX(CASE WHEN " + cns + " THEN 1 ELSE 0 END) = 1 THEN 'cns'"
                + " WHEN MAX(CASE WHEN " + anyInfection + " THEN 1 ELSE 0 END) = 1 THEN 'other'"
                + " ELSE 'none_recorded' END"
                + " FROM {db}.fact_diagnosis dg"
                + " WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0')";
    }

    /**
     * 本期已落地的基线变量。
     *
     * <p><b>每一行都必须能在真实库上取到值，且来源已核实。</b>
     * 不预先登记「计划中」的变量：注册表里出现一个恒为 NULL 的行，
     * 会让 Table 1 出现一整行破折号，读者会以为「这些病人恰好都没测」，
     * 而真相是「我们还没接这个字段」——两者在方法学上完全不同。
     *
     * <p><b>已刻意排除的变量与本轮缺口（写在这里而不是悄悄省略）：</b>
     * <ul>
     *   <li><b>入科来源（{@code admission_source}）</b>：本轮已从注册表移除。
     *       实测该列在 6,623 行停留上<b>全部为 NULL</b>（{@code null_cnt=6623}）。
     *       保留它会让 Table 1 出现一整行破折号——读者看到的是「这些病人恰好
     *       都没记录来源」，而真相是「这个字段从未被接入」。两者在方法学上完全
     *       不同：前者是数据缺失，后者是能力缺失，报表却长得一模一样。
     *       等源系统把 {@code admission_source} 搬进 {@code dim_stay} 后再加回来。</li>
     *   <li><b>BMI</b>：需要身高体重。{@code dim_patient} 无身高列，
     *       {@code stg_patient_info} 未搬运，源 {@code patient_info.height}
     *       实测覆盖率极低。不放。</li>
     *   <li><b>液体平衡过负荷百分比</b>：{@code derived_fluid} 已有
     *       {@code net_72h_ml}，但 {@code overload_percent} 因体重缺失
     *       全表为 NULL。只放绝对量，不放百分比——放一个全 NULL 的列
     *       等于在表里写「不知道」而不解释。</li>
     *   <li><b>血管活性药当量、具体通气参数</b>：派生层未产出，不放。
     *       本轮只新增「是否使用血管活性药」与「是否有呼吸机参数记录」两个标志，
     *       不把它们冒充为剂量、通气时长或参数明细。</li>
     *   <li><b>合并症、感染部位</b>：本轮已从 {@code fact_diagnosis} 的住院级
     *       诊断名称补入。它们是<b>诊断文本归类</b>，不是结构化既往史或微生物学
     *       判定；无诊断记录者保持缺失，有记录但未命中者才显示「否/未见」。</li>
     *   <li><b>计划入科（{@code is_planned}）</b>：本轮从注册表移除。它不是「全部非计划」，
     *       而是<b>该列从未被写过</b>——{@code CoreDimLoader} 的 {@code dim_stay} INSERT
     *       自始至终没有这一列，6,623 行取到的全是 DDL 的 {@code DEFAULT '0'}。
     *       于是表上出现「非计划 3849 (100.0%)」这种一行一类别、SMD 恒为 0.000 的
     *       「发现」，读者会当成「本院 ICU 全部非计划入科」这一队列特征。
     *       更根本的问题是<b>「否」与「未接入」被压成了同一个值</b>：只要默认值还是 0，
     *       任何一次装机都会重新长出这条假数据。故除移除本行外，还把该列与时同样
     *       从未写入的 {@code is_readmit_48h} 的默认值改成 NULL、存量 0 置空
     *       （{@code deploy/sql/mysql/024_stay_flags_unknown.sql}），让「未知」可辨。
     *       等装载补上这两列后再加回来。</li>
     *   <li><b>72h 液体净平衡（{@code derived_fluid.net_72h_ml}）</b>：本轮移除。
     *       算法与派生表都没问题，问题在<b>入量侧缺主项</b>：{@code io} 模块里根本没有
     *       静脉输液类项目（0.9%NS、葡萄糖、血浆、红细胞在暂存层一条都没有），
     *       入量只剩口服/鼻饲/冲洗这类小体积记录。出量侧是完整的，
     *       于是净平衡系统性地朝负方向偏：非空的 5,865 例<b>无一为正</b>，
     *       72h 平均入量约 1.0 L、平均出量约 8.3 L，缺口恰好接近 2 L/日 的输液量。
     *       这一列若进表，读者会得出「全队列零正平衡」这种临床上不成立的结论，
     *       且从数字本身看不出是缺项。待入量源补齐（或改从医嘱执行侧取输液量）后重启。</li>
     *   <li><b>APACHE II 评分</b>：本轮从注册表移除，但<b>理由与前几项都不同</b>。
     *       它不是全 NULL，也不是能力缺失，而是<b>完整度根本上不去</b>：
     *       实测 6,623 例中最高完整度仅 8/14（217 例），14 项齐全 0 例；
     *       缺 13 项的 3,294 例其 total 均值 4.41、最大 6，实际只剩年龄分。
     *       由于总分是「已知项之和」，各档「已知项」不同（缺 10 项那 2,903 例
     *       内部还有 2 种不同组合），任一子集都不是可解释的 APACHE II。
     *       明细与决策依据见 BUILTIN 中该项原位置的长注释。</li>
     * </ul>
     *
     * <p><b>与上面相反，{@code ward_name} 虽然有 62.8% 的空值，仍然保留。</b>
     * 它的问题是「部分缺失」而不是「全部缺失」：2,466 行有真实病区
     * （1-3B 1111 / A-4 960 / 1-2B 394 / 1-15B 1），其余 4,157 行为空串。
     * 空串会被 {@link Descriptive#describeCategorical} 计入缺失并给出缺失率，
     * 读者能看见「这一行只覆盖 37% 的病人」——这正是缺失率该起的作用。
     * 全 NULL 与部分缺失的处置差别，就在这里。
     */
    private static final List<Variable> BUILTIN = List.of(
            // ---------- 人口学 ----------
            new Variable("age", "年龄", Kind.CONTINUOUS,
                    "(YEAR(s.in_depart_time) - p.birth_year)", "岁", true,
                    "由入科年份减出生年份推算；源无精确出生日期，故为整数近似",
                    "人口学"),
            new Variable("gender", "性别", Kind.CATEGORICAL,
                    "p.gender", "", false,
                    "取源系统原值（中文「男」「女」）", "人口学"),

            // ---------- 合并症（住院级诊断文本；无诊断记录保持缺失） ----------
            binary("hypertension", "高血压", diagnosisFlag("高血压"),
                    diagnosisNote("高血压"), "合并症"),
            binary("diabetes", "糖尿病", diagnosisFlag("糖尿病"),
                    diagnosisNote("糖尿病"), "合并症"),
            binary("coronaryDisease", "冠心病",
                    diagnosisFlag("冠心病", "冠状动脉粥样硬化性心脏病", "冠状动脉粥样硬化",
                            "缺血性心脏病"),
                    diagnosisNote("冠心病", "冠状动脉粥样硬化性心脏病", "冠状动脉粥样硬化",
                            "缺血性心脏病"), "合并症"),
            binary("copd", "慢性阻塞性肺疾病",
                    diagnosisFlag("慢性阻塞性肺疾病", "慢性阻塞性肺病", "慢阻肺", "COPD"),
                    diagnosisNote("慢性阻塞性肺疾病", "慢性阻塞性肺病", "慢阻肺", "COPD"),
                    "合并症"),
            binary("ckd", "慢性肾脏病",
                    diagnosisFlag("慢性肾脏病", "慢性肾病", "慢性肾功能不全", "慢性肾衰竭",
                            "慢性肾功能衰竭", "终末期肾病", "尿毒症"),
                    diagnosisNote("慢性肾脏病", "慢性肾病", "慢性肾功能不全", "慢性肾衰竭",
                            "慢性肾功能衰竭", "终末期肾病", "尿毒症"), "合并症"),
            binary("chronicLiverDisease", "慢性肝病",
                    diagnosisFlag("慢性肝病", "肝硬化", "肝硬变", "慢性乙型肝炎",
                            "慢性丙型肝炎", "慢性肝炎"),
                    diagnosisNote("慢性肝病", "肝硬化", "肝硬变", "慢性乙型肝炎",
                            "慢性丙型肝炎", "慢性肝炎"), "合并症"),
            binary("malignancy", "恶性肿瘤",
                    diagnosisFlagExcluding("癌前", "恶性肿瘤", "癌", "白血病", "淋巴瘤",
                            "骨髓瘤", "肉瘤"),
                    diagnosisNote("恶性肿瘤", "癌", "白血病", "淋巴瘤", "骨髓瘤", "肉瘤")
                            + "；已排除「癌前病变」",
                    "合并症"),
            new Variable("infectionSite", "感染部位（诊断文本）", Kind.CATEGORICAL,
                    infectionSiteSql(), "", false,
                    "按本次住院全部诊断名称关键词归类；命中多个部位记「多部位」，"
                            + "仅见脓毒症等未指明部位者记「其他/未特指」；有诊断记录但未命中"
                            + "感染词记「未见感染诊断」；无诊断记录为缺失。"
                            + "不是微生物学或临床感染判定，脓毒症不直接归为血流感染",
                    "感染部位",
                    orderedPairs("none_recorded", "未见感染诊断",
                            "pulmonary", "肺部", "urinary", "泌尿系统",
                            "abdominal", "腹腔/盆腔", "bloodstream", "血流",
                            "skin", "皮肤软组织", "cns", "中枢神经系统",
                            "other", "其他/未特指", "multiple", "多部位")),

            // ---------- 入科情况 ----------
            new Variable("ward", "入科病区", Kind.CATEGORICAL,
                    "s.ward_name", "", false,
                    "取停留记录的 ward_name；空串计为缺失，缺失率见表中该行",
                    "入科情况"),
            // 注：admissionSource 已移除。实测 admission_source 在 6623 行上全为 NULL，
            // 保留会让表格出现一整行破折号（见类级 javadoc 的说明）。
            // 注：plannedAdmission（s.is_planned）同样已移除，但成因不同——它不是 NULL，
            // 而是 CoreDimLoader 从未写过这一列，6623 行全是 DDL 的 DEFAULT '0'。
            // 「100% 非计划」是默认值，不是队列特征；详见类级 javadoc 的排除清单。
            // 重新登记前必须先让 loader 真的写入该列，否则本条会原地复活。
            new Variable("losDays", "ICU 停留天数", Kind.CONTINUOUS,
                    "(COALESCE(s.los_hours, TIMESTAMPDIFF(HOUR, s.in_depart_time,"
                            + " s.out_depart_time)) / 24.0)", "天", false,
                    "优先用已结算的 los_hours；未出科者按当前时刻推算（见缺失说明）",
                    "入科情况"),

            // ---------- 早期检验 ----------
            new Variable("lactate24h", "入科 24h 最高乳酸", Kind.CONTINUOUS,
                    lactate24hSql(), "mmol/L", false,
                    "入 ICU 后 24h 内且不晚于出科的血气乳酸最大值；"
                            + "同时覆盖两院实测血气编码 505845 与 108；"
                            + "未测或窗口内无记录为缺失，不取住院全程值代替",
                    "早期检验"),

            // ---------- 治疗支持 ----------
            binary("vasoactiveUse", "血管活性药使用", vasoactiveFlag(),
                    "整个 ICU 停留内，医嘱执行药名命中去甲肾上腺素、肾上腺素、多巴胺、"
                            + "多巴酚丁胺、间羟胺、血管加压素或垂体后叶素为是；"
                            + "有用药记录但未命中为否；无用药记录为缺失。"
                            + "只判使用，不折算剂量当量",
                    "治疗支持"),
            binary("mechanicalVentilation", "机械通气（呼吸机参数推断）", ventilationFlag(),
                    "整个 ICU 停留内有 PEEP 或 FiO2 设定值（含数值 0）为是；"
                            + "有观察记录但未检出上述参数为否；无观察记录为缺失。"
                            + "否不等于临床排除机械通气",
                    "治疗支持"),

            // ---------- 评分 ----------
            // 【这两条 CASE 是本表最重要的口径约束，且理由与「假 0」无关】
            //
            // 必须先把机制说准，否则改法会跟着错。SofaScore.total() 的语义是
            // 「已知项之和」——缺项不计入、也不当作 0 分计入（见其类注释）。
            // 所以六项全缺时 total=0 是算术必然，不是实现缺陷；派生层是对的。
            // 真正的约束来自更普遍的一条：**不同完整度的「已知项之和」彼此不可比，
            // 把它们放进同一个均值，等于把几个不同的量取平均。**
            //
            // 【以下实测数字是 2026-11-01 批次的历史记录，只作取舍依据】
            // 它们随装载批次变化（后续批次上「缺 1 项」只剩 38 例），
            // 故**只写在注释里，不进 note 文案**——文案会与同一次响应里的 n 矛盾。
            // 实测缺失分层（derived_sofa，每停留取最差）：
            //   缺 1 项 145 例、2 项 1894、3 项 1010、4 项 197、5 项 52、6 项 3325。
            // 各组 total 的量纲完全不同：缺 6 项者的 0 是空值算术结果，
            // 缺 2 项者的 4.9 是「四项之和」，两者均值不可比。
            // 修正前把全部 6623 例混算，得整体 2.3±2.9、SMD 1.554、p<0.001，
            // 看起来「死亡组显著更重」；其中相当部分是「死亡组更少发生全项缺失」
            // 造成的选择效应，不是病情差异。
            //
            // 【阈值只用方案里给定的那个，不自己发明】
            // 方案 §5.1 第 3 条：研究导出提供「完整度 ≥ 5/6」过滤。
            // 对应 SofaScore.researchUsable()（缺项 ≤1），是系统内既有口径。
            // 我最初写的 `>= 6`（只剔全缺）没有任何出处，而且把缺 2–5 项的
            // 3153 例（47.6%）全部留下——恰恰是「不同完整度混算」最严重的那批。
            // 一个自己发明的阈值在评审时无法辩护，这比它想防的偏差更危险。
            //
            // 代价是样本量骤降（缺项 ≤1 的占比很低），这是数据现状而非实现选择：
            // 实验室四项与循环项的事实层尚未装载。如实显示高缺失率，
            // 比给一个跨完整度可比性存疑的漂亮数字要好。
            //
            // 【阈值取常量，不写字面量】本 CASE 与 ChartService 的取数、以及
            // SofaScore.researchUsable() 必须同时是「缺项 ≤1」。三处各写一个 1，
            // 改动时改漏一处，Table 1 与服务层的可用例数就会静默分叉。
            new Variable("sofa", "SOFA 评分", Kind.CONTINUOUS,
                    "CASE WHEN sofa.missing_item_count <= " + ChartService.SOFA_USABLE_MISSING
                            + " THEN sofa.sofa_total ELSE NULL END",
                    "分", true,
                    "入科 24 小时内最差值。按方案 §5.1「完整度 ≥5/6」过滤"
                            + "（缺项 ≤1），缺项 ≥2 者不计入——总分是「已知项之和」，"
                            + "不同完整度不可比。缺 1 项者为其余五项之和，属保守下界，"
                            + "不可与完整六项评分直接比较。可用例数与缺失率随装载批次变化，"
                            + "以本表脚注为准",
                    "评分"),
            // 【这一行是数据质量指标，不是临床特征，因此只描述、不检验】
            // 实测它对两组做 Welch t 得 p<0.001、SMD 1.016，看似「死亡组更重」，
            // 实际含义是「死亡病例测得全（缺 2.7±1.0 项），存活病例测得少
            //（缺 4.3±1.9 项）」——它衡量的是两组的测量强度差异。
            // 把它当临床特征检验，等于在表上宣称一个不存在的发现；
            // 而真要看的是它如何影响 SOFA 的可用性，那是脚注与过滤条件的事。
            // 保留这一行的价值在于：读者能看见多数病人缺 2 项以上，
            // 从而理解上行 SOFA 为何只剩少数例。
            Variable.descriptive("sofaMissing", "SOFA 缺失项数", Kind.CONTINUOUS,
                    "sofa.missing_item_count", "项", true,
                    "六项中缺几项，属数据质量指标（非临床特征），故不做组间检验；"
                            + "0 项表示六项齐全，6 项表示全缺。各缺项档的例数按本次取数统计",
                    "评分"),

            // 【APACHE II 已整行移除，原因是「没有任何一例构成有效 APACHE II」】
            // 这不是「数据缺失」，也不是我先前以为的「假 0」，而是完整度根本上不去。
            // 实测 derived_apache2（每停留取最差，共 6,623 例）：
            //   缺 14 项（0 项有值）10 例 ／ 缺 13 项（只剩年龄）3,294 例
            //   缺 12 项 55 例 ／ 缺 11 项 132 例 ／ 缺 10 项（4 项有值）2,903 例
            //   缺 9 项 1 例 ／ 缺 8 项 9 例 ／ 缺 7 项（7 项有值）217 例 ／ 缺 6 项 2 例
            // 即 **最高完整度只有 8/14（217 例）**，14 项齐全 0 例。
            // 而 15 项里的生理 12 项中，体温/心率/呼吸/血压/氧合/pH/钠/钾/
            // 肌酐/红细胞压积/白细胞 大部分无数据源（见 DerivedApache2Loader 列表），
            // GCS 与慢性健康分也缺。缺 13 项那 3,294 例的 total 实测均值 4.41、
            // 最大 6，正落在年龄分 0–6 区间内——也就是说它不是病情评分，只是年龄分。
            //
            // 后果：任何一档的 total 都是「若干个已知项之和」，而各档「已知项」
            // 不同（缺 10 项那 2,903 例内部还有 2 种不同组合），彼此量纲不同。
            // 把它们混在一起算 mean±SD 得到的 SMD 2.029 不是「死亡组更重」，
            // 而是「几个不同的量被平均」——这种数字无法向审稿人解释。
            //
            // 【为什么是整行移除，而不是给个过滤条件】
            // 唯一同质的档是缺 7 项的 217 例，但它的死亡组仅 9 例，
            // p 值会被 HypothesisTest.MIN_GROUP_N 拒算；剩下的就只有 217 例的
            // 一个均值，它能回答的问题远小于「本队列 APACHE II 不可用」这句结论。
            // 按本类已确立的守则（不登记恒为 NULL 的行，见 admissionSource 的先例），
            // 过滤后必然全空的行不该留在表体里——那会让读者以为「病人都没测」，
            // 而真相是「测了但凑不成一份 APACHE II」。
            // 这个结论已写进 note() 的口径脚注，研究团队需要知道去补事实层。

            new Variable("kdigo", "KDIGO 分期", Kind.CATEGORICAL,
                    "kdigo.stage", "期", false,
                    "0=未达 AKI（合法值，不是未测）；按 n(%) 给出各期构成，不按连续变量描述", "评分",
                    orderedPairs("0", "0 期", "1", "1 期", "2", "2 期", "3", "3 期")),

            // ---------- 结局 ----------
            // 【outcome 与 deceased 是同义变量，按结局分组时它只能描述、不能检验】
            // 按 deceased 分组时，outcome 会给出 SMD 1.750，看上去是个强发现，
            // 实际是「用一个结局去解释另一个结局」：outcome=death 与 is_deceased=1
            // 高度重合，这个 SMD 衡量的是两个字段的一致程度，不是组间临床差异。
            // 同义变量放在表里仍有价值——读者能核对两个来源是否吻合
            //（两列并示、以便发现 staying 级与 patient 级的不一致），
            // 但不能对它们做组间检验，否则必然得到「高度显著」的假发现。
            Variable.descriptive("outcome", "出科结局", Kind.CATEGORICAL,
                    "s.outcome", "", false,
                    "death / discharge / transfer_ward / transfer_hospital / unknown。"
                            + "与下行「住院死亡」是同义字段（停留级 vs 患者级），"
                            + "两列并示用于核对来源一致性，故不做组间检验",
                    "结局"),
            new Variable("deceased", "住院死亡", Kind.BINARY,
                    "p.is_deceased", "", false,
                    "取患者级标记；与停留级 outcome=death 可能不一致，两列并示以便核对",
                    "结局", orderedPairs("0", "存活", "1", "死亡"))
            // ---------- 液体平衡 ----------
            // 【本组当前为空：72h 液体净平衡已移除，原因是入量源缺主项】
            // 派生层 derived_fluid.net_72h_ml 有 5,865 例非空，看似可用，
            // 但 io 模块里没有静脉输液类项目（0.9%NS / 葡萄糖 / 血浆 / 红细胞
            // 在暂存层一条都没有），入量只剩口服、鼻饲、冲洗这些几十毫升的记录；
            // 出量侧却是完整的。实测 72h 平均入量约 1.0 L、出量约 8.3 L，
            // 非空例数无一为正、均值约 −7.2 L —— 缺口恰好是没进来的输液量。
            // 这是入量侧缺项，不是「全队列零正平衡」这一临床结论。
            //
            // 把它留在表里，等于发布一个从数字本身看不出错的错数字；
            // 按本类既有守则（全 NULL / 常量列不登记），整行移除，
            // 并在图表目录里登记为「暂不可用」并写明原因，
            // 让「没有这一行」有解释，而不是让读者以为漏做了。
            //
            // 重启条件：入量侧补齐静脉输液（io 模块补项，或改从医嘱执行侧取输液量）。
            // 届时恢复本行，同时确认 Table1Service.cohortFromFull 的 fluid 子查询仍在。
            // （该 JOIN 目前保留未删：无变量引用它，但删掉会让重启时忘建别名而静默 500。）
            //
            // 另：overload_percent 因体重缺失全表为 NULL（见类级 javadoc），
            // 即便入量补齐也只放绝对量，不放百分比。
    );

    private Table1Variables() {
    }

    /** 全部已登记的基线变量 */
    public static List<Variable> all() {
        return BUILTIN;
    }

    /** 按 key 查找 */
    public static Optional<Variable> byKey(String key) {
        return BUILTIN.stream().filter(v -> v.key().equals(key)).findFirst();
    }

    /** 按分组聚合，保持注册顺序（组的顺序即报表顺序） */
    public static List<String> groups() {
        return BUILTIN.stream().map(Variable::group).distinct().toList();
    }

    /** 该组的变量 */
    public static List<Variable> byGroup(String group) {
        return BUILTIN.stream().filter(v -> v.group().equals(group)).toList();
    }

    /**
     * 分组的稳定排序键。
     *
     * <p><b>不能用 {@code distinct()} 的结果直接当顺序保证。</b>
     * 那样顺序取决于注册表的书写顺序，一旦有人调整注册表里两行的位置，
     * 报表的行序会变，而历史导出文件与新报表就对不上了。
     * 这里显式给出顺序。
     */
    public static List<String> orderedGroups() {
        List<String> declared = groups();
        List<String> preferred = List.of("人口学", "合并症", "感染部位", "入科情况",
                "早期检验", "治疗支持", "评分", "液体平衡", "结局", "其他");
        return preferred.stream().filter(declared::contains).toList();
    }

    /** 派生层子查询的别名要求：SQL 里用这些别名引用派生表 */
    public static final List<String> DERIVED_ALIASES =
            List.of("sofa", "apache2", "kdigo", "fluid");
}

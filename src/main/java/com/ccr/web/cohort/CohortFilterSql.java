package com.ccr.web.cohort;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link CohortFilter} → 参数化 SQL 片段（T5.2）。
 *
 * <p><b>只拼列名与占位符，绝不拼值。</b>
 * 这是本类唯一的安全边界，也是最容易被「顺手优化」破坏的地方：
 * 一旦某处写成 {@code "age >= " + filter.ageMin()}，注入面就出现了。
 * 列名之所以能拼，是因为它们全部来自代码内的常量；
 * 凡是来自 {@code filter} 的值，一律进 {@code params}。
 *
 * <p><b>为什么每个条件都写成固定表达式，而不是按字段动态生成：</b>
 * 动态列名最容易在重构时被改成「从参数取列名」。这里 {@code filter}
 * 只决定「要不要这个条件」「绑什么值」。想加一个可筛字段，
 * 就必须在本类里显式写一条新表达式——那正是希望的门槛。
 *
 * <p><b>评分的取值口径：</b>派生表每个停留可能有多行（不同
 * {@code algorithm_version} / {@code score_time}）。这里取「该停留最重的一次」，
 * 与「用最差状态判断是否入组」的临床口径一致。若取平均或首条，
 * 按阈值筛选会系统性少筛，而且少得没有规律。
 */
public final class CohortFilterSql {

    /** SQL 片段 + 按出现顺序排列的参数 */
    public record Compiled(String whereClause, List<Object> params) {
        public Compiled {
            whereClause = whereClause == null ? "" : whereClause;
            params = params == null ? List.of() : List.copyOf(params);
        }

        public boolean hasWhere() {
            return !whereClause.isEmpty();
        }
    }

    private CohortFilterSql() {
    }

    /**
     * 一个可单独成步的筛选条件。
     *
     * <p><b>为什么按"条件"而不是按"SQL 片段"分组：</b>一个条件可能编译成多个片段
     * （年龄区间是 {@code >=} 与 {@code <=} 两条；SOFA 区间同理）。
     * 漏斗要的是「这一步排掉多少人」，所以这两条必须归为同一步——
     * 拆成两步行会让「年龄 18 岁以上排除 30 人」这种无意义的中转结果出现在图上。
     *
     * @param label     中文步骤名，用于漏斗回显
     * @param fragments WHERE 片段（按出现顺序）
     * @param params    与片段一一对应的参数值
     */
    public record Condition(String label, List<String> fragments, List<Object> params) {
        public Condition {
            fragments = fragments == null ? List.of() : List.copyOf(fragments);
            params = params == null ? List.of() : List.copyOf(params);
        }
    }

    /**
     * 编译成<b>有序的步骤列表</b>，供漏斗逐级累加。
     *
     * <p>这是条件定义的<b>唯一来源</b>：{@link #compile} 由本方法拼接而成，
     * 因此漏斗与队列查询不可能用不同的口径——若两处各写一遍，
     * 「漏斗末步剩余 120」与「队列总数 118」会在某个条件上悄悄分叉，
     * 而两边都跑得通，只能靠人工比对数字才能发现。
     */
    public static List<Condition> compileSteps(CohortFilter f, String db, boolean mysql) {
        return compileSteps(f, db, mysql, null);
    }

    /**
     * 带「派生快照批次」的版本 —— <b>这是生产路径该用的那个</b>。
     *
     * @param batch 应读取的派生批次（见 {@link DerivedSnapshot#resolve}）；
     *              {@code null} 表示不钉批次，此时筛选条件里含派生指标
     *              （SOFA / APACHE II / KDIGO）会跨批次取 {@code MAX}
     */
    public static List<Condition> compileSteps(CohortFilter f, String db, boolean mysql,
                                               String batch) {
        return compileSteps(f, db, mysql, batch, true);
    }

    /**
     * <b>只编译临床条件，不含「分析单位与索引病例」这一步。</b>
     *
     * <p><b>为什么必须单独提供一个入口，而不是让调用方自己滤掉单位步骤：</b>
     * {@code ResearchQueryService.cohort} 要同时给出三个数：
     * {@code total}（停留数）、{@code patientTotal}（去重患者数）与
     * {@code unitTotal}（按用户选定的单位与索引算出的分母）。
     *
     * <p><b>这三个数不能共用同一份 WHERE，否则两条验收恒等式会变成恒真、彻底失去验证能力：</b>
     * 若 {@code patientTotal} 也带上索引谓词，则「命中条件的患者数」与
     * 「命中条件且留下首次的患者数」永远是同一个集合——
     * <ul>
     *   <li>{@code first_eligible} 要求的 {@code unitTotal == patientTotal} 恒真；</li>
     *   <li>{@code first_stay} 要求的 {@code unitTotal ≤ patientTotal} 也恒真（两边相等）。</li>
     * </ul>
     * 于是「{@code first_stay} 与 {@code first_eligible} 被实现成了同一个」
     * 这种最该被发现的错误，<b>两条断言一条都不会红</b>。
     *
     * <p>因此口径必须分成两份：
     * <ul>
     *   <li>{@code total} / {@code patientTotal} → 只含临床条件（本方法），
     *       保持改动前的语义逐字节不变，存量数字零影响；</li>
     *   <li>{@code unitTotal} → 临床条件 + 单位/索引（{@link #compile}）。</li>
     * </ul>
     * 两份条件出自同一套实现（{@link #compileSteps} 的同一个私有重载），
     * 临床部分不可能分叉；差别只在「是否附加单位步骤」这一个显式开关上。
     *
     * @param batch 派生批次；与 {@link #compile} 必须传同一个，否则两个分母
     *              建立在不同的派生数据上
     */
    public static Compiled compileClinicalOnly(CohortFilter f, String db, boolean mysql,
                                               String batch) {
        List<String> parts = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (Condition cond : compileSteps(f, db, mysql, batch, false)) {
            parts.addAll(cond.fragments());
            params.addAll(cond.params());
        }
        return new Compiled(String.join(" AND ", parts), params);
    }

    /**
     * 带「是否附加单位步骤」开关的内部版本。
     *
     * <p><b>为什么需要这个开关：</b>{@code FIRST_ELIGIBLE} 的子查询要重放同一组临床条件，
     * 而条件定义的唯一来源是本方法（见上方注释）。若靠「编译完再按 label 剔除单位步骤」
     * 来实现重放，会形成<b>无限递归</b>：本方法 → addUnitStep → 重放 → 本方法 → ……
     * 用一个显式参数切断递归，条件仍然只有一份实现（{@code withUnit=false}
     * 时产出的就是纯临床条件），而递归在结构上不可能发生。
     *
     * @param withUnit false 时只产出临床条件（供 FIRST_ELIGIBLE 子查询重放）
     */
    private static List<Condition> compileSteps(CohortFilter f, String db, boolean mysql,
                                                String batch, boolean withUnit) {
        List<Condition> steps = new ArrayList<>();

        // 【用药维度】此前 17 个条件里没有任何一项碰得到用药——
        // 而 fact_medication 有 23.7 万行、drug_name 100% 非空、字典 8,745 种，
        // 数据一直在，只是没人能从「用过某药」这个方向反查病人。
        if (f.drugKeyword() != null) {
            // 【为什么用 EXISTS 而不是 JOIN】一个停留会有多次给药：用万古霉素 12 次，
            // JOIN 就让这个病人出现 12 行，「共 N 条」变成「共 N 次给药」，
            // 队列人数直接失真。EXISTS 只判存在性，一行都不多。
            //
            // 【为什么不用钉派生快照批次】fact_medication 是事实层，主键
            // (stay_id, execute_time, src_record_id) 不含 load_batch，装载器用
            // REPLACE 覆盖而非按批累积——与 derived_* 那种「历次装载都留着」
            // 是两回事。给它挂批次谓词只会筛掉数据。
            //
            // 【性能】drug_name 上目前没有索引，23.7 万行全表 LIKE 在毫秒级，
            // 可以先接受。若用药事实涨到千万级，应改为按 drug_code 精确匹配
            // （idx_fact_medication_drug 已就绪）并配前端药品选择器。
            steps.add(new Condition("用药「" + f.drugKeyword() + "」",
                    List.of("EXISTS (SELECT 1 FROM " + db + ".fact_medication m"
                            + "  WHERE m.stay_id = s.id AND m.del_flag = '0'"
                            + "    AND m.drug_name LIKE ?)"),
                    List.of("%" + f.drugKeyword() + "%")));
        }

        // 【诊断维度】诊断名反查病人。此前 19 个条件里没有任何一项碰得到诊断——
        // 而 fact_diagnosis 有 6.9 万行、diag_name 非空，数据一直在建，
        // 队列页那一列却一直硬编码 null。
        if (!f.diagnosisKeywords().isEmpty()) {
            steps.add(diagnosisStep(f, db));
        }
        if (!f.excludedDiagnosisKeywords().isEmpty()) {
            // 仅排除有命中记录的住院。无诊断的停留不据此剔除。
            List<String> matches = new ArrayList<>();
            List<Object> excluded = new ArrayList<>();
            for (String word : f.excludedDiagnosisKeywords()) {
                matches.add("dx.diag_name LIKE ? ESCAPE '!'");
                String literal = word.replace("!", "!!").replace("%", "!%").replace("_", "!_");
                excluded.add("%" + literal + "%");
            }
            String predicate = "NOT EXISTS (SELECT 1 FROM " + db + ".fact_diagnosis dx"
                    + " WHERE dx.encounter_id = s.encounter_id AND dx.del_flag = '0'"
                    + " AND (" + String.join(" OR ", matches) + "))";
            steps.add(new Condition("排除诊断「" + String.join("」或「", f.excludedDiagnosisKeywords())
                    + "」", List.of(predicate), excluded));
        }

        // 【观察项】按 stay_id 关联（实测 2,652,361 行全部落在停留窗内）。
        // 【检验】按 encounter_id 关联——该表根本没有 stay_id，见 itemStep 的说明。
        boolean indexed = f.analysisUnit() != CohortFilter.AnalysisUnit.STAY;
        if (!f.observations().isEmpty()) {
            steps.add(itemStep("观察项", f.observations(), f.observationMatch(), "停留全程",
                    db, mysql, "fact_observation", "o", "o.stay_id = s.id",
                    "o.item_time", "o.item_value", "observe", indexed));
        }
        if (!f.labs().isEmpty()) {
            steps.add(itemStep("检验", f.labs(), f.labMatch(), "住院全程",
                    db, mysql, "fact_lab", "l", "l.encounter_id = s.encounter_id",
                    "l.check_time", "l.item_value", "lab", indexed));
        }

        if (f.keyword() != null) {
            String like = "%" + f.keyword() + "%";
            // 【2026-11-09 补上住院号】原条件只匹配 s.patient_id / s.encounter_id，
            // 那是本平台的自增代理键——医生手上没有，界面上也从未展示过。
            // 他真正会输入的是住院号（病案号）和 ICU 停留号，两者存在 dim_encounter。
            // 不接这一条，医生把住院号打进搜索框永远查不到人，
            // 而页面看起来「有搜索功能」——这比没有搜索框更误导。
            //
            // 【为什么用 EXISTS 而不是 JOIN】JOIN 要改 FROM，而计数与取数共用同一份
            // FROM，改一次两处都得跟着改；更麻烦的是一旦 dim_encounter 出现重复行，
            // 结果集会被放大，「共 N 条」与列表条数又对不上。EXISTS 不改变行粒度。
            //
            // 【为什么可以直接 LIKE 明文】dim_encounter.in_hospital_no 与
            // in_hospital_serial_no 目前就是明文列（实测样本 300268404），
            // 与 dim_patient.patient_hash 的 HMAC 策略并不一致。这里就着现状匹配，
            // 是为了让医生今天就能查到人；脱敏口径的统一是另一件事，
            // 不能因为「将来要改」就让检索继续空着。
            steps.add(new Condition("关键词「" + f.keyword() + "」",
                    List.of("(CAST(s.patient_id AS CHAR) LIKE ?"
                            + " OR CAST(s.encounter_id AS CHAR) LIKE ?"
                            + " OR EXISTS (SELECT 1 FROM " + db + ".dim_encounter e"
                            + "  WHERE e.id = s.encounter_id AND e.del_flag = '0'"
                            + "    AND (e.in_hospital_no LIKE ?"
                            + "     OR e.in_hospital_serial_no LIKE ?)))"),
                    List.of(like, like, like, like)));
        }

        // 年龄：dim_patient 只有 birth_year，按入科年相减，误差 ≤1 岁。
        // 口径必须与页面显示的「年龄(估算)」一致，否则会出现
        // 「列表显示 64 岁但按 65 岁筛不到」的矛盾。
        // YEAR() 两侧都支持；注意 birth_year 可能为 NULL，比较结果会变成
        // NULL（被 WHERE 当作不匹配），这正是想要的：缺出生年的人无法按年龄筛。
        List<String> ageFrag = new ArrayList<>();
        List<Object> ageParams = new ArrayList<>();
        if (f.ageMin() != null) {
            ageFrag.add(ageExpr() + " >= ?");
            ageParams.add(f.ageMin());
        }
        if (f.ageMax() != null) {
            ageFrag.add(ageExpr() + " <= ?");
            ageParams.add(f.ageMax());
        }
        if (!ageFrag.isEmpty()) {
            steps.add(new Condition("年龄 " + rangeText(f.ageMin(), f.ageMax(), "岁"),
                    ageFrag, ageParams));
        }

        if (!f.genders().isEmpty()) {
            // dim_patient.gender 未归一化（源侧有 1/2 与 M/F 两种写法），
            // 因此按归一化后的集合反推所有可能的原始值。
            // 这些是固定常量而非用户输入，可以安全内联；换成占位符只会
            // 让参数个数随性别数变化，反而更难核对。
            List<String> raws = new ArrayList<>();
            for (String g : f.genders()) {
                if ("男".equals(g)) {
                    raws.add("'1'");
                    raws.add("'M'");
                    raws.add("'m'");
                    raws.add("'男'");
                } else {
                    raws.add("'2'");
                    raws.add("'F'");
                    raws.add("'f'");
                    raws.add("'女'");
                }
            }
            steps.add(new Condition("性别 " + String.join("、", f.genders()),
                    List.of("p.gender IN (" + String.join(", ", raws) + ")"), List.of()));
        }

        // 派生表都是「每个停留多行」。用相关子查询取最值，
        // 而不是 JOIN —— 直接 JOIN 会让一个停留按评分条数扇出成多行，
        // 队列总数凭空变大且不会报错。
        //
        // 按注册表生成：新增指标只要在 MetricRegistry 加一行，
        // 筛选、回显、宽表三处自动跟随。
        for (MetricRegistry.Metric m : MetricRegistry.all()) {
            addScoreStep(steps, db, m.table(), m.column(), m.label(),
                    f.metricRange(m.key(), true), f.metricRange(m.key(), false), batch);
        }

        List<String> dateFrag = new ArrayList<>();
        List<Object> dateParams = new ArrayList<>();
        if (f.inDepartFrom() != null) {
            dateFrag.add("s.in_depart_time >= ?");
            dateParams.add(f.inDepartFrom() + " 00:00:00");
        }
        if (f.inDepartTo() != null) {
            // 结束日含当天：用 < 次日 00:00 而不是 <= 当日 23:59:59，
            // 后者会漏掉 23:59:59.5 这类带毫秒的记录。
            dateFrag.add("s.in_depart_time < " + nextDay(mysql));
            dateParams.add(f.inDepartTo() + " 00:00:00");
        }
        if (!dateFrag.isEmpty()) {
            steps.add(new Condition("入 ICU 日期 " + rangeText(f.inDepartFrom(), f.inDepartTo(), ""),
                    dateFrag, dateParams));
        }

        List<String> losFrag = new ArrayList<>();
        List<Object> losParams = new ArrayList<>();
        if (f.losDaysMin() != null) {
            losFrag.add(losDaysExpr(mysql) + " >= ?");
            losParams.add(f.losDaysMin());
        }
        if (f.losDaysMax() != null) {
            losFrag.add(losDaysExpr(mysql) + " <= ?");
            losParams.add(f.losDaysMax());
        }
        if (!losFrag.isEmpty()) {
            steps.add(new Condition("停留时长 " + rangeText(f.losDaysMin(), f.losDaysMax(), "天"),
                    losFrag, losParams));
        }

        if (f.hospitalDaysMin() != null || f.hospitalDaysMax() != null) {
            String duration = (mysql ? "TIMESTAMPDIFF" : "DATEDIFF")
                    + "(SECOND, e.admit_time, e.discharge_time) / 86400.0";
            List<String> bounds = new ArrayList<>();
            List<Object> params = new ArrayList<>();
            if (f.hospitalDaysMin() != null) {
                bounds.add(duration + " >= ?");
                params.add(f.hospitalDaysMin());
            }
            if (f.hospitalDaysMax() != null) {
                bounds.add(duration + " <= ?");
                params.add(f.hospitalDaysMax());
            }
            steps.add(new Condition("住院天数（已出院） "
                    + rangeText(f.hospitalDaysMin(), f.hospitalDaysMax(), "天"),
                    List.of("EXISTS (SELECT 1 FROM " + db + ".dim_encounter e"
                            + " WHERE e.id = s.encounter_id AND e.del_flag = '0'"
                            + " AND e.discharge_time >= e.admit_time AND "
                            + String.join(" AND ", bounds) + ")"), params));
        }

        if (f.onlyDeceased()) {
            steps.add(new Condition("仅已故", List.of("p.is_deceased = '1'"), List.of()));
        }

        // 整组在漏斗中只扣减一次。区间上下界必须先用 AND 绑定，再与同层其他条件组合。
        if (f.logicGroup() != null) {
            var group = f.logicGroup();
            List<String> branches = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            for (CohortFilter rule : group.rules()) {
                List<String> fragments = new ArrayList<>();
                if (!rule.observations().isEmpty() || !rule.labs().isEmpty()) {
                    Condition item = groupItem(rule, db, mysql);
                    fragments.addAll(item.fragments());
                    values.addAll(item.params());
                } else {
                    for (Condition child : compileSteps(rule, db, mysql, batch, false)) {
                        fragments.addAll(child.fragments());
                        values.addAll(child.params());
                    }
                }
                if (fragments.isEmpty()) throw new IllegalStateException("组合条件未产生有效谓词");
                branches.add("(" + String.join(" AND ", fragments) + ")");
            }
            String join = group.mode() == CohortFilter.MatchMode.ALL ? " AND " : " OR ";
            steps.add(new Condition(group.describe(), List.of("(" + String.join(join, branches) + ")"), values));
        }

        // 【分析单位与索引病例：作为漏斗的最后一个独立步骤】
        // 必须是独立一步，不能混进某条临床条件：漏斗的语义是「这一步排掉多少人」，
        // 而索引去重排掉的人与任何一条纳排标准都无关——它排掉的是
        // 「同一患者的第 2、3 次停留」。混进第一条临床条件会让用户看到
        // 「年龄 18 岁以上排除 30 人」，而真相是那 30 人里 25 个是重复停留，
        // 只有 5 个是年龄不符——「哪条标准砍得最狠」这个漏斗唯一的用途就失效了。
        //
        // withUnit=false 是 FIRST_ELIGIBLE 子查询重放条件时的入口，
        // 此时不能再加单位步骤（否则子查询里会嵌一层自己，条件自我递归且参数翻倍）。
        if (withUnit) {
            addUnitStep(steps, f, db, mysql, batch);
        }

        return steps;
    }

    /**
     * 编译「分析单位与索引病例」这一步。
     *
     * <p><b>为什么用 {@code NOT EXISTS(…更早…)} 而不是 {@code ROW_NUMBER()}：</b>
     * 仓库把 MySQL 5.7 兼容当硬约束，而窗口函数在 5.7 里不存在
     * （见 {@code TopicUnionService} 类注释）。相关子查询 + 排除更早者
     * 在 MySQL 5.7 / MariaDB / DM8 三端语义一致。
     *
     * <p><b>为什么不用 {@code s.in_depart_time = (SELECT MIN(...))}：</b>
     * 入科时间并列时 MIN 写法会让该患者出现多行 → 队列人数凭空变大且不报错。
     * {@code NOT EXISTS} 同样会在并列时留多条，故<b>必须带 {@code s.id} tie-breaker</b>
     * —— 与 {@link #orderBy} 已有的 {@code , s.id ASC} 是同一套纪律。
     *
     * <p><b>为什么本方法没有方言分支：</b>谓词只用到 {@code = / < / AND / NOT EXISTS /
     * IS NOT NULL}，不碰 {@code TIMESTAMPDIFF} / {@code DATE_ADD} 这类函数。
     * 不用函数就没有分支，也就没有「DM 侧静默丢条件」的风险
     * （deploy/sql/dm/015_research_project.sql 记的正是那个教训）。
     *
     * @param batch 派生批次；{@code FIRST_ELIGIBLE} 要在子查询里重放条件，故必须同源
     */
    private static void addUnitStep(List<Condition> steps, CohortFilter f, String db,
                                    boolean mysql, String batch) {
        CohortFilter.AnalysisUnit unit = f.analysisUnit();
        CohortFilter.IndexCase index = f.indexCase();
        // STAY + NONE = 不改口径：不产生步骤，与改动前逐字节相同
        if (unit == CohortFilter.AnalysisUnit.STAY && index == CohortFilter.IndexCase.NONE) {
            return;
        }
        // 组合非法已在 parser 拦下；这里是最后一道防线，绝不静默跳过
        String bad = CohortFilter.combinationProblem(unit, index);
        if (bad != null) {
            throw new IllegalStateException("分析单位与索引组合非法（本应由 parser 拦截）：" + bad);
        }

        // 索引按哪个键分组：与外层去重键同一个列。
        //
        // 【为什么必须显式分开写两边的列，而不能用 replaceFirst 一次性生成】
        // 2026-12-08 写的是 `unit.column() + " = " + unit.column().replaceFirst("^s\\.", "s2.")`。
        // `String.replaceFirst` **只替换第一处匹配**，而 column() 在这个表达式里出现两次
        // 是两次独立求值 —— 结果是 `s.patient_id = s2.patient_id`，看起来像关联谓词，
        // 实际两边都是「列」的引用，没有任何一行与外层行绑定：
        // 子查询变成「该库里是否存在任何 patient_id 非空的停留」，几乎恒真，
        // **索引去重整体失效**，而 SQL 不报错、人数看起来完全正常。
        //
        // 【这类缺陷为什么必须由单测的 SQL 文本断言抓住】
        // 行为上它表现为 unitTotal ≈ total，而「unitTotal ≤ total」这条不等式
        // 恰好仍然成立（只是变得毫无区分度），恒等式也仍然成立 ——
        // 只有「分组键里必须同时出现 s. 与 s2. 两个前缀」这种文本断言能直接拦下。
        //
        // 【为什么不必担心注入】unit.column() 的取值是枚举里的三个常量
        // （s.id / s.encounter_id / s.patient_id），不来自外部输入；本类只拼列名不拼值。
        String outerCol = unit.column();
        String innerCol = "s2." + outerCol.substring(outerCol.indexOf('.') + 1);
        String groupKey = innerCol + " = " + outerCol;

        List<String> frags = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        // 【FIRST_ELIGIBLE：先筛条件再取索引 —— 子查询里必须重放同一组条件】
        //
        // 【这是本方法最要紧的一句，也是最容易写错的一句】
        // 子查询若不带条件，得到的仍是「该键下所有停留里最早的那条」，
        // 那与 FIRST_STAY 完全等价——两个选项就变成了同一个，
        // 而用户会以为自己在用两种不同的口径，分母却一模一样。
        // 「先筛条件再取索引」的定义就是「在该键下、满足条件的那些停留里取最早」。
        //
        // 【参数顺序纪律】子查询片段带 ? 占位符，params 必须按 SQL 文本顺序
        // 追加。错位不会报错，只会把条件绑到另一个值上（见 itemPredicate 的注释），
        // 查出来的人数不对而无从追查。
        //
        // 【为什么子查询里的条件片段必须改写别名 s → s2】
        // 临床条件编译出来的片段一律引用外层别名 s（如 o.stay_id = s.id、
        // p.gender、s.in_depart_time）。直接搬进子查询会变成「子查询自己的行
        // 与外层行比较」的关联子查询——而我们要在子查询内部判定的是
        // **子查询那一行（s2）**是否满足条件，不是外层行（s）。
        // 不改写的话，「先筛条件」实际筛的是外层行，与「先取索引再筛」无差别。
        if (index == CohortFilter.IndexCase.FIRST_ELIGIBLE) {
            List<Condition> clinical = compileSteps(f, db, mysql, batch, false);
            List<String> inner = new ArrayList<>();
            for (Condition c : clinical) {
                for (String frag : c.fragments()) {
                    inner.add(retargetToInner(frag));
                }
                params.addAll(c.params());
            }
            frags.add(indexExists(db, groupKey,
                    inner.isEmpty() ? null : String.join(" AND ", inner)));
        } else {
            // FIRST_STAY / NONE：子查询不带临床条件。
            //
            // 【NONE 为什么也会走到这里】NONE 只在 STAY / ADMISSION 单位下合法
            // （combinationProblem 拦掉了 patient+none 与 stay+非 none）。
            // ADMISSION + NONE 的语义是「按住院次去重，但每次住院内不挑代表行」——
            // 那就是「每个 encounter_id 只算一行」，而子查询里没有临床条件时
            // 「不存在更早的停留」恰好把每次住院收敛到最早那一条。
            // 两者结果相同，但本分支不声称自己在做「取索引」，
            // 只是恰好用同一个谓词实现「按 encounter_id 去重」。
            frags.add(indexExists(db, groupKey, null));
        }

        // 无分组键的行不参与 COUNT(DISTINCT)，入科时间缺失时也无法判断先后。
        frags.set(0, frags.getFirst() + " AND " + outerCol + " IS NOT NULL AND s.in_depart_time IS NOT NULL");
        steps.add(new Condition(f.unitNote(), frags, params));
    }

    /**
     * 把临床条件片段里的外层别名 {@code s} 改写成子查询别名 {@code s2}。
     *
     * <p><b>为什么必须改写而不是直接搬：</b>片段形如
     * {@code EXISTS (SELECT 1 FROM ...fact_observation o WHERE o.stay_id = s.id ...)}。
     * 直接搬进 {@code FROM dim_stay s2} 的子查询后，{@code s.id} 仍然指向
     * <b>外层</b>那一行，于是条件判的是外层行是否满足，而不是子查询的 s2 是否满足。
     * 那样的结果与 FIRST_STAY 完全一样——「先筛条件再取索引」就白做了。
     *
     * <p><b>为什么用词边界正则而不是 replace("s.", "s2.")：</b>
     * 后者会误伤列名与表名里恰好含 {@code s.} 的片段（如 {@code dg.is_primary_final}
     * 里没有 s.，但 {@code fact_diagnosis dg} 的别名或库名里可能出现），
     * 而误伤不会报错、只会让条件绑错列。词边界 {@code \bs\.} 只匹配
     * 「独立的 s 后跟点」，即别名引用。
     *
     * <p><b>别名 p（dim_patient）不需要改写：</b>子查询没有 JOIN dim_patient，
     * 而 {@code p.gender} / {@code p.is_deceased} 引用的是 LEFT JOIN 出来的外层行。
     * 对「该患者」的属性来说这是正确的——性别与是否已故是患者级属性，
     * 同一患者的所有停留共享同一个值，故在子查询里引用外层的 p 不会改变语义。
     */
    private static String retargetToInner(String fragment) {
        return fragment.replaceAll("\\bs\\.", "s2.");
    }

    /**
     * 「该键下不存在更早的停留」的谓词。
     *
     * @param groupKey   子查询与外层的分组关联谓词（如 {@code s2.patient_id = s.patient_id}）
     * @param innerWhere 子查询里额外重放的临床条件（FIRST_ELIGIBLE）；null 表示不带
     */
    private static String indexExists(String db, String groupKey, String innerWhere) {
        StringBuilder sb = new StringBuilder();
        sb.append("NOT EXISTS (SELECT 1 FROM ").append(db).append(".dim_stay s2")
                .append("  WHERE ").append(groupKey)
                .append("    AND s2.del_flag = '0'")
                // 入科时间非空：与漏斗分母同口径（ResearchQueryService.funnel 的 from）。
                // 若不排除 NULL 入科，NULL 比较恒为 UNKNOWN 会让「更早」判定
                // 在某些行上恒不成立，去重失效而不报错。
                .append("    AND s2.in_depart_time IS NOT NULL")
                // tie-breaker：入科时间并列时用主键收敛到恰好一条。
                // 不加这一句，并列的两次停留会同时满足「不存在更早者」，该患者算两人。
                .append("    AND ( s2.in_depart_time < s.in_depart_time")
                .append("          OR ( s2.in_depart_time = s.in_depart_time AND s2.id < s.id ) )");
        if (innerWhere != null && !innerWhere.isBlank()) {
            sb.append("    AND (").append(innerWhere).append(')');
        }
        sb.append(')');
        return sb.toString();
    }

    /**
     * 诊断条件：多关键词 × 两种连接方式。
     *
     * <p><b>为什么关联 encounter_id 而不是 stay_id：</b>诊断是<b>住院级</b>概念。
     * 实测源表 69,974 条诊断里只有 16,880 条（24.5%）落在该次 ICU 停留的
     * 时间窗内；其余 75.5% 是出院诊断、他科会诊、入院前门诊诊断、损伤与死亡原因，
     * 它们都属于这次住院，只是不落在 ICU 那段日子里。
     * 按 stay_id 关联只能覆盖 9.3% 的停留——那不是「更严谨的子集」，
     * 是把 91% 的真实诊断当噪声扔掉，而队列人数看起来完全正常。
     *
     * <p><b>为什么用 EXISTS 而不是 JOIN：</b>一次住院有多个诊断
     * （实测「其它诊断」就有 56,002 条）。JOIN 会让队列按诊断条数膨胀，
     * 「共 N 条」与列表条数对不上、而且一句错都不报。EXISTS 只判存在性。
     *
     * <p><b>为什么不匹配 is_primary：</b>按诊断名反查要覆盖<b>全部</b>诊断类型：
     * 「查糖尿病患者的 ICU 队列」若只匹配主要诊断，会漏掉所有把糖尿病
     * 写在「其它诊断」里的病人——而那恰恰是多数。主要诊断只用于<b>展示</b>
     * （见 ResearchQueryService 里 is_primary_final 那一列），两件事不能混。
     *
     * <p><b>【ALL 必须生成 N 个独立的 EXISTS，这是本方法最要紧的一句】</b>
     * 一行诊断只有一个 {@code diag_name}。若为了「省一个子查询」把「且」写成
     * 一个 EXISTS 里的两个 LIKE 相 AND：
     * <pre>EXISTS (… AND diag_name LIKE '%脓毒症%' AND diag_name LIKE '%肾损伤%')</pre>
     * 这个条件是<b>恒假</b>的——没有任何一行的 diag_name 能同时包含两个不同的病名。
     * 于是「脓毒症合并急性肾损伤」永远查出 0 人。更糟的是它<b>不报错</b>：
     * 研究者看到「共 0 条」，第一反应是「我们院没有这样的病人」，
     * 而不是「查询写错了」。要「且」，就必须让每个诊断各自命中一行——即 N 个子查询。
     *
     * <p><b>ANY 则正好相反，必须合成一个 EXISTS：</b>写成 N 个 EXISTS 再用 OR 连，
     * 语义上也对（同一批人），但数据库要跑 N 次子查询。合成一个带 OR 的 EXISTS，
     * 一次扫描就能判定，且语义完全等价（命中任一行即成立）。
     *
     * <p><b>性能：为什么 LIKE '%x%' 用不上索引也不用改。</b>
     * diag_name 上有 idx_fact_diagnosis_name，但前导通配的 LIKE 无法用它，
     * 这里是有意接受全表扫：表只有 7 万行级，全表扫在毫秒级。
     * 写清这一条，是为了别让后来的人以为「漏了索引」而去加一个
     * 永远不会被用到的索引，或者更糟——把 LIKE 改成等值匹配以「用上索引」。
     */
    private static Condition diagnosisStep(CohortFilter f, String db) {
        List<String> kws = f.diagnosisKeywords();
        // 公共前缀：连表条件与过滤条件都在里面，只有 LIKE 部分随模式变化
        String head = "EXISTS (SELECT 1 FROM " + db + ".fact_diagnosis dg"
                + "  WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'"
                + "    AND ";
        List<String> frags = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        if (f.diagnosisMode() == CohortFilter.MatchMode.ANY) {
            List<String> likes = new ArrayList<>(kws.size());
            for (String kw : kws) {
                likes.add("dg.diag_name LIKE ?");
                params.add("%" + kw + "%");
            }
            frags.add(head + "(" + String.join(" OR ", likes) + "))");
        } else {
            // 每个关键词一个独立子查询，可分别命中不同的诊断行（见方法注释）
            for (String kw : kws) {
                frags.add(head + "dg.diag_name LIKE ?)");
                params.add("%" + kw + "%");
            }
        }

        // 步骤名带上连接方式：漏斗图上「诊断 2 项」看不出是且还是或，
        // 而这两者的人数一增一减，正是研究者最需要当场核对的地方。
        // 【连接词两侧不留空格】这是漏斗图例与 STROBE 流程图上的标签，
        // 宽度有限；「」本身已经起了分隔作用，再加空格等于同一件事做两遍，
        // 在窄图例里会长到被截断——而截断恰好会截掉「或」这个关键信息。
        List<String> quoted = new ArrayList<>(kws.size());
        for (String kw : kws) {
            quoted.add("「" + kw + "」");
        }
        String label = kws.size() == 1
                ? "诊断" + quoted.get(0)
                : "诊断" + String.join(f.diagnosisMode().label(), quoted);
        return new Condition(label, frags, params);
    }

    /**
     * 观察项 / 检验条件的通用编译。
     *
     * <p><b>两张表的关联粒度相反，故本方法必须由调用方传入关联谓词：</b>
     * {@code fact_observation} 有 {@code stay_id}（实测 2,652,361 行<b>全部</b>
     * 落在 {@code [in_depart_time, out_depart_time]} 内，按 stay 关联一条不丢）；
     * 而 {@code fact_lab} <b>没有</b> {@code stay_id}，只能按
     * {@code encounter_id} 关联，那意味着「该次住院期间」——<b>含入 ICU 之前</b>。
     * 这不是取舍，是表结构决定的：把入科前的基线检验强行摊到某个停留上，
     * 会让基线肌酐归属错人，而基线肌酐正是 KDIGO 分期最敏感的一步。
     * 要限定到 ICU 早期，用 {@code withinHours}。
     *
     * <p><b>【「且」必须是 N 个独立 EXISTS，与诊断同理】</b>
     * 一个停留有成千上万条观察项/检验，一行只有一个 {@code item_id} 与一个
     * {@code item_value}。若把「心率 &lt;50 且 收缩压 &lt;90」写成同一个 EXISTS 里的
     * 两个条件相 AND，那就变成「要求<b>同一条测量记录里</b>心率与收缩压同时异常」——
     * 而监护仪不会把两个项目写在同一行。结果恒假，且不报错。
     * 每个条件各自命中一行，才是「这个病人同时出现过这两种异常」。
     *
     * <p><b>「或」则合成一个 EXISTS 内部 OR</b>：语义等价，且少跑 N−1 次子查询。
     *
     * <p><b>两个边界都为空 = 只判「做过这个项目」</b>，此时不生成任何数值谓词。
     * 这正是「做了什么项目的检验患者」这个问题的答案。
     */
    private static Condition itemStep(String label, List<ItemFilter> items,
                                      CohortFilter.MatchMode mode, String wholeScope,
                                      String db, boolean mysql, String table, String alias,
                                      String joinPred, String timeCol, String valueCol,
                                      String module, boolean indexed) {
        if (indexed) {
            joinPred += " AND " + alias + ".patient_id = s.patient_id";
            if (module.equals("observe")) joinPred += " AND o.encounter_id = s.encounter_id";
        }
        String head = "EXISTS (SELECT 1 FROM " + db + "." + table + " " + alias
                + "  WHERE " + joinPred + " AND " + alias + ".del_flag = '0'"
                + "    AND ";
        List<String> frags = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        if (mode == CohortFilter.MatchMode.ANY) {
            // 合成一个 EXISTS，内部 OR：语义等价于 N 个 EXISTS 再 OR，但只扫一次
            List<String> ors = new ArrayList<>(items.size());
            for (ItemFilter it : items) {
                ors.add("(" + itemPredicate(it, db, mysql, alias, timeCol, valueCol,
                        module, params, indexed) + ")");
            }
            frags.add(head + "(" + String.join(" OR ", ors) + "))");
        } else {
            for (ItemFilter it : items) {
                frags.add(head + itemPredicate(it, db, mysql, alias, timeCol, valueCol,
                        module, params, indexed) + ")");
            }
        }

        // 步骤名带上时间口径：「观察项 2 项」看不出是全程还是入科 6 小时，
        // 而这两者的人数可能差一倍——漏斗标签会被原样抄进标书与 STROBE 流程图。
        List<String> quoted = new ArrayList<>(items.size());
        for (ItemFilter it : items) {
            quoted.add("「" + it.describe(wholeScope) + "」");
        }
        String stepLabel = items.size() == 1
                ? label + quoted.get(0)
                : label + String.join(mode.label(), quoted);
        return new Condition(stepLabel, frags, params);
    }

    /**
     * 单个项目条件的 SQL 谓词。<b>参数按 SQL 文本顺序追加</b>——顺序错位不会报错，
     * 只会把条件绑到另一个值上，查出来的人数不对而无从追查。
     *
     * <p><b>项目用 {@code item_code} 而不是 {@code item_id} 定位</b>：
     * 字典是重装式的，实测 {@code MAX(id) - COUNT(*)} 已达 6,891，同一个项目
     * 每次重装都会换 id。条件里存 id 的话，字典重建后<b>同一份 filter_json
     * 会静默指向另一个项目</b>。
     *
     * <p><b>这里刻意不过滤 {@code dim_item.del_flag}</b>：子查询的职责是
     * 「把编码解析成代理键」，不是在列目录。若要求字典行未删除，
     * 一个被软删的项目下已有的历史事实就会变得无法筛选——
     * 而那些事实本身并没有被删。
     */
    private static String itemPredicate(ItemFilter it, String db, boolean mysql, String alias,
                                        String timeCol, String valueCol, String module,
                                        List<Object> params, boolean indexed) {
        List<String> parts = new ArrayList<>(4);
        String sameUnit = indexed && it.hasValueBound()
                ? " AND (di.item_unit IS NULL OR TRIM(di.item_unit) = '' OR "
                    + (mysql ? "BINARY " : "") + "TRIM(" + alias + ".item_unit) = TRIM(di.item_unit))" : "";
        parts.add(alias + ".item_id IN (SELECT di.id FROM " + db + ".dim_item di"
                + " WHERE di.source_module = ? AND di.item_code = ?" + sameUnit + ")");
        params.add(module);
        params.add(it.itemCode());

        if (indexed && module.equals("lab") && it.hasValueBound()) {
            parts.add(alias + ".parse_status='numeric' AND " + alias + ".comparator IS NULL");
        }
        if (indexed && it.hasWindow()) {
            parts.add(windowPredicate(timeCol, mysql));
            params.add(it.withinHours());
        } else if (it.hasWindow()) {
            // 「入科 N 小时内」= 距入科时间的小时数落在 [0, N]。
            // 用 TIMESTAMPDIFF / DATEDIFF 而不是 DATE_ADD(INTERVAL ? HOUR)：
            // 后者要让占位符出现在 INTERVAL 里，两种方言写法还不一样；
            // 而「小时差」这套表达式本类已有的 losDaysExpr 就是这么处理的。
            String h = hoursSinceIn(timeCol, mysql);
            parts.add(h + " >= 0");
            parts.add(h + " <= ?");
            params.add(it.withinHours());
        }
        if (it.min() != null) {
            parts.add(valueCol + " >= ?");
            params.add(it.min());
        }
        if (it.max() != null) {
            parts.add(valueCol + " <= ?");
            params.add(it.max());
        }
        return String.join(" AND ", parts);
    }

    /**
     * 「距入科时间的小时数」表达式，双方言。
     *
     * <p>MySQL/MariaDB 用 {@code TIMESTAMPDIFF}，DM8 用 {@code DATEDIFF}——
     * 与 {@link #losDaysExpr} 同一组函数、同一套分支理由。
     * 两个分支都返回可比较的整数，故边界值仍走 {@code ?} 绑定。
     */
    static String hoursSinceIn(String timeCol, boolean mysql) {
        return mysql
                ? "TIMESTAMPDIFF(HOUR, s.in_depart_time, " + timeCol + ")"
                : "DATEDIFF(HOUR, s.in_depart_time, " + timeCol + ")";
    }

    private static String windowPredicate(String time, boolean mysql) {
        String end = mysql ? "DATE_ADD(s.in_depart_time, INTERVAL ? HOUR)" : "DATEADD(HOUR, ?, s.in_depart_time)";
        return time + " >= s.in_depart_time AND " + time + " <= " + end
                + " AND (s.out_depart_time IS NULL OR " + time + " <= s.out_depart_time)";
    }

    /** 组合规则的窗口按精确时间戳比较，出科后同一住院的检验不能落入早期窗口。 */
    private static Condition groupItem(CohortFilter rule, String db, boolean mysql) {
        boolean lab = !rule.labs().isEmpty();
        ItemFilter item = lab ? rule.labs().get(0) : rule.observations().get(0);
        String table = lab ? "fact_lab" : "fact_observation";
        String time = lab ? "v.check_time" : "v.item_time";
        List<Object> values = new ArrayList<>();
        StringBuilder sql = new StringBuilder("EXISTS (SELECT 1 FROM ").append(db).append('.').append(table)
                .append(" v WHERE v.del_flag='0' AND v.patient_id=s.patient_id AND v.encounter_id=s.encounter_id");
        if (!lab) sql.append(" AND v.stay_id=s.id");
        sql.append(" AND v.item_id IN (SELECT di.id FROM ").append(db)
                .append(".dim_item di WHERE di.source_module=? AND di.item_code=?)");
        values.add(lab ? "lab" : "observe");
        values.add(item.itemCode());
        if (item.hasWindow()) {
            sql.append(" AND ").append(windowPredicate(time, mysql));
            values.add(item.withinHours());
        }
        if (lab && (item.min() != null || item.max() != null)) {
            sql.append(" AND v.parse_status='numeric' AND v.comparator IS NULL");
        }
        if (item.min() != null) {
            sql.append(" AND v.item_value >= ?");
            values.add(item.min());
        }
        if (item.max() != null) {
            sql.append(" AND v.item_value <= ?");
            values.add(item.max());
        }
        return new Condition(rule.describe().get(0), List.of(sql.append(')').toString()), values);
    }

    /** 区间的中文回显：两端都空时为"不限"，只有一端时写开区间 */
    private static String rangeText(Object min, Object max, String unit) {
        if (min == null && max == null) {
            return "不限";
        }
        if (min == null) {
            return "≤" + numText(max) + unit;
        }
        if (max == null) {
            return "≥" + numText(min) + unit;
        }
        return numText(min) + "–" + numText(max) + unit;
    }

    /**
     * 数值转自然文本：整数不带小数位。
     *
     * <p>JSON 数字经 Jackson 反序列化后一律是 {@code Double}，直接拼接会得到
     * 「SOFA ≥2.0」「停留 ≥1.0天」。这些标签会被原样抄进标书与本论文的
     * STROBE 流程图，多一位无意义小数属于可见瑕疵。此处统一收口。
     */
    private static String numText(Object v) {
        if (v == null) {
            return "—";
        }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                return String.valueOf((long) d);
            }
            // 非整数（如停留 0.5 天）去掉末尾多余的 0，最多保留两位
            return String.valueOf(Math.round(d * 100) / 100.0);
        }
        return String.valueOf(v);
    }

    /** 评分区间作为一个整体步骤，不拆成两步 */
    private static void addScoreStep(List<Condition> steps, String db, String table,
                                     String column, String label, Double min, Double max,
                                     String batch) {
        if (min == null && max == null) {
            return;
        }
        String sub = scoreSub(db, table, column, batch);
        List<String> frag = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (min != null) {
            frag.add(sub + " >= ?");
            params.add(min);
        }
        if (max != null) {
            frag.add(sub + " <= ?");
            params.add(max);
        }
        steps.add(new Condition(label + " " + rangeText(min, max, ""), frag, params));
    }

    /**
     * 编译 WHERE 条件（不含 {@code WHERE} 关键字）。
     *
     * <p>由 {@link #compileSteps} 拼接而成——<b>刻意不在这里重写一遍条件</b>：
     * 两处各写一遍是「漏斗与总数悄悄不一致」的唯一成因。
     *
     * @param f       筛选条件
     * @param db      目标库名，用于子查询里的库名限定
     * @param mysql   目标库是否 MySQL 系。<b>必须由连接元数据判定</b>，
     *                不能用库名判断——研究库名 {@code zing_ccr_db_prod} 里
     *                既没有 mysql 也没有 dm 字样，按名字猜必然猜错。
     */
    public static Compiled compile(CohortFilter f, String db, boolean mysql) {
        return compile(f, db, mysql, null);
    }

    /**
     * 带「派生快照批次」的版本 —— 生产路径用这个。
     *
     * <p>批次必须与 {@code Table1Service} / {@code DatasetBuilderService}
     * 读到的是同一个，否则「按 SOFA≥8 筛出 200 人」与「Table 1 里 SOFA 的中位数」
     * 会建立在两份不同的数据上，而两边各自都算得通。
     *
     * @param batch 派生批次（见 {@link DerivedSnapshot#resolve}）；null = 不钉批次
     */
    public static Compiled compile(CohortFilter f, String db, boolean mysql, String batch) {
        List<String> parts = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (Condition cond : compileSteps(f, db, mysql, batch)) {
            parts.addAll(cond.fragments());
            params.addAll(cond.params());
        }
        return new Compiled(String.join(" AND ", parts), params);
    }

    /** 年龄表达式：入科年 − 出生年。别名 s / p 由调用方的 FROM 子句固定 */
    static String ageExpr() {
        return "(YEAR(s.in_depart_time) - p.birth_year)";
    }

    /** 停留天数：优先用已算好的 los_hours，缺失时退回按出入科时间差折算 */
    static String losDaysExpr(boolean mysql) {
        String hours = mysql
                ? "TIMESTAMPDIFF(HOUR, s.in_depart_time, s.out_depart_time)"
                : "DATEDIFF(HOUR, s.in_depart_time, s.out_depart_time)";
        return "COALESCE(s.los_hours, " + hours + ") / 24.0";
    }

    /**
     * 「给定日期的次日 00:00」的函数形态，参数由调用方以占位符绑定。
     *
     * <p>MySQL 系用 {@code DATE_ADD(?, INTERVAL 1 DAY)}；
     * DM8 用 {@code DATEADD(DAY, 1, ?)}（DM8 不支持 MySQL 的 DATE_ADD 写法）。
     * <b>两个分支都用 {@code ?}</b>——日期值仍走参数绑定，
     * 与「本类不拼任何值」的承诺一致；虽然日期已过格式校验，
     * 但一旦允许「这个是安全的所以可以拼」，边界就会逐步失守。
     */
    static String nextDay(boolean mysql) {
        return mysql ? "DATE_ADD(?, INTERVAL 1 DAY)" : "DATEADD(DAY, 1, ?)";
    }

    /**
     * 排序子句。
     *
     * <p>列名同样只来自白名单常量（见 {@link CohortFilter#SORTABLE}），
     * 不接收外部输入；{@code filter.sortBy()} 已由 Parser 校验过。
     * 每个分支都带确定性 tie-breaker（{@code s.id}）——按评分排序时
     * 大量患者同分，没有 tie-breaker 会让分页结果在两次查询间漂移。
     */
    public static String orderBy(CohortFilter f, String db, boolean mysql) {
        return orderBy(f, db, mysql, null);
    }

    /**
     * 带「派生快照批次」的排序版本。
     *
     * <p>排序用到的 {@code sofa_total} / {@code total_score} / {@code stage}
     * 与筛选走的是同一个 {@link #scoreSub}，故批次也必须一致 ——
     * 否则「按 SOFA 降序取前 20」会按跨批 MAX 排，而页面显示的是单批值，
     * 用户会看到一排「名不副实」的顺序。
     */
    public static String orderBy(CohortFilter f, String db, boolean mysql, String batch) {
        String col = switch (f.sortBy()) {
            case "losDays" -> losDaysExpr(mysql);
            case "age" -> ageExpr();
            case "sofa" -> scoreSub(db, "derived_sofa", "sofa_total", batch);
            case "apache2" -> scoreSub(db, "derived_apache2", "total_score", batch);
            case "kdigo" -> scoreSub(db, "derived_kdigo", "stage", batch);
            default -> "s.in_depart_time";
        };
        return " ORDER BY " + col + (f.sortDesc() ? " DESC" : " ASC") + ", s.id ASC";
    }

    /**
     * 「该停留的某个派生指标值」的相关子查询。
     *
     * <p><b>为什么 {@code MAX} 之前必须先钉批次：</b>派生表按批次累积
     * （{@code DerivedLoadTemplate} 只删本批），同停留会在多个批次里各有一行。
     * 这个 {@code MAX} 的原始理由是防扇出，但在多批共存后它实际上是
     * 「跨多次装载取最大值」—— 去重手段悄悄兼任了取值口径。
     * 本方法把"取哪一批"显式前置：{@code batch} 非空时子查询只命中一批，
     * {@code MAX} 才退回它本来的职责（同一批内的多行去重）。
     *
     * @param batch {@link DerivedSnapshot} 解析出的批号；null 表示沿用旧口径
     *              （跨批次取 MAX，仅用于历史数据集复现，不可用于新计算）
     */
    private static String scoreSub(String db, String table, String column, String batch) {
        return "(SELECT MAX(d." + column + ") FROM " + db + "." + table
                + " d WHERE d.stay_id = s.id AND d.del_flag = '0'"
                + DerivedSnapshot.filter("d", batch) + ")";
    }
}

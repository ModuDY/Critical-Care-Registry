package com.ccr.web;

import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.DerivedSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 页面真实数据查询。
 *
 * <p><b>本类的核心原则：查不到就如实说查不到，绝不退回占位数据。</b>
 * 占位数据的危险在于——它看起来像真数据。一个有 6,609 个停留的数据库
 * 和一个硬编码「6,609」的页面，在截图里完全一样。若接口在数据库连不上时
 * 静默回退到占位值，评审的人会以为看到了真实队列。
 *
 * <p>因此每个响应都带两个诚实标记：
 * <ul>
 *   <li>{@code placeholder: false} —— 这不是演示数据；</li>
 *   <li>{@code degraded: true} + {@code note} —— 数据不全的原因。</li>
 * </ul>
 * 数据库连不上时返回 {@code error} 字段和空数据，而不是假数据。
 */
@Service
public class ResearchQueryService {

    /**
     * 评分解析「成功」的状态取值。
     *
     * <p><b>实测四种，不是单一的 {@code ok}：</b>
     * {@code coded}(228,719) / {@code numeric}(271,138) / {@code text}(68,287)
     * / {@code coded_partial}(47)。若按 {@code parse_status='ok'} 判定，
     * 57 万行会全部变「不通过」——一个看起来极严重、实际只是判据写错的结论。
     */
    static final List<String> PARSE_OK = List.of("coded", "numeric", "text", "coded_partial");

    /** 评分解析「失败」的状态取值：空值与数值越界。 */
    static final List<String> PARSE_FAIL = List.of("empty", "out_of_range");

    /** SOFA「完整」的缺项阈值：六项全有才算，缺任一项都只是已知部分的下界。 */
    static final int SOFA_COMPLETE_MISSING = 0;

    /** 趋势图窗口：源库跨度 66 个月，只展示近 24 个月 */
    static final int TREND_MONTHS = 24;

    /**
     * 标量计数的超时（秒）。
     *
     * <p>取值依据：正常 COUNT 在 {@code fact_score}（113 万行）上约 0.3–1 秒，
     * 在 {@code fact_lab}（百万行）上 1–3 秒。给 15 秒留足了十倍余量，
     * 又不至于让一个卡住的请求永远占着线程。
     */
    static final int SCALAR_TIMEOUT_SECONDS = 15;

    private static final Logger log = LoggerFactory.getLogger(ResearchQueryService.class);
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());

    private final DataSourceRegistry registry;
    private final String db;

    public ResearchQueryService(DataSourceRegistry registry,
                                com.ccr.config.DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /** 首页 KPI：全部来自真实表，每个数值都写明它代表什么 */
    public Map<String, Object> kpis() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> items = new ArrayList<>();

        try (Connection c = registry.getResearch().getConnection()) {
            // 【先钉批次，再谈去重】本方法有 3 条语句读派生表（sofa / kdigo / apache2）。
            // 派生表按批次累积：DerivedLoadTemplate 重装只删本批
            // （DELETE ... WHERE load_batch = ?），历次装载的行同时留在表里 ——
            // 实测某院四张派生表各有 3 个批次、每批 6,623 行，且每个 stay 三批都有行。
            //
            // COUNT(DISTINCT stay_id) 收得住「数了几个人」，收不住「这个人的值取自哪一次装载」。
            // 同一 stay 在 A 批 missing_item_count=3、在 B 批=2 时，跨批的 DISTINCT 会把
            // 「某一批里存在齐全行」这件事合并成「该 stay 齐全」，而单批口径下它并不齐全；
            // 实测 derived_apache2.total_score 有 1,663/6,623（25%）例跨批取值不一致，
            // sofa 231 例、kdigo 133 例。故批次必须前置成读取条件，
            // COUNT(DISTINCT) 才退回它本来的职责（同一批内防同停留多行）。
            String b = DerivedSnapshot.resolve(c, db);

            // 【本方法原先一次请求发 19 条 SQL，现压到 6 条】
            //
            // 合并的依据是「同一张表、同一 WHERE」：dim_stay 的 COUNT(*) 与
            // COUNT(DISTINCT patient_id) 走的是同一个访问路径，扫描量完全相同。
            // 分成两次查并不比一次便宜，只是白付一次网络往返 + 解析开销。
            // 同理 derived_sofa 的两个计数、derived_kdigo 的两个计数、
            // derived_apache2 的两个聚合，都可以一条 SQL 出全部值。
            //
            // 注意：合并只发生在「同表多次聚合」。跨表合并（如把 fact_input
            // 与 fact_output 塞进 UNION）没有收益——照样扫两张表，
            // 却让 SQL 复杂到难以核对。故那一条仍保持两次查询。
            Map<String, Number> stay = ScalarQuery.values(c,
                    "SELECT COUNT(*) AS stays,"
                            + " COUNT(DISTINCT patient_id) AS patients"
                            + " FROM " + db + ".dim_stay WHERE del_flag = '0'",
                    "stays", "patients");

            // fact_score 单独一条：它没有 WHERE，与 dim_stay 无关，跨表合并无收益
            long scores = ScalarQuery.longValue(
                    ScalarQuery.values(c, "SELECT COUNT(*) AS n FROM " + db + ".fact_score", "n"),
                    "n");

            // 派生表：一次查两个计数。
            // 【必须按 stay_id 去重】派生表每批各写一行/停留，换批号重跑会留下旧批
            // （幂等只保证同批不重复）。实测 {prod-20261101, full-20261101} 两批
            // 各 6,623 行，COUNT(*) 会显示 13,246「例」，而实际只有 6,623 个停留。
            //
            // 【不能用 SUM(CASE WHEN ...) 替代第二个 COUNT(DISTINCT)】六项齐全的停留
            // 可能有多个批次行，SUM 会把同一停留数两次，而 DISTINCT 不会。
            // 这正是本轮最容易写错的地方，故保留两个独立的 COUNT(DISTINCT)。
            //
            // 【钉批次】missing_item_count 是逐行取值，跨批被 DISTINCT 合并后
            // 判定会偏向「齐全」；加批次谓词后两个计数都只看同一批装载。
            Map<String, Number> sofaStat = ScalarQuery.values(c,
                    "SELECT COUNT(DISTINCT stay_id) AS sofa,"
                            + " COUNT(DISTINCT CASE WHEN missing_item_count = "
                            + SOFA_COMPLETE_MISSING
                            + " THEN stay_id END) AS sofaComplete"
                            + " FROM " + db + ".derived_sofa"
                            + derivedBatchPredicate("derived_sofa", b),
                    "sofa", "sofaComplete");

            long stays = ScalarQuery.longValue(stay, "stays");
            long patients = ScalarQuery.longValue(stay, "patients");
            long sofa = ScalarQuery.longValue(sofaStat, "sofa");
            long sofaComplete = ScalarQuery.longValue(sofaStat, "sofaComplete");

            // 【单位列必须与取值同一口径，逐行核】这一块的三个数有两种粒度：
            //   ICU 停留 = COUNT(DISTINCT stay_id)  → 条
            //   SOFA 已算 = COUNT(DISTINCT stay_id) → 条
            //   去重患者  = COUNT(DISTINCT patient_id) → 人（写在取值列里，不是单位列）
            // 此前两行停留数都标「例」。同一张表里「6,623 例」会被读成 6,623 个病人，
            // 而 A 院实际是 6,623 条停留 / 6,279 个注册号 —— 差的那部分是同一病人
            // 多次入 ICU。这种单位错不会报错、不会让页面异常，只会让抄数字的人
            // 把「停留数」当「病例数」写进方法学部分。
            items.add(item("ICU 停留", String.format("%,d", stays),
                    "去重患者 " + String.format("%,d", patients) + " 人", "条"));
            items.add(item("评分记录", String.format("%,d", scores),
                    "六种评分，按 score_code 区分", "条"));
            items.add(item("SOFA 已算", String.format("%,d", sofa),
                    "六项齐全的 " + String.format("%,d", sofaComplete) + " 个", "条"));

            // 三条事实表的计数。每条都同时服务于 dataNote()，
            // 故在这里算一次并把结果传下去——原来 dataNote() 会各重算一遍，
            // 等于同一张百万行表在同一请求内被数两次。
            //
            // 【为什么必须用别名取值】三个 COUNT(*) 结果都是 long，
            // 按位置取（getLong(1)/(2)/(3)）一旦顺序调整就静默取错值。
            Map<String, Number> facts = ScalarQuery.values(c,
                    "SELECT COUNT(*) AS bloodgas FROM " + db + ".fact_bloodgas",
                    "bloodgas");
            long bloodgas = ScalarQuery.longValue(facts, "bloodgas");

            Map<String, Number> lab = ScalarQuery.values(c,
                    "SELECT COUNT(*) AS n FROM " + db + ".fact_lab", "n");
            long labRows = ScalarQuery.longValue(lab, "n");

            Map<String, Number> io = ScalarQuery.values(c,
                    "SELECT (SELECT COUNT(*) FROM " + db + ".fact_input) AS inRows,"
                            + " (SELECT COUNT(*) FROM " + db + ".fact_output) AS outRows",
                    "inRows", "outRows");
            long ioRows = ScalarQuery.longValue(io, "inRows")
                    + ScalarQuery.longValue(io, "outRows");

            items.add(item("血气记录", String.format("%,d", bloodgas),
                    "PaO2 / FiO2 / 乳酸 三项", "条"));
            // 下面三项是 2026-11 补齐的事实层通道。分别列出而不是合并成「事实记录总数」：
            // 它们的粒度、覆盖人群、可用性都不同（检验是住院级、观测是停留级），
            // 合成一个数会掩盖「某一张还是 0」这种真问题。
            items.add(item("检验记录", String.format("%,d", labRows),
                    "血小板 / 总胆红素 / 肌酐", "条"));
            items.add(item("观测记录", String.format("%,d", observationCount(c)),
                    "生命体征 / 护理观察", "条"));
            items.add(item("出入量", String.format("%,d", ioRows),
                    "入量 + 出量（按 dim_item.io_type 分流）", "条"));
            // KDIGO：同样按 stay_id 去重。分期只统计非空（stage IS NOT NULL），
            // 因为「有停留但输入全缺」的行走的是 stage=NULL 分支——
            // 把它算进分母会让「已分期比例」看起来高得离谱。
            //
            // 两个计数合成一条。这里同样不能用 SUM(CASE...) 代替 COUNT(DISTINCT)：
            // 同一停留可能有多批次行，"stage>=1 的行数" 与 "stage>=1 的停留数" 不等。
            // 【钉批次】stage 也是逐行取值：跨批时同一 stay 可能在 A 批已分期、B 批未分期，
            // 不钉批次的话「已分期」「AKI」两个数各自取自不同装载，彼此不可解释。
            Map<String, Number> kdigo = ScalarQuery.values(c,
                    "SELECT COUNT(DISTINCT CASE WHEN stage IS NOT NULL THEN stay_id END) AS staged,"
                            + " COUNT(DISTINCT CASE WHEN stage >= 1 THEN stay_id END) AS aki"
                            + " FROM " + db + ".derived_kdigo"
                            + derivedBatchPredicate("derived_kdigo", b),
                    "staged", "aki");
            long kdigoStaged = ScalarQuery.longValue(kdigo, "staged");
            long kdigoAki = ScalarQuery.longValue(kdigo, "aki");
            items.add(item("KDIGO 已分期", String.format("%,d", kdigoStaged),
                    "其中 AKI（≥1 期）" + String.format("%,d", kdigoAki) + " 例", "例"));

            // APACHE II：同样按 stay_id 去重。这里<b>不</b>统计「满分项齐全」的比例作为
            // 主数值，因为 12 项里有 4–5 项事实层根本没有来源（pH / 钠 / 钾 / 压积 / 白细胞），
            // 齐全项永远到不了 12，显示「齐全 0 例」会被误读成「装载失败」。
            // 改为报「已算例数 + 平均缺项数」，缺项数是这套评分当前可信度的直接度量。
            //
            // 原先这是两条 SQL（COUNT(DISTINCT) + AVG），合并成一条。
            // 【AVG 必须用 getObject 取成 double】用 getLong 会把 5.4 截成 5，
            // 平均缺项数这种小数指标失真且看不出来 —— ScalarQuery 内部用 getObject 规避。
            //
            // 【钉批次对 AVG 尤其必要】AVG(missing_item_count) 是逐行平均：
            // 同一 stay 在 3 个批次里各占一行，跨批时它被计 3 次，
            // 且三次取值不同（25% 的 stay 如此），于是「平均缺项数」既不是
            // 任一单批的值、也不是按停留平均的值，无法解释。
            // 钉死批次后 AVG 的分母才是「一批内的行数」。
            Map<String, Number> apache = ScalarQuery.values(c,
                    "SELECT COUNT(DISTINCT stay_id) AS stays,"
                            + " AVG(missing_item_count) AS avgMissing"
                            + " FROM " + db + ".derived_apache2"
                            + derivedBatchPredicate("derived_apache2", b),
                    "stays", "avgMissing");
            long apacheStays = ScalarQuery.longValue(apache, "stays");
            double apacheAvgMissing = ScalarQuery.doubleValue(apache, "avgMissing");
            items.add(item("APACHE II 已算", String.format("%,d", apacheStays),
                    apacheStays == 0 ? "12 项中 4–5 项无数据源，见缺项说明"
                            : "平均缺 " + String.format("%.1f", apacheAvgMissing) + " 项（12 项中）",
                    "例"));
            m.put("items", items);

            // 把已算出的事实层行数传下去，避免 dataNote() 重新 COUNT 一遍。
            // 原来这里对 fact_lab / fact_input / fact_output 各再查一次，
            // 同一张百万行表在同一请求内被数了两次。
            m.put("dataNote", dataNote(c,
                    new FactPresence(labRows > 0, ioRows > 0)));
        } catch (SQLException e) {
            log.error("KPI 查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("items", List.of());
        }
        return m;
    }

    /**
     * 事实层「有没有数据」的已知结论，由调用方传入。
     *
     * <p><b>为什么要显式传而不是在 dataNote 里自己查：</b>
     * {@code dataNote()} 原来对 {@code fact_lab / fact_input / fact_output}
     * 各做一次 {@code COUNT(*)}，而 {@code kpis()} 为了显示 KPI 刚刚已经数过一遍。
     * 同一张百万行的表在同一请求内被数两次，
     * 第二次纯属重复劳动 —— 扫描量完全相同，结果也必然相同。
     *
     * <p>用一个布尔而不是行数：dataNote 只需要知道「有没有」，
     * 传行数会让它有机会拿去做别的判断，反而把两个不同的问题混在一起。
     */
    private record FactPresence(boolean lab, boolean io) {
    }

    /**
     * 数据完整性说明：按<b>实际缺哪张表</b>生成，而不是写死一句话。
     *
     * <p>硬编码「实验室与观测未装载」在装载完成后会变成假话，而评审看到的
     * 是一句看起来专业、实际已经过期的话。这里逐项探测事实层是否有数，
     * 只把真正缺的列出来。
     *
     * @param known 已由调用方算出的事实层存在性。避免重复 COUNT 百万行表
     */
    private String dataNote(Connection c, FactPresence known) throws SQLException {
        List<String> missing = new ArrayList<>();
        if (!known.lab()) {
            missing.add("实验室检验");
        }
        // 【只判断「有没有」，不数总量】这里原来写的是 COUNT(*)==0，
        // 对 fact_observation 来说那是一次读盘的全表扫描（8 GB / 128 MB buffer pool）。
        // 判断存在性用 SELECT 1 ... LIMIT 1，走 load_batch 或主键前缀，代价可忽略。
        if (!existsObservation(c)) {
            missing.add("观测");
        }
        if (!known.io()) {
            missing.add("出入量");
        }
        if (missing.isEmpty()) {
            return "五类事实层均已装载；SOFA 的呼吸/神经/凝血/肝/肾项可用，"
                    + "循环项仍缺升压药事实；KDIGO 肌酐标准可算，尿量标准缺体重（源库仅约 1% 有值）；"
                    + "APACHE II 12 项中 pH / 血钠 / 血钾 / 红细胞压积 / 白细胞在事实层无来源，"
                    + "这几项按缺项处理而非代 0，故总分是下界";
        }
        return "尚未装载：" + String.join("、", missing)
                + "；依赖它们的 SOFA 项与 KDIGO 分期暂时算不出";
    }

    /**
     * 首页趋势：近 24 个月每月入 ICU 停留数（真实按月聚合，不是硬编码 7 个点）。
     *
     * <p><b>同一条语义要写两侧方言：</b>
     * MySQL/MariaDB 用 {@code DATE_FORMAT(...,'%Y-%m')} + {@code LIMIT}；
     * DM8 无 {@code DATE_FORMAT}、不认 {@code LIMIT}，
     * 改用 {@code TO_CHAR(...,'YYYY-MM')} 分组、{@code ROWNUM} 限行。
     * 只在 MySQL 一侧写死，B 院 DM8 上首页会直接 SQL 报错。
     */
    public Map<String, Object> trend() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<String> labels = new ArrayList<>();
        List<Long> values = new ArrayList<>();

        // 只取近 24 个月：实测源库跨度 2020-11 至 2026-05 共 66 个月，
        // 全塞给一条趋势线会让最近的变化被压成一条平线，页面也放不下。
        // 按时间倒序取 24 个月再正序展示，保证最新月份留在图上。
        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);
            String sql = QueryDialect.monthlyStayCount(db, TREND_MONTHS, mysql);
            try (PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    labels.add(rs.getString("ym"));
                    values.add(rs.getLong("n"));
                }
            }
            m.put("labels", labels);
            m.put("values", values);
            m.put("months", TREND_MONTHS);
            if (labels.isEmpty()) {
                m.put("degraded", true);
                m.put("note", "dim_stay 里没有入科时间，无法按月聚合");
            }
        } catch (SQLException e) {
            log.error("趋势查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("labels", List.of());
            m.put("values", List.of());
        }
        return m;
    }

    /**
     * 真实队列表（支持结构化条件筛选，T5.2）。
     *
     * <p><b>只列出有真实停留的患者，不做任何编造。</b>
     * 取不到值就返回 null，不返回「重症肺炎」「存活」这类看起来合理的假值。
     * 诊断已接事实层（{@code fact_diagnosis}，行粒度=住院），
     * 每次住院取唯一一条主要诊断；源系统 2025 年才上线诊断，
     * 早年入院者本就为空——响应里的 {@code diagnosisCoverage} 就是这个缺口的大小。
     *
     * <p><b>筛选走 {@link com.ccr.web.cohort.CohortFilterSql} 编译的参数化 SQL。</b>
     * 不接收任何 SQL 片段：方案 §14.6 要求「仅生成受控 filter_json，禁止自由 SQL」。
     * 条件本身已由 {@code CohortFilterParser} 校验过取值域。
     *
     * <p><b>为什么同时返回 {@code total} 与 {@code rows}：</b>
     * total 是「符合条件的总数」，rows 是「本页拿到的」，两者在分页时必然不同。
     * 只返回其中一个，会让「共 N 条」在超过 limit 时变成谎报。
     *
     * @param filter 结构化筛选条件；{@code CohortFilter.empty()} 表示不筛选
     * @param limit  最多返回多少行
     * @param batch  派生快照批次（见 {@link DerivedSnapshot#resolve}）。
     *               {@code null} 表示由本方法自行解析「当前应读的那一批」；
     *               显式传入用于研究包复现某一次运行的口径
     */
    public Map<String, Object> cohort(com.ccr.web.cohort.CohortFilter filter, int limit,
                                      String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rows = new ArrayList<>();
        int safeLimit = Math.max(1, Math.min(limit, 500));

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);

            // 【先定批次，再编译条件】筛选条件里可能含 SOFA / APACHE II / KDIGO 区间，
            // 它们编译成形如 (SELECT MAX(d.col) ... WHERE d.stay_id = s.id) 的相关子查询。
            // 那个 MAX 原本是防扇出（一个停留多行会让 JOIN 变多行），但在多批共存后
            // 它实际是在「跨三次装载取最大值」—— 去重手段悄悄兼任了取值口径。
            // 批号必须在这里定下来并一路传进编译，不能等聚合时再说。
            String b = batch != null ? batch : DerivedSnapshot.resolve(c, db);

            // 【三个分母必须来自两份 WHERE，缺一不可 —— 这是本轮最容易做错的一处】
            //
            // whereClinical 只含临床条件：total / patientTotal / 三条覆盖率用它，
            // 语义与改动前逐字节相同。
            // whereUnit = 临床条件 + 分析单位/索引：只有 unitTotal 用它。
            //
            // 【为什么不能图省事让三者共用 whereUnit】
            // 那样 patientTotal 也会被索引谓词过滤，于是
            // 「命中条件的患者数」与「命中条件且留下首次的患者数」永远是同一个集合：
            //   · first_eligible 要求的 unitTotal == patientTotal 恒真；
            //   · first_stay     要求的 unitTotal <= patientTotal 也恒真（两边相等）。
            // 两条验收判据同时失去验证能力，而「两种索引被实现成了同一个」
            // 这种最该被发现的错误一条断言都不会红。
            //
            // 【两份条件不会分叉】它们出自 compileSteps 的同一个私有重载，
            // 差别只在 withUnit 这一个显式开关上（见 compileClinicalOnly 的注释）。
            com.ccr.web.cohort.CohortFilterSql.Compiled whereClinical =
                    com.ccr.web.cohort.CohortFilterSql.compileClinicalOnly(filter, db, mysql, b);
            com.ccr.web.cohort.CohortFilterSql.Compiled whereUnit =
                    com.ccr.web.cohort.CohortFilterSql.compile(filter, db, mysql, b);

            // 计数与取数共用同一份 FROM + WHERE，避免「算总数」和「查明细」
            // 用了不同条件——那种不一致会让「共 N 条」与列表条数永远对不上，
            // 而两边各自都跑得通，最难查。
            //
            // 【两份 FROM 抽成了 CohortFroms.of()，不要在方法体里各拼一遍】
            // 拼接逻辑一旦在两处各写一份，将来有人「顺手」把某一份的 WHERE 换成
            // whereUnit，两条验收恒等式就会重新变成恒真、彻底失去验证能力，
            // 而那个改动不会让任何一条单测变红。抽成方法后由
            // CohortFromsBindingTest 直接断言绑定关系（不连库，CI 必跑）。
            CohortFroms froms = CohortFroms.of(db, whereClinical, whereUnit);
            String from = froms.clinical();

            // 【停留数与患者数必须出自同一条 SQL】
            // total 是停留数（dim_stay 行数），patientTotal 是去重患者数。
            // 分两次查看着更直白，但两次之间隔着一次网络往返，装载进程随时可能
            // 提交新行 —— 于是「1,306 条停留 · 1,402 例患者」这种自相矛盾的组合
            // 会真的出现在页面上，而且两个数各自都对、都不报错，只有并排看才不对劲。
            // 同一条 SQL 的两个聚合取自同一个读视图，这种矛盾在结构上就不可能出现。
            //
            // 【别改 total 的语义】total 一直是、且只用于「共 N 条停留」；
            // patientTotal 是新增的第二个数，不是 total 的替代品。
            // 前端要的是「1,306 条停留 · 1,183 例患者」，两个数并排显示。
            Map<String, Number> cohortCounts = countCohortMany(c,
                    "SELECT COUNT(*) AS stays,"
                            + " COUNT(DISTINCT s.patient_id) AS patients" + from,
                    whereClinical.params(), "stays", "patients");
            long total = ScalarQuery.longValue(cohortCounts, "stays");
            // patient_id 为空的停留会被 COUNT(DISTINCT) 跳过（SQL 里 DISTINCT 不数 NULL），
            // 故 patientTotal 是「能归属到病人的停留覆盖了多少人」，可能略小于真实人数。
            // 不拿 COALESCE 补一个假 id：那会把所有无主停留并成「一个病人」。
            long patientTotal = ScalarQuery.longValue(cohortCounts, "patients");

            // 【unitTotal：按用户选定的分析单位与索引算出的分母】
            //
            // 【为什么它必须单独一条 SQL —— 这与 T02 原写的「同一条 SQL」相反，
            //  而原写法的目的（避免自相矛盾）在这里由另一种方式达成】
            // 若 unitTotal 与 total / patientTotal 共用 whereUnit，
            // patientTotal 也会被索引谓词过滤，「命中条件的患者数」与
            // 「命中条件且留下首次的患者数」就成了同一个集合：
            //   · first_eligible 要求的 unitTotal == patientTotal 恒真；
            //   · first_stay     要求的 unitTotal <= patientTotal 也恒真（两边相等）。
            // 两条验收判据同时失去验证能力，「两种索引被实现成同一个」这种最该被发现的
            // 错误一条断言都不会红。故 unitTotal 只能走 whereUnit，
            // 而 total / patientTotal 必须留在 whereClinical（改动前语义逐字节不变）。
            //
            // 【那「自相矛盾」怎么办】total 与 patientTotal 仍然同一条 SQL（既有纪律未动），
            // 两者之间不存在往返窗口。unitTotal 与它们隔着一次往返，理论上装载进程可能在
            // 两者之间提交新行 —— 但这个窗口与本接口既有的「计数与明细之间」的窗口同性质，
            // 而 unitTotal 只用于与 patientTotal 做数量级核对（恒等/不等式），
            // 不参与任何分母计算，量级一致即可，不引入新的矛盾面。
            String fromUnit = froms.unit();
            // 去重列由 AnalysisUnit.column() 给（s.id / s.encounter_id / s.patient_id），
            // 是枚举里的常量、不接受外部输入，可安全内联。
            // 用 COUNT(DISTINCT 列) 而不是 COUNT(*)：索引谓词已把每个键收敛到至多一行，
            // 两者本应相等；用 DISTINCT 是为了让「谓词没生效」这种缺陷表现为
            // 「unitTotal 仍等于 total」而不是「unitTotal 莫名变小」——
            // 前者一眼可辨，后者会被误读成去重生效了。
            long unitTotal = countCohort(c,
                    "SELECT COUNT(DISTINCT " + filter.analysisUnit().column() + ")" + fromUnit,
                    whereUnit.params());

            // 【诊断覆盖率：为什么必须连着人数一起给，而不是等用户自己发现「怎么一半是 —」】
            // 源系统 2025 年才上线诊断：2020–2023 年入 ICU 的病人在源库一条诊断都没有，
            // 2024 年 1,236 条停留只有 13 条有（1.1%），2025 年 37.8%，2026 年 94%。
            // 于是「同样的筛选条件，换个年份区间，诊断列一半是空」会让研究者以为
            // 平台在丢数据。覆盖率把这个「年份断层」变成页面上一个可读的数字。
            //
            // 【分母与分子各是什么，必须钉死——这两个数会被抄进论文】
            // 分母 total = 本队列的**停留**数（dim_stay 行数），不是患者数：
            // 一个病人两次入 ICU 就贡献两行。分子 diagCovered = 其中有
            // `is_primary_final='1'` 的停留数，即「该次住院窗内挑出了主要诊断」的停留。
            // 两者都按停留计，所以文案里写「条停留」而不是「例」。
            //
            // 【为什么分子要带 is_primary_final 而不是「窗内至少一条诊断」】
            // 因为它要解释的是**诊断这一列为什么是「—」**：那一列展示的就是
            // is_primary_final 那一条。若换成「窗内有任意诊断」，覆盖率会偏高，
            // 出现「覆盖 90%」但列表里仍有一片「—」的自相矛盾。
            // 两者之差 = 「窗内没有任何行的类型在优先级列表内」的停留，那正是该显示「—」的。
            //
            // 【这一条是**按类型优先级推断**的，不等同于病案首页的主诊断】
            // 分子取的是 is_primary_final='1' 的那条，而它是装载器按
            // `diagnosis.primary-type-priority`（主要诊断 > 出院 > 死亡 > 确定 > 修正 > 入院 …）
            // 排序挑出来的**兜底推断**，不是病案首页填写值。B 院源库的 diag_type_name
            // 18 个取值里根本没有「主要诊断」，源数据里也没有可靠的主诊断语义
            // （实测同一住院出院诊断平均 9.6 条，按时间挑临床合理率 19–27/104，两个方向都不「对」）。
            // 因此：**队列展示与粗分组可以用，论文里的「主要诊断」必须以病案首页为准。**
            // 不这么写，产物会被当成主诊断直接写进论文 —— 那比「显示 —」严重得多。
            // 判据与量级见 docs/1.11.0-升级作业单-主要诊断口径.md。
            //
            // 【为什么三条覆盖率继续用 from（临床条件）而不是 whereUnit】
            // 它们的分母写死是「本队列的停留数 total」，分子也是停留数，
            // 两者必须与 total 同源；换成 whereUnit 会让分子分母一起变成
            // 「去重后的行」，而文案（见 cohortNote）说的是「条停留」——
            // 那正是本轮要消灭的量纲错配。
            // 覆盖率文案的量纲同步归 T04（前端按 unitLabel 动态渲染）。
            //
            // from 里已经带了 WHERE s.del_flag = '0'，故这里用 AND 直接拼，
            // 不能写第二个 WHERE（那会变成语法错误，且只在含筛选条件时才出现）。
            long diagCovered = countCohort(c,
                    "SELECT COUNT(*)" + from
                            + " AND EXISTS (SELECT 1 FROM " + db + ".fact_diagnosis dg"
                            + "  WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'"
                            + "    AND dg.is_primary_final = '1')",
                    whereClinical.params());

            // 诊断覆盖率与下面两项覆盖率共用 coverage()，保证百分比口径同源
            m.put("diagnosisCoverage", coverage(diagCovered, total));

            // 【观察项 / 检验覆盖率：这两块的数据缺口比诊断严重得多，必须给数】
            // 实测（A 院，2026-11-10）：
            //   fact_observation 只覆盖 576 / 6,623 个停留（8.7%），且只装到 2025-03-12
            //     ——那是某次中断的补数批次留下的，不是「这些病人没做过观察」
            //   fact_lab 覆盖 3,156 / 6,483 个住院（48.7%），有数据的项目只有 3 个
            //
            // 【为什么这个数比诊断的覆盖率更关键】
            // 诊断的缺口集中在早年，用户按年份一换就能察觉；
            // 而观察项的缺口是「整段时间根本没装载」，用户按「乳酸 > 2」筛出 300 人，
            // 唯一的合理解释就是「这批病人里只有 300 个乳酸升高」——
            // 而真相是另外 6,000 个停留一条观察项都没有。
            // 不给分母，这个错误无法被任何页面现象发现。
            //
            // 分母与上面诊断覆盖率同源（都是本队列的停留数 total），故两者可直接对比。
            long obsCovered = countCohort(c,
                    "SELECT COUNT(*)" + from
                            + " AND EXISTS (SELECT 1 FROM " + db + ".fact_observation o"
                            + "  WHERE o.stay_id = s.id AND o.del_flag = '0')",
                    whereClinical.params());
            long labCovered = countCohort(c,
                    "SELECT COUNT(*)" + from
                            + " AND EXISTS (SELECT 1 FROM " + db + ".fact_lab l"
                            + "  WHERE l.encounter_id = s.encounter_id AND l.del_flag = '0')",
                    whereClinical.params());

            Map<String, Object> itemCov = new LinkedHashMap<>();
            itemCov.put("observations", coverage(obsCovered, total));
            itemCov.put("labs", coverage(labCovered, total));
            m.put("itemCoverage", itemCov);

            // 【本次取数所钉的派生批次，必须随结果返回】
            // 批号在上面就定下来了（b），但它此前只活在这一次请求的局部变量里。
            // 少了这一个字段，前端绑队列时只能把「1,807 例」这个结果报上来，
            // 却无法说明这个数是在哪一批派生数据上数出来的——而 derived_* 各表
            // 按 load_batch 累积（实测同院四表各 3 批、同一 stay 三批都有行），
            // 于是同一个 SOFA≥8 的条件在不同批次上能筛出不同的人：
            // 条件一字不差，人却不是同一批。课题里存着 1,807，改天重跑得 1,810，
            // 而系统里没有任何一处能解释那 3 个人从哪来。
            // 前端拿到它、绑队列时原样带回，落进 research_project.snapshot_batch。
            m.put("snapshotBatch", b);

            String sql = QueryDialect.limit(
                    "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                            + " s.ward_name, s.in_depart_time, s.out_depart_time, s.los_hours,"
                            + " s.outcome, p.gender, p.birth_year, p.is_deceased"
                            // 【主要诊断】这一列此前在 cohortRow 里硬编码 null，
                            // 页面显示「—」，医生会读成「这个病人没有诊断」——
                            // 而源库有 69,974 条诊断，只是从没接进来。
                            //
                            // is_primary_final='1' 在**每次住院内至多一行**（见
                            // deploy/sql/mysql/026 的表头），故外层 MAX 只是「取那个值」，
                            // 不是聚合口径，不会改变行数。
                            //
                            // 用 MAX 而不是 LIMIT 1：DM8 不支持 LIMIT，而 MySQL 的相关子查询里
                            // 写 LIMIT 极易写成扇出（把外层行按子查询行数放大），
                            // 且两种方言各写一套等于两份口径。
                            + ", (SELECT MAX(dg.diag_name) FROM " + db + ".fact_diagnosis dg"
                            + " WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'"
                            + "    AND dg.is_primary_final = '1') AS diagnosis"
                            // 【明细走 whereUnit 而不是 whereClinical】
                            // 用户选「每位患者仅保留最早一次」时，列表里就该是那些被保留的停留。
                            // 若明细仍用临床条件，页面上会出现「分母 812 例患者」而列表里躺着
                            // 同一个人的三条停留——两个数字各说各话，而用户无从发现。
                            // 明细与 unitTotal 同源，列表条数（returned）与 unitTotal 也对得上。
                            + fromUnit
                            // 排序同样要钉批次：按 SOFA 降序时用的是同一个相关子查询，
                            // 批次不一致会出现「筛选按 A 批、排序按跨批 MAX」，
                            // 于是列表显示的值与排出来的顺序对不上，而两边都不报错。
                            + com.ccr.web.cohort.CohortFilterSql.orderBy(filter, db, mysql, b),
                    safeLimit, mysql);

            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bindAll(ps, whereUnit.params());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(cohortRow(rs));
                    }
                }
            }

            m.put("rows", rows);
            // total 是停留数，patientTotal 是同一份筛选条件下的去重患者数。
            // 两者并排给出，读者才能自己看出「一条停留 ≠ 一个病人」，
            // 而不是靠一句话去解释。
            m.put("total", total);
            m.put("patientTotal", patientTotal);
            // 【三个字段名是冻结契约，不得改名】
            // T04 前端按这三个名字读：unitTotal 是分母数字，unitLabel 是短单位名
            // （「例患者」），unitNote 是完整口径说明。unitLabel 必须是短名而不是
            // CohortFilter.unitNote() 那句长文——长句放这里，页面上的单位小字
            // 会被排成一整段。
            m.put("unitTotal", unitTotal);
            m.put("unitLabel", filter.analysisUnit().label());
            m.put("unitNote", filter.unitNote());
            m.put("returned", rows.size());
            m.put("limit", safeLimit);
            m.put("filter", filter.describe());
            m.put("filterEmpty", filter.isEmpty());
            // 【note 里没有患者数】患者数是独立的 patientTotal 字段，note 只写停留口径。
            // 本响应不含把「N 条停留 · M 例患者」并成一句话的文本——这不是遗漏：
            // 页面两个数都读，而 note 这段文字只出现在页面（见 cohortNote 的说明）。
            m.put("note", cohortNote(total, rows.size(), filter, diagCovered));
        } catch (SQLException e) {
            log.error("队列查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("rows", List.of());
            m.put("total", 0);
            // 出错时两个计数一起归零：只归零一个会让前端显示
            // 「共 0 条停留 · 1,183 例患者」这种不可能的组合。
            m.put("patientTotal", 0);
            // 出错时 unitTotal 也必须一起归零，且三个冻结字段都要给：
            // 缺字段会让前端走进「字段缺失」的兜底分支，而那条分支是为
            // 「旧后端配新前端」准备的，出错时走它会让页面显示「—」而不是「0」，
            // 用户会以为口径是未知的，而真相是查询失败了。
            m.put("unitTotal", 0);
            m.put("unitLabel", filter.analysisUnit().label());
            m.put("unitNote", filter.unitNote());
            m.put("returned", 0);
        }
        return m;
    }

    /** 按参数列表绑定，顺序与 SQL 中的 ? 一致 */
    private static void bindAll(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object v = params.get(i);
            ps.setObject(i + 1, v);
        }
    }

    /**
     * 纳排漏斗：每一步排除多少人（场景 S2 / S3）。
     *
     * <p><b>它回答的是「为什么只剩这些」，而不是「一共多少」。</b>
     * 后者 {@link #cohort} 已经在做。写标书和伦理申报时真正卡住人的是前者：
     * 样本量不够时要知道是哪条标准砍得最狠，否则只能放宽标准瞎试。
     * 发表时 STROBE 流程图要的也正是这份逐级排除数据。
     *
     * <p><b>逐级累加而不是各步独立计数。</b>独立计数会把被两个条件同时排除的停留
     * 算两次，导致「各步排除之和 > 总停留数」。这里每一步的 SQL 都包含前面所有条件，
     * 差额才是边际排除量，因此「总数 − 各步排除之和 = 最终剩余」恒成立。
     *
     * <p><b>分母口径固定为 {@code del_flag='0'} 且入科时间非空。</b>
     * 加后一个条件是因为没有入科时间的停留，所有与时间相关的条件
     * （日期窗、停留时长、评分窗口）都无法计算，把它们算进分母
     * 会让「排除」变成一个无法解释的差值。
     *
     * <p>与 {@link #cohort} 共用 {@code CohortFilterSql.compileSteps}，
     * 因此漏斗末步剩余必然等于队列 total——两处各写一遍条件，
     * 这个等式会在某个条件上悄悄失效，而两个接口单独看都正常。
     *
     * <p><b>批次必须与 {@link #cohort} 同源。</b>每一步的排除量都来自
     * {@code compileSteps} 编出的条件；条件里若含 SOFA / APACHE II / KDIGO 区间，
     * 其形态是「对每个停留取一个派生值」。派生表按批次累积时，
     * 不钉批次的那个 {@code MAX} 就是跨批取最大 —— 于是「按 SOFA≥8 排除 120 人」
     * 与队列页同一条件下的总数可能不同，而两个页面各自都自洽、都不报错。
     *
     * @param filter 结构化筛选条件；{@code CohortFilter.empty()} 表示不筛选
     * @param batch  派生快照批次（见 {@link DerivedSnapshot#resolve}）；
     *               {@code null} 表示由本方法自行解析「当前应读的那一批」
     */
    public Map<String, Object> funnel(com.ccr.web.cohort.CohortFilter filter, String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);

            // 先钉批次，再编译条件：条件编出的相关子查询会把这个批号内联成
            // load_batch 字面量（见 DerivedSnapshot.filter），故必须在 compileSteps 之前拿到。
            String b = batch != null ? batch : DerivedSnapshot.resolve(c, db);

            String from = " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";

            long base = countCohort(c, "SELECT COUNT(*)" + from, List.of());

            // 基数这一步只读 dim_stay / dim_patient（见上面的 from），不涉及派生表，
            // 故不需要批次；但从下一步开始每条 SQL 都跑编译后的条件，必须带同一个 b。
            List<com.ccr.web.cohort.CohortFilterSql.Condition> conditions =
                    com.ccr.web.cohort.CohortFilterSql.compileSteps(filter, db, mysql, b);

            List<com.ccr.web.cohort.CohortFunnel.Step> steps = new ArrayList<>();
            List<String> accumulatedFrag = new ArrayList<>();
            List<Object> accumulatedParams = new ArrayList<>();
            long previous = base;

            for (com.ccr.web.cohort.CohortFilterSql.Condition cond : conditions) {
                accumulatedFrag.addAll(cond.fragments());
                accumulatedParams.addAll(cond.params());

                String whereClause = String.join(" AND ", accumulatedFrag);
                long remaining = countCohort(c, "SELECT COUNT(*)" + from
                                + (whereClause.isEmpty() ? "" : " AND (" + whereClause + ")"),
                        accumulatedParams);

                steps.add(new com.ccr.web.cohort.CohortFunnel.Step(
                        cond.label(), remaining, previous - remaining));
                previous = remaining;
            }

            com.ccr.web.cohort.CohortFunnel funnel =
                    new com.ccr.web.cohort.CohortFunnel(base, steps, previous, List.of());

            m.put("baseAvailable", base);
            m.put("finalCount", previous);
            m.put("consistent", funnel.consistent());
            m.put("inconsistencies", funnel.inconsistencies());

            // 每步附排除率：相对「上一步剩余」，不是相对基数。
            // 相对基数会让后面步骤看起来排除得很少，掩盖它才是真凶。
            List<Map<String, Object>> stepRows = new ArrayList<>();
            long prev = base;
            for (com.ccr.web.cohort.CohortFunnel.Step s : steps) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("label", s.label());
                row.put("remaining", s.remaining());
                row.put("excluded", s.excluded());
                row.put("excludedPercent", s.excludedPercent(prev));
                stepRows.add(row);
                prev = s.remaining();
            }
            m.put("steps", stepRows);
            m.put("note", funnelNote(base, steps, previous, filter));
        } catch (SQLException e) {
            log.error("漏斗计算失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("steps", List.of());
            m.put("baseAvailable", 0);
            m.put("finalCount", 0);
        }
        return m;
    }

    /**
     * 漏斗结果说明。
     *
     * <p>三种情况必须给出不同的话，否则同一个「0 例」会被误读：
     * ① 没有任何条件 → 「未设置纳排条件」；② 基数就是 0 →
     * 问题在数据覆盖而不是纳排；③ 某个条件排掉绝大部分 → 指出是哪一条。
     */
    private static String funnelNote(long base, List<com.ccr.web.cohort.CohortFunnel.Step> steps,
                                     long finalCount, com.ccr.web.cohort.CohortFilter filter) {
        if (filter.isEmpty()) {
            return "未设置纳排条件，当前为全部可用停留（" + base + " 例）。"
                    + "加条件后可看到每一步排除多少人。";
        }
        if (base == 0) {
            return "科研库内没有可用的 ICU 停留记录。"
                    + "这不是纳排条件的问题——请先确认事实层装载是否完成。";
        }
        if (finalCount == 0) {
            // 找出排掉最多的那一步：研究者最需要知道的是「哪条标准砍死了」
            com.ccr.web.cohort.CohortFunnel.Step worst = null;
            for (com.ccr.web.cohort.CohortFunnel.Step s : steps) {
                if (worst == null || s.excluded() > worst.excluded()) {
                    worst = s;
                }
            }
            String hint = worst == null ? "" : "排除最多的是「" + worst.label()
                    + "」（排掉 " + worst.excluded() + " 例）。";
            return "按当前条件筛出 0 例。" + hint
                    + "建议先放宽该条件，或检查对应变量的覆盖率。";
        }
        return "共 " + base + " 例可用停留，按 " + steps.size() + " 步纳排后剩 "
                + finalCount + " 例。各步排除量已逐级累加，可直接核对。";
    }

    /**
     * 队列查询的两份 {@code FROM + WHERE} 片段，以及它们的绑定关系。
     *
     * <p><b>为什么值得单独抽一个 record：</b>这两段字符串各自只有五行，
     * 看上去不值得抽象 —— 但它们承载的是「三个分母分别按哪份条件算」这个语义，
     * 而这个语义一旦被改错（把 {@code clinical} 的 WHERE 换成带索引谓词的那份，
     * 或把 {@code unit} 的换成纯临床条件），后果是
     * <b>两条验收恒等式同时变成恒真、彻底失去验证能力</b>：
     * {@code patientTotal} 被索引过滤后，「命中条件的患者数」与
     * 「命中条件且留下首次的患者数」永远是同一个集合。
     *
     * <p>这个后果在编译层与逻辑层都<b>没有任何现象</b> —— SQL 照常执行、
     * 数字看起来完全正常、{@code AnalysisUnitFilterTest} 的断言一条都不会红。
     * 只有把「哪份条件绑到哪个分母」单独拿出来断言才拦得住，
     * {@code CohortFromsBindingTest} 做的就是这件事，且不需要数据库。
     *
     * @param clinical 只含临床条件。供 {@code total} / {@code patientTotal} /
     *                 三条覆盖率使用 —— 语义与本轮改动前逐字节相同
     * @param unit     临床条件 + 分析单位/索引谓词。只有 {@code unitTotal} 与明细用它
     */
    record CohortFroms(String clinical, String unit) {

        /**
         * 拼出两份 FROM。
         *
         * <p><b>基础过滤 {@code s.del_flag='0'} 必须单独写</b>：{@code dim_stay} 里的
         * 已删停留若混进来，队列总数会偏大，且偏大的部分无从解释。
         * 它对两份都生效，故不进 {@code Compiled}。
         *
         * @param db            库名（来自配置，不接受外部输入）
         * @param whereClinical 只含临床条件的编译结果
         * @param whereUnit     含单位/索引的编译结果
         */
        static CohortFroms of(String db,
                              com.ccr.web.cohort.CohortFilterSql.Compiled whereClinical,
                              com.ccr.web.cohort.CohortFilterSql.Compiled whereUnit) {
            String base = " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    + " WHERE s.del_flag = '0'";
            return new CohortFroms(
                    base + (whereClinical.hasWhere()
                            ? " AND (" + whereClinical.whereClause() + ")" : ""),
                    base + (whereUnit.hasWhere()
                            ? " AND (" + whereUnit.whereClause() + ")" : ""));
        }
    }

    private long countCohort(Connection c, String sql, List<Object> params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindAll(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 覆盖率三元组：{@code {covered, total, percent}}。
     *
     * <p>三处覆盖率（诊断 / 观察项 / 检验）共用同一个装配方法，
     * 是为了让「百分比怎么算」只有一份实现。若各处自己写，
     * 就很容易出现「分母取停留数、分子取住院数」这种量纲不一致——
     * 算出来的百分比看起来正常，但它在比两个不同粒度的东西，
     * 而这一步无法从数字本身发现（一个住院可对应多次 ICU 停留）。
     */
    private static Map<String, Object> coverage(long covered, long total) {
        Map<String, Object> cov = new LinkedHashMap<>();
        cov.put("covered", covered);
        cov.put("total", total);
        cov.put("percent", total == 0 ? 0 : Math.round(covered * 1000.0 / total) / 10.0);
        return cov;
    }

    /**
     * 一次往返取多个计数（带绑定参数），按列名取值。
     *
     * <p>{@link ScalarQuery#values} 能一次取多个聚合，但它没有参数绑定入口；
     * 队列的 WHERE 是编译出来的带 {@code ?} 的条件，必须绑定。故这里补一个
     * 「同一张表、同一 WHERE、多个聚合」的入口，而不是把两个计数拆成两次查询——
     * 拆开会各自读一次数据库，中间插进来的装载批次能让两个数互相矛盾。
     *
     * <p><b>按列名取值，不按位置。</b>位置取值（{@code getLong(1)/(2)}）在有人
     * 调整 SELECT 列序时会静默取错值：两个都是 long，类型检查发现不了，
     * 页面上「停留数」和「患者数」互换而看不出为什么。
     *
     * @param sql     形如 {@code SELECT COUNT(*) AS a, COUNT(DISTINCT x) AS b FROM …}
     * @param columns 需要读取的列名，顺序无关
     * @return 列名 → 数值；缺列时不放入（调用方用 {@link ScalarQuery#longValue} 拿 0）
     */
    private static Map<String, Number> countCohortMany(Connection c, String sql,
                                                       List<Object> params, String... columns)
            throws SQLException {
        Map<String, Number> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindAll(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return out;
                }
                for (String col : columns) {
                    // getObject 而不是 getLong：COUNT 返回 long，但同一个入口
                    // 以后可能被复用来取 AVG，getLong 会把小数截断
                    Object v = rs.getObject(col);
                    if (v instanceof Number n) {
                        out.put(col, n);
                    } else if (v != null) {
                        // 个别驱动对聚合列返回字符串形态的数值，这里兜底转换；
                        // 转不了只记 WARN、不放 0——放 0 会让「查不到」变成「是零」，
                        // 而这两件事在页面上看起来一样。
                        try {
                            out.put(col, new java.math.BigDecimal(v.toString()));
                        } catch (NumberFormatException e) {
                            log.warn("队列计数的列 {} 无法转为数值: {}", col, v);
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * 结果说明。
     *
     * <p>三种情况必须说清楚，否则用户会误判：
     * <ol>
     *   <li>没筛选 → 这是全部队列，不是「筛出来的」；</li>
     *   <li>筛出 0 条 → 是条件太严，不是库是空的；</li>
     *   <li>命中数超过返回上限 → 只给了前 N 条，总数在 total 里。</li>
     * </ol>
     *
     * <p><b>只要队列非空就给出诊断覆盖率，不等「有缺口」才说。</b>
     * 覆盖率 100% 时这句话同样要出现——它是这批数据的口径声明，不是异常告警。
     * 只在有缺口时省略，页面上就会少一句「本队列主要诊断覆盖 412/412」，
     * 而研究者会把队列页上的比例抄进论文方法学部分，审稿人恰恰会问
     * 「你们的诊断列是不是全都有」。前端兜底行按数字判重，
     * 后端说了它就自动让位，因此 100% 也说不会造成重复。
     *
     * <p><b>覆盖率偏低时要主动解释年份断层</b>：
     * 只给一个「覆盖 412/1,306 条停留（31.5%，按 ICU 停留计）」的数字，
     * 读者会以为是本平台在丢数据，
     * 或者去查自己的筛选条件。真实原因是源系统 2025 年才上线诊断。
     * 而覆盖率低于 50% 时这句话尤其要紧：**按诊断筛选会把早年病人整段排除**，
     * 纳排流程里必须写明时间窗，否则这篇论文的队列定义无法被复现。
     *
     * <p><b>分母必须写明「按 ICU 停留计」，这不是措辞偏好：</b>
     * {@code total} 是 {@code dim_stay} 的行数（停留数），{@code diagCovered} 是其中
     * 有主要诊断的停留数。一个病人两次入 ICU 就贡献两行，所以「412/1,306」若写成
     * 「例」，会被读成「1,306 个病人」，而它实际是 1,306 条停留——这两个数在这家医院
     * 相差近三成。读者会把队列页上的这个比例抄进论文方法学部分，写错分母的代价是
     * 整套队列定义要重写，而这正是本平台一直在防的那个错（停留数不是人数）。
     *
     * <p><b>这段文字只出现在队列页，不进研究包——别按「包里读得到」来写它。</b>
     * {@code cohort()} 的唯一调用方是 {@code ApiController} 的队列接口；
     * {@code web/stats/pack/} 只调 {@code funnel()}（见 {@code PackConsistencyChecker}），
     * {@code PackBuilder} 的图注取的是 {@code funnel()} 的 note。此处曾写「这句话会随
     * note 进研究包」，是个没有依据的因果；照着它判断「哪些话该写」会判断错。
     * 包该不该有覆盖率和患者数，是 pack 侧的独立议题。
     *
     * @param diagCovered 本次队列里带主要诊断的**停留**数（见 {@link #cohort}）
     */
    private static String cohortNote(long total, int returned, com.ccr.web.cohort.CohortFilter f,
                                     long diagCovered) {
        // 覆盖率提示单独成段，拼在统一的出口，而不是在下面每个 return 里各抄一遍
        // （漏抄一处就少一句解释，而且不报错）
        StringBuilder sb = new StringBuilder();
        if (!f.isEmpty() && total == 0) {
            return "当前条件下没有匹配的停留。条件可能过严，或该指标尚未装载；"
                    + "请放宽条件后重试，不要据此判断库中没有这类患者";
        }
        if (f.isEmpty()) {
            sb.append("未设置筛选条件，列出的是全部「未逻辑删除」的 ICU 停留；")
                    // 【这句话此前写错了，必须说清现状】
                    // 原文是「诊断与结局当前事实层无来源，故留空而不是填示例值」——
                    // 诊断已经有来源了（fact_diagnosis，6.9 万行）。留着那句话，
                    // 页面会在诊断列明明有值的时候告诉用户「没有来源」，自相矛盾。
                    .append("结局列在未结算时为空（is_finalized=0 时 outcome 是 unknown）；")
                    // 【「住院窗内」四个字不能省】源表 patient_info_diagnosis 按停留 id
                    // 存的是该患者**历次住院**的诊断档案（实测 59% 的配对 diag_time
                    // 早于本次入院时间），装载期只保留本次住院窗 [admit, discharge+1d]
                    // 内的那批。于是「源库有诊断、但都不属于这次住院」是常见且正确的情形。
                    // 只说「源库没有诊断记录」会把这种情况说成源侧缺失，是假话。
                    .append("诊断为空表示该次住院的住院窗内在源库没有诊断记录")
                    .append("（源系统 2025 年才上线诊断，2020–2023 年普遍为空；")
                    .append("源表按停留 id 存的是该患者历次住院的档案，")
                    .append("本次住院窗之外的诊断不计入），不是本平台丢弃");
        } else if (total > returned) {
            sb.append("符合条件共 ").append(total).append(" 条，已按排序返回前 ")
                    .append(returned).append(" 条；调整上限或加严条件可缩小范围");
        } else {
            sb.append("符合条件共 ").append(total).append(" 条，已全部返回");
        }
        if (total > 0) {
            double percent = Math.round(diagCovered * 1000.0 / total) / 10.0;
            // 单位写「条停留」而不是「例」：见方法注释——「例」在这里会被读成人数
            // 千分位沿用本类既有的 String.format("%,d", …) 写法（见 quality 那一段）。
            // 不加千分位的话，后端是「412/1306」而前端兜底行是「412/1,306」——
            // 同一页两处数字长得不一样，读者第一反应是「这两个不是同一个数」。
            sb.append("本队列主要诊断覆盖 ")
                    .append(String.format("%,d", diagCovered)).append("/")
                    .append(String.format("%,d", total))
                    // 【逐字对齐前端兜底行】src/main/resources/static/app/cohort.html 的
                    // 覆盖率兜底行写的是「… 条停留（31.5%，按 ICU 停留计）」，连缩写词
                    // 与全角逗号都一致。前端那道去重守卫判数字不判措辞，所以措辞一旦
                    // 两边分叉，守卫照样能挡住重复；但分叉本身会让同一屏出现两种说法——
                    // 这段文字与兜底行是同一组数字的两个出口，措辞必须一致。
                    //
                    // 【percentText 而不是裸 double】整数不留 .0：同一段文字里
                    // 「31.5%」与「100.0%」并列出现两种精度，会被问「保留几位」。
                    .append(" 条停留（").append(percentText(percent)).append("%，按 ICU 停留计）。");
            // 【这里的 50 是覆盖率阈值，与上面是否打印覆盖率无关】
            // 100% 走不到这一支（100 < 50 为假），故「覆盖率偏低」不会在
            // 满分队列里出现——这句话若误出现在 100% 上方，读者会去查一个不存在的问题。
            if (percent < 50.0) {
                // 【数字是实测的，不是估的】A 院 2026-11、批号 20261109，
                // 口径是**按各年入 ICU 的全部停留**（不是出院年份、不是患者数）：
                // 分母是 dim_stay 行数，分子是其中带 is_primary_final='1' 的**停留**数，
                // 且已含住院窗过滤。
                //   2020    5 条 /     0 →  0%    2024 1,236 条 /     13 → 1.1%
                //   2021  506 条 /     0 →  0%    2025 1,592 条 /    602 → 37.8%
                //   2022  766 条 /     0 →  0%    2026 1,410 条 /  1,326 → 94%
                //   2023 1,108 条 /    0 →  0%    合计 6,623 条 / 1,941 条 → 29.3%
                //
                // 【合计行那两个数由逐行相加得出，任何读者可当场验】
                //   分母 5 + 506 + 766 + 1,108 + 1,236 + 1,592 + 1,410 = 6,623
                //   分子 0 +   0 +   0 +     0 +    13 +   602 + 1,326 = 1,941
                // 百分比同法（13/1,236 = 1.05%、602/1,592 = 37.81%、1,326/1,410 = 94.04%）。
                //
                // 【这决定了「哪些数可以写进注释」】本类注释里的数分两类：能被读者自己加出来
                // 的（6,623 / 1,941 / 6,483 / 1,832 及其加减）留下；只能从别人嘴里听到的
                // （本轮撤掉的 1,982 / 41 / 1,836 / 4）一律不写——它们看起来像实测，
                // 却无从复算，后来的人会引用、甚至据此判断「这坑值不值得修」。
                //
                // 【1,941 是「条停留」，不是「个住院」；分母不同，不能混算，也不能换算】
                // 同一份数据换住院做分母是另一组数：1,832 个住院 / 6,483 个住院 = 28.3%。
                // 两者相差 109，来源不是「丢了数据」：dim_stay 里 118 个住院有 2 次 ICU
                // 停留、11 个有 3 次（6,354×1 + 118×2 + 11×3 = 6,623 条停留，
                // 对应 6,354 + 118 + 11 = 6,483 个住院）。同一次住院的多次停留共享同一份
                // 出院诊断，故同一次住院的第二次入 ICU 也计「有主要诊断」。
                // 单位必须写全：否则下一个人一减 1,941 − 1,832 就会去找那「缺的 109」。
                //
                // 【另一组容易混的量：两个差不能并进同一个减法】
                // 本表之内：「有行」比「有 is_primary_final='1' 的行」宽。差的成因是窗内
                // 只有非主要诊断（FactDiagnosisMapper 不按类别取舍，这类行会入表但 flag 全 '0'），
                // 加上列宽隔离（对账分组里 quarantined 的列宽档，本批 0 条）。
                // 本表之外：「窗内有诊断」比「本表有行」宽。差的成因是窗外过滤、停留不在 dim_stay。
                // 两个差都存在，但不在同一层：跨层相减得到的数没有任何含义。
                // 曾写过的「1,982 / 41」溯源不到任何探针输出，已撤；不要在别处补回来。
                //
                // 【列表显示「—」的真正原因与规模】某停留的「主要诊断」为空，成因有两类：
                // 该住院在本表里一行都没有；或有一行或多行，但没有一行带 is_primary_final='1'。
                // 规模可复算：6,623 − 1,941 = 4,682 条停留（同一分母两数相减）。
                //
                // 【2020–2023 必须写「一条都没有」，不能写「几乎没有」】
                // 实测是 0，不是很少。写「几乎没有」会让读者以为还能筛出几个人，
                // 于是按诊断筛选筛出 0 人时回头怀疑自己的条件写错了。
                // 整段为空这件事必须说成整段为空。
                //
                // 【为什么这些数字可以写死】它们只用于解释「为什么早年没有诊断」这一
                // 历史事实，不参与任何计算；实时值由上面那句覆盖率给出。
                // 装载口径若再变，这几个数需要重测——这是写死数字的代价，故在此标明
                // 测量时点与批号，让后来的人知道该在什么条件下重跑。
                // 【不要改回「以实时值为准」这类免责句】那会把一句可引用的事实降级成
                // 一段「可能是错的」的说明，读者只会不知道该信哪个数。口径写在句子里、
                // 来源写在这段注释里，出现「这次和上次不一样」就意味着要重测。
                // 【这些数属于「全院逐年」，不属于「本队列」——必须在句子里说出来】
                // 本句挂在「本队列主要诊断覆盖 X/Y」后面，而它的分母是**全院各年
                // 入 ICU 的全部停留**（6,623 那一层），不是上面那个 Y（筛选后的 total）。
                // 用户把队列筛到 500 条、覆盖率 40% 时，这句话照样打印
                // 「2020–2023 年入 ICU 的 2,385 条停留一条诊断都没有」——
                // 不加限定，读者只能理解成「我这 500 条里有 2,385 条」。
                // 这与本轮反复处理的是同一类错：数是对的，分母不是这段话的。
                //
                // 不删数、也不改成实时查询：这组数是「源系统上线晚」这一口径的
                // **唯一测量证据**，删掉就只剩说法；而实时算要再加一次分组查询，
                // 换来的是同一批数据换个时点重算。故取限定做法：写明它是哪一层的。
                sb.append("覆盖率偏低主要来自源系统的上线时间（以下为全院逐年实测，不是本队列的数）：")
                        .append("2020–2023 年入 ICU 的 2,385 条停留一条诊断都没有，")
                        .append("2024 年 1,236 条里只有 13 条（1.1%），")
                        .append("2025 年 37.8%，2026 年 94%。")
                        .append("按诊断筛选会把早年病人整段排除，纳排流程里必须写明时间窗。");
            }
        }
        return sb.toString();
    }

    /**
     * 百分比文案：一位小数，整数不留 {@code .0}。
     *
     * <p><b>为什么不能只写 {@code String.valueOf(percent)}：</b>整数会输出
     * {@code 100.0}、{@code 31.0}，而同一段文字里的 {@code 31.5} 又必须带小数——
     * 两种精度并列会让读的人不知道这份报告保留几位。
     *
     * <p><b>为什么不能统一保留一位：</b>「100.0%」比「100%」更像还没算完。
     * 覆盖率 100% 是个结论，写全了反而弱化它。
     *
     * <p>与前端 {@code cohort.html} 的兜底行同规则
     * （{@code toFixed(1).replace(/\.0$/,'')}），故两边渲染出的文字一致。
     *
     * @param percent 已四舍五入到一位小数的百分比数值
     */
    private static String percentText(double percent) {
        if (!Double.isNaN(percent) && !Double.isInfinite(percent)
                && percent == Math.rint(percent)) {
            return String.valueOf((long) percent);
        }
        return String.valueOf(percent);
    }

    private Map<String, Object> cohortRow(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stayId", rs.getLong("stay_id"));
        row.put("patientId", rs.getObject("patient_id"));
        row.put("sex", gender(rs.getString("gender")));

        int birthYear = rs.getInt("birth_year");
        boolean birthMissing = rs.wasNull();
        Instant in = rs.getTimestamp("in_depart_time") == null ? null
                : rs.getTimestamp("in_depart_time").toInstant();
        // 只有出生年份：按年相减，误差 ≤1 岁。写进 note 而不是假装精确
        row.put("age", birthMissing || in == null ? null
                : in.atZone(ZoneId.systemDefault()).getYear() - birthYear);
        row.put("ageApproximate", true);

        row.put("inDepart", fmt(in));
        row.put("outDepart", fmt(rs.getTimestamp("out_depart_time") == null
                ? null : rs.getTimestamp("out_depart_time").toInstant()));

        // 停留天数：优先用 dim_stay 已算好的 los_hours，缺失时按出入科时间折算。
        // 这一列必须与「按停留天数筛选」用同一个口径，否则会出现
        // 「列表显示 3.2 天但按 ≥3 天筛不到」。
        java.math.BigDecimal losHours = rs.getBigDecimal("los_hours");
        if (losHours != null) {
            row.put("losDays", round1(losHours.doubleValue() / 24.0));
        } else {
            Instant out = rs.getTimestamp("out_depart_time") == null ? null
                    : rs.getTimestamp("out_depart_time").toInstant();
            row.put("losDays", in == null || out == null ? null
                    : round1(java.time.Duration.between(in, out).toMinutes() / 1440.0));
        }

        row.put("ward", rs.getString("ward_name"));

        // is_deceased 是真实列，但只有「是否死亡」没有「何时」和「何因」，
        // 且它不等同于本次住院结局（可能死在后来的住院）。照实返回，
        // 由页面显示为「已故」而不是「本次结局：死亡」。
        String deceased = rs.getString("is_deceased");
        row.put("deceased", deceased == null ? null
                : (deceased.trim().equals("1") || deceased.trim().equalsIgnoreCase("true")));

        // dim_stay.outcome 是真实结局（来源 out_vest_type 映射）。
        // 未结算时 is_finalized=0，outcome 会是 unknown —— 原样返回，不美化成「存活」。
        row.put("outcome", rs.getString("outcome"));

        // 【这一列此前是硬编码 null，理由还是「没有数据来源」——现在有了】
        // 取的是**该次住院**的主要诊断（fact_diagnosis.is_primary_final='1'）。
        // 两条必须让读的人知道的边界：
        // ① 行粒度是住院，不是停留。一次住院有两次 ICU 停留时，两条停留会显示
        //    同一个主要诊断——临床上这是对的（同一个病、同一次住院），
        //    但按停留计数做例数统计时必须知道这一点，否则同一个诊断会被数两次。
        // ② 源系统 2025 年才上线诊断，2020–2023 年入院的病人在源库就没有诊断记录；
        //    且源表按停留 id 存的是该患者**历次住院**的诊断档案，装载期只保留
        //    本次住院窗内的那批。所以「空」= 窗内没有，不是「这个病人没有诊断」，
        //    更不是本平台丢的。覆盖率见响应里的 diagnosisCoverage。
        //
        // 取不到值时**保持 null**，不填「未知」「无」之类的字符串：
        // null 让页面显示「—」，而「—」在中文界面里读作「没数据」，正好；
        // 填「无」则是一句断言——断言这个病人没有诊断，而我们并不知道。
        row.put("diagnosis", rs.getString("diagnosis"));
        return row;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String fmt(Instant t) {
        return t == null ? null : DATE.format(t);
    }

    private static String gender(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim()) {
            case "1", "M", "m", "男" -> "男";
            case "2", "F", "f", "女" -> "女";
            default -> raw;
        };
    }



    // 变量目录已移到 VariableService —— 原实现只返回「模块 + 前 30 个变量名」，
    // 没有单位、类型、参考区间，等于字典只做了索引没做正文。
    // 两个实现并存会让「同一个变量在两处显示不同名称」成为可能，故整体迁走。

    /**
     * 数据质量：全部按真实数据算，不用固定分数。
     *
     * <p><b>为什么不用「82 分」这种单一评分：</b>一个分数既不告诉人哪条规则不过，
     * 也无法验证。这里每条规则都给出「已通过 / 不通过」的实际行数和口径说明，
     * 评审时可以逐条对照 SQL。
     *
     * <p>规则选取的是<b>当前事实层真能算的</p>：评分缺项率、SOFA 缺项率、
     * 血气三项配对完整率、停留-患者比。不能算的（如外键完整性需 LIS 数据）
     * 不出现在列表里，而不是给个 0/0 的假通过。
     */
    public Map<String, Object> quality() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> rules = new ArrayList<>();

        try (Connection c = registry.getResearch().getConnection()) {
            boolean mysql = QueryDialect.isMysql(c);

            // 【先钉批次，再谈通过/不通过】本方法有 2 条规则读派生表（SOFA、APACHE II）。
            // 派生表按批次累积（DerivedLoadTemplate 只删本批），同一 stay 在历次装载里
            // 各有一行、取值可能不同。不钉批次时：
            //   · COUNT(DISTINCT stay_id) 的分母是对的（收得住人数），
            //   · 但「齐全 / 体征全取到」的分子是「任意一批里成立过」，
            // 于是通过率被系统性抬高，而失败数 = 分母 − 分子 仍然算得出来、
            // 看起来完全合理。这就是「去重手段兼任了取值口径」的具体后果。
            String b = DerivedSnapshot.resolve(c, db);

            // 1. 评分解析成功率。
            //
            // 【实测纠正】成功取值不是单一的 'ok'，而是四种：
            //   coded(228,719) / numeric(271,138) / text(68,287) / coded_partial(47)
            // 若按 parse_status='ok' 判定，全部 57 万行都会被计成「不通过」——
            // 一个看起来异常严重、实际是判据写错的结论。失败取值才是三种：
            //   empty(2,346) / out_of_range(3)。
            long scoreTotal = scalar(c, "SELECT COUNT(*) FROM " + db + ".fact_score");
            long scoreBad = scalar(c, "SELECT COUNT(*) FROM " + db + ".fact_score"
                    + " WHERE parse_status IN ('empty','out_of_range')");
            rules.add(rule("评分解析成功率",
                    scoreTotal - scoreBad, scoreBad,
                    "成功=coded/numeric/text/coded_partial；失败=empty(空值)、"
                            + "out_of_range(数值越界)"));

            // 2. SOFA 完整性：六项齐全才算完整。
            //
            // 【实测纠正】原写「缺项 ≤1 视为可用」，但实测缺项分布是
            // 4 项=120、5 项=2,821、6 项=3,682 —— 全是 4 项以上，
            // 因为呼吸/神经两项有数据、其余四项（凝血/肝/循环/肾）
            // 依赖尚未装载的实验室与观测事实层。所以「≤1 项」永远是 0，
            // 那个阈值在当前数据下没有意义。改为按「六项齐全」判定，
            // 让 0 这个结果如实指向真实原因（事实层未装载），而不是阈值错觉。
            //
            // 【钉批次】分母(sofaTotal)与分子(sofaUsable)必须来自同一批装载，
            // 否则分子可能来自 B 批、分母来自 A+B+C 三批，通过率既不是单批值也无法核对。
            long sofaTotal = scalar(c, "SELECT COUNT(DISTINCT stay_id) FROM " + db
                    + ".derived_sofa" + derivedBatchPredicate("derived_sofa", b));
            long sofaUsable = scalar(c, "SELECT COUNT(DISTINCT stay_id) FROM " + db
                    + ".derived_sofa WHERE missing_item_count = " + SOFA_COMPLETE_MISSING
                    + DerivedSnapshot.filter(db + ".derived_sofa", b));
            rules.add(rule("SOFA 完整性",
                    sofaUsable, sofaTotal - sofaUsable,
                    "六项齐全为通过；缺项数按 stay_id 去重统计（派生表可能存多个批次）"));

            // 3. 血气三项配对：同一 (停留, 时点) 上 PaO2 与 FiO2 同时存在。
            //    拼接方式按方言分开：MySQL 的 CONCAT 支持多参，DM8 只认 2 参，
            //    直接写三参 CONCAT 在 B 院会报「参数个数不匹配」。
            long bgTotal = scalar(c, mysql
                    ? "SELECT COUNT(DISTINCT CONCAT(stay_id, '|', item_time))"
                            + " FROM " + db + ".fact_bloodgas WHERE del_flag = '0'"
                    : "SELECT COUNT(DISTINCT (CAST(stay_id AS VARCHAR) || '|'"
                            + " || TO_CHAR(item_time, 'YYYY-MM-DD HH24:MI:SS')))"
                            + " FROM " + db + ".fact_bloodgas WHERE del_flag = '0'");
            long bgPaired = pairedBloodgas(c);
            rules.add(rule("PaO2/FiO2 配对率",
                    bgPaired, Math.max(0, bgTotal - bgPaired),
                    "同一停留同一时点上两项同时存在，否则算不出氧合指数"));

            // 4. 停留-患者比：一个患者多次入 ICU 是正常的，但比值异常说明维表有问题
            long stays = scalar(c, "SELECT COUNT(*) FROM " + db + ".dim_stay WHERE del_flag = '0'");
            long patients = scalar(c, "SELECT COUNT(DISTINCT patient_id) FROM " + db
                    + ".dim_stay WHERE del_flag = '0'");
            rules.add(rule("停留归属唯一性",
                    patients, Math.max(0, stays - patients),
                    "同一患者多次入 ICU 属正常；此处「不通过」数是多停留人次，供交叉核对"));

            // 5. 检验数值解析：raw_value 能解析成数字的比例。
            //    fact_lab 保留 raw_value 原值（可能是 "阴性"、"<0.5" 这类文本），
            //    item_value 为空就是「解析不出」，这直接决定 KDIGO 分期能否取到肌酐。
            //
            // 【实测纠正 2026-11-05】这里原先写的是 value_num —— 该列在
            // fact_lab 上根本不存在（1054 Unknown column），导致整个质量页打不开。
            // 实际列名是 item_value（DECIMAL(12,4)），见 LabParseStatus 的说明：
            // item_value 非空 ⇔ parse_status 属于 numeric/below_limit/above_limit，
            // 即"可无损入库"，与这里是同一判据。
            long labTotal = scalar(c, "SELECT COUNT(*) FROM " + db + ".fact_lab");
            if (labTotal > 0) {
                long labParsed = scalar(c, "SELECT COUNT(*) FROM " + db
                        + ".fact_lab WHERE item_value IS NOT NULL");
                rules.add(rule("检验数值解析率", labParsed, labTotal - labParsed,
                        "item_value 非空表示能做数值计算；空的仍然保留 raw_value 原文"));
            }

            // 6. 出入量方向分流：dim_item.io_type 只应有 i / o 两种取值。
            //    出现其它值意味着字典同步把描述项也写进来了，那些项会进不了任何一张事实表。
            long ioTotal = scalar(c, "SELECT COUNT(*) FROM " + db + ".dim_item"
                    + " WHERE del_flag = '0' AND source_module = 'io'");
            if (ioTotal > 0) {
                long ioDirectional = scalar(c, "SELECT COUNT(*) FROM " + db + ".dim_item"
                        + " WHERE del_flag = '0' AND source_module = 'io'"
                        + " AND io_type IN ('i','o')");
                rules.add(rule("出入量方向完整", ioDirectional, ioTotal - ioDirectional,
                        "io_type=i 进入量、o 进出量；其它取值（描述项）不产事实"));
            }

            // 7. APACHE II 体征完整度。
            //    判据用「四项体征全部取到」，而<b>不用</b> 12 项齐全：
            //    pH / 钠 / 钾 / 压积 / 白细胞在事实层没有数据源，
            //    用 12 项当分母会让通过数恒为 0，看起来像装载失败。
            //    四项体征是这套评分里数据可得性最好的一组，用它才能反映
            //    「观测事实层装了多少」这个真正在变的量。
            //
            //    【钉批次】四个 *_value 列是逐行取值，跨批时同一停留可能在一批里
            //    四项都取到、另一批缺一项；不钉批次会让分子变成「任意一批里取全过」，
            //    通过率被抬高而失败数依然算得出来 —— 唯一能看出问题的是去查原始批次。
            long apacheTotal = scalar(c, "SELECT COUNT(DISTINCT stay_id) FROM " + db
                    + ".derived_apache2" + derivedBatchPredicate("derived_apache2", b));
            if (apacheTotal > 0) {
                long apacheVitals = scalar(c, "SELECT COUNT(DISTINCT stay_id) FROM " + db
                        + ".derived_apache2 WHERE temp_value IS NOT NULL"
                        + " AND map_value IS NOT NULL AND hr_value IS NOT NULL"
                        + " AND rr_value IS NOT NULL"
                        + DerivedSnapshot.filter(db + ".derived_apache2", b));
                rules.add(rule("APACHE II 体征完整度",
                        apacheVitals, apacheTotal - apacheVitals,
                        "四项体征（体温/平均动脉压/心率/呼吸）全部取到为通过；"
                                + "不用 12 项齐全作判据，因 pH/钠/钾/压积/白细胞无数据源"));
            }

            m.put("rules", rules);
            m.put("note", "每条规则均可对照 SQL 复核；未装载的数据源对应的规则不在此列出，"
                    + "而不是以 0/0 显示为通过");
        } catch (SQLException e) {
            log.error("质量统计失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("rules", List.of());
        }
        return m;
    }

    /**
     * 同一停留同一时点上 PaO2 与 FiO2 都存在的血气泡数。
     *
     * <p><b>本条不读派生表</b>，只读 {@code fact_bloodgas} + {@code dim_item}，
     * 因此不需要派生批次谓词。判断依据：SQL 里出现的表名只有这两张，
     * 且没有任何 {@code derived_*} 字样 —— 本轮「先钉批次」只对读 {@code derived_*}
     * 的语句生效，给事实表加批次条件会改掉完全不同的语义（事实表按批次覆盖写入，
     * 但不能假定 load_batch 一定存在）。
     */
    private long pairedBloodgas(Connection c) throws SQLException {
        // 注意：两个 CASE 拼串时不能有裸露的换行缩进，否则会把 SQL 拆断
        String sql = "SELECT COUNT(*) FROM ("
                + " SELECT f.stay_id, f.item_time,"
                + " SUM(CASE WHEN i.item_code = '" + com.ccr.derived.SofaItemCodes.PAO2
                + "' THEN 1 ELSE 0 END) AS pao2,"
                + " SUM(CASE WHEN i.item_code = '" + com.ccr.derived.SofaItemCodes.FIO2_BLOODGAS
                + "' THEN 1 ELSE 0 END) AS fio2"
                + " FROM " + db + ".fact_bloodgas f JOIN " + db + ".dim_item i ON i.id = f.item_id"
                + " WHERE f.del_flag = '0'"
                + " GROUP BY f.stay_id, f.item_time) t"
                + " WHERE t.pao2 > 0 AND t.fio2 > 0";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private static Map<String, Object> rule(String name, long passed, long failed,
                                            String definition) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("passed", passed);
        m.put("failed", failed);
        m.put("definition", definition);
        return m;
    }

    /**
     * KPI 度量项组装。
     *
     * <p><b>第四个参数是 {@code unit}，不是图标。</b>它原先叫 {@code icon}，
     * 而调用点传进来的全是 "例 / 条 / 个" 这类量词 —— 前端因为字段名叫 icon
     * 就把它们整个丢弃了，页面上八个数字一个单位都没有，
     * 读者无法判断 "1,130,878" 是次数、行数还是人数。
     *
     * <p>量词单独成字段而不是拼进 {@code value}：前端要用小一号的字渲染它
     * （见 app.css 的 {@code .kpi .v small}），拼进去只会变成一整坨同字号数字。
     */
    private static Map<String, Object> item(String label, String value, String delta,
                                            String unit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        m.put("unit", unit);
        m.put("delta", delta);
        return m;
    }

    /**
     * {@code fact_observation} 的行数：优先读预计算快照，读不到才回退到 COUNT。
     *
     * <p><b>为什么不能直接 COUNT：</b>这张表装满后 1,700 万行、8 GB，
     * 而院方实例的 {@code innodb_buffer_pool_size} 仅 128 MB。
     * 对它做一次 COUNT(*) 要把索引页从磁盘逐页读进来——
     * 这正是装载吞吐掉到 300–850 行/秒的同一个原因，只是伤害从写移到了读。
     * 首页每刷新一次就付一次这个代价。
     *
     * <p><b>为什么不干脆返回「未知」：</b>首页的核心指标就是数据量，
     * 显示「—」会让评审以为系统坏了。快照缺失（未执行 012 脚本、或装载器尚未
     * 写过一次）时回退到 COUNT 是慢但正确的做法，比给一个假数字或空值都好。
     * 回退会在日志里留 WARN（由 {@link com.ccr.etl.TableStat} 打），
     * 谁都能看出「这里慢了是因为少跑了一个 DDL」。
     */
    private long observationCount(Connection c) throws SQLException {
        Long snapshot = new com.ccr.etl.TableStat(db, mysqlDialect(c))
                .readLatest(c, "fact_observation");
        if (snapshot != null) {
            return snapshot;
        }
        log.warn("无 fact_observation 统计快照，回退到直接 COUNT（会扫 8 GB，页面将变慢）；"
                + "执行 deploy/sql 下的 012_table_stat.sql 并重跑装载即可消除");
        return scalar(c, "SELECT COUNT(*) FROM " + db + ".fact_observation");
    }

    /**
     * {@code fact_observation} 是否有数据。
     *
     * <p>用 {@code SELECT 1 ... LIMIT 1} 而不是 {@code COUNT(*) == 0}：
     * 「有没有」和「有多少」是两件事，前者能在拿到第一行就停，
     * 后者必须扫完。这里的答案只用来决定要不要在提示里写「观测未装载」。
     */
    private boolean existsObservation(Connection c) throws SQLException {
        // DM8 不支持 LIMIT，用 ROWNUM；两侧都只看一行
        String sql = mysqlDialect(c)
                ? "SELECT 1 FROM " + db + ".fact_observation LIMIT 1"
                : "SELECT * FROM (SELECT 1 AS one FROM " + db
                        + ".fact_observation) WHERE ROWNUM <= 1";
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(SCALAR_TIMEOUT_SECONDS);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next();
            }
        }
    }

    /**
     * 由连接自身判定方言，而不是靠配置猜。
     * <p>与 {@code Dialect} 同一依据：{@code getDatabaseProductName()}。
     * 这里只做一层薄封装，让旧调用点不用改签名；新代码直接调 {@link QueryDialect#isMysql}。
     */
    private static boolean mysqlDialect(Connection c) {
        return QueryDialect.isMysql(c);
    }

    /**
     * 派生表的批次谓词，用于<b>本来没有 WHERE 子句</b>的计数语句。
     *
     * <p>{@link DerivedSnapshot#filter} 返回的片段以 {@code " AND "} 开头 ——
     * 它假定调用方已经有 WHERE。而 KPI 与质量页里这几条是裸的
     * {@code FROM <db>.derived_sofa}，直接把片段拼上去会得到
     * {@code FROM x AND x.load_batch = '...'}，语法错。故这里补一个恒真的
     * {@code WHERE 1 = 1} 当锚点，让 {@code " AND ..."} 有处可落。
     *
     * <p><b>为什么不顺手写成 {@code WHERE del_flag = '0'}</b>：那会改变这些计数的口径
     * （首页 KPI 卡与质量页的通过/不通过数被 golden 断言盯着）。本轮只做
     * 「先钉批次」一件事，不夹带口径变更 —— 两件事一起改，数字变了也说不清是谁导致的。
     *
     * <p>批号为空（{@code resolve} 找不到公共批次，或读库失败）时返回 {@code ""}，
     * 语句退回原来的跨批口径。按 {@link DerivedSnapshot#filter} 的约定，
     * 这种情况调用方必须知道自己读的是混合批次，而不是以为过滤生效了。
     *
     * @param table 物理表名（<b>不带</b>库名）；内部拼成
     *              {@code <db>.<table>.load_batch} 三级限定 —— MySQL 与 DM8 都合法，
     *              且因为该语句没有别名，不需要、也不允许新增别名
     * @param batch 批号；null 或空白表示不过滤
     */
    private String derivedBatchPredicate(String table, String batch) {
        String fragment = DerivedSnapshot.filter(db + "." + table, batch);
        return fragment.isEmpty() ? "" : " WHERE 1 = 1" + fragment;
    }

    /**
     * 取单个计数值。
     *
     * <p><b>必须带超时。</b>这个方法是质量页 {@code quality()} 的主要取数途径，
     * 其中包含对 {@code fact_score}（113 万行）、{@code fact_lab}（百万行）的
     * 无条件 {@code COUNT(*)}。没有超时意味着：一旦某张表正在被装载任务写入，
     * 计数可能长时间拿不到一致性快照，整个请求就一直挂着，
     * Tomcat 的工作线程逐步被占满 —— 一个慢查询会演变成「全站打不开」。
     *
     * <p>超时后抛 {@link SQLException}，由各调用点已有的 catch
     * 转成 {@code error} 字段。宁可页面上显示一条明确的失败，
     * 也不让请求永久挂起。
     */
    private long scalar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(SCALAR_TIMEOUT_SECONDS);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    // scalarDouble 已删除：原本只服务于 kpis() 里的 AVG(missing_item_count)，
    // 该查询已合并进 ScalarQuery 的多聚合语句。
    // ScalarQuery 内部用 getObject 读数值，表为空时 AVG 返回 NULL 会自然缺列，
    // doubleValue 取不到即返回 0 —— 与原先 wasNull() 的处理等价，
    // 且顺带避免了「用 getDouble 读整数列」这种类型错配。
}

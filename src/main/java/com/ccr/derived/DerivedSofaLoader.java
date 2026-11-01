package com.ccr.derived;

import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 从事实层算出 SOFA 并写入 {@code derived_sofa}（任务 T4.1）。
 *
 * <p><b>本类补的是整条链路的最后一环。</b>此前 {@link SofaCalculator} 的六项算法、
 * {@link CnsItemExtractor} 的 GCS 取数、{@link SofaScore} 的缺项语义都已存在并有测试，
 * 但<b>没有任何生产代码把它们接到事实表上</b>——{@code derived_sofa} 在真机上一直是 0 行。
 * 算法再正确，没有取数等于平台没有产出。
 *
 * <p><b>【口径一】窗口是「入 ICU 后 24 小时内各器官最差值」，不是「最后一次」。</b>
 * 若取最后一次，凌晨 PaO2 60、傍晚升到 200 的患者会被记成 0 分，
 * 而他在当日确实经历了重度低氧——Sepsis-3 会漏掉真实的器官功能障碍。
 *
 * <p><b>【口径二】缺项写 NULL，绝不写 0。</b>方案 §6.3 的历史缺陷正是「缺失静默计 0」：
 * 84 条记录 resp/coag/liver 原始值全 null，系统仍给 0 分，只有 2 项有数据的患者
 * 拿到 SOFA 3 分、跨过 Sepsis-3 阈值被误判脓毒症。写 0 会让「没测」与「正常」无法区分。
 *
 * <p><b>【口径三】依赖的事实层还没数据时如实产出缺项，不伪造正常。</b>
 * 实测真机当前 {@code fact_lab} 0 行、{@code fact_observation} 4 行，
 * 故血小板/胆红素/肌酐（来自 LIS）与 MAP（来自观测）必然缺。
 * 本类照实写 {@code missing_item_codes}，{@code researchUsable()} 为 false，
 * 研究导出会正确排除这些窗口——比「先按 0 分算、等事实层补齐后数字全变」诚实得多。
 */
public class DerivedSofaLoader {

    public static final String TASK_CODE = "etl_derived_sofa";

    /** 算法版本，参与唯一键；换算法必须换版本，老队列才不漂移 */
    public static final String ALGORITHM_VERSION = "sofa_1996";
    /** 窗口规则，参与唯一键 */
    public static final String WINDOW_RULE = "first_24h_worst";
    /** 基线规则，参与唯一键 */
    public static final String BASELINE_RULE = "icu_admission";

    /** SOFA 窗口：入 ICU 后 24 小时 */
    static final Duration WINDOW = Duration.ofHours(24);

    private static final Logger log = LoggerFactory.getLogger(DerivedSofaLoader.class);

    /** LIS 指标种类：源侧无稳定编码，只能按 item_name 中文包含判定 */
    static final String KIND_PLATELET = "plt";
    static final String KIND_BILIRUBIN = "tbil";
    static final String KIND_CREATININE = "cr";

    private final Supplier<DataSource> researchProvider;
    private final String db;

    public DerivedSofaLoader(Supplier<DataSource> researchProvider, String db) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                Stays stays = readStays(c);
                if (stays.all().isEmpty()) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("无有效停留，dim_stay 为空"));
                }

                Facts facts = readFacts(c, stays);
                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("derived_sofa 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                Instant now = Instant.now();
                try (PreparedStatement ps = c.prepareStatement(insertSql())) {
                    int pending = 0;
                    for (StayWindow stay : stays.all()) {
                        Instant windowEnd = windowEnd(stay);
                        Row row = compute(stay, facts, windowEnd);
                        tally.count(row.score().missingItemCount());

                        bind(ps, stay, row, loadBatch, now);
                        ps.addBatch();
                        pending++;
                        tally.loaded++;
                        if (pending >= 1_000) {
                            ps.executeBatch();
                            pending = 0;
                            c.commit();
                        }
                    }
                    if (pending > 0) {
                        ps.executeBatch();
                    }
                    c.commit();
                }

                // 对账：源 = 停留数，入仓 = 写出行数。
                // 每个停留都产出恰好一行，没有过滤/隔离概念——缺项由 NULL 表达。
                // 若写出行数 != 停留数，说明循环漏了某个停留，必须暴露。
                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch,
                        stays.all().size(), tally.loaded, 0, 0,
                        List.of(tally.describe()));
                if (rec.balanced()) {
                    log.info("derived_sofa 生成完成：{}；{}", rec.describeImbalance(), tally.describe());
                } else {
                    log.error(rec.describeImbalance());
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 回滚不能覆盖主因：连接断掉时回滚本身也会失败，
                // 直接调用会把「装载失败」覆盖成「回滚时连接已关闭」。
                try {
                    c.rollback();
                } catch (SQLException | RuntimeException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }

    /**
     * 窗口右端。
     *
     * <p>停留短于 24h 时截止到出科——把出科后的数据算进来，
     * 等于用下一段（或普通病房）的状态给这次 ICU 评分。
     */
    static Instant windowEnd(StayWindow stay) {
        Instant end = stay.inDepart().plus(WINDOW);
        if (stay.outDepart() != null && stay.outDepart().isBefore(end)) {
            return stay.outDepart();
        }
        return end;
    }

    /**
     * 算出单个停留的 SOFA。
     *
     * <p>六项各自独立取窗口内最差值。缺项由 {@link #build} 从「分值为 null」自动推导，
     * 不靠调用方手工维护缺失清单。
     */
    private Row compute(StayWindow stay, Facts facts, Instant windowEnd) {
        Instant from = stay.inDepart();
        Instant to = windowEnd;

        // 呼吸项：PaO2 与 FiO2 必须同源配对（同一次检测）
        BloodgasPoint bg = facts.worstBloodgas(stay.stayId(), from, to);
        Integer resp = null;
        String respData = null;
        if (bg != null) {
            resp = respLowerBound(bg);
            Double pf = bg.pfRatio();
            respData = "PaO2=" + bg.pao2() + ",FiO2=" + bg.fio2()
                    + ",PF=" + (pf == null ? "?" : String.format("%.0f", pf))
                    + ",support=unknown";
            if (pf != null && pf < 200) {
                // 下界与实际可能差 1–2 分，必须写清，否则会有人把它当完整评分
                respData = respData + "（P/F<200 但呼吸支持未知，取保守下界 2，"
                        + "实际可能为 3 或 4）";
            }
        }

        // 凝血项：血小板窗口内最低值
        Double plt = facts.lab(stay.stayId(), from, to, KIND_PLATELET, true);
        Integer coag = SofaCalculator.coag(plt);
        String coagData = plt == null ? null : "PLT=" + plt;

        // 肝项：总胆红素窗口内最高值（越差越高）
        Double tbil = facts.lab(stay.stayId(), from, to, KIND_BILIRUBIN, false);
        Integer liver = SofaCalculator.liver(tbil, SofaCalculator.Unit.SI);
        String liverData = tbil == null ? null : "TBIL=" + tbil;

        // 循环项：MAP 最低值。升压药无事实来源，传 null 不猜
        Double map = facts.minMap(stay.stayId(), from, to);
        Integer cardio = SofaCalculator.cardio(map, null);
        String cardioData = map == null ? null : "MAP=" + map;

        // 神经项：走已验证的 CnsItemExtractor（内部剔除越界与缺项）
        CnsItemExtractor.Result cnsResult =
                CnsItemExtractor.worstInWindow(facts.gcs(stay.stayId(), from, to));
        Integer cns = cnsResult.score();
        String cnsData = cnsResult.gcsTotal() == null ? null : "GCS=" + cnsResult.gcsTotal();

        // 肾项：肌酐最高值。尿量需按 24h 求和，事实层未就绪，传 null 交缺项语义
        Double cr = facts.lab(stay.stayId(), from, to, KIND_CREATININE, false);
        Integer renal = SofaCalculator.renal(cr, null, SofaCalculator.Unit.SI);
        String renalData = cr == null ? null : "Cr=" + cr;

        SofaScore score = build(resp, coag, liver, cardio, cns, renal);
        return new Row(score, respData, coagData, liverData, cardioData, cnsData, renalData);
    }

    /**
     * 呼吸项的<b>保守下界</b>：呼吸支持状态未知时能确定的分数。
     *
     * <p><b>为什么不直接返回 null：</b>{@link SofaCalculator#resp} 三参全非空才算，
     * 传 null 支持状态会让整项变缺项——实测这让 9,474 条血气、3,159 个真实
     * PaO2/FiO2 组合<b>全部被丢弃</b>，呼吸项覆盖率 0/6,623。
     * 那是把「一个未知的次要条件」升级成「整项没有数据」，明显过度。
     *
     * <p><b>为什么不假定 support=false：</b>SOFA 的 0–2 分只看 P/F，与支持无关；
     * 只有 3/4 分要求「有呼吸支持」。P/F &lt; 200 时若假定 false 会稳定给 2 分，
     * 而真实插管患者应为 3 或 4——系统性低估最重的那批人。
     *
     * <p>因此取<b>可由 P/F 确定的下界</b>：P/F ≥ 200 时 0–2 分是准确值；
     * P/F &lt; 200 时确定不了 3 还是 4（也确定不了是否真无支持），取 2 作为下界，
     * 由 {@code resp_data} 显式标注「实际可能为 3 或 4」。
     * 这样总分是<b>下界</b>而非「已知部分之和」，语义更弱但不会静默低估到 0 分这一极端。
     */
    static Integer respLowerBound(BloodgasPoint bg) {
        Double pf = bg.pfRatio();
        if (pf == null) {
            return null;
        }
        // P/F < 300 一律 2 分：<200 区间因支持状态未知，与 200–299 同为下界 2
        if (pf < 300) {
            return 2;
        }
        if (pf < 400) {
            return 1;
        }
        return 0;
    }

    /**
     * 组装 {@link SofaScore}，缺失清单由分值自动推导。
     *
     * <p><b>为什么必须自动推导：</b>手工维护一处漏加，就会产出
     * 「{@code cns_score} 为 NULL 但 {@code missing_item_count}=5」的矛盾记录，
     * {@code researchUsable()} 误判为可用，而导出的人看不出问题。
     */
    private static SofaScore build(Integer resp, Integer coag, Integer liver,
                                   Integer cardio, Integer cns, Integer renal) {
        List<String> missing = new ArrayList<>();
        Integer[] values = {resp, coag, liver, cardio, cns, renal};
        for (int i = 0; i < values.length; i++) {
            if (values[i] == null) {
                missing.add(SofaScore.ITEM_NAMES.get(i));
            }
        }
        return new SofaScore(resp, coag, liver, cardio, cns, renal,
                missing, ALGORITHM_VERSION, WINDOW_RULE, BASELINE_RULE);
    }

    private String insertSql() {
        return "INSERT INTO " + db + ".derived_sofa (stay_id, score_time, sofa_total,"
                + " resp_score, coag_score, liver_score, cardio_score, cns_score, renal_score,"
                + " missing_item_count, missing_item_codes, resp_data, coag_data, liver_data,"
                + " cardio_data, cns_data, renal_data, algorithm_version, window_rule,"
                + " baseline_rule, load_batch, del_flag, create_time)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'0',?)";
    }

    private void bind(PreparedStatement ps, StayWindow stay, Row row,
                      String loadBatch, Instant now) throws SQLException {
        SofaScore score = row.score();
        ps.setLong(1, stay.stayId());
        ps.setTimestamp(2, Timestamp.from(stay.inDepart()));
        // sofa_total 用「已知项之和」；缺项不参与，且缺失数单独记录，
        // 使「总分」永远不会被误当成完整评分（SofaScore.total() 的语义）
        ps.setInt(3, score.total());
        setInt(ps, 4, score.resp());
        setInt(ps, 5, score.coag());
        setInt(ps, 6, score.liver());
        setInt(ps, 7, score.cardio());
        setInt(ps, 8, score.cns());
        setInt(ps, 9, score.renal());
        ps.setInt(10, score.missingItemCount());
        ps.setString(11, score.missingItems().isEmpty()
                ? null : String.join(",", score.missingItems()));
        ps.setString(12, clip(row.respData()));
        ps.setString(13, clip(row.coagData()));
        ps.setString(14, clip(row.liverData()));
        ps.setString(15, clip(row.cardioData()));
        ps.setString(16, clip(row.cnsData()));
        ps.setString(17, clip(row.renalData()));
        ps.setString(18, score.algorithmVersion());
        ps.setString(19, score.windowRule());
        ps.setString(20, score.baselineRule());
        ps.setString(21, loadBatch);
        ps.setTimestamp(22, Timestamp.from(now));
    }

    private static String clip(String s) {
        return s == null || s.length() <= 255 ? s : s.substring(0, 255);
    }

    private static void setInt(PreparedStatement ps, int idx, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.INTEGER);
        } else {
            ps.setInt(idx, v);
        }
    }

    private long deleteBatch(Connection c, String loadBatch) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM " + db + ".derived_sofa WHERE load_batch = ?")) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    /** 一个停留的窗口 */
    record StayWindow(long stayId, long patientId, Instant inDepart, Instant outDepart) {
        /** 该时点是否落在本次停留内；出科为空视为窗口右端开放 */
        boolean contains(Instant at) {
            if (at == null || at.isBefore(inDepart)) {
                return false;
            }
            return outDepart == null || !at.isAfter(outDepart);
        }
    }

    /**
     * 全部停留窗口，并提供「按患者 + 时点定位唯一停留」。
     *
     * <p><b>为什么必须能定位唯一停留：</b>{@code fact_lab} 只有
     * {@code patient_id + check_time}，没有 {@code stay_id}。一个患者可能多次入 ICU
     * （实测 3,328 人 1 次、2 人 4 次以上）。若把检验挂到该患者的「所有」停留上，
     * 第二次入科的血小板会被算进第一次的 SOFA——行数完全对得上，分值全错。
     * 定位不到唯一停留时返回 {@code null}（不猜），由调用方跳过。
     */
    record Stays(List<StayWindow> all, Map<Long, List<StayWindow>> byPatient) {

        /** 按患者 + 时点定位唯一停留；落在多段内或都不在时返回 null */
        Long resolve(long patientId, Instant at) {
            List<StayWindow> list = byPatient.get(patientId);
            if (list == null) {
                return null;
            }
            Long found = null;
            for (StayWindow s : list) {
                if (s.contains(at)) {
                    if (found != null) {
                        // 窗口重叠：无法判定归属，不猜
                        return null;
                    }
                    found = s.stayId();
                }
            }
            return found;
        }
    }

    private Stays readStays(Connection c) throws SQLException {
        List<StayWindow> stays = new ArrayList<>();
        Map<Long, List<StayWindow>> byPatient = new LinkedHashMap<>();
        String sql = "SELECT id AS stay_id, patient_id, in_depart_time, out_depart_time FROM " + db
                + ".dim_stay WHERE del_flag = '0' AND in_depart_time IS NOT NULL ORDER BY id";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp in = rs.getTimestamp("in_depart_time");
                if (in == null) {
                    continue;
                }
                Timestamp out = rs.getTimestamp("out_depart_time");
                StayWindow w = new StayWindow(rs.getLong("stay_id"), rs.getLong("patient_id"),
                        in.toInstant(), out == null ? null : out.toInstant());
                stays.add(w);
                byPatient.computeIfAbsent(w.patientId(), k -> new ArrayList<>()).add(w);
            }
        }
        return new Stays(stays, byPatient);
    }

    /**
     * 一次性读全窗口内需要的所有事实。
     *
     * <p><b>为什么全量读进内存而不逐停留查询：</b>6,579 个停留 × 4 类事实
     * = 约 2.6 万次 SQL 往返，即使每次 5ms 也要 2 分钟以上；
     * 而全量读一次 {@code fact_score}（4.9 万行）只要几百毫秒。
     */
    private Facts readFacts(Connection c, Stays stays) throws SQLException {
        Map<Long, List<CnsItemExtractor.TimedRaw>> gcs = new LinkedHashMap<>();
        Map<Long, List<LabPoint>> labs = new LinkedHashMap<>();
        Map<Long, List<BloodgasPoint>> bloodgas = new LinkedHashMap<>();
        Map<Long, List<ObsPoint>> maps = new LinkedHashMap<>();

        // GCS：取编码串原值，解析与越界剔除交给 CnsItemExtractor。
        // 纯数值形态落在 score_value 上（实测 3 条 16 就是这种），也要带上。
        //
        // 【注意】fact_score 没有 item_id，评分按 score_code 区分（source_type='doc'）。
        // 这与 fact_lab / fact_bloodgas 走 dim_item 代理键不同——评分种类是固定枚举，
        // 不需要项目字典，直接存 doc_code 更省一次 JOIN。
        String gcsSql = "SELECT f.stay_id, f.score_time, f.score_text, f.score_value FROM "
                + db + ".fact_score f"
                + " WHERE f.del_flag = '0' AND f.score_code = '" + SofaItemCodes.GCS_DOC_CODE + "'";
        try (PreparedStatement ps = c.prepareStatement(gcsSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String raw = rs.getString("score_text");
                if (raw == null) {
                    BigDecimal v = rs.getBigDecimal("score_value");
                    raw = v == null ? null : v.toPlainString();
                }
                Instant at = instant(rs, "score_time");
                if (raw == null || at == null) {
                    continue;
                }
                gcs.computeIfAbsent(rs.getLong("stay_id"), k -> new ArrayList<>())
                        .add(new CnsItemExtractor.TimedRaw(at, raw));
            }
        }

        // LIS：按 item_name 中文判定（源侧无稳定编码，见 SofaItemCodes）。
        //
        // 【关键】fact_lab 没有 stay_id，只有 patient_id + check_time。
        // 归属必须按停留窗口推导，且一个患者可能多次入 ICU——
        // 若按 patient_id 直接把检验挂到该患者的「所有」停留上，
        // 第二次入科的血小板会被算进第一次的 SOFA，行数对得上、分值全错。
        // 因此这里先读全部停留窗口，再按 (patient, time) 定位唯一停留。
        String labSql = "SELECT f.patient_id, f.check_time, f.item_value, i.item_name FROM "
                + db + ".fact_lab f JOIN " + db + ".dim_item i ON i.id = f.item_id"
                + " WHERE f.del_flag = '0' AND i.item_name IS NOT NULL"
                + " AND f.item_value IS NOT NULL";
        try (PreparedStatement ps = c.prepareStatement(labSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String kind = labKind(rs.getString("item_name"));
                Instant at = instant(rs, "check_time");
                if (kind == null || at == null) {
                    continue;
                }
                Long stayId = stays.resolve(rs.getLong("patient_id"), at);
                if (stayId == null) {
                    // 落在两段停留之间或窗口重叠：无法唯一归属，不猜
                    continue;
                }
                labs.computeIfAbsent(stayId, k -> new ArrayList<>())
                        .add(new LabPoint(at, kind, rs.getDouble("item_value")));
            }
        }

        // 血气：PaO2 与 FiO2 必须配对同一次检测，靠 (stay, item_time) 归组
        String bgSql = "SELECT f.stay_id, f.item_time, f.item_value, i.item_code"
                + " FROM " + db + ".fact_bloodgas f JOIN " + db + ".dim_item i ON i.id = f.item_id"
                + " WHERE f.del_flag = '0' AND f.item_value IS NOT NULL"
                + " AND i.item_code IN ('" + SofaItemCodes.PAO2 + "','"
                + SofaItemCodes.FIO2_BLOODGAS + "')";
        Map<String, Map<String, Double>> byRecord = new LinkedHashMap<>();
        Map<String, Instant> recordAt = new LinkedHashMap<>();
        Map<String, Long> recordStay = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(bgSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = rs.getString("item_code");
                Instant at = instant(rs, "item_time");
                if (code == null || at == null) {
                    continue;
                }
                long stayId = rs.getLong("stay_id");
                String key = stayId + "|" + at;
                byRecord.computeIfAbsent(key, k -> new LinkedHashMap<>())
                        .put(code, rs.getDouble("item_value"));
                recordAt.put(key, at);
                recordStay.put(key, stayId);
            }
        }
        for (Map.Entry<String, Map<String, Double>> e : byRecord.entrySet()) {
            Map<String, Double> items = e.getValue();
            Double pao2 = items.get(SofaItemCodes.PAO2);
            Double fio2 = items.get(SofaItemCodes.FIO2_BLOODGAS);
            if (pao2 == null || fio2 == null) {
                // 只有一半的配对算不出 P/F；留给缺项而不是用别的时刻凑
                continue;
            }
            bloodgas.computeIfAbsent(recordStay.get(e.getKey()), k -> new ArrayList<>())
                    .add(new BloodgasPoint(recordAt.get(e.getKey()), pao2, fio2));
        }

        // 观测：MAP。当前 fact_observation 近空，代码就位后事实层一补齐即可用
        String mapSql = "SELECT f.stay_id, f.item_time, f.item_value FROM "
                + db + ".fact_observation f JOIN " + db + ".dim_item i ON i.id = f.item_id"
                + " WHERE f.del_flag = '0' AND f.item_value IS NOT NULL"
                + " AND i.item_code IN ('" + SofaItemCodes.MAP_NONINVASIVE + "','"
                + SofaItemCodes.MAP_INVASIVE + "')";
        try (PreparedStatement ps = c.prepareStatement(mapSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Instant at = instant(rs, "item_time");
                if (at == null) {
                    continue;
                }
                maps.computeIfAbsent(rs.getLong("stay_id"), k -> new ArrayList<>())
                        .add(new ObsPoint(at, rs.getDouble("item_value")));
            }
        }

        return new Facts(gcs, labs, bloodgas, maps);
    }

    /** LIS 名称归类；与 {@link SofaItemCodes} 的中文过滤模式一一对应 */
    private static String labKind(String name) {
        if (name == null) {
            return null;
        }
        if (name.contains("血小板")) {
            return KIND_PLATELET;
        }
        if (name.contains("胆红素")) {
            return KIND_BILIRUBIN;
        }
        if (name.contains("肌酐")) {
            return KIND_CREATININE;
        }
        return null;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    /**
     * 一次血气检测的配对值。
     *
     * <p><b>呼吸支持当前返回 null（未知），不猜。</b>它来自通气记录，
     * 其事实层尚未装载。猜成 {@code false} 会让 P/F &lt; 200 的插管患者
     * 最高只到 2 分，系统性低估；猜成 {@code true} 则给未插管者虚高。
     * 传 null 让该项落进缺项，如实反映「现在还算不出」。
     */
    record BloodgasPoint(Instant at, Double pao2, Double fio2) {
        Double fio2Fraction() {
            return SofaCalculator.fio2Fraction(fio2);
        }

        /** P/F 比值；任一缺失或 FiO2 为 0 时返回 null */
        Double pfRatio() {
            Double f = fio2Fraction();
            if (pao2 == null || f == null || f <= 0) {
                return null;
            }
            return pao2 / f;
        }
    }

    record LabPoint(Instant at, String kind, double value) {
    }

    record ObsPoint(Instant at, double value) {
    }

    /** 按停留组织的事实集合，提供窗口内最差值查询 */
    record Facts(Map<Long, List<CnsItemExtractor.TimedRaw>> gcs,
                 Map<Long, List<LabPoint>> labs,
                 Map<Long, List<BloodgasPoint>> bloodgas,
                 Map<Long, List<ObsPoint>> maps) {

        List<CnsItemExtractor.TimedRaw> gcs(long stayId, Instant from, Instant to) {
            List<CnsItemExtractor.TimedRaw> out = new ArrayList<>();
            for (CnsItemExtractor.TimedRaw r : list(gcs, stayId)) {
                if (inWindow(r.at(), from, to)) {
                    out.add(r);
                }
            }
            return out;
        }

        /**
         * LIS 指标的最差值。
         *
         * @param lowest true 取最小（血小板）；false 取最大（胆红素、肌酐）
         */
        Double lab(long stayId, Instant from, Instant to, String kind, boolean lowest) {
            Double best = null;
            for (LabPoint p : list(labs, stayId)) {
                if (!p.kind().equals(kind) || !inWindow(p.at(), from, to)) {
                    continue;
                }
                if (best == null || (lowest ? p.value() < best : p.value() > best)) {
                    best = p.value();
                }
            }
            return best;
        }

        Double minMap(long stayId, Instant from, Instant to) {
            Double min = null;
            for (ObsPoint p : list(maps, stayId)) {
                if (!inWindow(p.at(), from, to)) {
                    continue;
                }
                if (min == null || p.value() < min) {
                    min = p.value();
                }
            }
            return min;
        }

        /** 窗口内 P/F 最低的那次血气，即呼吸项的最差值 */
        BloodgasPoint worstBloodgas(long stayId, Instant from, Instant to) {
            BloodgasPoint worst = null;
            double worstPf = Double.MAX_VALUE;
            for (BloodgasPoint p : list(bloodgas, stayId)) {
                if (!inWindow(p.at(), from, to)) {
                    continue;
                }
                Double f = p.fio2Fraction();
                if (p.pao2() == null || f == null || f <= 0) {
                    continue;
                }
                double pf = p.pao2() / f;
                if (pf < worstPf) {
                    worstPf = pf;
                    worst = p;
                }
            }
            return worst;
        }

        private static <T> List<T> list(Map<Long, List<T>> map, long stayId) {
            List<T> l = map.get(stayId);
            return l == null ? List.of() : l;
        }

        /** 窗口为闭区间：入科与出科那一刻的记录都属于本次停留 */
        private static boolean inWindow(Instant at, Instant from, Instant to) {
            return at != null && !at.isBefore(from) && !at.isAfter(to);
        }
    }

    /** 一个停留的计算结果，含溯源字段 */
    record Row(SofaScore score, String respData, String coagData, String liverData,
               String cardioData, String cnsData, String renalData) {
    }

    private static final class Tally {
        private long loaded;
        private final Map<Integer, Long> byMissing = new LinkedHashMap<>();

        private void count(int missingCount) {
            byMissing.merge(missingCount, 1L, Long::sum);
        }

        private String describe() {
            StringBuilder sb = new StringBuilder("缺项分布：");
            for (Map.Entry<Integer, Long> e : byMissing.entrySet()) {
                sb.append(e.getKey()).append(" 项=").append(e.getValue()).append(" 个；");
            }
            return sb.toString();
        }
    }
}

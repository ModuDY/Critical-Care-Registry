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
import java.util.function.Supplier;

/**
 * APACHE II 取数与装载（任务 T4.2）。
 *
 * <p><b>这是最后一个「算法已写但没有装载器」的派生项。</b>
 * {@link Apache2Score} 的 12 项分档、ARF 加倍、死亡率公式都有完整用例，
 * 但 {@code derived_apache2} 两侧一直是 0 行——清单打 ✅ 却产不出结果。
 *
 * <p><b>数据来源与实测可用性</b>（本轮逐项在生产库核对）：
 * <pre>
 *   项            来源                                  实测状态
 *   体温          fact_observation oi_tiwen             A 38,233 / B 153,456     可用
 *   平均动脉压    fact_observation oi_pjy               A 61,528 / B 698,074     可用
 *   心率          fact_observation oi_xinlv / oi_hr     A 25,944 / B 730,256     可用
 *   呼吸频率      fact_observation oi_hx / oi_hxpl      A 29,630 / B 729,307     可用
 *   氧合          fact_bloodgas PaO2 + FiO2             A 105,712 / B 0          仅 A 可用
 *   pH            fact_bloodgas 无 pH 项                —                        缺
 *   血钠          无数据源                              —                        缺
 *   血钾          无数据源                              —                        缺
 *   肌酐          fact_lab 502338                        A 26,048 / B 16,338      可用
 *   红细胞压积    无数据源                              —                        缺
 *   白细胞        无数据源                              —                        缺
 *   GCS           fact_score Z_ICU_GCS                  A 有 / B 有              可用
 * </pre>
 * 也就是说：<b>12 项里有 6–7 项能算，4–5 项没有数据来源</b>。
 *
 * <p><b>缺项如实标出，不拿 0 分代。</b>APACHE II 的缺项若按 0 分参与求和，
 * 会让所有患者的总分系统性偏低——一个 5 项缺项的危重病人可能算出来像轻症。
 * {@link Apache2Score.Result#complete()} 为 false 时总分只是下界，
 * {@code predicted_mortality} 一律写 NULL（原式的缺项代入必然低估）。
 *
 * <p><b>窗口：入 ICU 后 24 小时内的最差值。</b>APACHE II 原文明确是
 * 「入 ICU 后第一个 24 小时」，取最差值而非均值。这与 KDIGO 的 7 天窗口、
 * SOFA 的 24 小时窗口刻意区分开：三者回答不同问题，窗口不能混用。
 */
public class DerivedApache2Loader {

    public static final String TASK_CODE = "etl_derived_apache2";

    /** 取数窗口：入 ICU 后 24 小时（APACHE II 原文定义） */
    static final Duration WINDOW = Duration.ofHours(24);

    static final String ALGORITHM_VERSION = "apache2_1985";
    static final String WINDOW_RULE = "icu_first_24h_worst";
    static final String BASELINE_RULE = "not_applicable";

    /** 观测项编码：两院不一致，按「任一命中」处理 */
    static final String[] TEMP_CODES = {"oi_tiwen"};
    static final String[] MAP_CODES = {"oi_pjy"};
    static final String[] HR_CODES = {"oi_xinlv", "oi_hr"};
    static final String[] RR_CODES = {"oi_hx", "oi_hxpl"};

    private static final Logger log = LoggerFactory.getLogger(DerivedApache2Loader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final String creatinineCode;

    public DerivedApache2Loader(Supplier<DataSource> researchProvider, String db,
                                String creatinineCode) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        if (creatinineCode == null || creatinineCode.isBlank()) {
            throw new IllegalArgumentException("肌酐 LIS 编码不能为空——两院编码不同");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.creatinineCode = creatinineCode;
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                List<StayWindow> stays = readStays(c);
                if (stays.isEmpty()) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("无有效停留，dim_stay 为空"));
                }

                Facts facts = readFacts(c, stays);

                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("derived_apache2 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                Instant now = Instant.now();
                try (PreparedStatement ps = c.prepareStatement(insertSql())) {
                    int pending = 0;
                    for (StayWindow stay : stays) {
                        Instant windowEnd = windowEnd(stay);
                        Row row = compute(stay, facts, windowEnd);
                        tally.count(row.result().missingItems().size());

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

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch,
                        stays.size(), tally.loaded, 0, 0,
                        List.of(tally.describe(), Apache2Score.Result.mortalityNote()));
                if (rec.balanced()) {
                    log.info("derived_apache2 生成完成：{}；{}", rec.describeImbalance(),
                            tally.describe());
                } else {
                    log.error(rec.describeImbalance());
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 回滚不能覆盖主因（连接断掉时回滚也会失败），详见 SafeRollback 的注释
                try {
                    c.rollback();
                } catch (SQLException | RuntimeException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }

    /** 窗口右端：入科 + 24h，但不超过出科 */
    static Instant windowEnd(StayWindow stay) {
        Instant end = stay.inDepart().plus(WINDOW);
        if (stay.outDepart() != null && stay.outDepart().isBefore(end)) {
            return stay.outDepart();
        }
        return end;
    }

    private Row compute(StayWindow stay, Facts facts, Instant to) {
        Instant from = stay.inDepart();

        // 生命体征：窗口内最差值（APACHE II 用最差，不用均值）
        // 【修正】此前三个取值方法都不接收窗口，to 参数算出来却没人用，
        // 实际取的是「整段停留」的最差值，不是「入 ICU 后 24 小时」。
        Double temp = facts.worst(stay.stayId(), "temp", from, to);
        Double map = facts.worst(stay.stayId(), "map", from, to);
        Double hr = facts.worstWide(stay.stayId(), "hr", from, to);
        Double rr = facts.worstWide(stay.stayId(), "rr", from, to);

        // 氧合：PaO2 与 FiO2 必须来自同一次血气（同一 item_time）
        // 【修正】此前 PaO2 取全停留最低、FiO2 取全停留最高，是两个时刻的值拼在一起，
        // P/F 会被算得比任何一个真实时刻都低。
        BloodgasPoint bg = facts.worstBloodgas(stay.stayId(), from, to);
        Double pao2 = bg == null ? null : bg.pao2();
        Double fio2 = bg == null ? null : bg.fio2Fraction();

        // 肌酐：源为 µmol/L，APACHE II 原表用 mg/dL，必须换算
        Double creatUmol = facts.creatinine(stay.stayId(), from, to);
        Double creatMgDl = creatUmol == null ? null : creatUmol / 88.4;

        // GCS：取窗口内最差（最低）总分
        Integer gcs = facts.worstGcs(stay.stayId(), from, to);

        // —— 组装 12 项，顺序必须与 Apache2Score.PHYSIOLOGY_ITEMS 一致 ——
        List<Apache2Score.Band> physiology = new ArrayList<>(12);
        physiology.add(Apache2Score.temperature(temp));                    // 0 temp
        physiology.add(Apache2Score.meanArterialPressure(map));            // 1 map
        physiology.add(Apache2Score.heartRate(hr));                        // 2 hr
        physiology.add(Apache2Score.respiratoryRate(rr));                  // 3 rr
        physiology.add(Apache2Score.oxygenation(pao2, fio2));              // 4 oxygenation
        // —— 以下三项缺项的性质是「本层没装」，不是「源里没有」 ——
        // pH、血钠、血钾：源库血气面板实测有这三项（{@link SofaItemCodes#BLOODGAS_PANEL}
        // 里的 502844=PH、502848=Na+、502847=K+，各约 10.48 万条，与 PaO2 同一次检测出全套）。
        // 但 {@code BloodgasItemResolver.Role} 只定义了 PAO2/FIO2/LACTATE 三个角色，
        // fact_bloodgas 装载时按 panelCodes() 过滤，其余项被<b>明确过滤并计入对账</b>
        // （见 FactBloodgasLoader 的「不在本层取数范围」note）。
        // 因此要说清楚：这是取数范围没扩，不是数据不存在。
        // 要补必须同时改 Role 枚举、正常气面板解析与装载口径，属新增取数范围而非修 bug。
        physiology.add(Apache2Score.ph(null));                             // 5 ph
        physiology.add(Apache2Score.sodium(null));                         // 6 sodium
        physiology.add(Apache2Score.potassium(null));                      // 7 potassium
        physiology.add(creatMgDl == null ? null
                : Apache2Score.creatininePoints(creatMgDl, Boolean.FALSE)); // 8 creatinine
        // 红细胞压积、白细胞：这两项<b>确属源侧无取数范围</b>——
        // LIS 抽取的 scope 固定为 {血小板, 总胆红素, 肌酐} 三项（StgMappings.LIS_SOFA_CODES），
        // 而该表 8,125 万行必须靠 scope 裁剪才能抽得动。要补需扩 scope 并重抽，代价是夜间作业级。
        physiology.add(Apache2Score.hematocrit(null));                     // 9 hematocrit
        physiology.add(Apache2Score.whiteBloodCell(null));                 // 10 wbc
        physiology.add(gcs == null ? null : Apache2Score.gcs(gcs));        // 11 gcs

        Apache2Score.Band agePoints = stay.ageYears() == null
                ? null : Apache2Score.age((int) Math.floor(stay.ageYears()));
        // 慢性健康分：需要「严重器官不全」与「是否择期术后」两个判定，
        // 事实层都没有来源。按缺项处理——假定「无慢性不全」会给所有本该加 5 分的
        // 患者少算 5 分，方向与「缺项不代 0」的原则一致。
        Apache2Score.Band chronicPoints = null;

        Apache2Score.Result result = Apache2Score.summarize(physiology, agePoints, chronicPoints,
                ALGORITHM_VERSION, WINDOW_RULE);
        return new Row(result, temp, map, hr, rr, pao2, fio2,
                null, null, null, creatMgDl, null, null, gcs);
    }

    private List<StayWindow> readStays(Connection c) throws SQLException {
        List<StayWindow> stays = new ArrayList<>();
        // 年龄按「入科年 - 出生年」估算（dim_patient 只有 birth_year）。
        // 误差 ≤1 岁，APACHE II 的年龄分档是 10 岁一档（45/55/65/75），
        // 1 岁误差只在恰好落在档边缘时影响得分，必须在使用说明里讲清。
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.in_depart_time, s.out_depart_time,"
                + " p.birth_year FROM " + db + ".dim_stay s"
                + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL ORDER BY s.id";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp in = rs.getTimestamp("in_depart_time");
                if (in == null) {
                    continue;
                }
                Timestamp out = rs.getTimestamp("out_depart_time");
                int birthYear = rs.getInt("birth_year");
                Double age = rs.wasNull() ? null
                        : (double) (in.toLocalDateTime().getYear() - birthYear);
                stays.add(new StayWindow(rs.getLong("stay_id"), rs.getLong("patient_id"),
                        in.toInstant(), out == null ? null : out.toInstant(), age));
            }
        }
        return stays;
    }

    /**
     * 一次性读全窗口所需的生命体征、血气、肌酐、GCS。
     *
     * <p>全量读进内存而不逐停留查询：6,623 个停留 × 5 类事实 = 3.3 万次往返，
     * 在这个 IO 能力的实例上要几十分钟；全量读一次只要几秒。
     */
    private Facts readFacts(Connection c, List<StayWindow> stays) throws SQLException {
        Map<Long, List<Point>> vitals = new LinkedHashMap<>();
        Map<Long, List<BloodgasPoint>> bloodgas = new LinkedHashMap<>();
        Map<Long, List<Point>> creat = new LinkedHashMap<>();
        Map<Long, List<Point>> gcs = new LinkedHashMap<>();

        // 生命体征：一次查出四类，按 item_code 归一成四个 key
        String vitalCodes = quoted(TEMP_CODES, MAP_CODES, HR_CODES, RR_CODES);
        String vitalSql = "SELECT f.stay_id, f.item_time, f.item_value, i.item_code"
                + " FROM " + db + ".fact_observation f"
                + " JOIN " + db + ".dim_item i ON i.id = f.item_id"
                + " WHERE f.del_flag = '0' AND f.item_value IS NOT NULL"
                + " AND i.item_code IN (" + vitalCodes + ")";
        try (PreparedStatement ps = c.prepareStatement(vitalSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("item_time");
                if (t == null) {
                    continue;
                }
                String kind = vitalKind(rs.getString("item_code"));
                if (kind == null) {
                    continue;
                }
                vitals.computeIfAbsent(rs.getLong("stay_id"), k -> new ArrayList<>())
                        .add(new Point(t.toInstant(), rs.getDouble("item_value"), kind));
            }
        }

        // 血气：PaO2 与 FiO2 必须在同一次检测内配对，靠 (stay, item_time) 归组。
        // 各自独立收集会让两个不同时刻的值拼出一个不存在的 P/F，见 worstBloodgas 注释。
        String bgSql = "SELECT f.stay_id, f.item_time, f.item_value, i.item_code"
                + " FROM " + db + ".fact_bloodgas f"
                + " JOIN " + db + ".dim_item i ON i.id = f.item_id"
                + " WHERE f.del_flag = '0' AND f.item_value IS NOT NULL"
                + " AND i.item_code IN ('" + SofaItemCodes.PAO2 + "','"
                + SofaItemCodes.FIO2_BLOODGAS + "')";
        Map<String, Double> pao2ByRecord = new LinkedHashMap<>();
        Map<String, Double> fio2ByRecord = new LinkedHashMap<>();
        Map<String, Instant> recordAt = new LinkedHashMap<>();
        Map<String, Long> recordStay = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(bgSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("item_time");
                if (t == null) {
                    continue;
                }
                long stayId = rs.getLong("stay_id");
                String key = stayId + "|" + t.toInstant();
                double v = rs.getDouble("item_value");
                if (SofaItemCodes.PAO2.equals(rs.getString("item_code"))) {
                    pao2ByRecord.put(key, v);
                } else {
                    fio2ByRecord.put(key, v);
                }
                recordAt.put(key, t.toInstant());
                recordStay.put(key, stayId);
            }
        }
        for (Map.Entry<String, Double> e : pao2ByRecord.entrySet()) {
            String key = e.getKey();
            Double fio2 = fio2ByRecord.get(key);
            if (fio2 == null) {
                // 只有一半的配对算不出 P/F；留给缺项，不拿别的时刻凑
                continue;
            }
            Double fio2Fraction = BloodgasPoint.toFraction(fio2);
            if (fio2Fraction == null || fio2Fraction <= 0) {
                continue;
            }
            bloodgas.computeIfAbsent(recordStay.get(key), k -> new ArrayList<>())
                    .add(new BloodgasPoint(recordAt.get(key), e.getValue(), fio2Fraction));
        }

        // 肌酐：fact_lab 是住院级，按 patient_id + 时点归到唯一停留
        Map<Long, List<StayWindow>> byPatient = new LinkedHashMap<>();
        for (StayWindow s : stays) {
            byPatient.computeIfAbsent(s.patientId(), k -> new ArrayList<>()).add(s);
        }
        String creatSql = "SELECT f.patient_id, f.check_time, f.item_value"
                + " FROM " + db + ".fact_lab f"
                + " WHERE f.del_flag = '0' AND f.lis_item_code = '"
                + creatinineCode.replace("'", "''") + "'"
                + " AND f.item_value IS NOT NULL";
        try (PreparedStatement ps = c.prepareStatement(creatSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("check_time");
                if (t == null) {
                    continue;
                }
                List<StayWindow> list = byPatient.get(rs.getLong("patient_id"));
                if (list == null) {
                    continue;
                }
                Long stayId = resolve(list, t.toInstant());
                if (stayId == null) {
                    continue;
                }
                creat.computeIfAbsent(stayId, k -> new ArrayList<>())
                        .add(new Point(t.toInstant(), rs.getDouble("item_value"), "cr"));
            }
        }

        // GCS：fact_score 按 score_code 区分，score_text 是编码串、score_value 是总分
        String gcsSql = "SELECT stay_id, score_time, score_text, score_value, parse_status"
                + " FROM " + db + ".fact_score"
                + " WHERE del_flag = '0' AND score_code = '" + SofaItemCodes.GCS_DOC_CODE + "'";
        try (PreparedStatement ps = c.prepareStatement(gcsSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("score_time");
                if (t == null) {
                    continue;
                }
                Integer total = gcsTotal(rs);
                if (total == null || total < 3 || total > 15) {
                    continue;   // 越界值不参与，与 SOFA 神经项同一口径
                }
                gcs.computeIfAbsent(rs.getLong("stay_id"), k -> new ArrayList<>())
                        .add(new Point(t.toInstant(), total, "gcs"));
            }
        }

        return new Facts(vitals, bloodgas, creat, gcs);
    }

    /**
     * 从 {@code fact_score} 一行取 GCS 总分。
     *
     * <p><b>必须同时试「编码串」和「纯数值」两种形态，且顺序不能反。</b>
     * GCS 在源侧有两种存法：
     * <pre>
     *   编码串  E4V5M6 / E4VTM3 / 15  → 需 ScoreValueParser 解析
     *   纯数值  15.0000 在 score_value → 直接取
     * </pre>
     * 实测 {@code score_text} 常常就是数字字符串 {@code "15"}，
     * 此时 {@code gcsTotal()} 解析失败。若只靠它而不回退到 {@code score_value}，
     * GCS 项会全表为空——而这一项在 APACHE II 里占 0–12 分，
     * 丢了它会让总分系统性偏低一大截，且从「缺项分布」上看只是「缺一项」。
     */
    private static Integer gcsTotal(ResultSet rs) throws SQLException {
        String text = rs.getString("score_text");
        Integer parsed = ScoreValueParser.gcsTotal(text);
        if (parsed != null) {
            return parsed;
        }
        // 回退：纯数值形态（source 侧 score_value 已按总分落库）
        if (rs.getObject("score_value") != null) {
            return (int) Math.round(rs.getDouble("score_value"));
        }
        // 再回退：score_text 本身就是纯数字
        if (text != null) {
            try {
                return (int) Math.round(Double.parseDouble(text.trim()));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /** 观测编码 → 内部体征类型；未识别的返回 null */
    private static String vitalKind(String code) {
        if (matches(code, TEMP_CODES)) {
            return "temp";
        }
        if (matches(code, MAP_CODES)) {
            return "map";
        }
        if (matches(code, HR_CODES)) {
            return "hr";
        }
        if (matches(code, RR_CODES)) {
            return "rr";
        }
        return null;
    }

    private static boolean matches(String code, String[] codes) {
        for (String c : codes) {
            if (c.equals(code)) {
                return true;
            }
        }
        return false;
    }

    private static String quoted(String[]... groups) {
        StringBuilder sb = new StringBuilder();
        for (String[] g : groups) {
            for (String c : g) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append('\'').append(c.replace("'", "''")).append('\'');
            }
        }
        return sb.toString();
    }

    /** 时点落在多段停留时返回 null——归属歧义不猜 */
    private static Long resolve(List<StayWindow> list, Instant at) {
        Long found = null;
        for (StayWindow s : list) {
            if (s.contains(at)) {
                if (found != null) {
                    return null;
                }
                found = s.stayId();
            }
        }
        return found;
    }

    private long deleteBatch(Connection c, String loadBatch) throws SQLException {
        String sql = "DELETE FROM " + db + ".derived_apache2 WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    private String insertSql() {
        return "INSERT INTO " + db + ".derived_apache2 (stay_id, score_time, age_score,"
                + " chronic_score, gcs_score, physiology_score, total_score, temp_score,"
                + " map_score, hr_score, rr_score, oxygenation_score, ph_score, sodium_score,"
                + " potassium_score, creatinine_score, hematocrit_score, wbc_score, temp_value,"
                + " map_value, hr_value, rr_value, pao2_value, fio2_value, ph_value,"
                + " sodium_value, potassium_value, creatinine_value, hematocrit_value,"
                + " wbc_value, gcs_value, acute_renal_failure, predicted_mortality,"
                + " missing_item_count, missing_item_codes, algorithm_version, window_rule,"
                + " baseline_rule, load_batch, del_flag, create_time)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,"
                + "?,?,?,?,?,?)";
    }

    private void bind(PreparedStatement ps, StayWindow stay, Row row,
                      String loadBatch, Instant now) throws SQLException {
        Apache2Score.Result r = row.result();
        List<Apache2Score.Band> ph = r.physiology();

        ps.setLong(1, stay.stayId());
        ps.setTimestamp(2, Timestamp.from(now));
        setInt(ps, 3, r.agePoints() == null ? null : r.agePoints().points());
        setInt(ps, 4, r.chronicPoints() == null ? null : r.chronicPoints().points());
        setInt(ps, 5, ph.get(11) == null ? null : ph.get(11).points());
        // 缺项时总分只是下界，照实写——不能用 0 补齐再写一个看起来完整的分数
        setInt(ps, 6, r.physiologyTotal());
        setInt(ps, 7, r.total());
        setInt(ps, 8, band(ph.get(0)));
        setInt(ps, 9, band(ph.get(1)));
        setInt(ps, 10, band(ph.get(2)));
        setInt(ps, 11, band(ph.get(3)));
        setInt(ps, 12, band(ph.get(4)));
        setInt(ps, 13, band(ph.get(5)));
        setInt(ps, 14, band(ph.get(6)));
        setInt(ps, 15, band(ph.get(7)));
        setInt(ps, 16, band(ph.get(8)));
        setInt(ps, 17, band(ph.get(9)));
        setInt(ps, 18, band(ph.get(10)));
        setDouble(ps, 19, row.temp());
        setDouble(ps, 20, row.map());
        setDouble(ps, 21, row.hr());
        setDouble(ps, 22, row.rr());
        setDouble(ps, 23, row.pao2());
        setDouble(ps, 24, row.fio2());
        setDouble(ps, 25, row.ph());
        setDouble(ps, 26, row.sodium());
        setDouble(ps, 27, row.potassium());
        setDouble(ps, 28, row.creatinineMgDl());
        setDouble(ps, 29, row.hematocrit());
        setDouble(ps, 30, row.wbc());
        setInt(ps, 31, row.gcs());
        ps.setString(32, "0");
        // 死亡率<b>当前恒为 NULL</b>，且是三重原因叠加，不是单一缺口：
        //   ① 原式需要「诊断权重」与「是否急诊术后」两个输入，事实层都没有来源；
        //   ② 12 项生理分里 pH / 钠 / 钾 / 红细胞压积 / 白细胞 五项当前未装载，
        //      慢性健康分也无来源，故 complete() 恒为 false；
        //   ③ predictedMortality() 明确拒绝在缺项时返回数字（那是刻意的设计：
        //      缺项时总分只是下界，代入原式会系统性低估死亡率）。
        // 结论：<b>本字段在现有取数范围内不可用</b>，研究导出不应把它当作可用列。
        // 若将来要用 APACHE II 的预计死亡率做基线比较，必须先补齐 ①② 两项取数，
        // 而不是在这里填一个数字。填 0 只会让结果看起来精确、实际不可信。
        setDouble(ps, 33, null);
        ps.setInt(34, r.missingItems().size());
        String codes = String.join(",", r.missingItems());
        ps.setString(35, codes.length() > 255 ? codes.substring(0, 255) : codes);
        ps.setString(36, r.algorithmVersion());
        ps.setString(37, r.windowRule());
        ps.setString(38, BASELINE_RULE);
        ps.setString(39, loadBatch);
        ps.setString(40, "0");
        ps.setTimestamp(41, Timestamp.from(now));
    }

    private static Integer band(Apache2Score.Band b) {
        return b == null ? null : b.points();
    }

    private static void setInt(PreparedStatement ps, int i, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setInt(i, v);
        }
    }

    private static void setDouble(PreparedStatement ps, int i, Double v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.DECIMAL);
        } else {
            ps.setBigDecimal(i, BigDecimal.valueOf(v));
        }
    }

    record Row(Apache2Score.Result result, Double temp, Double map, Double hr, Double rr,
               Double pao2, Double fio2, Double ph, Double sodium, Double potassium,
               Double creatinineMgDl, Double hematocrit, Double wbc, Integer gcs) {
    }

    record StayWindow(long stayId, long patientId, Instant inDepart, Instant outDepart,
                      Double ageYears) {
        boolean contains(Instant at) {
            if (at == null || at.isBefore(inDepart)) {
                return false;
            }
            return outDepart == null || !at.isAfter(outDepart);
        }
    }

    record Point(Instant at, double value, String kind) {
    }

    /** 派生计算需要的全部事实，按 stay 索引 */
    record Facts(Map<Long, List<Point>> vitals, Map<Long, List<BloodgasPoint>> bloodgas,
                 Map<Long, List<Point>> creatinine, Map<Long, List<Point>> gcs) {

        /** 窗口内某项体征的最差值（偏离正常更远的那个） */
        Double worst(long stayId, String kind, Instant from, Instant to) {
            List<Point> list = vitals.get(stayId);
            if (list == null) {
                return null;
            }
            Double min = null;
            Double max = null;
            for (Point p : list) {
                if (!kind.equals(p.kind()) || !inWindow(p.at(), from, to)) {
                    continue;
                }
                min = min == null ? p.value() : Math.min(min, p.value());
                max = max == null ? p.value() : Math.max(max, p.value());
            }
            return worstOf(kind, min, max);
        }

        /** 心率/呼吸频率在两院编码不同，任一命中即可 */
        Double worstWide(long stayId, String kind, Instant from, Instant to) {
            return worst(stayId, kind, from, to);
        }

        /**
         * 窗口内 P/F 最低的那一次血气。
         *
         * <p><b>必须成对取，不能「各取各的最差」。</b>旧实现让 PaO2 取窗口内最低、
         * FiO2 取窗口内最高，两者可能来自相隔数小时的两份血气：FiO2 0.21 时 PaO2 60
         * （P/F≈286）与 FiO2 1.0 时 PaO2 300（P/F=300）会拼出 P/F≈60，
         * 而真实最差只有 286。方向固定为<b>高估低氧严重度</b>，
         * 直接把氧合项推到 4 分，进而抬高总分与预计死亡率。
         *
         * <p>配对口径与 {@code DerivedSofaLoader.worstBloodgas} 一致：
         * 同一次检测内 PaO2 与 FiO2 缺一不可，不足就留给缺项，不拿别的时刻凑。
         */
        BloodgasPoint worstBloodgas(long stayId, Instant from, Instant to) {
            List<BloodgasPoint> list = bloodgas.get(stayId);
            if (list == null) {
                return null;
            }
            BloodgasPoint worst = null;
            double worstPf = Double.MAX_VALUE;
            for (BloodgasPoint p : list) {
                if (!inWindow(p.at(), from, to)) {
                    continue;
                }
                double pf = p.pao2() / p.fio2Fraction();
                if (pf < worstPf) {
                    worstPf = pf;
                    worst = p;
                }
            }
            return worst;
        }

        /**
         * 按指标性质取「更差」的一端。
         *
         * <p><b>不能统一取最大值。</b>低体温、低血压、低心率、低呼吸频率
         * 同样是病情严重的表现——统一取 max 会让所有低值异常的患者得分偏低，
         * 而这类患者恰恰是病情最重的那批。
         */
        private static Double worstOf(String kind, Double min, Double max) {
            if (min == null) {
                return null;
            }
            return switch (kind) {
                // 体温、血压、心率、呼吸：两侧都可能异常，取偏离 37/93/90/18 更远的一端
                case "temp" -> Math.abs(max - 37) >= Math.abs(min - 37) ? max : min;
                case "map" -> Math.abs(max - 93) >= Math.abs(min - 93) ? max : min;
                case "hr" -> Math.abs(max - 90) >= Math.abs(min - 90) ? max : min;
                case "rr" -> Math.abs(max - 18) >= Math.abs(min - 18) ? max : min;
                default -> max;
            };
        }

        /** 窗口内最高肌酐（越高越差） */
        Double creatinine(long stayId, Instant from, Instant to) {
            return extreme(creatinine.get(stayId), "cr", true, from, to);
        }

        /** 窗口内最差（最低）GCS 总分 */
        Double worstGcsValue(long stayId, Instant from, Instant to) {
            return extreme(gcs.get(stayId), "gcs", false, from, to);
        }

        Integer worstGcs(long stayId, Instant from, Instant to) {
            Double v = worstGcsValue(stayId, from, to);
            return v == null ? null : (int) Math.round(v);
        }

        private static Double extreme(List<Point> list, String kind, boolean max,
                                      Instant from, Instant to) {
            if (list == null) {
                return null;
            }
            Double out = null;
            for (Point p : list) {
                if (!kind.equals(p.kind()) || !inWindow(p.at(), from, to)) {
                    continue;
                }
                if (out == null) {
                    out = p.value();
                } else {
                    out = max ? Math.max(out, p.value()) : Math.min(out, p.value());
                }
            }
            return out;
        }

        /** 窗口为闭区间：入科与出科那一刻的记录都属于本次停留，与 SOFA loader 同口径 */
        private static boolean inWindow(Instant at, Instant from, Instant to) {
            return at != null && from != null && to != null
                    && !at.isBefore(from) && !at.isAfter(to);
        }
    }

    /**
     * 一次血气检测的配对值。
     *
     * <p>源侧 FiO2 以百分数存（21–100），而 {@link Apache2Score#oxygenation}
     * 要小数形式，故在这里一次性转换，并把<b>小数</b>作为对外暴露的值。
     */
    record BloodgasPoint(Instant at, Double pao2, Double fio2Fraction) {

        /** 百分数 → 小数，取值域 21–100；≤1 视为已是小数 */
        static Double toFraction(Double fio2) {
            return fio2 == null ? null : (fio2 > 1.0 ? fio2 / 100.0 : fio2);
        }
    }

    private static final class Tally {
        private long loaded;
        private final Map<Integer, Long> missingDistribution = new LinkedHashMap<>();

        private void count(int missing) {
            missingDistribution.merge(missing, 1L, Long::sum);
        }

        private String describe() {
            StringBuilder sb = new StringBuilder("缺项分布：");
            missingDistribution.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sb.append(e.getKey()).append(" 项=")
                            .append(e.getValue()).append(" 个；"));
            if (missingDistribution.isEmpty()) {
                sb.append("（无）");
            }
            return sb.toString();
        }
    }
}

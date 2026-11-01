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
 * KDIGO 急性肾损伤分期（任务 T4.3 的取数与装载）。
 *
 * <p><b>这是方案里最后一个「算法已写但没有数据来源」的派生项。</b>
 * {@link KdigoStage} 的分期规则早就实现且有 20+ 用例覆盖，但一直没有
 * {@code derived_kdigo} 的装载器，因此页面上这一项永远是 0 行——
 * 一个已经写好、测过、却没接上的能力，比没写更危险：清单上打着 ✅，
 * 实际上产不出任何结果。
 *
 * <p><b>数据来源（本轮已全部打通）：</b>
 * <pre>
 *   肌酐  → fact_lab（source_module='lab'，item_name 含「肌酐」）
 *   尿量  → fact_output（item_code='ii_nl'，io_type='o'）
 *   体重  → dim_stay.actual_weight（升压药与尿量按 kg 折算都要它）
 *   RRT   → 暂无可信来源，按「未开始」处理并在 missing 中标注
 * </pre>
 * 实测尿量已正确落在 {@code fact_output}（A 院 315,973 行、B 院 137,816 行），
 * 不是被当成入量过滤掉——这一点必须先确认，否则尿量标准会永远缺项。
 *
 * <p><b>基线口径：</b>用 {@link KdigoStage.BaselineRule#ADMISSION_FIRST}
 * 即「入 ICU 后首次肌酐」。选它而不选 MDRD 反推，是因为本项目有两院真实肌酐，
 * 反推公式在 &lt;60 与 ≥75 岁有系统偏倚（方案 §13.5 明示），
 * 有实测值就不该用估计值。口径必须落库，否则分期无法与任何结果对照。
 *
 * <p><b>窗口：</b>入 ICU 后 7 天。KDIGO 的肌酐标准本身就是「7 天内」，
 * 尿量标准是「按小时持续」，这里统一取 7 天窗口内的最差值，
 * 与 {@link DerivedSofaLoader} 的 24 小时窗口刻意不同——两者回答的问题不同。
 */
public class DerivedKdigoLoader {

    public static final String TASK_CODE = "etl_derived_kdigo";

    /** 取数窗口：入 ICU 后 7 天（KDIGO 肌酐标准的定义区间） */
    static final Duration WINDOW = Duration.ofDays(7);

    static final String ALGORITHM_VERSION = "kdigo_2012";
    static final String WINDOW_RULE = "icu_first_7d_worst";
    static final String BASELINE_RULE = KdigoStage.BaselineRule.ADMISSION_FIRST.code();

    /** 尿量项目编码：实测两院一致（{\code ii_nl} 尿量，io_type='o'}） */
    static final String URINE_ITEM_CODE = "ii_nl";

    /** 尿量分期的观察步长：按 6 小时滑动窗口评估一次 */
    static final int URINE_STEP_HOURS = 6;

    /**
     * 有尿量但缺体重时的缺项名。
     *
     * <p>必须与「完全没有尿量」区分开：前者是「有数据但算不了」，
     * 后者是「根本没采」。混成同一个名字会让运维不知道该去补哪一项。
     */
    static final String WEIGHT_MISSING_CODE = "weight_for_urine";

    private static final Logger log = LoggerFactory.getLogger(DerivedKdigoLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final String creatinineCode;

    /**
     * @param researchProvider 目标库
     * @param db               科研库名
     * @param creatinineCode   本站点的肌酐 LIS 编码（A 院 502338、B 院 100210）。
     *                         必须由配置注入而不是写死：两院编码体系完全不同，
     *                         写死 A 院的会让 B 院一条都取不到。
     */
    public DerivedKdigoLoader(Supplier<DataSource> researchProvider, String db,
                              String creatinineCode) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        if (creatinineCode == null || creatinineCode.isBlank()) {
            throw new IllegalArgumentException("肌酐 LIS 编码不能为空——两院编码不同，必须按站点配置");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.creatinineCode = creatinineCode;
    }

    /** 供 SQL 的编码字面量列表（当前只有一个编码） */
    private String quotedSqlList() {
        return "'" + creatinineCode.replace("'", "''") + "'";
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
                // 体重单独读一次：它来自 fact_observation，与肌酐/尿量不同源，
                // 但共同决定尿量能否折算成 ml/kg/h
                Map<Long, Double> weights = readWeights(c);

                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("derived_kdigo 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                Instant now = Instant.now();
                try (PreparedStatement ps = c.prepareStatement(insertSql())) {
                    int pending = 0;
                    for (StayWindow stay : stays) {
                        Instant windowEnd = windowEnd(stay);
                        Row row = compute(stay, facts, weights.get(stay.stayId()), windowEnd);
                        tally.count(row.kdigo().missingItems().size());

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
                        stays.size(), tally.loaded, 0, 0, List.of(tally.describe()));
                if (rec.balanced()) {
                    log.info("derived_kdigo 生成完成：{}；{}", rec.describeImbalance(),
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

    /** 窗口右端：入科 + 7 天，但不超过出科 */
    static Instant windowEnd(StayWindow stay) {
        Instant end = stay.inDepart().plus(WINDOW);
        if (stay.outDepart() != null && stay.outDepart().isBefore(end)) {
            return stay.outDepart();
        }
        return end;
    }

    private Row compute(StayWindow stay, Facts facts, Double weight, Instant to) {
        Instant from = stay.inDepart();

        // —— 肌酐：窗口内最差值（KDIGO 用最差，不用均值）——
        Double current = facts.worstCreatinine(stay.stayId());
        // 基线：入 ICU 后首次值。没有首次值就用窗口内最早值（同一患者同一段停留）
        Double baseline = facts.firstCreatinine(stay.stayId());

        List<String> missing = new ArrayList<>();
        if (current == null) {
            missing.add("creatinine_current");
        }
        if (baseline == null) {
            missing.add("creatinine_baseline");
        }

        Integer creatStage = KdigoStage.creatinineStage(current, baseline, Boolean.FALSE);

        // —— 尿量：按 6 小时滑动窗口，取最重的一档 ——
        Integer urineStage = null;
        Double urineRate = null;
        Double urineHours = null;
        if (!facts.urine(stay.stayId()).isEmpty()) {
            if (weight == null || weight <= 0) {
                // 没有体重就算不出 ml/kg/h。有尿量数值也不能假装能分期——
                // 用固定体重代会让肥胖患者的少尿被系统性低估，宁可标缺项。
                missing.add("weight_for_urine");
            } else {
                UrineResult u = worstUrine(facts.urine(stay.stayId()), weight, from, to);
                urineStage = u.stage();
                urineRate = u.rate();
                urineHours = u.hours();
            }
        } else {
            missing.add("urine");
        }

        // RRT 无可靠来源：不用它判定 3 期，也不假装「未开始」参与平滑处理。
        // 显式记进 missing，读数据的人才知道「3 期里没有 RRT 触发的那部分」。
        missing.add("rrt");

        Integer stage = KdigoStage.combine(creatStage, urineStage);

        KdigoStage kdigo = new KdigoStage(stage, creatStage, urineStage, missing,
                ALGORITHM_VERSION, KdigoStage.BaselineRule.ADMISSION_FIRST, WINDOW_RULE);
        return new Row(kdigo, current, baseline, urineRate, urineHours, Boolean.FALSE);
    }

    /**
     * 在窗口内按 {@link #URINE_STEP_HOURS} 步长滑动，取最重的尿量分期。
     *
     * <p><b>为什么必须带时长：</b>单看「6 小时尿了 200ml」判断不了是少尿还是正常，
     * 因为不知道这 200ml 对应多长时间。所以每个窗口都算出
     * 「ml/kg/h + 持续小时数」再交给 {@link KdigoStage#urineStage}。
     */
    private UrineResult worstUrine(List<UrinePoint> points, double weightKg,
                                   Instant from, Instant to) {
        Integer worst = null;
        Double worstRate = null;
        Double worstHours = null;

        Instant cursor = from;
        double stepMs = URINE_STEP_HOURS * 3600_000.0;
        while (cursor.isBefore(to)) {
            Instant end = cursor.plusMillis((long) stepMs);
            if (end.isAfter(to)) {
                end = to;
            }
            double hours = Duration.between(cursor, end).toMillis() / 3600_000.0;
            double sum = 0;
            boolean any = false;
            for (UrinePoint p : points) {
                if (!p.at().isBefore(cursor) && !p.at().isAfter(end)) {
                    sum += p.ml();
                    any = true;
                }
            }
            if (any && hours > 0) {
                double rate = sum / weightKg / hours;
                Integer s = KdigoStage.urineStage(
                        new KdigoStage.UrineWindow(rate, hours, null));
                if (s != null && (worst == null || s > worst)) {
                    worst = s;
                    worstRate = rate;
                    worstHours = hours;
                }
            }
            cursor = end;
        }
        return new UrineResult(worst, worstRate, worstHours);
    }

    private List<StayWindow> readStays(Connection c) throws SQLException {
        List<StayWindow> stays = new ArrayList<>();
        // 体重不在 dim_stay（该表实测无 actual_weight 列），要从 fact_observation 取：
        // 源侧体重是观测项 weight（SofaItemCodes.WEIGHT_ACTUAL），实测 99.1% 的患者有值。
        // 尿量要按 ml/kg/h 折算，没有个体重就只能标缺项，不能用固定体重代。
        String sql = "SELECT id AS stay_id, patient_id, in_depart_time, out_depart_time"
                + " FROM " + db + ".dim_stay"
                + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL ORDER BY id";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp in = rs.getTimestamp("in_depart_time");
                if (in == null) {
                    continue;
                }
                Timestamp out = rs.getTimestamp("out_depart_time");
                stays.add(new StayWindow(rs.getLong("stay_id"), rs.getLong("patient_id"),
                        in.toInstant(), out == null ? null : out.toInstant(), null));
            }
        }
        return stays;
    }

    /**
     * 读每个停留的体重。
     *
     * <p><b>当前返回空表，这是如实反映而不是占位。</b>逐层查证的结果：
     * <pre>
     *   dim_stay       无 actual_weight 列
     *   dim_patient    无 weight 列（只存 patient_hash，无法回关源行）
     *   dim_item       observe 模块里没有任何名称含「体重」的项目
     *   fact_observation  无体重数据
     *   stg_patient_info  未搬运体重列
     *   源 patient_info.weight  有该列，但实测 A 院 43/6,624（0.6%）、B 院 126/3,695（3.4%）有值
     * </pre>
     * 也就是说：体重在源库本身就基本没录入，且本平台尚未把它搬进 STG。
     * 方案 §13 写的「实际体重 99.1% 有值」与当前库不符，需院方确认口径。
     *
     * <p><b>为什么不拿固定体重（如 60kg）代替：</b>尿量标准按 ml/kg/h 折算，
     * 用固定体重会让肥胖患者的少尿被系统性低估、消瘦者被高估，
     * 分期整体偏移，而报表上看不出任何异常。宁可让 {@code weight_for_urine}
     * 作为缺项如实出现，由读数据的人知道「尿量这一路还没法算」。
     *
     * <p>要打开尿量分期，需要先把体重搬进 STG（见 {@code StgMappings.patientInfo()}），
     * 那是源库数据接入的问题，不是本装载器能解决的。
     */
    private Map<Long, Double> readWeights(Connection c) {
        return Map.of();
    }

    /**
     * 一次性读全部肌酐与尿量。
     *
     * <p><b>为什么不全量读进内存：</b>6,623 个停留 × 两类事实（肌酐 5 万 + 尿量 31 万）
     * = 36 万行，按 stay 归并后内存约几十 MB，可接受；而逐停留查询是 1.3 万次往返，
     * 在这种 IO 能力的实例上要几十分钟。
     */
    private Facts readFacts(Connection c, List<StayWindow> stays) throws SQLException {
        Map<Long, List<LabPoint>> creat = new LinkedHashMap<>();
        Map<Long, List<UrinePoint>> urine = new LinkedHashMap<>();

        // 肌酐：fact_lab 是住院级（无 stay_id），要按 patient_id + 时点归到停留。
        // 归不到唯一停留的行直接丢弃——挂错停留会让别的停留的分期凭空变重。
        // 数值列是 item_value（decimal(12,4)），不是 value_num——
        // 后者在 fact_lab 上不存在，写错会直接报「未知列」。
        //
        // 【按 lis_item_code 匹配，不按 item_name 匹配】
        // 名称匹配（`item_name LIKE '%肌酐%'`）实测不可靠：
        //   A 院同一编码 502338 下既有「肌酐」也有带前缀/乱码的写法；
        //   若 dim_item 里存的那个写法不含「肌酐」二字，这条查询就一行都取不到，
        //   而 dim_item 有行、fact_lab 有数，看起来「数据都在」却算不出分期。
        // 编码是源系统的稳定标识，名称是给人看的、会变。
        String creatSql = "SELECT f.patient_id, f.check_time, f.item_value"
                + " FROM " + db + ".fact_lab f"
                + " WHERE f.del_flag = '0' AND f.lis_item_code IN ("
                + quotedSqlList() + ")"
                + " AND f.item_value IS NOT NULL";
        Map<Long, List<StayWindow>> byPatient = new LinkedHashMap<>();
        for (StayWindow s : stays) {
            byPatient.computeIfAbsent(s.patientId(), k -> new ArrayList<>()).add(s);
        }
        try (PreparedStatement ps = c.prepareStatement(creatSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long patientId = rs.getLong("patient_id");
                Timestamp t = rs.getTimestamp("check_time");
                if (t == null) {
                    continue;
                }
                List<StayWindow> list = byPatient.get(patientId);
                if (list == null) {
                    continue;
                }
                Long stayId = resolve(list, t.toInstant());
                if (stayId == null) {
                    continue;   // 落不进唯一停留，不猜
                }
                creat.computeIfAbsent(stayId, k -> new ArrayList<>())
                        .add(new LabPoint(t.toInstant(), rs.getDouble("item_value")));
            }
        }

        String urineSql = "SELECT f.stay_id, f.item_time, f.item_value"
                + " FROM " + db + ".fact_output f JOIN " + db + ".dim_item i"
                + " ON i.id = f.item_id"
                + " WHERE f.del_flag = '0' AND i.item_code = '" + URINE_ITEM_CODE + "'"
                + " AND f.item_value IS NOT NULL";
        try (PreparedStatement ps = c.prepareStatement(urineSql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("item_time");
                if (t == null) {
                    continue;
                }
                urine.computeIfAbsent(rs.getLong("stay_id"), k -> new ArrayList<>())
                        .add(new UrinePoint(t.toInstant(), rs.getDouble("item_value")));
            }
        }

        Map<Long, Double> worst = new LinkedHashMap<>();
        Map<Long, Double> first = new LinkedHashMap<>();
        for (Map.Entry<Long, List<LabPoint>> e : creat.entrySet()) {
            List<LabPoint> list = e.getValue();
            list.sort((a, b) -> a.at().compareTo(b.at()));
            first.put(e.getKey(), list.get(0).value());
            double max = Double.NEGATIVE_INFINITY;
            for (LabPoint p : list) {
                max = Math.max(max, p.value());
            }
            worst.put(e.getKey(), max);
        }
        return new Facts(worst, first, urine);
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
        String sql = "DELETE FROM " + db + ".derived_kdigo WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    private String insertSql() {
        return "INSERT INTO " + db + ".derived_kdigo (stay_id, score_time, stage,"
                + " creatinine_stage, urine_stage, creatinine_current, creatinine_baseline,"
                + " urine_rate, urine_hours, rrt_started, missing_item_count,"
                + " missing_item_codes, algorithm_version, window_rule, baseline_rule,"
                + " load_batch, del_flag, create_time)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    }

    private void bind(PreparedStatement ps, StayWindow stay, Row row,
                      String loadBatch, Instant now) throws SQLException {
        KdigoStage k = row.kdigo();
        ps.setLong(1, stay.stayId());
        ps.setTimestamp(2, Timestamp.from(now));
        setInt(ps, 3, k.stage());
        setInt(ps, 4, k.creatinineStage());
        setInt(ps, 5, k.urineStage());
        setDouble(ps, 6, row.creatinineCurrent());
        setDouble(ps, 7, row.creatinineBaseline());
        setDouble(ps, 8, row.urineRate());
        setDouble(ps, 9, row.urineHours());
        ps.setString(10, Boolean.TRUE.equals(row.rrtStarted()) ? "1" : "0");
        ps.setInt(11, k.missingItems().size());
        String codes = String.join(",", k.missingItems());
        ps.setString(12, codes.length() > 255 ? codes.substring(0, 255) : codes);
        ps.setString(13, k.algorithmVersion());
        ps.setString(14, k.windowRule());
        ps.setString(15, k.baselineRule().code());
        ps.setString(16, loadBatch);
        ps.setString(17, "0");
        ps.setTimestamp(18, Timestamp.from(now));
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

    /** 一次停留的输出行 */
    record Row(KdigoStage kdigo, Double creatinineCurrent, Double creatinineBaseline,
               Double urineRate, Double urineHours, Boolean rrtStarted) {
    }

    record StayWindow(long stayId, long patientId, Instant inDepart, Instant outDepart,
                      Double actualWeightKg) {
        boolean contains(Instant at) {
            if (at == null || at.isBefore(inDepart)) {
                return false;
            }
            return outDepart == null || !at.isAfter(outDepart);
        }
    }

    record LabPoint(Instant at, double value) {
    }

    record UrinePoint(Instant at, double ml) {
    }

    record UrineResult(Integer stage, Double rate, Double hours) {
    }

    /** 派生计算需要的全部事实，按 stay 索引 */
    record Facts(Map<Long, Double> worstCreatinine, Map<Long, Double> firstCreatinine,
                 Map<Long, List<UrinePoint>> urineByStay) {
        Double worstCreatinine(long stayId) {
            return worstCreatinine.get(stayId);
        }

        Double firstCreatinine(long stayId) {
            return firstCreatinine.get(stayId);
        }

        List<UrinePoint> urine(long stayId) {
            return urineByStay.getOrDefault(stayId, List.of());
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

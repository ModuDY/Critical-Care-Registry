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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 课题 2 的取数与装载：从 {@code fact_input} / {@code fact_output} 算出液体平衡并写入
 * {@code derived_fluid}（任务 T4.4 的液体平衡一路）。
 *
 * <p><b>本类补的是整条链路的最后一环。</b>{@link FluidBalance} 的语义（空值不写 0、
 * 按下限而不是按时间摊分、过负荷百分比必须换单位）早已实现且有 23 个用例，
 * 但<b>没有任何生产代码把它接到事实表上</b>——库里连 {@code derived_fluid} 这张表都没有。
 * 与 KDIGO 当时的处境一模一样：算法 ✅、用例 ✅、产物 0 行。
 *
 * <p><b>【口径一】窗口是「入 ICU 后 72 小时」，不是「ICU 全程」。</b>
 * 课题 2 的核心指标就是 72 小时累积平衡。把它和「全程」混在同一列，
 * 会让住了 3 天的患者与住了 30 天的患者算出的数字含义不同，
 * 而两者的 {@code net_total_ml} 看起来是一回事。全程另有版本，
 * 通过 {@code algorithm_version} 区分，不在本版里混算。
 * <b>仍未出科的患者按 72 小时截断，而不是按「现在」截断</b>——
 * 用 now() 会让同一个停留隔一天重跑得到不同结果，可复现性直接失效。
 *
 * <p><b>【口径二】空桶中断，绝不按 0 平衡计入。</b>
 * 0 表示「进出恰好相等」，是一个有意义的临床状态；没记录是「不知道」。
 * 把没记录的日桶按 0 计入，累积平衡会朝 0 方向收缩，
 * 而收缩量随停留长度增长，报表上看不出异常。
 * 因此日桶序列在第一个空桶处截断，{@code net_total_ml} 只覆盖那一段。
 *
 * <p><b>【口径三】单位不是体积的记录必须显式排除并计数。</b>
 * 出入量模块里混有输血「2 U」这类非体积单位。把 {@code 2 U} 当 2 ml 计入，
 * 会让平衡出现任意方向的偏差且不报错。排除条数落进 {@code missing_item_codes}，
 * 让「这一项为什么不准」可查，而不是靠推断。
 *
 * <p><b>【口径四】负数与 0 值记录排除。</b>出量实测存在 {@code '-'} 形态，
 * 把 -300 ml 的尿量当成负出量会让净平衡凭空变正。
 */
public class DerivedFluidLoader {

    public static final String TASK_CODE = "etl_derived_fluid";

    /** 窗口：入 ICU 后 72 小时（课题 2 的核心时间窗） */
    static final Duration WINDOW = Duration.ofHours(72);

    /** 日桶宽度。改它必须同时改 window_rule，否则两个口径的数字会被当成同一个 */
    static final double BUCKET_HOURS = 24.0;

    static final String ALGORITHM_VERSION = "fluid_v1";
    /** 含桶宽、截断方式与摊分假设——这些都是「同一个 72 小时」下的不同口径 */
    static final String WINDOW_RULE = "icu_first_72h_24h_bucket_linear";
    /** 体重口径；不足 72 小时时也用它，故不与 window_rule 合并 */
    static final String BASELINE_RULE = "admission_first_weight";

    /** 缺项名：完全没有入量记录 */
    static final String MISSING_INTAKE = "intake";
    /** 缺项名：完全没有出量记录 */
    static final String MISSING_OUTPUT = "output";
    /** 缺项名：有出入量但无可评估的日桶（窗口为零长或首桶即空） */
    static final String MISSING_NO_BUCKET = "no_evaluable_bucket";
    /** 缺项名：连续覆盖段被空桶中断，提前结束 */
    static final String MISSING_GAP = "gap_within_window";
    /** 缺项名：有累积平衡但缺体重，过负荷百分比算不出 */
    static final String MISSING_WEIGHT = "weight_for_overload";
    /** 缺项名：存在因单位不是体积而被排除的记录 */
    static final String MISSING_UNIT_EXCLUDED = "unit_not_volume_excluded";
    /** 缺项名：存在非正值记录被排除 */
    static final String MISSING_NONPOSITIVE = "nonpositive_excluded";

    /** 视为体积的单位（比较前统一小写去空白） */
    private static final Set<String> VOLUME_UNITS = Set.of("ml", "毫升", "cc", "cm3");

    /** 稀疏日桶的判据：桶内首末记录跨度不足桶宽的 1/4 */
    private static final double SPARSE_SPAN_RATIO = 0.25;

    private static final int MAX_DETAIL_CODES = 12;

    private static final Logger log = LoggerFactory.getLogger(DerivedFluidLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;

    public DerivedFluidLoader(Supplier<DataSource> researchProvider, String db) {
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
                List<StayWindow> stays = readStays(c);
                if (stays.isEmpty()) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("无有效停留，dim_stay 为空"));
                }

                Flows flows = readFlows(c, stays);
                Map<Long, Double> weights = readWeights(c);

                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("derived_fluid 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                Tally tally = new Tally();
                Instant now = Instant.now();
                try (PreparedStatement ps = c.prepareStatement(insertSql())) {
                    int pending = 0;
                    for (StayWindow stay : stays) {
                        Instant end = windowEnd(stay);
                        Row row = compute(stay, end, flows.in(stay.stayId()),
                                flows.out(stay.stayId()), weights.get(stay.stayId()),
                                flows.unitExcluded(stay.stayId()),
                                flows.nonPositiveExcluded(stay.stayId()));
                        tally.count(row.missing().size());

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

                // 每个停留产出恰好一行（缺数据时写 NULL，不是写 0，也不是跳过该停留）。
                // 若写出行数 != 停留数，说明循环漏了某个停留，必须暴露出来。
                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch,
                        stays.size(), tally.loaded, 0, 0, List.of(tally.describe()));
                if (rec.balanced()) {
                    log.info("derived_fluid 生成完成：{}；{}", rec.describeImbalance(),
                            tally.describe());
                } else {
                    log.error(rec.describeImbalance());
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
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
     * 窗口右端：入科 + 72 小时，但不超过出科。
     *
     * <p>出科为空（仍在 ICU）时按 72 小时截断而不是按 now()——用 now()
     * 会让同一停留隔天重跑得到不同数字，可复现性直接失效。
     */
    static Instant windowEnd(StayWindow stay) {
        Instant cap = stay.inDepart().plus(WINDOW);
        if (stay.outDepart() != null && stay.outDepart().isBefore(cap)) {
            return stay.outDepart();
        }
        return cap;
    }

    /**
     * 把入量/出量明细切成按「入科后第 N 个 24 小时」划分的日桶。
     *
     * <p><b>桶宽从入科时刻起算，不从自然日零点起算。</b>自然日切法会让
     * 「入 ICU 后 24 小时累积平衡」随入科钟点变化：20:00 入科的患者，
     * 第一个自然日桶只有 4 小时，第二个却是整 24 小时，而两个都被记成「一天」。
     * 入科相对切法让 at24h 恰好等于第一个桶，指标在患者之间可比。
     *
     * <p><b>空桶直接中断序列</b>（见类注释口径二）。返回的列表是「从入科起连续有记录的
     * 前若干桶」，其 {@code hoursCovered} 之和即真实连续覆盖时长。
     *
     * <p><b>桶边界用左闭右开</b>，避免正好落在边界上的记录被两个桶重复计入。
     * 因此「正好第 24 小时」的记录属于第 2 个桶，与临床「第 25 小时开始新的一天」一致。
     *
     * @param from       入科时刻
     * @param to         窗口右端（已按出科/72h 截断）
     * @param intake     窗内入量明细，含窗外点由本方法自行过滤
     * @param output     窗内出量明细
     * @param bucketHours 桶宽（小时）；生产值为 24，测试用更小值验证边界
     * @return 连续覆盖的日桶序列；首桶即空时返回空列表
     */
    static List<FluidBalance.Day> buildDays(List<FlowPoint> intake, List<FlowPoint> output,
                                            Instant from, Instant to, double bucketHours) {
        List<FluidBalance.Day> days = new ArrayList<>();
        if (from == null || to == null || !to.isAfter(from) || bucketHours <= 0) {
            return days;
        }
        Duration step = Duration.ofMinutes((long) Math.round(bucketHours * 60));
        Instant bucketStart = from;
        while (bucketStart.isBefore(to)) {
            Instant naturalEnd = bucketStart.plus(step);
            Instant bucketEnd = naturalEnd.isAfter(to) ? to : naturalEnd;

            List<FlowPoint> in = pointsIn(intake, bucketStart, bucketEnd);
            List<FlowPoint> out = pointsIn(output, bucketStart, bucketEnd);
            if (in.isEmpty() && out.isEmpty()) {
                // 空桶：不能当作「进出相等」。中断，让上游把差额如实标为缺项。
                break;
            }

            double hours = Duration.between(bucketStart, bucketEnd).toMinutes() / 60.0;
            if (hours <= 0) {
                break;
            }
            double intakeMl = sum(in);
            double outputMl = sum(out);
            days.add(new FluidBalance.Day(intakeMl, outputMl, hours));
            bucketStart = bucketEnd;
        }
        return days;
    }

    /** 桶内点位（左闭右开，最后一桶的右端由调用方保证等于窗口末端） */
    private static List<FlowPoint> pointsIn(List<FlowPoint> points, Instant start, Instant end) {
        List<FlowPoint> hit = new ArrayList<>();
        if (points == null) {
            return hit;
        }
        for (FlowPoint p : points) {
            if (p.at() == null) {
                continue;
            }
            if (!p.at().isBefore(start) && p.at().isBefore(end)) {
                hit.add(p);
            }
        }
        return hit;
    }

    private static double sum(List<FlowPoint> points) {
        double total = 0;
        for (FlowPoint p : points) {
            total += p.ml();
        }
        return total;
    }

    /**
     * 单位是否为体积。
     *
     * <p><b>空单位按 ml 计入，但调用方必须单独计数</b>：出入量模块的名称本身就是「量」，
     * 绝大多数行单位为空或 ml。把空单位一律排除会让 {@code derived_fluid} 几乎全空，
     * 那是另一个「表建好了但 0 行」的陷阱；一律当作 ml 又不加计数，
     * 则混进来的「2 U」无从发现。两种都要有，故本方法只判「明确非体积」。
     *
     * @param unit 源 {@code item_unit}
     * @return true 表示可以按 ml 计入（含空单位）
     */
    static boolean volumeUnit(String unit) {
        if (unit == null || unit.isBlank()) {
            return true;
        }
        String u = unit.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        return VOLUME_UNITS.contains(u);
    }

    /**
     * 组装一个停留的输出行。
     */
    static Row compute(StayWindow stay, Instant end, List<FlowPoint> intake, List<FlowPoint> output,
                       Double weightKg, long unitExcluded, long nonPositiveExcluded) {
        Instant from = stay.inDepart();
        List<FluidBalance.Day> days = buildDays(intake, output, from, end, BUCKET_HOURS);

        List<String> missing = new ArrayList<>();
        if (intake == null || intake.isEmpty()) {
            missing.add(MISSING_INTAKE);
        }
        if (output == null || output.isEmpty()) {
            missing.add(MISSING_OUTPUT);
        }
        if (unitExcluded > 0) {
            missing.add(MISSING_UNIT_EXCLUDED + ":" + unitExcluded);
        }
        if (nonPositiveExcluded > 0) {
            missing.add(MISSING_NONPOSITIVE + ":" + nonPositiveExcluded);
        }

        if (days.isEmpty()) {
            missing.add(MISSING_NO_BUCKET);
            return new Row(null, null, null, null, null, null, null, null, null, null,
                    0, 0.0, null, 0, missing);
        }

        double hoursCovered = 0;
        int sparse = 0;
        double recordedHours = 0;
        for (int i = 0; i < days.size(); i++) {
            FluidBalance.Day d = days.get(i);
            hoursCovered += d.hoursCovered();
            Instant s = from.plus(Duration.ofHours((long) (i * BUCKET_HOURS)));
            Instant e = s.plus(Duration.ofHours((long) BUCKET_HOURS));
            if (e.isAfter(end)) {
                e = end;
            }
            double span = recordedSpanHours(intake, output, s, e);
            recordedHours += span;
            if (span < d.hoursCovered() * SPARSE_SPAN_RATIO) {
                sparse++;
            }
        }

        FluidBalance.Trajectory traj = FluidBalance.trajectory(days);
        Double intakeTotal = sumDays(days, true);
        Double outputTotal = sumDays(days, false);
        Double netTotal = FluidBalance.cumulative(days);
        Double maxDaily = FluidBalance.maxDailyMagnitude(days);
        Integer firstNegative = FluidBalance.firstNegativeDay(days);
        Double overload = FluidBalance.overloadPercent(netTotal, weightKg);

        if (overload == null) {
            // 有净平衡但缺体重：百分比算不出，必须与「净平衡算不出」区分开
            missing.add(MISSING_WEIGHT);
        }
        // 连续覆盖段提前结束（窗口还没到就被空桶截断）
        double windowHours = Duration.between(from, end).toMinutes() / 60.0;
        if (hoursCovered + 1e-9 < Math.min(windowHours, 72.0)) {
            missing.add(MISSING_GAP);
        }

        return new Row(intakeTotal, outputTotal, netTotal, traj.at24h(), traj.at48h(), traj.at72h(),
                maxDaily, firstNegative, overload, weightKg, days.size(), hoursCovered,
                recordedHours, sparse, missing);
    }

    private static double recordedSpanHours(List<FlowPoint> intake, List<FlowPoint> output,
                                            Instant start, Instant end) {
        Instant first = null;
        Instant last = null;
        for (List<FlowPoint> list : List.of(
                intake == null ? List.<FlowPoint>of() : intake,
                output == null ? List.<FlowPoint>of() : output)) {
            for (FlowPoint p : list) {
                if (p.at() == null || p.at().isBefore(start) || !p.at().isBefore(end)) {
                    continue;
                }
                if (first == null || p.at().isBefore(first)) {
                    first = p.at();
                }
                if (last == null || p.at().isAfter(last)) {
                    last = p.at();
                }
            }
        }
        if (first == null || last == null) {
            return 0;
        }
        return Duration.between(first, last).toMinutes() / 60.0;
    }

    private static double sumDays(List<FluidBalance.Day> days, boolean intake) {
        double total = 0;
        for (FluidBalance.Day d : days) {
            total += intake ? d.intakeMl() : d.outputMl();
        }
        return total;
    }

    private List<StayWindow> readStays(Connection c) throws SQLException {
        List<StayWindow> stays = new ArrayList<>();
        String sql = "SELECT id AS stay_id, in_depart_time, out_depart_time"
                + " FROM " + db + ".dim_stay"
                + " WHERE del_flag = '0' AND in_depart_time IS NOT NULL ORDER BY id";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp out = rs.getTimestamp("out_depart_time");
                stays.add(new StayWindow(rs.getLong("stay_id"),
                        rs.getTimestamp("in_depart_time").toInstant(),
                        out == null ? null : out.toInstant()));
            }
        }
        return stays;
    }

    /**
     * 流式读入量与出量，按停留归集。
     *
     * <p><b>为什么全量读进内存不划算、逐停留查询也不划算：</b>
     * {@code fact_input} 60 万 + {@code fact_output} 67 万行，按停留逐个查是 1.3 万次往返；
     * 而全部读进内存约需上百 MB，容器里未必够。折中：<b>单条查询流式扫</b>，
     * 读到即按窗口过滤，只保留窗口内的点（约一半），且窗口外的行立刻丢弃。
     *
     * <p>窗口在 Java 侧判定而不是 SQL 侧：{@code in_depart_time + 72 小时} 在 MySQL 与
     * DM8 上的写法不同，为一个过滤条件分叉两套 SQL，不如在过滤后仍能核对
     * 「哪些行被窗口挡掉了」。
     */
    private Flows readFlows(Connection c, List<StayWindow> stays) throws SQLException {
        Map<Long, StayWindow> byId = new LinkedHashMap<>();
        for (StayWindow s : stays) {
            byId.put(s.stayId(), s);
        }
        Flows flows = new Flows();
        flows.read(c, db, "fact_input", "item_time", byId, true);
        flows.read(c, db, "fact_output", "item_time", byId, false);
        log.info("derived_fluid 取数：入量 {} 点 / 出量 {} 点（单位排除 {} / 非正值排除 {}）",
                flows.intakeCount(), flows.outputCount(),
                flows.unitExcludedTotal(), flows.nonPositiveTotal());
        return flows;
    }

    /**
     * 读每个停留的体重。
     *
     * <p><b>当前恒为空表，这是如实反映而不是占位。</b>逐层查证结论与
     * {@link DerivedKdigoLoader#readWeights} 一致：{@code dim_stay} / {@code dim_patient}
     * 无体重列，{@code fact_observation} 无体重数据，{@code stg_patient_info} 未搬运体重列，
     * 源 {@code patient_info.weight} 实测 A 院 0.6% / B 院 3.4% 有值。
     *
     * <p>因此 {@code overload_percent} 当前必然为 NULL，并由
     * {@link #MISSING_WEIGHT} 显式出现在缺项清单里。要打开这一项，
     * 需要先把体重搬进 STG——那是数据接入问题，不是本装载器能解决的。
     */
    private Map<Long, Double> readWeights(Connection c) {
        return Map.of();
    }

    private long deleteBatch(Connection c, String loadBatch) throws SQLException {
        String sql = "DELETE FROM " + db + ".derived_fluid WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    private String insertSql() {
        return "INSERT INTO " + db + ".derived_fluid (stay_id, score_time,"
                + " intake_total_ml, output_total_ml, net_total_ml,"
                + " net_24h_ml, net_48h_ml, net_72h_ml,"
                + " max_daily_net_ml, first_negative_day, overload_percent, weight_kg,"
                + " day_count, hours_covered, recorded_hours, sparse_bucket_count,"
                + " missing_item_count, missing_item_codes,"
                + " algorithm_version, window_rule, baseline_rule,"
                + " load_batch, del_flag, create_time)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'0',?)";
    }

    private void bind(PreparedStatement ps, StayWindow stay, Row row,
                      String loadBatch, Instant now) throws SQLException {
        ps.setLong(1, stay.stayId());
        ps.setTimestamp(2, Timestamp.from(stay.inDepart()));
        setDouble(ps, 3, row.intakeTotalMl());
        setDouble(ps, 4, row.outputTotalMl());
        setDouble(ps, 5, row.netTotalMl());
        setDouble(ps, 6, row.net24hMl());
        setDouble(ps, 7, row.net48hMl());
        setDouble(ps, 8, row.net72hMl());
        setDouble(ps, 9, row.maxDailyNetMl());
        setInt(ps, 10, row.firstNegativeDay());
        setDouble(ps, 11, row.overloadPercent());
        setDouble(ps, 12, row.weightKg());
        ps.setInt(13, row.dayCount());
        ps.setBigDecimal(14, BigDecimal.valueOf(row.hoursCovered()));
        setDouble(ps, 15, row.recordedHours());
        ps.setInt(16, row.sparseBucketCount());
        ps.setInt(17, row.missing().size());
        ps.setString(18, clipCodes(row.missing()));
        ps.setString(19, ALGORITHM_VERSION);
        ps.setString(20, WINDOW_RULE);
        ps.setString(21, BASELINE_RULE);
        ps.setString(22, loadBatch);
        ps.setTimestamp(23, Timestamp.from(now));
    }

    /**
     * 缺项清单落库。
     *
     * <p>列宽有限，且 {@code unit_not_volume_excluded:1234} 这类带计数的项可能很多。
     * 截断必须显式：截断后追加 {@code +n} 表示还有多少项没写进去，
     * 否则「缺项数」与「清单长度」对不上，复核时会误以为数据错。
     */
    private static String clipCodes(List<String> missing) {
        StringBuilder sb = new StringBuilder();
        int omitted = 0;
        for (String code : missing) {
            String next = sb.length() == 0 ? code : "," + code;
            if (sb.length() + next.length() > 240) {
                omitted++;
                continue;
            }
            sb.append(next);
        }
        if (omitted > 0) {
            sb.append(",+").append(omitted);
        }
        if (sb.length() > 255) {
            // 兜底：追加后的长度仍超列宽时硬截，绝不写超长值让库侧报错
            return sb.substring(0, 255);
        }
        return sb.toString();
    }

    private static void setInt(PreparedStatement ps, int idx, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.INTEGER);
        } else {
            ps.setInt(idx, v);
        }
    }

    private static void setDouble(PreparedStatement ps, int idx, Double v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, BigDecimal.valueOf(v));
        }
    }

    /** 一次停留的输出行 */
    record Row(Double intakeTotalMl, Double outputTotalMl, Double netTotalMl,
               Double net24hMl, Double net48hMl, Double net72hMl,
               Double maxDailyNetMl, Integer firstNegativeDay, Double overloadPercent,
               Double weightKg, int dayCount, double hoursCovered, Double recordedHours,
               int sparseBucketCount, List<String> missing) {
    }

    /** 一个停留的窗口 */
    record StayWindow(long stayId, Instant inDepart, Instant outDepart) {
        boolean contains(Instant at) {
            if (at == null || at.isBefore(inDepart)) {
                return false;
            }
            return outDepart == null || !at.isAfter(outDepart);
        }
    }

    /** 一个出入量点位 */
    record FlowPoint(Instant at, double ml) {
    }

    /**
     * 全部停留的入量与出量，按 stay 索引。
     *
     * <p>排除计数按 {@code stayId} 单列保存，而不是只留一个全局总数：
     * 「这个停留为什么净平衡偏低」必须能定位到它自己排掉了多少行，
     * 全局总数只能证明「确实排过」，无法回答是哪几个患者受影响。
     */
    static final class Flows {
        private final Map<Long, List<FlowPoint>> intake = new LinkedHashMap<>();
        private final Map<Long, List<FlowPoint>> output = new LinkedHashMap<>();
        private final Map<Long, Long> unitExcluded = new LinkedHashMap<>();
        private final Map<Long, Long> nonPositive = new LinkedHashMap<>();
        private long intakeCount;
        private long outputCount;

        void read(Connection c, String db, String table, String timeColumn,
                  Map<Long, StayWindow> byId, boolean isIntake) throws SQLException {
            // 只取窗口内的点：窗口判定放在 Java 侧（见 readFlows 的说明）。
            // 排序按 stay_id 走主键前缀，避免全表随机读。
            String sql = "SELECT stay_id, " + timeColumn + " AS at_time, item_value, item_unit"
                    + " FROM " + db + "." + table
                    + " WHERE del_flag = '0' AND item_value IS NOT NULL"
                    + " ORDER BY stay_id";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setFetchSize(5_000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long stayId = rs.getLong("stay_id");
                        StayWindow w = byId.get(stayId);
                        if (w == null) {
                            continue;   // 归属不到任何有效停留（例如已被逻辑删除）
                        }
                        Timestamp ts = rs.getTimestamp("at_time");
                        if (ts == null) {
                            continue;
                        }
                        Instant at = ts.toInstant();
                        if (at.isAfter(windowEnd(w)) || !w.contains(at)) {
                            continue;   // 窗口外：不算，也不计入排除（它不是「坏数据」）
                        }
                        String unit = rs.getString("item_unit");
                        if (!volumeUnit(unit)) {
                            unitExcluded.merge(stayId, 1L, Long::sum);
                            continue;
                        }
                        double value = rs.getDouble("item_value");
                        if (rs.wasNull() || value <= 0) {
                            // 0 值记录不是「平衡为 0」，它什么也没说；负值更会让净平衡凭空变正
                            nonPositive.merge(stayId, 1L, Long::sum);
                            continue;
                        }
                        FlowPoint point = new FlowPoint(at, value);
                        if (isIntake) {
                            intake.computeIfAbsent(stayId, k -> new ArrayList<>()).add(point);
                            intakeCount++;
                        } else {
                            output.computeIfAbsent(stayId, k -> new ArrayList<>()).add(point);
                            outputCount++;
                        }
                    }
                }
            }
        }

        List<FlowPoint> in(long stayId) {
            return intake.getOrDefault(stayId, List.of());
        }

        List<FlowPoint> out(long stayId) {
            return output.getOrDefault(stayId, List.of());
        }

        long unitExcluded(long stayId) {
            return unitExcluded.getOrDefault(stayId, 0L);
        }

        long nonPositiveExcluded(long stayId) {
            return nonPositive.getOrDefault(stayId, 0L);
        }

        long intakeCount() {
            return intakeCount;
        }

        long outputCount() {
            return outputCount;
        }

        long unitExcludedTotal() {
            return unitExcluded.values().stream().mapToLong(Long::longValue).sum();
        }

        long nonPositiveTotal() {
            return nonPositive.values().stream().mapToLong(Long::longValue).sum();
        }
    }

    /** 缺项分布，进对账理由 */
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
                    .limit(MAX_DETAIL_CODES)
                    .forEach(e -> sb.append(e.getKey()).append(" 项=")
                            .append(e.getValue()).append(" 个；"));
            if (missingDistribution.isEmpty()) {
                sb.append("（无）");
            }
            return sb.toString();
        }
    }
}

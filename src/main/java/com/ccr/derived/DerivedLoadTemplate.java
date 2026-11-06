package com.ccr.derived;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 派生层装载骨架：一份实现，替代此前散落在四个加载器里的四份副本。
 *
 * <p><b>为什么值得抽：</b>SOFA / APACHE II / KDIGO / 液体平衡四个加载器的
 * {@code load()} 逐行同构——开事务、读停留、读事实、删旧批次、逐行 bind、
 * 每 1000 行提交、对账、失败回滚。四处重复的不是"风格"，而是四条独立的
 * 正确性责任：任何一处漏了 {@code load_batch} 条件、把 commit 放进循环外、
 * 或者用 {@code now()} 当窗口右端，都会造成静默的数据错误，而其余三处
 * 照样正确——这种错误极难在评审里被发现。
 *
 * <p><b>抽取后各加载器只剩"什么不同"</b>：目标表、INSERT 列、bind 的列序、
 * 单停留的行计算、缺项计数。这些是<b>本来就应该各自不同</b>的部分。
 *
 * <p><b>刻意不抽的部分——{@code StayWindow}：</b>四个加载器的窗口字段集不同
 * （液体系不需要 patient_id，APACHE II 需要年龄，KDIGO 需要体重）。
 * 强行合并成一个"万能窗口"会引入三个恒为 null 的字段，且让
 * "这个加载器到底按什么口径算"变得不可读。字段集不同是<b>合理差异</b>，
 * 不是重复，故保持各自定义。
 *
 * <p><b>模板只依赖 {@link Spec}，不认识任何医学概念。</b>它不知道 SOFA 是什么，
 * 也就不会成为"下次接别的专科时要改的地方"——这是通用内核的判据
 * （见《应用场景与通用模块切分》§4）。
 */
final class DerivedLoadTemplate {

    private static final Logger log = LoggerFactory.getLogger(DerivedLoadTemplate.class);

    /**
     * 每批提交行数。
     *
     * <p>1000 是四处实现里已经一致的值，沿用而不是重新选型：
     * 停留级派生的单行很小（几十列标量），1000 行一批在 6,600 个停留的规模下
     * 约 7 批，既不会让单事务过大，也不会因批次过密而让提交开销占比变高。
     */
    private static final int BATCH_SIZE = 1000;

    private DerivedLoadTemplate() {
    }

    /**
     * 一个加载器与模板之间的全部差异点。
     *
     * <p>泛型 {@code S} 是各加载器自己的窗口类型，{@code R} 是自己的一行计算结果。
     * 模板不触碰这两个类型的任何字段，只在它们之间搬运。
     */
    interface Spec<S, R> {

        /** 通道标识，须与任务表 task_code 一致 */
        String taskCode();

        /** 目标表名（不含 schema），用于删除旧批次 */
        String targetTable();

        /**
         * 读全部停留窗口。
         *
         * <p>实现须自行过滤 {@code del_flag} 与 {@code in_depart_time IS NULL}：
         * 是否把"入科时间为空"的停留纳入，取决于各指标的口径，模板不替它决定。
         */
        List<S> readStays(Connection c) throws SQLException;

        /** 目标表的完整 INSERT 语句（含列清单与占位符） */
        String insertSql();

        /** 计算单个停留的派生结果；可返回 null 表示该停留本次不产出 */
        R compute(S stay) throws SQLException;

        /** 把一行结果绑定到占位符。列序必须与 {@link #insertSql()} 一致 */
        void bind(PreparedStatement ps, S stay, R row, String loadBatch, Instant now)
                throws SQLException;

        /** 该行的缺项数，用于缺项分布统计。无缺项概念时返回 0 */
        int missingCount(R row);

        /** 额外的对账说明（如版本口径提示）。无则返回 null */
        default String extraNote() {
            return null;
        }
    }

    /**
     * 执行装载。
     *
     * <p>对账口径固定为<b>「源 = 停留数，入仓 = 实际写出行数，过滤与隔离恒为 0」</b>。
     * 派生层没有隔离概念：缺数据用 NULL 表达，停留本身照常产出一行。
     * 因此写出行数必须等于停留数，少一行就说明循环漏了某个停留——
     * 这是模板唯一能替四个加载器统一断言的事。
     *
     * @param provider    科研库连接来源
     * @param db          schema 名
     * @param spec        差异点
     * @param loadBatch   批次标识；非空
     */
    static <S, R> com.ccr.etl.Reconciliation load(Supplier<DataSource> provider, String db,
                                                  Spec<S, R> spec, String loadBatch)
            throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        if (provider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }

        try (Connection c = provider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                return loadInTx(c, db, spec, loadBatch);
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

    private static <S, R> com.ccr.etl.Reconciliation loadInTx(
            Connection c, String db, Spec<S, R> spec, String loadBatch) throws SQLException {

        List<S> stays = spec.readStays(c);
        if (stays.isEmpty()) {
            // 停留为空不是"装载成功但 0 行"，而是"上游没准备好"。
            // 两者在监控上必须可区分，否则 dim_stay 为空会一直显示绿色。
            return new com.ccr.etl.Reconciliation(spec.taskCode(), loadBatch, 0, 0, 0, 0,
                    List.of("无有效停留，dim_stay 为空"));
        }

        long deleted = deleteBatch(c, db, spec.targetTable(), loadBatch);
        if (deleted > 0) {
            log.info("{} 清理批次 {} 的旧数据 {} 行", spec.targetTable(), loadBatch, deleted);
        }

        Tally tally = new Tally();
        Instant now = Instant.now();
        try (PreparedStatement ps = c.prepareStatement(spec.insertSql())) {
            int pending = 0;
            for (S stay : stays) {
                R row = spec.compute(stay);
                if (row == null) {
                    // 不产出不等于可以静默跳过：计入对账差异，由 balanced() 报出来。
                    // 但模板无法替调用方决定"为什么没产出"，故只在说明里计数。
                    tally.skipped++;
                    continue;
                }
                tally.count(spec.missingCount(row));

                spec.bind(ps, stay, row, loadBatch, now);
                ps.addBatch();
                pending++;
                tally.loaded++;
                if (pending >= BATCH_SIZE) {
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

        List<String> reasons = spec.extraNote() == null
                ? List.of(tally.describe())
                : List.of(tally.describe(), spec.extraNote());
        com.ccr.etl.Reconciliation rec = new com.ccr.etl.Reconciliation(
                spec.taskCode(), loadBatch, stays.size(), tally.loaded, 0, 0, reasons);
        if (rec.balanced()) {
            log.info("{} 生成完成：{}；{}", spec.taskCode(), rec.describeImbalance(),
                    tally.describe());
        } else {
            log.error(rec.describeImbalance());
        }
        return rec;
    }

    /**
     * 删除本批次的旧数据。
     *
     * <p><b>条件必须是 {@code load_batch = ?}，且只删本批次。</b>删全表会让
     * 并存的历史版本（不同 {@code algorithm_version}）一起消失，
     * 而方案 §5.1 明确要求两套版本可并行——删了就等于把历史队列的可复现性抹掉。
     */
    private static long deleteBatch(Connection c, String db, String table, String loadBatch)
            throws SQLException {
        String sql = "DELETE FROM " + db + "." + table + " WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            return ps.executeUpdate();
        }
    }

    /** 缺项分布统计：四份实现里唯一"逐字相同"的类（除 Fluid 的显示上限） */
    static final class Tally {
        private long loaded;
        private long skipped;
        private final Map<Integer, Long> byMissing = new java.util.LinkedHashMap<>();

        private void count(int missingCount) {
            byMissing.merge(missingCount, 1L, Long::sum);
        }

        String describe() {
            StringBuilder sb = new StringBuilder("缺项分布：");
            byMissing.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sb.append(e.getKey()).append(" 项=")
                            .append(e.getValue()).append(" 个；"));
            if (byMissing.isEmpty()) {
                sb.append("（无）");
            }
            if (skipped > 0) {
                // 未产出的行必须显式出现：对账等式里它们会让 loaded 小于停留数，
                // 读的人需要知道差在哪，而不是只看到一个不平的数字。
                sb.append("；未产出 ").append(skipped).append(" 个（计入对账差异）");
            }
            return sb.toString();
        }
    }
}

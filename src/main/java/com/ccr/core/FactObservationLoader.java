package com.ccr.core;

import com.ccr.etl.EtlCheckpoint;
import com.ccr.etl.EtlWatermark;
import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * {@code fact_observation} 装载（T3.1）。
 *
 * <p><b>取数口径：只读 {@code patient_observe_module_item_record}，不读 history。</b>
 * 院方确认 history 是改值历史、不承载实时记录行；实测其只有 10 列，
 * 缺 {@code is_auto}/{@code del_flag}/{@code item_json_value}/{@code doc_record_id}，
 * 正是本层必需项。详见 {@link FactObservationMapper} 的类注释。
 *
 * <p><b>与血气装载的实质差异：观测没有"面板"。</b>
 * 血气只收三项，所以存在「面板外项计入过滤」这一层；观测按
 * {@code dim_item(source_module='observe')} 的白名单收，
 * 非白名单项在映射阶段判为 FILTERED，因此源总数天然等于
 * 入仓 + 过滤 + 隔离，不需要额外的差额补偿。
 *
 * <p><b>为什么要分块且每块独立连接：</b>观测是 1,810 万行量级，
 * 单连接长事务会被服务端切断（同 {@code FactScoreLoader} 的实测结论）；
 * 每块提交也让失败后重跑只重做未提交的部分。
 */
public class FactObservationLoader {

    public static final String TASK_CODE = "etl_fact_observation";

    /** 本装载器读的 STG 表；消费水位线的键与它绑定 */
    private static final String STG_TABLE = "stg_observe_module_item_record";

    /** 游标分页大小 */
    /**
     * 单批行数。
     *
     * <p><b>为什么从 5,000 提到 20,000——实测出来的：</b>
     * fact_observation 是 STG 1,812 万行的落点，全量装载的耗时是硬约束。
     * <pre>
     *   批量  5,000：40,000 行 27,540 ms →  87,146 行/分钟 → 全量 3.5 小时
     *   批量 20,000：40,000 行 16,861 ms → 142,340 行/分钟 → 全量 2.1 小时
     * </pre>
     * 批量变大主要摊薄了每批的固定开销（建连、prepared 语句、事务提交）。
     * 池化连接下实测写入占 90%、读取占 10%，所以瓶颈是「批次数 × 固定开销」，
     * 而不是行数本身。
     *
     * <p>仍受 A 院约 15 秒的单语句窗口约束：20,000 行一批实测约 8 秒，
     * 留了余量；5 万行一批曾实测 34.5 秒（见 StgMappings 的注释），
     * 因此不能再往上加。
     */
    static final int CHUNK_SIZE = 20_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactScoreLoader} */
    static final int DELETE_CHUNK = 20_000;

    static final String ITEM_SOURCE_MODULE = DimObserveItemLoader.SOURCE_MODULE;

    private static final int MAX_REASON_KINDS = 20;
    private static final Logger log = LoggerFactory.getLogger(FactObservationLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;
    private final EtlCheckpoint checkpoint;
    private final com.ccr.etl.TableStat tableStat;

    public FactObservationLoader(Supplier<DataSource> researchProvider, String db,
                                 boolean mysqlDialect) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.mysqlDialect = mysqlDialect;
        this.checkpoint = new EtlCheckpoint(db);
        this.tableStat = new com.ccr.etl.TableStat(db, mysqlDialect);
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        return load(loadBatch, 0);
    }

    /**
     * 装载本批观测事实。
     *
     * @param loadBatch  批次
     * @param maxChunks  最多处理多少块；{@code 0} 表示不限（全量）。
     *                   <p><b>样本模式存在的原因：</b>院方实例 buffer pool 仅 128MB，
     *                   全量装载（1,812 万行、约 6 小时）会占满 IO 并影响科室业务系统。
     *                   白天排查/验证只能用样本：跑 1–2 块（2–4 万行，几十秒）即可验证
     *                   映射、对账、检查点是否正确，不必跑全量。
     *                   <p>样本模式下<b>不写检查点、不清理本批旧数据</b>——
     *                   否则会把「只跑了一小块」记录成「已跑到这个位置」，
     *                   或先删掉全量数据只补回一小块。这两种都会让数据静默变少。
     */
    public Reconciliation load(String loadBatch, int maxChunks) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }
        if (maxChunks < 0) {
            throw new IllegalArgumentException("maxChunks 不能为负");
        }
        boolean sampleMode = maxChunks > 0;
        if (sampleMode) {
            log.info("fact_observation 样本模式：最多处理 {} 块（{} 行），不写检查点、不清理旧数据",
                    maxChunks, (long) maxChunks * CHUNK_SIZE);
        }

        // 外层只做统计与清理，保持自动提交；每批读写在独立连接内完成，
        // 避免「单连接总生命周期过长被服务端切断」（同 FactScoreLoader 的实测结论）
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                // 区间下界：> 已消费、<= 本批（见 ConsumeStart）
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                        List.of(STG_TABLE), db);
                // 样本模式不做全表 COUNT(*)：那一次就是千万行扫描，
                // 白天跑它对院方实例的伤害不比装载小
                long source = sampleMode ? -1 : countSource(c, from, loadBatch);
                if (!sampleMode && source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                // 前置校验必须早于删除旧事实：顺序反了会先毁掉上一批再报错
                Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_observation 源批次非空，但 dim_stay 为空；"
                            + "请先完成 CORE 维表");
                }
                Map<String, Long> items = readItems(c);
                if (items.isEmpty()) {
                    throw new SQLException("dim_item 没有 source_module=" + ITEM_SOURCE_MODULE
                            + " 的项目；请先跑 " + DimItemEtlConfig.OBSERVE_TASK_CODE
                            + " 同步观测字典");
                }

                FactObservationMapper mapper = new FactObservationMapper(stays, items, loadBatch);

                // 【断点续跑：先看本批已提交到哪，而不是无脑清空重来】
                //
                // 这张表 STG 1,812 万行、按实测约 845 行/秒要跑约 6 小时。
                // 之前每次失败都整批删除重来，于是：
                //   第一次 1840 s（30m40s）失败 —— 是 Hikari maxLifetime 腰斩
                //   第二次 5687 s（1h35m）失败 —— 是 Socket error 断连
                // 两次都装到了 190 万行左右然后归零。在 6 小时的任务上，
                // 「失败即清零」等价于「永远装不完」，与实例快慢无关。
                //
                // 游标是 STG 的 id（严格递增），且每批独立事务提交，
                // 所以检查点里记的「已落库的最大源 id」就是可靠断点。
                long resumeFrom = 0;
                if (sampleMode) {
                    // 样本模式既不写检查点，也不清理旧数据：
                    // 清理会先删掉全量数据再只补回一小块，数据会静默变少。
                    //
                    // 【但必须从检查点位置往后取样，不能从 id=0 开始】
                    // 实测踩到：中止前已有 315,305 行落库，样本模式从 0 重跑，
                    // 立刻撞主键（Duplicate entry ... for key 'PRIMARY'）——
                    // 因为事实表主键含 load_batch，同一批里同样的源行不能插两次。
                    // 所以样本模式<b>读</b>检查点（只读，不写），从断点之后取样。
                    resumeFrom = checkpoint.readLong(c, TASK_CODE, loadBatch);
                    if (resumeFrom > 0) {
                        log.info("fact_observation 样本模式：从检查点位置 {} 之后取样"
                                        + "（前面已有数据不重跑，避免主键冲突）", resumeFrom);
                    }
                } else {
                    resumeFrom = checkpoint.readLong(c, TASK_CODE, loadBatch);
                    if (resumeFrom > 0) {
                        log.info("fact_observation 断点续跑：批次 {} 从源 id > {} 继续"
                                        + "（不重跑已提交部分）", loadBatch, resumeFrom);
                    } else {
                        long deleted = deleteBatch(c, from, loadBatch);
                        if (deleted > 0) {
                            log.info("fact_observation 清理批次 {} 的旧数据 {} 行",
                                    loadBatch, deleted);
                        }
                    }
                }

                Tally tally = new Tally();
                long cursor = resumeFrom;
                int chunkNo = 0;
                while (true) {
                    if (sampleMode && chunkNo >= maxChunks) {
                        log.info("样本模式：已处理 {} 块，停止（未跑全量）", chunkNo);
                        break;
                    }
                    List<SourceRow> rows = readChunkFresh(cursor, from, loadBatch);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(mapper, rows, tally);
                    chunkNo++;
                    // 数据已提交，再记检查点。顺序不能反：
                    // 先记检查点后崩溃会永久跳过那一段；先提交后崩溃只会重做一批，
                    // 而重做可被幂等键吸收。宁可重做，不可跳过。
                    if (!sampleMode) {
                        checkpoint.write(c, TASK_CODE, loadBatch, String.valueOf(cursor),
                                tally.loaded);
                    }
                }

                if (sampleMode) {
                    // 样本模式对账用一个「本批实际扫过的行数」作分母，
                    // 而不是全表源数——两者本就不同，混用会得出「丢了大量数据」的错误结论。
                    List<String> reasons = new ArrayList<>(tally.reasons());
                    reasons.add("样本模式：仅处理 " + chunkNo + " 块（上限 " + maxChunks
                            + "），未做全表对账；此结果不能当作该批次装载完成的依据");
                    return new Reconciliation(TASK_CODE, loadBatch,
                            tally.loaded + tally.filtered + tally.quarantined,
                            tally.loaded, tally.filtered, tally.quarantined, reasons);
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_observation 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }

                // 消费水位线只在对账平衡时推进。这张表 1,812 万行，
                // 一旦推进早了，被漏掉的那段永远不会再被读——正是本版要修的失效形态。
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_TABLE, loadBatch);
                } else {
                    log.warn("fact_observation 对账未通过，消费水位线不推进");
                }
                // 【清理旧批次】理由与三前提详见 {@link BatchRetention}。
                //
                // 这张表 1,700 万行 / 8 GB，多留一个批次的代价最直观：
                // 每换一次批号就多占一份空间，且任何忘记按 load_batch 过滤的
                // 查询都会把行数翻倍。样本模式（sampleMode）只装了残缺数据，
                // 已在上面提前 return，走不到这里——这是对的，
                // 用样本清理旧批次会删掉完整的历史数据。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, "fact_observation", loadBatch,
                            mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_observation 对账未通过，保留旧批次不清理（重复会留在表中）");
                }
                // 跑完了就清掉检查点：留着会让「已完成的批次」看起来像
                // 「跑到一半的中间态」，下次同批重跑会误以为可以续跑而跳过全部数据。
                checkpoint.clear(c, TASK_CODE, loadBatch);
                // 清完检查点后顺手记统计快照：分钟级的准确行数在这里是免费的
                // （batch 级 DELETE 走索引，不是全表扫），而页面每次查询都 COUNT
                // 这张 8 GB 的表要读盘。慢查询的责任放在装载侧，不放在页面上。
                writeTableStat(loadBatch);
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 外层是自动提交连接，不能 rollback；各批已在自己的事务里提交或回滚。
                // 已提交的部分不会丢：检查点记录了游标，同批号重跑会从中断处继续，
                // 而不是从头再扫 1,812 万行（那需要 6 小时，期间任何抖动都会再归零）。
                log.error("fact_observation 装载失败，检查点保留在已提交位置，"
                        + "以同批号重跑即从断点继续（batch={}）: {}", loadBatch, e.toString());
                throw e;
            }
        }
    }

    /**
     * 记录本表本批的行数快照，供页面 O(1) 读取。
     *
     * <p><b>为什么在装载结束时数，而不是让页面数：</b>这张表 1,700 万行、8 GB，
     * 实例 buffer pool 仅 128 MB。页面每打开一次首页就要 COUNT 一遍，
     * 而装载侧此时本来就要对账——用的是 {@code WHERE load_batch = ?}，
     * 走 load_batch 索引，代价远小于全表扫。
     *
     * <p><b>失败不得影响装载结论：</b>快照只是缓存，装载与对账已经完成。
     * 若因为快照表缺失或写入失败就抛异常，等于「没跑 012 脚本整批装载算失败」，
     * 而数据其实一行不少。所以这里吞掉异常并记 WARN，
     * 页面侧会因读不到快照而回退到直接 COUNT（慢，但正确）。
     */
    private void writeTableStat(String loadBatch) {
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            long rows = countLoaded(c, loadBatch);
            tableStat.write(c, "fact_observation", TASK_CODE, loadBatch, rows);
            log.info("统计快照已更新：fact_observation 本批 {} 行", rows);
        } catch (SQLException | RuntimeException e) {
            log.warn("统计快照写入失败（装载本身已完成，页面将回退到直接 COUNT）: {}",
                    e.toString());
        }
    }

    /** 本表指定批次的实际行数，走 load_batch 索引 */
    private long countLoaded(Connection c, String loadBatch) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + db + ".fact_observation WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 统计本批行数；观测没有面板，因此整批即取数范围。 */
    private long countSource(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        // 分母按区间算，与 readChunk 一致（见 ConsumeStart）。
        //
        // 【曾在这里写「count 走 load_batch 索引前缀，不是全表扫」—— 那句话是错的】
        // 本表唯一键是 uq_stg_observe_src (src_record_id, load_batch)，
        // load_batch 在【第二列】，复合索引只能从最左列开始用，
        // 所以 WHERE load_batch > ? 用不上它，规划器只能全表扫。
        // 13 张 STG 表里只有 stg_patient_info_lis_item 有
        // idx_stg_lis_batch (load_batch, id)，其余 12 张都没有。
        //
        // LIS 表当年就是缺这个索引导致「分片抽取第一批就 Socket error」
        // —— 连等值查询都会超时，区间更不会例外。
        //
        // 补索引的脚本是 deploy/sql/{mysql,dm}/051_etl_batch_index.sql，
        // 默认不执行（与 017 同一取向：必须先测量装载吞吐再决定）。
        // 在这里写明，是因为「注释声称走了索引、实际没走」比没有注释更危险：
        // 它会让人不再去查这件事。
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_observe_module_item_record"
                + " WHERE load_batch > ? AND load_batch <= ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 读停留窗口。与 {@link FactScoreLoader}/{@link FactBloodgasLoader} 完全同一套口径——
     * 评分、血气、观测三张事实表都要处理「一个患者多段停留」，
     * 若口径不一致，同一时点在不同事实表里会被归到不同停留，交叉分析就错了。
     */
    private Map<Long, List<FactScoreMapper.StayWindow>> readStays(Connection c)
            throws SQLException {
        return readStays(c, db, List.of());
    }

    private static Map<Long, List<FactScoreMapper.StayWindow>> readStays(
            Connection c, String db, List<String> patientKeys) throws SQLException {
        Map<Long, List<FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + db + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL"
                + selectedKeys("s.src_stay_id", patientKeys);

        try (PreparedStatement ps = selectKeys(c, sql, patientKeys); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Long key = FactScoreMapper.parseStayKey(rs.getString("src_stay_id"));
                if (key == null) {
                    continue;
                }
                stays.computeIfAbsent(key, k -> new ArrayList<>()).add(
                        new FactScoreMapper.StayWindow(
                                rs.getLong("stay_id"), rs.getLong("patient_id"),
                                rs.getLong("encounter_id"),
                                instant(rs, "in_depart_time"), instant(rs, "out_depart_time")));
            }
        }
        return stays;
    }

    private Map<String, Long> readItems(Connection c) throws SQLException {
        return readItems(c, db, List.of());
    }

    private static Map<String, Long> readItems(Connection c, String db, List<String> codes) throws SQLException {
        Map<String, Long> items = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + db + ".dim_item"
                + " WHERE source_module = '" + ITEM_SOURCE_MODULE + "' AND del_flag = '0'"
                + selectedKeys("item_code", codes);
        try (PreparedStatement ps = selectKeys(c, sql, codes); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = rs.getString("item_code");
                if (code == null || code.isBlank()) {
                    continue;
                }
                items.put(code.trim(), rs.getLong("id"));
            }
        }
        return items;
    }

    /** Evaluate gateway samples using exactly the same clinical mapping as the fact loader. */
    public static Map<FactObservationMapper.Status, Long> inspectSamples(
            Connection c, String db, List<FactObservationMapper.SourceRow> rows) throws SQLException {
        if (rows.isEmpty()) return Map.of();
        List<String> keys = rows.stream().map(FactObservationMapper.SourceRow::patientId).map(String::trim).distinct().toList();
        List<String> codes = rows.stream().map(FactObservationMapper.SourceRow::itemCode).map(String::trim).distinct().toList();
        var mapper = new FactObservationMapper(readStays(c, db, keys), readItems(c, db, codes), "preview");
        Map<FactObservationMapper.Status, Long> totals = new java.util.EnumMap<>(FactObservationMapper.Status.class);
        Instant now = Instant.now();
        for (var row : rows) totals.merge(mapper.map(row, now).status(), 1L, Long::sum);
        return totals;
    }

    private static String selectedKeys(String column, List<String> keys) {
        return keys.isEmpty() ? "" : " AND " + column + " IN ("
                + String.join(",", java.util.Collections.nCopies(keys.size(), "?")) + ")";
    }

    private static PreparedStatement selectKeys(Connection c, String sql, List<String> keys) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            if (!keys.isEmpty()) ps.setQueryTimeout(10);
            for (int i = 0; i < keys.size(); i++) ps.setString(i + 1, keys.get(i));
            return ps;
        } catch (SQLException e) {
            try { ps.close(); } catch (SQLException closeFailure) { e.addSuppressed(closeFailure); }
            throw e;
        }
    }

    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与读取范围对齐（不动已消费的历史批次）
        String sql = "DELETE FROM " + db + ".fact_observation"
                + " WHERE load_batch > ? AND load_batch <= ? LIMIT " + DELETE_CHUNK;
        while (true) {
            int n;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, fromBatch);
                ps.setString(2, loadBatch);
                n = ps.executeUpdate();
            }
            total += n;
            if (n < DELETE_CHUNK) {
                break;
            }
        }
        return total;
    }

    /** 用新连接读一批，避免单连接跨批存活 */
    private List<SourceRow> readChunkFresh(long cursor, String fromBatch, String loadBatch)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            return readChunk(c, fromBatch, loadBatch, cursor);
        }
    }

    /**
     * 分页读 STG 观测。
     *
     * <p><b>为什么不在 SQL 里按字典白名单过滤：</b>观测字典 175 项、
     * 源 1,810 万行，白名单是「几乎全部项目」——放 SQL 里只会拼一个超长 IN
     * 却几乎筛不掉任何行。非白名单项在 Java 里判 FILTERED 并计入对账，
     * 反而能如实报出「哪些编码没进白名单」，这正是排查字典没同步的证据。
     */
    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor) throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, item_code, item_value,"
                + " item_json_value, item_unit, item_time, is_auto"
                + " FROM " + db + ".stg_observe_module_item_record"
                // 区间取数：> 已消费、<= 本批（见 ConsumeStart）
                + " WHERE load_batch > ? AND load_batch <= ? AND id > ? ORDER BY id";
        String sql = mysqlDialect
                ? select + " LIMIT " + CHUNK_SIZE
                : "SELECT * FROM (" + select + ") WHERE ROWNUM <= " + CHUNK_SIZE;

        List<SourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromBatch);
            ps.setString(2, loadBatch);
            ps.setLong(3, cursor);
            ps.setFetchSize(CHUNK_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new SourceRow(rs.getLong("id"), rs.getString("src_record_id"),
                            rs.getString("src_patient_id"), rs.getString("item_code"),
                            rs.getString("item_value"), rs.getString("item_json_value"),
                            rs.getString("item_unit"), instant(rs, "item_time"),
                            rs.getString("is_auto")));
                }
            }
        }
        return rows;
    }

    /** 用新连接写一批；独立事务，写完即提交 */
    private void insertChunkFresh(FactObservationMapper mapper, List<SourceRow> rows, Tally tally)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                insertChunk(c, mapper, rows, tally);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                // 用 SafeRollback 而不是直接 c.rollback()：连接断掉时回滚本身也会失败，
                // 那会把「写数据时连接断了」这个真正原因覆盖成「回滚时连接已关」。
                // 实测 A 院跑 30 分钟后就是这么失败的，栈里只剩 rollback 那行。
                SafeRollback.attempt(c, e);
                throw e;
            }
        }
    }

    private void insertChunk(Connection c, FactObservationMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        // 【DELETE+INSERT 而不是 REPLACE INTO】主键已改为只含业务键（2026-11-05），
        // 同业务键重复写入会撞主键。幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，
        // 但达梦不支持该语法（B 院生产实测解析报错），仓库既有约定
        // （dialect/common/replace_row.sql）正是「DM 用 DELETE+INSERT」。
        // 故在同一事务内先按业务键删本块命中的旧行、再整块插入：
        // 同键存在即覆盖、不存在即普通插入；全部列显式给值，不会抹成 NULL。
        //
        // 【事务边界】DELETE 与 INSERT 在同一连接、同一事务里（见 insertChunkFresh），
        // 要么一起提交、要么一起回滚，不会出现「删了没插」的中间态。
        //
        // 【这张表的代价最高，必须说明】fact_observation 是 1,810 万行的落点。
        // DELETE 的条件是本表主键（stay_id, item_id, item_time, source_type, src_record_id），
        // 走主键定值定位、只碰本块命中的业务键，批量绑定而不是逐行拼 SQL；
        // 不会退化为全表或范围扫描。删+插会更新二级索引并加行锁，比纯 INSERT 重。
        // 若此处出现超时，正确的处置是把 CHUNK 调小（如 5,000 → 1,000），
        // 而不是退回裸 INSERT——退回去会让重复重新变成静默污染。
        //
        // 【块内同键去重，后者为准】REPLACE 对块内重复业务键是「后写覆盖先写」，
        // 纯 INSERT 会撞主键；故按业务键去重（LinkedHashMap 保序、同键留最后一条）。
        // 对账口径不变：每个 ACCEPTED 源行仍各计一次 loaded。
        String deleteSql = "DELETE FROM " + db + ".fact_observation"
                + " WHERE stay_id = ? AND item_id = ? AND item_time = ?"
                + " AND source_type = ? AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + ".fact_observation (stay_id, patient_id,"
                + " encounter_id, item_id, item_time, store_time, item_value, item_json_value,"
                + " item_unit, source_type, del_flag, src_record_id, load_batch)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        Map<BusinessKey, FactObservationMapper.FactRow> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            FactObservationMapper.Outcome outcome = mapper.map(source.toStgRow(), loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactObservationMapper.FactRow fact = outcome.fact();
                    accepted.put(new BusinessKey(fact.stayId(), fact.itemId(),
                            fact.itemTime(), fact.sourceType(), fact.srcRecordId()), fact);
                    tally.loaded++;
                    if (outcome.reason() != null) {
                        tally.note("DQ标记", outcome.reason());
                    }
                }
                case FILTERED -> {
                    tally.filtered++;
                    tally.note("过滤", outcome.reason());
                }
                case QUARANTINED -> {
                    tally.quarantined++;
                    tally.note("隔离", outcome.reason());
                }
            }
        }
        if (accepted.isEmpty()) {
            return;
        }

        // 先删（按业务键）后插，两步同事务提交，见本方法头注释
        try (PreparedStatement del = c.prepareStatement(deleteSql)) {
            for (BusinessKey key : accepted.keySet()) {
                del.setLong(1, key.stayId());
                del.setLong(2, key.itemId());
                del.setTimestamp(3, Timestamp.from(key.itemTime()));
                del.setString(4, key.sourceType());
                del.setString(5, key.srcRecordId());
                del.addBatch();
            }
            del.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            for (FactObservationMapper.FactRow row : accepted.values()) {
                bind(ps, row);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** {@code fact_observation} 的业务键（= 表主键，2026-11-05 起不再含 load_batch）。 */
    private record BusinessKey(long stayId, long itemId, Instant itemTime, String sourceType,
                               String srcRecordId) {
    }

    private static void bind(PreparedStatement ps, FactObservationMapper.FactRow row)
            throws SQLException {
        ps.setLong(1, row.stayId());
        ps.setLong(2, row.patientId());
        ps.setLong(3, row.encounterId());
        ps.setLong(4, row.itemId());
        ps.setTimestamp(5, Timestamp.from(row.itemTime()));
        if (row.storeTime() == null) {
            ps.setNull(6, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(6, Timestamp.from(row.storeTime()));
        }
        if (row.itemValue() == null) {
            ps.setNull(7, Types.DECIMAL);
        } else {
            ps.setBigDecimal(7, row.itemValue());
        }
        ps.setString(8, row.itemJsonValue());
        ps.setString(9, row.itemUnit());
        ps.setString(10, row.sourceType());
        ps.setString(11, row.delFlag());
        ps.setString(12, row.srcRecordId());
        ps.setString(13, row.loadBatch());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** 一行 STG 观测；{@code patientId} 由 STG 原样搬运的源 {@code patient_id}。 */
    private record SourceRow(long id, String srcRecordId, String patientId, String itemCode,
                             String itemValue, String itemJsonValue, String itemUnit,
                             Instant itemTime, String isAuto) {
        FactObservationMapper.SourceRow toStgRow() {
            return new FactObservationMapper.SourceRow(srcRecordId, patientId, itemCode,
                    itemValue, itemJsonValue, itemUnit, itemTime, isAuto);
        }
    }

    private static final class Tally {
        private long loaded;
        private long filtered;
        private long quarantined;
        private final Map<String, Long> reasonCounts = new LinkedHashMap<>();
        private long omittedReasonRows;

        private void note(String category, String reason) {
            String key = category + "：" + reason;
            if (!reasonCounts.containsKey(key) && reasonCounts.size() >= MAX_REASON_KINDS) {
                omittedReasonRows++;
                return;
            }
            reasonCounts.merge(key, 1L, Long::sum);
        }

        private List<String> reasons() {
            List<String> out = new ArrayList<>();
            reasonCounts.forEach((reason, count) -> out.add(count + " 行：" + reason));
            if (omittedReasonRows > 0) {
                out.add("另有 " + omittedReasonRows + " 行未展开原因（原因种类超过 "
                        + MAX_REASON_KINDS + "，行数已计入对账）");
            }
            return out;
        }
    }
}

package com.ccr.core;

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
 * 将本批 {@code stg_doc_record_score} 写入住院级 {@code fact_score}（任务 T3.1）。
 *
 * <p><b>与 {@link FactLabLoader} 的两处结构性差异：</b>
 * <ol>
 *   <li><b>归属靠时间窗，不靠流水号。</b>检验明细自带 {@code in_hospital_serial_no}
 *       可查住院白名单；评分明细没有住院字段（源表 19 列里既无 stay_id 也无
 *       encounter_id），只能按 {@code patient_info.id} 找该患者的全部停留，
 *       再按时点判定落在哪一段。</li>
 *   <li><b>一个患者可能有多次停留。</b>实测 3,328 人只有 1 次，2 人有 4 次以上。
 *       若只取一个窗口，多次入 ICU 的患者会全部归到其中一次——
 *       行数对得上、归属错，这类错误最难发现。</li>
 * </ol>
 *
 * <p><b>分层做法：时间窗判定在 Java 而不是 SQL。</b>写成
 * {@code JOIN dim_stay ON record_time BETWEEN in_depart_time AND out_depart_time}
 * 看似简洁，但「时点同时落进两个停留」这种歧义会被 SQL 静默复制成两行或
 * 按某种顺序取一行。放在 Java 里可以对歧义显式隔离，让问题浮出来。
 */
public class FactScoreLoader {

    public static final String TASK_CODE = "etl_fact_score";

    /** 本装载器读的 STG 表；消费水位线的键与它绑定 */
    private static final String STG_TABLE = "stg_doc_record_score";
    /**
     * 单批读/写行数。
     *
     * <p>原为 5,000。实测 104 万行 × 5,000 = 208 批仍有批次被切断，
     * 降到 2,000 把单语句时长压到窗口内（批数增至 520，但每批只建一次连接，
     * 代价是几百毫秒 × 520 ≈ 数分钟，相比整表失败可以接受）。
     */
    static final int CHUNK_SIZE = 2_000;

    /** 单条 DELETE 的行数上限，理由同 {@link #CHUNK_SIZE} */
    static final int DELETE_CHUNK = 20_000;
    private static final int MAX_REASON_KINDS = 20;
    private static final Logger log = LoggerFactory.getLogger(FactScoreLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

    public FactScoreLoader(Supplier<DataSource> researchProvider, String db, boolean mysqlDialect) {
        if (researchProvider == null) {
            throw new IllegalArgumentException("researchProvider 不能为空");
        }
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.researchProvider = researchProvider;
        this.db = db;
        this.mysqlDialect = mysqlDialect;
    }

    /**
     * 同批重跑先删除本批事实，再按 STG 主键游标重做。
     */
    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        // 外层连接只做统计与清理，保持自动提交：
        // 它要活到整个装载结束，若开事务就是一个横跨 208 批的长事务，
        // 会与各批的独立连接产生锁等待（StgExtractor 实测过，
        // 长事务会让所有表报 Socket timeout）。
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                // 区间下界：> 已消费、<= 本批（见 ConsumeStart）
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), TASK_CODE,
                        List.of(STG_TABLE), db);
                long source = countSource(c, from, loadBatch);
                if (source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_score 源批次非空，但 dim_stay 为空；请先完成 CORE 维表");
                }
                FactScoreMapper mapper = new FactScoreMapper(stays, loadBatch);

                // 【清理范围必须与读取范围一致，否则会留下无法解释的旧行】
                // 只删本批是不够的：本批这次会把 (已消费, 本批] 整段重搬一遍，
                // 而上一批的数据若还在（未被 BatchRetention 清），会变成
                // 「同一业务键存两行、load_batch 不同」。事实表主键不含批号，
                // 所以重复写入会撞键失败可见，但清理范围与读取范围对齐更直接。
                long deleted = deleteBatch(c, from, loadBatch);
                if (deleted > 0) {
                    log.info("fact_score 清理批次区间 ({}, {}] 的旧数据 {} 行",
                            from, loadBatch, deleted);
                }

                Tally tally = new Tally();
                long cursor = 0;
                while (true) {
                    // 【每批用新连接】A 院 MariaDB 上单连接的总生命周期过长会被切断
                    // （实测 Connection is closed / Socket timeout，单语句约 15 秒窗口）。
                    // 104 万行 × 每批 5,000 = 208 批，复用同一连接必然在中途断开——
                    // 实测就是这样失败的。StgExtractor 早已采用「每批新连接」，
                    // 事实层此前没有，这是本轮修掉的真机缺陷。
                    List<SourceRow> rows = readChunkFresh(cursor, from, loadBatch);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(mapper, rows, tally);
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_score 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }

                // 【消费水位线只在对账平衡时推进】不平衡说明这批没搬全，
                // 推进就会把剩下的永久跳过——正是本版要修的失效形态换个位置复发。
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, TASK_CODE, STG_TABLE, loadBatch);
                } else {
                    log.warn("fact_score 对账未通过，消费水位线不推进（本批下次重新消费）：{}",
                            rec.describeImbalance());
                }

                // 【清理旧批次，只在本次装载有数据时做】
                //
                // 两批同业务键的行在表里共存：主键含 load_batch，所以
                // 旧批次既不冲突也不报错，只是查询时同一行被算两遍。
                // 实测 2026-11-05 真库 fact_score 总行 1,130,878，
                // 业务键仅 570,827 —— 98% 是跨批次重复。
                //
                // 三个前提必须同时满足才删，否则宁可留着重复：
                //   ① 本次确实装进去了行（tally.loaded > 0）
                //      —— 空装载（源批次为空、或全部被过滤）时删旧批次，
                //         等于把这个变量在库里彻底清空。
                //   ② 对账通过（rec.balanced()）
                //      —— 对账不过说明去向没算清，此时旧批次是唯一可回退的底。
                //   ③ 批号非空（BatchRetention 内部也会挡）
                //
                // 注意：清理失败不抛异常，只记 WARN —— 详见 BatchRetention。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, "fact_score", loadBatch,
                            mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_score 对账未通过，保留旧批次不清理（重复会留在表中）；"
                            + "先解决对账差额，再以同批号重跑即可自动清理");
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 无法整体回滚：每批用独立连接、独立事务，已成功的批次已落库。
                // 靠 load_batch 幂等——重跑时开头会 DELETE 本批全部行再重搬。
                // 若这里宣称「已回滚」，会让人以为失败是原子的从而不去重跑。
                log.error("fact_score 装载失败，已落库批次需以同批号重跑（batch={}）: {}",
                        loadBatch, e.toString());
                throw e;
            }
        }
    }

    private long countSource(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        // 【分母必须是区间行数，不能是「本批行数」】
        // 改成区间取数后，一次装载搬的是 (已消费, 本批] 这一整段。
        // 若分母仍按本批算，入仓数会大于分母，对账永远不平衡 ——
        // 而对账不平衡会让消费水位线不推进，于是每天都重搬同一段，雪球越滚越大。
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_doc_record_score"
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
     * 读该患者的全部停留窗口，按 {@code src_stay_id} 归一。
     *
     * <p><b>为什么以 {@code src_stay_id} 为键：</b>它是源侧 {@code patient_info.id}，
     * 与 {@code stg_doc_record_score.src_patient_id} 同域（实测都是
     * 19 位雪花或 32 位 UUID 混存）。用 {@code patient_id}（dim 代理键）
     * 做键则对不上——那是入仓后自增的 id。
     *
     * <p><b>同一 src_stay_id 出现多行时按 window 去重：</b>{@code dim_stay}
     * 里同一源停留理论上只有一行；若有多行说明维表重复装载，此时保留
     * 最早入科那条并记警告，而不是让归属判定在多个几乎相同的窗口间摇摆。
     */
    private Map<Long, List<FactScoreMapper.StayWindow>> readStays(Connection c) throws SQLException {
        Map<Long, List<FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + db + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";

        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String srcKey = rs.getString("src_stay_id");
                Long key = FactScoreMapper.parseStayKey(srcKey);
                if (key == null) {
                    // UUID 形态的停留无法与评分（雪花形态为主）关联，
                    // 静默跳过而不是猜测
                    continue;
                }
                FactScoreMapper.StayWindow w = new FactScoreMapper.StayWindow(
                        rs.getLong("stay_id"), rs.getLong("patient_id"), rs.getLong("encounter_id"),
                        instant(rs, "in_depart_time"), instant(rs, "out_depart_time"));
                stays.computeIfAbsent(key, k -> new ArrayList<>()).add(w);
            }
        }
        log.info("fact_score 读取停留窗口：{} 个患者 / {} 段停留",
                stays.size(), stays.values().stream().mapToInt(List::size).sum());
        return stays;
    }

    /**
     * 分批清理本批旧数据。
     *
     * <p><b>为什么必须分批：</b>实测 A 院 MariaDB 单语句约 15 秒就被切断
     * （{@code Socket timeout}）。重跑时本批已有 57 万行，
     * 一条 {@code DELETE ... WHERE load_batch = ?} 必然撞上窗口，
     * 而它失败意味着整个装载连第一批都进不去。按 2 万行一批删，
     * 每批都在窗口内。
     *
     * <p>用 {@code LIMIT} 而不是游标：删除后该行不再满足条件，
     * 天然不会重复删同一行；循环直到影响行数小于批量。
     */
    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与读取范围严格对齐：读到哪一段就清哪一段。
        // 注意方向：这里删的是「将要在本次重写的那段」(fromBatch, loadBatch]，
        // <b>不是</b> <= loadBatch 的全部历史 —— 若那样写，会把已消费且正确落库的
        // 历史批次一并删掉，而它们不会被重新读到（已被消费水位线排除）。
        String sql = "DELETE FROM " + db + ".fact_score"
                + " WHERE load_batch > ? AND load_batch <= ? LIMIT "
                + DELETE_CHUNK;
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

    /**
     * 用新连接读一批。
     *
     * <p><b>为什么每批都新建连接：</b>见 {@code load()} 里的说明——
     * 单连接在 A 院活不过整表装载。读与写各用独立连接，
     * 且两者都不跨批存活，这样任何一批失败只影响本批。
     */
    private List<SourceRow> readChunkFresh(long cursor, String fromBatch, String loadBatch)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            return readChunk(c, fromBatch, loadBatch, cursor);
        }
    }

    /** 用新连接写一批；独立事务，写完即提交。 */
    private void insertChunkFresh(FactScoreMapper mapper, List<SourceRow> rows, Tally tally)
            throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                insertChunk(c, mapper, rows, tally);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                // 回滚不能覆盖主因（连接断掉时回滚也会失败），详见 SafeRollback
                SafeRollback.attempt(c, e);
                throw e;
            }
        }
    }

    /** 两种方言都使用主键游标，避免大表 OFFSET 越翻越慢。 */
    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor)
            throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, doc_code, record_time,"
                + " store_time, score_value, score_json_value"
                + " FROM " + db + ".stg_doc_record_score"
                // 区间取数：> 已消费、<= 本批。见 ConsumeStart 与 CoreDimLoader.readStg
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
                            rs.getString("src_patient_id"), rs.getString("doc_code"),
                            instant(rs, "record_time"), rs.getString("score_value"),
                            rs.getString("score_json_value"), instant(rs, "store_time")));
                }
            }
        }
        return rows;
    }

    private void insertChunk(Connection c, FactScoreMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        // 【DELETE+INSERT 而不是 REPLACE INTO】
        //
        // 事实表主键已改为「只含业务键」（2026-11-05），批号退出唯一性判定。
        // 因此同一业务键重复写入会直接撞主键——而重跑、增量追加都会遇到这种情况。
        //
        // 幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，但达梦不支持该语法
        // （B 院生产实测：REPLACE INTO 解析报「第 8 列[INTO]附近语法分析出错」），
        // 仓库既有约定（dialect/common/replace_row.sql）正是「DM 用 DELETE+INSERT」。
        // 故在同一事务内先按业务键删掉本块命中的旧行、再整块插入：
        //   · 同键已存在 → 先删后插，等价于覆盖为最新内容
        //   · 不存在     → DELETE 命中 0 行，退化为普通插入
        // 这样装载器不再依赖「先按批号删干净」，也就不再需要批号互斥。
        //
        // 【事务边界】DELETE 与 INSERT 在同一连接、同一事务里
        // （见 insertChunkFresh：autoCommit=false，insertChunk 返回后才 commit），
        // 要么一起提交、要么一起回滚，不会出现「删了没插」的中间态。
        //
        // 【DELETE 的代价】条件是本表主键（stay_id, score_code, score_time, src_record_id），
        // 走主键定值定位，只碰本块命中的业务键；批量绑定，不逐行拼 SQL。
        //
        // 【块内同键去重，后者为准】REPLACE 对同一块内的重复业务键是「后写覆盖先写」，
        // 纯 INSERT 会直接撞主键。故先按业务键去重（LinkedHashMap 保序、同键留最后一条），
        // 与 REPLACE 的最终结果一致。对账口径不变：每个 ACCEPTED 源行仍各计一次 loaded。
        //
        // 全部列都显式给值（无 DEFAULT 依赖），覆盖不会把缺列抹成 NULL。
        String deleteSql = "DELETE FROM " + db + ".fact_score"
                + " WHERE stay_id = ? AND score_code = ? AND score_time = ?"
                + " AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + ".fact_score (stay_id, patient_id, encounter_id,"
                + " score_time, store_time, score_code, score_value, score_text, score_json,"
                + " parse_status, source_type, del_flag, src_record_id, load_batch)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        // 业务键 → 待写行；store_time 来自源行（STG 铺平的上级 create_time），随行保留
        Map<BusinessKey, Accepted> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            // store_time 在 STG 铺平时已取上级 create_time；这里不再回源
            FactScoreMapper.SourceRow row = new FactScoreMapper.SourceRow(
                    source.patientId(), source.docCode(), source.recordTime(),
                    source.scoreValue(), source.scoreJson(), source.srcRecordId());
            FactScoreMapper.Outcome outcome = mapper.map(row, loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactScoreMapper.FactRow fact = outcome.fact();
                    accepted.put(new BusinessKey(fact.stayId(), fact.scoreCode(),
                                    fact.scoreTime(), fact.srcRecordId()),
                            new Accepted(fact, source.storeTime()));
                    tally.loaded++;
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
                del.setString(2, key.scoreCode());
                del.setTimestamp(3, Timestamp.from(key.scoreTime()));
                del.setString(4, key.srcRecordId());
                del.addBatch();
            }
            del.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            for (Accepted row : accepted.values()) {
                bind(ps, row.fact(), row.storeTime());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** {@code fact_score} 的业务键（= 表主键，2026-11-05 起不再含 load_batch）。 */
    private record BusinessKey(long stayId, String scoreCode, Instant scoreTime,
                               String srcRecordId) {
    }

    /** 一条待写行及其源侧 {@code store_time}（见 {@link #bind}）。 */
    private record Accepted(FactScoreMapper.FactRow fact, Instant storeTime) {
    }

    private static void bind(PreparedStatement ps, FactScoreMapper.FactRow row, Instant storeTime)
            throws SQLException {
        ps.setLong(1, row.stayId());
        ps.setLong(2, row.patientId());
        ps.setLong(3, row.encounterId());
        ps.setTimestamp(4, Timestamp.from(row.scoreTime()));
        if (storeTime == null) {
            ps.setNull(5, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(5, Timestamp.from(storeTime));
        }
        ps.setString(6, row.scoreCode());
        if (row.scoreValue() == null) {
            ps.setNull(7, Types.DECIMAL);
        } else {
            ps.setBigDecimal(7, row.scoreValue());
        }
        ps.setString(8, row.scoreText());
        ps.setString(9, row.scoreJson());
        ps.setString(10, row.parseStatus() == null ? null : row.parseStatus().code());
        ps.setString(11, row.sourceType());
        ps.setString(12, row.delFlag());
        ps.setString(13, row.srcRecordId());
        ps.setString(14, row.loadBatch());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /**
     * 一行 STG 评分。
     *
     * @param storeTime 已由 STG 层从文书头 {@code create_time} 铺平
     */
    private record SourceRow(long id, String srcRecordId, String patientId, String docCode,
                             Instant recordTime, String scoreValue, String scoreJson,
                             Instant storeTime) {
    }

    /** 对账总数完整累计；原因种类限制展开数量，避免未知项目过多撑大任务日志。 */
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

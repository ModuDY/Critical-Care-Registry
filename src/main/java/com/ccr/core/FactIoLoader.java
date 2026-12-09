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
 * {@code fact_input} / {@code fact_output} 的共享装载（T3.2）。
 *
 * <p><b>为什么做成方向参数化的一个装载器，而不是复制两份：</b>
 * 入量与出量读的是<b>同一张</b> {@code stg_io_module_item_record}、同一套游标分页、
 * 同一种停留归属，唯一差别是「白名单取 {@code io_type} 的哪一半」与「写哪张事实表」。
 * 复制两份会让「游标分页大小」「每块独立连接」「按批号清理」这些吃过亏的口径
 * 变成两处各拼一份——本项目已经因为这种重复出过闸门永不满足的问题，这里不再重演。
 * 方向差异收敛成两个抽象方法：{@link #factTable()} 与 {@link #ioType()}。
 *
 * <p><b>为什么要分块且每块独立连接：</b>A 院出入量源 ~1260 万行（B 院自
 * 2025-12-31 起），单连接长事务会被服务端切断（同 {@code FactScoreLoader} 实测）；
 * 每块提交让失败重跑只重做未提交部分。
 *
 * <p><b>幂等靠「业务键覆盖 + 按批清理」：</b>主键只含业务键（2026-11-05 起不含
 * {@code load_batch}），同键重复写在同一事务内先按业务键 DELETE 再 INSERT
 * （达梦不支持 REPLACE INTO，详见 {@code insertChunk}）；开头再按
 * {@code load_batch} 清掉本批旧行，同批号重跑可从干净状态重做。
 */
abstract class FactIoLoader {

    /** 游标分页大小 */
    static final int CHUNK_SIZE = 5_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactScoreLoader} */
    static final int DELETE_CHUNK = 20_000;

    static final String ITEM_SOURCE_MODULE = "io";

    /** 本装载器读的 STG 表；入量与出量共用这一张 */
    private static final String STG_IO_TABLE = "stg_io_module_item_record";

    private static final int MAX_REASON_KINDS = 20;

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

    FactIoLoader(Supplier<DataSource> researchProvider, String db, boolean mysqlDialect) {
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

    /** 任务标识，如 {@code etl_fact_input}。 */
    abstract String taskCode();

    /** 目标事实表名（不含库名前缀），如 {@code fact_input}。 */
    abstract String factTable();

    /** 本方向在 {@code dim_item.io_type} 的取值：入量 {@code i}，出量 {@code o}。 */
    abstract String ioType();

    abstract FactIoMapper newMapper(Map<Long, List<FactScoreMapper.StayWindow>> stays,
                                    Map<String, Long> items, String loadBatch);

    private Logger log() {
        return LoggerFactory.getLogger(getClass());
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        // 外层只做统计与清理，保持自动提交；每批读写在独立连接内完成，
        // 避免「单连接总生命周期过长被服务端切断」（同 FactScoreLoader 的实测结论）
        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                // 入量与出量是两条独立任务（etl_fact_input / etl_fact_output），
                // 但它们读的是同一张 STG 表。故消费水位线的键必须按任务分开，
                // 否则「入量跑完推进水位线」会让出量误以为这段已消费而读不到。
                // 用 taskCode() 作键的第一段，天然隔离两条方向。
                String from = ConsumeStart.resolve(c, new EtlWatermark(db), taskCode(),
                        List.of(STG_IO_TABLE), db);
                long source = countSource(c, from, loadBatch);
                if (source == 0) {
                    return new Reconciliation(taskCode(), loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                // 前置校验必须早于删除旧事实：顺序反了会先毁掉上一批再报错
                Map<Long, List<FactScoreMapper.StayWindow>> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException(factTable() + " 源批次非空，但 dim_stay 为空；"
                            + "请先完成 CORE 维表");
                }
                Map<String, Long> items = readItems(c);
                if (items.isEmpty()) {
                    throw new SQLException("dim_item 没有 source_module='" + ITEM_SOURCE_MODULE
                            + "' 且 io_type='" + ioType() + "' 的项目；请先跑 "
                            + DimItemEtlConfig.IO_TASK_CODE + " 同步出入量字典");
                }

                FactIoMapper mapper = newMapper(stays, items, loadBatch);

                long deleted = deleteBatch(c, from, loadBatch);
                if (deleted > 0) {
                    log().info("{} 清理批次 {} 的旧数据 {} 行", factTable(), loadBatch, deleted);
                }

                Tally tally = new Tally();
                long cursor = 0;
                while (true) {
                    List<SourceRow> rows = readChunkFresh(cursor, from, loadBatch);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(mapper, rows, tally);
                }

                Reconciliation rec = new Reconciliation(taskCode(), loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log().info("{} 加载完成：{}", factTable(), rec.describeImbalance());
                } else {
                    log().error(rec.describeImbalance());
                }

                // 消费水位线只在对账平衡时推进（推进早了会把没搬完的批次永久标成已消费）
                if (rec.balanced()) {
                    new EtlWatermark(db).advanceConsumed(c, taskCode(), STG_IO_TABLE, loadBatch);
                } else {
                    log().warn("{} 对账未通过，消费水位线不推进", factTable());
                }

                // 【清理旧批次】理由与三前提详见 {@link BatchRetention}。
                // 注意这里必须用 factTable() 而不是写死表名：
                // 本类被 fact_input 与 fact_output 两个子类复用，
                // 写死表名会让其中一个方向的旧批次永远清不掉。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, factTable(), loadBatch, mysqlDialect);
                } else if (tally.loaded > 0) {
                    log().warn("{} 对账未通过，保留旧批次不清理（重复会留在表中）", factTable());
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 外层是自动提交连接，不能 rollback；各批已在自己的事务里提交或回滚。
                // 失败后以同批号重跑即可（开头会清理本批全部行）。
                log().error("{} 装载失败，已落库批次需以同批号重跑（batch={}）: {}",
                        factTable(), loadBatch, e.toString());
                throw e;
            }
        }
    }

    /**
     * 统计本批行数。
     *
     * <p><b>为什么不能只数本方向的行：</b>同一张源表里入量与出量混在一起，
     * 方向靠 Java 侧白名单分流，SQL 无法预知某行属于哪张事实表。
     * 因此「源总数」是整批（两个方向的装载器数到的是同一个值），
     * 「非本方向白名单」在映射阶段判 FILTERED 计入对账——
     * 于是 {@code source = loaded + filtered + quarantined} 在每张事实表上都成立。
     */
    private long countSource(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        // 分母按区间算，与 readChunk 的取数范围一致（见 ConsumeStart）
        String sql = "SELECT COUNT(*) FROM " + db + ".stg_io_module_item_record"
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
     * 读停留窗口。与 {@code FactScoreLoader}/{@code FactObservationLoader} 同一套口径——
     * 评分、血气、观测、出入量四类事实都要处理「一个患者多段停留」，
     * 口径不一致会让同一时点在不同事实表归到不同停留。
     */
    private Map<Long, List<FactScoreMapper.StayWindow>> readStays(Connection c)
            throws SQLException {
        Map<Long, List<FactScoreMapper.StayWindow>> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id,"
                + " s.in_depart_time, s.out_depart_time, s.src_stay_id"
                + " FROM " + db + ".dim_stay s"
                + " WHERE s.del_flag = '0' AND s.in_depart_time IS NOT NULL";

        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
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

    /**
     * 读本方向的项目白名单。
     *
     * <p>方向过滤靠 {@code io_type} 列——这是方案 A 的关键：方向沉淀在维度，
     * 两个装载器各取所需，不需要回查源字典。
     */
    private Map<String, Long> readItems(Connection c) throws SQLException {
        Map<String, Long> items = new LinkedHashMap<>();
        String sql = "SELECT item_code, id FROM " + db + ".dim_item"
                + " WHERE source_module = '" + ITEM_SOURCE_MODULE + "'"
                + " AND io_type = '" + ioType() + "' AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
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

    /**
     * 清掉本批旧行。
     *
     * <p><b>【必须每批提交，不能在一个长事务里删完】</b>
     * 实测死锁：{@code fact_input} 首次装载时报
     * {@code Deadlock found when trying to get lock}，InnoDB 记录显示
     * 事务 2 是「{@code DELETE ... WHERE load_batch=? LIMIT 20000} 持有 47,249 个行锁」，
     * 事务 1 是「{@code INSERT} 等待 {@code idx_fact_input_load_batch} 的 insert intention 锁」，
     * 而两者都在同一个索引上。
     *
     * <p>原因是外层连接是自动提交，{@code DELETE ... LIMIT} 每执行一次就提交一次，
     * 但外层还持有统计时留下的读视图；同时清理尚未跑完，写批已经在另一个连接上插新行。
     * 清理与插入<b>并发</b>在同一索引区间上，一个占着 gap、一个要插入 → 死锁。
     *
     * <p>所以：本方法在<b>外层连接上串行执行完</b>全部清理（每批自动提交、不留事务），
     * 之后才开始插入。这样清理与插入绝不重叠，从结构上消除这类死锁。
     * 若清理中途失败，重跑即可——删的是本批自己的行，删一半不影响正确性。
     */
    private long deleteBatch(Connection c, String fromBatch, String loadBatch)
            throws SQLException {
        long total = 0;
        // 区间删除，与读取范围对齐（不动已消费的历史批次）
        String sql = "DELETE FROM " + db + "." + factTable()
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
     * 分页读 STG 出入量。
     *
     * <p><b>为什么不在 SQL 里按方向白名单过滤：</b>方向白名单有数百项，
     * 拼超长 IN 几乎筛不掉行（出入量本就几乎全是白名单项），
     * 还会让「非本方向」的行在对账里彻底消失——它们在 Java 里判 FILTERED 并计数，
     * 这正是「这批量里入量/出量各有多少」的证据。
     */
    private List<SourceRow> readChunk(Connection c, String fromBatch, String loadBatch,
                                      long cursor) throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, item_code, item_value,"
                + " item_json_value, item_unit, item_time, record_type"
                + " FROM " + db + ".stg_io_module_item_record"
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
                            rs.getString("record_type")));
                }
            }
        }
        return rows;
    }

    /** 用新连接写一批；独立事务，写完即提交 */
    private void insertChunkFresh(FactIoMapper mapper, List<SourceRow> rows, Tally tally)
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

    private void insertChunk(Connection c, FactIoMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        // 【DELETE+INSERT 而不是 REPLACE INTO】主键已改为只含业务键（2026-11-05），
        // 同业务键重复写入会撞主键。幂等覆盖曾在 MySQL 上用 REPLACE INTO 实现，
        // 但达梦不支持该语法（B 院生产实测解析报错），仓库既有约定
        // （dialect/common/replace_row.sql）正是「DM 用 DELETE+INSERT」。
        // 故在同一事务内先按业务键删本块命中的旧行、再整块插入：
        // 同键存在即覆盖、不存在即普通插入；全部列显式给值，不会抹成 NULL。
        // fact_input / fact_output 共用这段（DELETE 与 INSERT 都用 factTable()）。
        //
        // 【事务边界】DELETE 与 INSERT 在同一连接、同一事务里（见 insertChunkFresh），
        // 要么一起提交、要么一起回滚，不会出现「删了没插」的中间态。
        //
        // 【块内同键去重，后者为准】REPLACE 对块内重复业务键是「后写覆盖先写」，
        // 纯 INSERT 会撞主键；故按业务键去重（LinkedHashMap 保序、同键留最后一条）。
        // 对账口径不变：每个 ACCEPTED 源行仍各计一次 loaded。
        String deleteSql = "DELETE FROM " + db + "." + factTable()
                + " WHERE stay_id = ? AND item_id = ? AND item_time = ? AND src_record_id = ?";
        String insertSql = "INSERT INTO " + db + "." + factTable() + " (stay_id, patient_id,"
                + " encounter_id, item_id, item_time, store_time, item_value, item_json_value,"
                + " item_unit, record_type, del_flag, src_record_id, load_batch)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Instant loadedAt = Instant.now();

        Map<BusinessKey, FactIoMapper.FactRow> accepted = new LinkedHashMap<>();
        for (SourceRow source : rows) {
            FactIoMapper.Outcome outcome = mapper.map(source.toStgRow(), loadedAt);
            switch (outcome.status()) {
                case ACCEPTED -> {
                    FactIoMapper.FactRow fact = outcome.fact();
                    accepted.put(new BusinessKey(fact.stayId(), fact.itemId(),
                            fact.itemTime(), fact.srcRecordId()), fact);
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
                del.setLong(2, key.itemId());
                del.setTimestamp(3, Timestamp.from(key.itemTime()));
                del.setString(4, key.srcRecordId());
                del.addBatch();
            }
            del.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement(insertSql)) {
            for (FactIoMapper.FactRow row : accepted.values()) {
                bind(ps, row);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** {@code fact_input}/{@code fact_output} 的业务键（= 表主键，不含 load_batch）。 */
    private record BusinessKey(long stayId, long itemId, Instant itemTime, String srcRecordId) {
    }

    private static void bind(PreparedStatement ps, FactIoMapper.FactRow row)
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
        ps.setString(10, row.recordType());
        ps.setString(11, row.delFlag());
        ps.setString(12, row.srcRecordId());
        ps.setString(13, row.loadBatch());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** 一行 STG 出入量；{@code patientId} 由 STG 原样搬运的源 {@code patient_id}。 */
    private record SourceRow(long id, String srcRecordId, String patientId, String itemCode,
                             String itemValue, String itemJsonValue, String itemUnit,
                             Instant itemTime, String recordType) {
        FactIoMapper.SourceRow toStgRow() {
            return new FactIoMapper.SourceRow(srcRecordId, patientId, itemCode,
                    itemValue, itemJsonValue, itemUnit, itemTime, recordType);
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

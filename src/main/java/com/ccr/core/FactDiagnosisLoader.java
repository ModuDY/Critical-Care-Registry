package com.ccr.core;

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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * {@code fact_diagnosis} 装载（源 {@code stg_diagnosis}）。
 *
 * <p><b>与 {@link FactMedicationLoader} 的关系：</b>骨架照抄——游标分页、按批清理、
 * 逐块提交、对账、BatchRetention 那套已经吃过亏的地方与业务无关，重写只会引入差异。
 * 业务侧比用药简单一大截：<b>没有多表拼接</b>，只有「建档停留 → 住院」一次解析
 * 加两个主要诊断标志。
 *
 * <p><b>【本表最容易写错的四件事，写在最前面】</b>
 * <ol>
 *   <li><b>行粒度是住院，不是 ICU 停留。</b>源表用 {@code patient_info.id}
 *       （= 一次停留）做关联，但 75.5% 的诊断落在该停留时间窗之外（出院诊断、
 *       会诊、门诊诊断）。按窗过滤只剩 619 个停留（9.3%）——那是把 91% 的真实
 *       诊断当噪声扔掉，不是「更严谨的子集」。故这里<b>完全不做时间判定</b>。</li>
 *   <li><b>不要按 {@code in_hospital_no} 关联。</b>A 院这一列是病案号，跨住院不变，
 *       同一患者多次入院共用一个号，按它关联会把不同住院的诊断串到一起。</li>
 *   <li><b>读 {@code dim_stay} 不加 {@code del_flag='0'} 过滤。</b>逻辑删除的停留
 *       仍然属于真实住院；加了会把一批本来能归属的诊断变成隔离。</li>
 *   <li><b>{@code is_primary} 与 {@code is_primary_final} 不是一回事。</b>
 *       前者照搬源 {@code diag_type_name='主要诊断'}（可能多条），
 *       后者是每次住院挑出的唯一一条。</li>
 * </ol>
 *
 * <p><b>对账口径：</b>源总数取 {@code stg_diagnosis} 本批行数。
 * <b>过滤恒为 0</b>——本表没有任何「主动不收」的场景（无时间窗、无白名单）；
 * 「建档停留查不到」计入<b>隔离</b>，因为那是源侧 {@code patient_info.id} 失效，
 * 属于院方要修的源问题，不是本平台的取舍。两者混算会让这一批数据质量无从判断。
 *
 * <p><b>主要诊断索引为什么只取『主要诊断』那批：</b>全表 69,974 行做内存分组
 * 既慢又没必要——winner 只可能出自 4,613 条 {@code diag_type_name='主要诊断'}。
 * 一次流式查询把这批读进内存，按 encounter 分组取最优即可。
 */
public class FactDiagnosisLoader {

    public static final String TASK_CODE = "etl_fact_diagnosis";

    /** 目标事实表名（清理旧批次时用，避免拼写漂移） */
    static final String FACT_TABLE = "fact_diagnosis";

    /** 源 STG 表名 */
    static final String STG_TABLE = "stg_diagnosis";

    /** 游标分页大小 */
    static final int CHUNK_SIZE = 5_000;

    /** 单条 DELETE 行数上限，理由同 {@code FactMedicationLoader} */
    static final int DELETE_CHUNK = 20_000;

    /**
     * 写入列，顺序即占位符下标（1 起）。与 026 的列顺序逐列一致。
     *
     * <p>单独抽成常量而不是拼在 SQL 字符串里，是为了让
     * {@code FactDiagnosisMapperTest} 能<b>数一遍</b>：
     * 本项目出过「插一列不报错，之后每个值整体错一位」的事故，
     * 那种错误在库里表现为「诊断名跑到编码列里」，且不报任何错。
     */
    static final List<String> INSERT_COLUMNS = List.of(
            "encounter_id",      // 1
            "patient_id",        // 2
            "stay_id",           // 3
            "diag_code",         // 4
            "diag_name",         // 5
            "diag_type_name",    // 6
            "diag_type_code",    // 7
            "diag_kind_name",    // 8
            "diag_level",        // 9
            "diag_time",         // 10
            "is_primary",        // 11
            "is_primary_final",  // 12
            "src_status",        // 13
            "del_flag",          // 14
            "src_record_id",     // 15
            "load_batch",        // 16
            "create_time");      // 17

    private static final int MAX_REASON_KINDS = 20;

    /**
     * {@code is_primary_final} 的挑选顺序：
     * {@code (diag_time DESC, src_sort_no ASC, src_record_id DESC)}。
     *
     * <p><b>{@code diag_time} 为 NULL 排最后</b>（{@link Comparator#nullsLast}）：
     * 缺失时间不等于最新时间。若把 NULL 当最新，一条没有时间的补充诊断
     * 会顶掉有明确时间的出院诊断，而这正是「主要诊断」这一列最不能出的错。
     *
     * <p>{@code src_sort_no} 为 NULL 同样排最后（记在已知序号之后）：
     * 源侧没给序号的行不应优先于明确给了序号的行。
     *
     * <p>末位用 {@code src_record_id DESC} 是为了<b>确定</b>：
     * 前三键全相同时若不定序，每次装载可能挑出不同的行，
     * 同一份数据在两次运行之间结论会变，且看不出来。
     */
    static final Comparator<PrimaryCandidate> FINAL_PRIMARY_ORDER = Comparator
            .comparing(PrimaryCandidate::diagTime,
                    Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
            .thenComparing(PrimaryCandidate::sortNo,
                    Comparator.nullsLast(Comparator.<Integer>naturalOrder()))
            .thenComparing(PrimaryCandidate::srcRecordId,
                    Comparator.nullsLast(Comparator.<String>reverseOrder()));

    private static final Logger log = LoggerFactory.getLogger(FactDiagnosisLoader.class);

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final boolean mysqlDialect;

    public FactDiagnosisLoader(Supplier<DataSource> researchProvider, String db,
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
    }

    public Reconciliation load(String loadBatch) throws SQLException {
        if (loadBatch == null || loadBatch.isBlank()) {
            throw new IllegalArgumentException("loadBatch 不能为空");
        }

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(true);
            try {
                long source = countSource(c, loadBatch);
                if (source == 0) {
                    return new Reconciliation(TASK_CODE, loadBatch, 0, 0, 0, 0,
                            List.of("源批次为空"));
                }

                // 前置校验必须早于删除旧事实：顺序反了会先毁掉上一批再报错
                Map<Long, FactDiagnosisMapper.StayRef> stays = readStays(c);
                if (stays.isEmpty()) {
                    throw new SQLException("fact_diagnosis 源批次非空，但 dim_stay 为空；"
                            + "没有停留就无法定位住院（encounter_id 是 NOT NULL）。"
                            + "请先完成 CORE 维表（etl_core_dims）");
                }

                // 主要诊断索引：只取 diag_type_name='主要诊断'，实测 4,613 行，可全量进内存
                Map<Long, String> finalPrimary = readFinalPrimary(c, loadBatch, stays);

                long deleted = deleteBatch(c, loadBatch);
                if (deleted > 0) {
                    log.info("fact_diagnosis 清理批次 {} 的旧数据 {} 行", loadBatch, deleted);
                }

                FactDiagnosisMapper mapper =
                        new FactDiagnosisMapper(stays, finalPrimary, loadBatch);
                Tally tally = new Tally();
                long cursor = 0;
                while (true) {
                    List<SourceRow> rows = readChunkFresh(cursor, loadBatch);
                    if (rows.isEmpty()) {
                        break;
                    }
                    cursor = rows.get(rows.size() - 1).id();
                    insertChunkFresh(mapper, rows, tally);
                }

                Reconciliation rec = new Reconciliation(TASK_CODE, loadBatch, source,
                        tally.loaded, tally.filtered, tally.quarantined, tally.reasons());
                if (rec.balanced()) {
                    log.info("fact_diagnosis 加载完成：{}", rec.describeImbalance());
                } else {
                    log.error("fact_diagnosis {}", rec.describeImbalance());
                }

                // 【清理旧批次】三前提与理由详见 {@link BatchRetention}。
                if (tally.loaded > 0 && rec.balanced()) {
                    BatchRetention.purgeOtherBatches(c, db, FACT_TABLE, loadBatch, mysqlDialect);
                } else if (tally.loaded > 0) {
                    log.warn("fact_diagnosis 对账未通过，保留旧批次不清理（重复会留在表中）");
                }
                return rec;
            } catch (SQLException | RuntimeException e) {
                // 外层是自动提交连接，不能 rollback；各批已在自己的事务里提交或回滚。
                // 失败后以同批号重跑即可（开头会清理本批全部行）。
                log.error("fact_diagnosis 装载失败，已落库批次需以同批号重跑（batch={}）: {}",
                        loadBatch, e.toString());
                throw e;
            }
        }
    }

    private long countSource(Connection c, String loadBatch) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + db + "." + STG_TABLE + " WHERE load_batch = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * 读全部停留的「源停留键 → 代理键 + 住院归属」。
     *
     * <p><b>【刻意不加 {@code del_flag = '0'}】**：{@code dim_stay} 里的逻辑删除
     * 是针对「维表行是否失效」，不是「这次住院是否发生过」。一条被标删的停留
     * 仍然对应一次真实住院，排除它只会把本来能正确归属的诊断推进隔离。
     * 实测这类差别会影响一批行的归属，而隔离计数不会告诉任何人「原因是维表标删」。
     *
     * <p><b>不加时间过滤**：本表不做时间判定（见类注释），
     * 因此也不需要 {@code in_depart_time IS NOT NULL} —— 那个条件在
     * {@code FactScoreLoader} 里是为时间窗比较服务的，这里没有比较可做。
     */
    private Map<Long, FactDiagnosisMapper.StayRef> readStays(Connection c)
            throws SQLException {
        Map<Long, FactDiagnosisMapper.StayRef> stays = new LinkedHashMap<>();
        String sql = "SELECT s.id AS stay_id, s.patient_id, s.encounter_id, s.src_stay_id"
                + " FROM " + db + ".dim_stay s";
        int duplicates = 0;

        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Long key = FactScoreMapper.parseStayKey(rs.getString("src_stay_id"));
                if (key == null) {
                    // src_stay_id 为空或非雪花形态：无法与源 patient_info.id 对上
                    continue;
                }
                FactDiagnosisMapper.StayRef ref = new FactDiagnosisMapper.StayRef(
                        rs.getLong("stay_id"), rs.getLong("patient_id"),
                        rs.getLong("encounter_id"));
                FactDiagnosisMapper.StayRef previous = stays.putIfAbsent(key, ref);
                if (previous != null && previous.encounterId() != ref.encounterId()) {
                    // dim_stay 上有 uq_dim_stay_src 唯一键，正常不该出现。
                    // 真出现了说明维表被绕过唯一键写入（或 DM 侧未建该唯一索引），
                    // 那时「取第一条」是任意选择，必须留痕，否则诊断会被静默挂到错误住院
                    duplicates++;
                }
            }
        }
        if (duplicates > 0) {
            log.warn("dim_stay 有 {} 个 src_stay_id 对应多个住院，"
                    + "diagnosis 取首次出现的停留（该情形不应存在，请核对 uq_dim_stay_src）",
                    duplicates);
        }
        return stays;
    }

    /**
     * 构建「每次住院的唯一主要诊断」索引。
     *
     * <p><b>只查 {@code diag_type_name='主要诊断'} 这一批</b>（实测 4,613 行）：
     * winner 只可能出自这批，扫全表 69,974 行换不来任何正确性，只是更慢。
     *
     * <p><b>按本批过滤</b>（{@code load_batch = ?}）：装载器只装本批行，
     * 若把其它批次的候选也算进来，winner 可能落在<b>本批之外</b>，
     * 于是本次装载的每一行都是 {@code '0'}，那次住院就永远没有 final 行——
     * 这种「对账通过但没有主要诊断」的结果不会报错，只会在页面上显示「—」。
     *
     * <p><b>{@code result} 为 encounter_id → winner 的 {@code src_record_id}：</b>
     * 用 encounter 做键而不是只用一个 Set，是为了在同一条源记录被重复挂到
     * 不同住院时仍能按住院各判一次，而不是两边都判成 winner。
     *
     * <p>解析不到停留的候选直接跳过：那行本身会在映射阶段被判隔离并计入对账，
     * 让它参与竞争只会把 winner 挪到一条进不了事实表的记录上。
     */
    private Map<Long, String> readFinalPrimary(Connection c, String loadBatch,
                                               Map<Long, FactDiagnosisMapper.StayRef> stays)
            throws SQLException {
        List<PrimaryCandidate> candidates = new ArrayList<>();
        String sql = "SELECT src_patient_id, src_record_id, diag_time, src_sort_no"
                + " FROM " + db + "." + STG_TABLE
                + " WHERE load_batch = ? AND diag_type_name = ?";

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            ps.setString(2, FactDiagnosisMapper.TYPE_NAME_PRIMARY);
            ps.setFetchSize(CHUNK_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String srcRecordId = trim(rs.getString("src_record_id"));
                    if (srcRecordId == null || srcRecordId.isEmpty()) {
                        // 无主键的行无法成为 winner，也进不了事实表（映射阶段隔离）
                        continue;
                    }
                    Long stayKey = FactScoreMapper.parseStayKey(rs.getString("src_patient_id"));
                    if (stayKey == null) {
                        continue;
                    }
                    FactDiagnosisMapper.StayRef stay = stays.get(stayKey);
                    if (stay == null) {
                        continue;
                    }
                    candidates.add(new PrimaryCandidate(stay.encounterId(), srcRecordId,
                            instant(rs, "diag_time"), nullableInt(rs, "src_sort_no")));
                }
            }
        }

        Map<Long, String> finalPrimary = pickFinalPrimary(candidates);
        log.info("fact_diagnosis 主要诊断候选 {} 行，覆盖 {} 次住院", candidates.size(),
                finalPrimary.size());
        return finalPrimary;
    }

    /**
     * 每次住院挑出唯一一条主要诊断。纯函数，可脱离数据库单测。
     *
     * @param candidates 全部 {@code diag_type_name='主要诊断'} 且已解析到住院的候选
     * @return encounter_id → winner 的 {@code src_record_id}
     */
    static Map<Long, String> pickFinalPrimary(Iterable<PrimaryCandidate> candidates) {
        Map<Long, PrimaryCandidate> winners = new LinkedHashMap<>();
        for (PrimaryCandidate candidate : candidates) {
            winners.merge(candidate.encounterId(), candidate,
                    (a, b) -> FINAL_PRIMARY_ORDER.compare(a, b) <= 0 ? a : b);
        }
        Map<Long, String> out = new LinkedHashMap<>();
        winners.forEach((encounterId, winner) -> out.put(encounterId, winner.srcRecordId()));
        return out;
    }

    /**
     * 清掉本批旧行。
     *
     * <p><b>必须每批提交、且与外层统计连接串行</b>：实测同类表
     * （{@code fact_input}）因清理与插入并发在同一索引区间上而死锁。
     * 这里同样在<b>外层连接上串行执行完</b>全部清理（每批自动提交、不留事务），
     * 之后才用新连接插入，从结构上消除这类死锁。
     *
     * <p>DM 没有 {@code DELETE ... LIMIT}，用 {@code AND ROWNUM <= n} 等价的限流；
     * 本表没有自增 {@code id} 列，故不能照抄 {@code BatchRetention} 的
     * {@code WHERE id IN (SELECT ...)} 写法。
     */
    private long deleteBatch(Connection c, String loadBatch) throws SQLException {
        long total = 0;
        String sql = mysqlDialect
                ? "DELETE FROM " + db + "." + FACT_TABLE + " WHERE load_batch = ? LIMIT "
                  + DELETE_CHUNK
                : "DELETE FROM " + db + "." + FACT_TABLE + " WHERE load_batch = ?"
                  + " AND ROWNUM <= " + DELETE_CHUNK;
        while (true) {
            int n;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, loadBatch);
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
    private List<SourceRow> readChunkFresh(long cursor, String loadBatch) throws SQLException {
        try (Connection c = researchProvider.get().getConnection()) {
            return readChunk(c, loadBatch, cursor);
        }
    }

    private List<SourceRow> readChunk(Connection c, String loadBatch, long cursor)
            throws SQLException {
        String select = "SELECT id, src_record_id, src_patient_id, diag_code, diag_name,"
                + " diag_type_name, diag_type_code, diag_kind_name, diag_level, diag_time,"
                + " src_status"
                + " FROM " + db + "." + STG_TABLE
                + " WHERE load_batch = ? AND id > ? ORDER BY id";
        // 分页必须区分方言：DM8 不支持 LIMIT
        String sql = mysqlDialect
                ? select + " LIMIT " + CHUNK_SIZE
                : "SELECT * FROM (" + select + ") WHERE ROWNUM <= " + CHUNK_SIZE;

        List<SourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            ps.setLong(2, cursor);
            ps.setFetchSize(CHUNK_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new SourceRow(rs.getLong("id"), rs.getString("src_record_id"),
                            rs.getString("src_patient_id"), rs.getString("diag_code"),
                            rs.getString("diag_name"), rs.getString("diag_type_name"),
                            rs.getString("diag_type_code"), rs.getString("diag_kind_name"),
                            rs.getString("diag_level"), instant(rs, "diag_time"),
                            rs.getString("src_status")));
                }
            }
        }
        return rows;
    }

    /** 用新连接写一批；块内一个事务，失败整块回滚后以同批号重跑 */
    private void insertChunkFresh(FactDiagnosisMapper mapper, List<SourceRow> rows, Tally tally)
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

    /**
     * 写入一块。
     *
     * <p><b>【REPLACE INTO 而不是 INSERT INTO】</b>主键只含业务键
     * （{@code (encounter_id, src_record_id)}），同业务键重复写入会撞主键。
     * REPLACE = 删同键旧行再插入，满足幂等；全部列显式给值，不会抹成 NULL。
     *
     * <p><b>【列必须与占位符逐个数对齐】</b>本项目出过「插一列不报错，
     * 之后每个值整体错一位」的事故，故此处下标写在 {@link #bind} 里，
     * 列清单由 {@link #INSERT_COLUMNS} 单一来源生成，
     * 并由单测核对「列数 = 问号数 = 026 的列数」。
     */
    private void insertChunk(Connection c, FactDiagnosisMapper mapper, List<SourceRow> rows,
                             Tally tally) throws SQLException {
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < INSERT_COLUMNS.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append('?');
        }
        String sql = "REPLACE INTO " + db + "." + FACT_TABLE
                + " (" + String.join(", ", INSERT_COLUMNS) + ")"
                + " VALUES (" + placeholders + ")";
        Instant loadedAt = Instant.now();

        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int pending = 0;
            for (SourceRow source : rows) {
                FactDiagnosisMapper.Outcome outcome = mapper.map(source.toStgRow(), loadedAt);
                switch (outcome.status()) {
                    case ACCEPTED -> {
                        bind(ps, outcome.fact());
                        ps.addBatch();
                        pending++;
                        tally.loaded++;
                    }
                    case FILTERED -> {
                        // 本表当前没有 FILTERED 场景（无时间窗、无白名单）。
                        // 保留分支是为了将来若出现「主动不收」时不会静默变成
                        // 「去向不明」——对账等式会立刻不平衡。
                        tally.filtered++;
                        tally.note("过滤", outcome.reason());
                    }
                    case QUARANTINED -> {
                        tally.quarantined++;
                        tally.note("隔离", outcome.reason());
                    }
                }
            }
            if (pending > 0) {
                ps.executeBatch();
            }
        }
    }

    /**
     * 绑定一行。下标与 {@link #INSERT_COLUMNS} 一一对应：
     * <pre>
     *   1 encounter_id      2 patient_id        3 stay_id（可空）
     *   4 diag_code         5 diag_name         6 diag_type_name
     *   7 diag_type_code    8 diag_kind_name    9 diag_level
     *  10 diag_time（可空） 11 is_primary       12 is_primary_final
     *  13 src_status       14 del_flag         15 src_record_id
     *  16 load_batch       17 create_time
     * </pre>
     */
    private static void bind(PreparedStatement ps, FactDiagnosisMapper.FactRow row)
            throws SQLException {
        ps.setLong(1, row.encounterId());
        ps.setLong(2, row.patientId());
        // stay_id 允许 NULL：本表只在解析到停留时才会入仓（解析不到即隔离），
        // 故正常恒有值；仍按可空绑定，避免将来放宽归属规则时静默写 0
        if (row.stayId() == null) {
            ps.setNull(3, Types.BIGINT);
        } else {
            ps.setLong(3, row.stayId());
        }
        ps.setString(4, row.diagCode());
        ps.setString(5, row.diagName());
        ps.setString(6, row.diagTypeName());
        ps.setString(7, row.diagTypeCode());
        ps.setString(8, row.diagKindName());
        ps.setString(9, row.diagLevel());
        if (row.diagTime() == null) {
            ps.setNull(10, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(10, Timestamp.from(row.diagTime()));
        }
        ps.setString(11, row.isPrimary());
        ps.setString(12, row.isPrimaryFinal());
        ps.setString(13, row.srcStatus());
        ps.setString(14, row.delFlag());
        ps.setString(15, row.srcRecordId());
        ps.setString(16, row.loadBatch());
        if (row.createTime() == null) {
            ps.setNull(17, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(17, Timestamp.from(row.createTime()));
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    /**
     * {@code is_primary_final} 的候选：一条 {@code diag_type_name='主要诊断'} 的源行。
     *
     * @param encounterId 已解析出的住院代理键
     * @param srcRecordId 源主键，作为排序末位与 winner 标识
     * @param diagTime    诊断时间；可空（空值排序时视为最旧）
     * @param sortNo      源 {@code sort_no}；可空
     */
    record PrimaryCandidate(long encounterId, String srcRecordId, Instant diagTime,
                            Integer sortNo) {
    }

    /** 一行 STG 诊断（带上自增 id 供游标分页） */
    private record SourceRow(long id, String srcRecordId, String srcPatientId, String diagCode,
                             String diagName, String diagTypeName, String diagTypeCode,
                             String diagKindName, String diagLevel, Instant diagTime,
                             String srcStatus) {
        FactDiagnosisMapper.SourceRow toStgRow() {
            return new FactDiagnosisMapper.SourceRow(srcRecordId, srcPatientId, diagCode,
                    diagName, diagTypeName, diagTypeCode, diagKindName, diagLevel, diagTime,
                    srcStatus);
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

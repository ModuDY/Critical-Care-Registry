package com.ccr.core;

import com.ccr.etl.Reconciliation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import javax.sql.DataSource;

/**
 * 把 {@code stg_patient_info} 落成 CORE 三层维表（任务 T2.3 / T2.4 落库段）。
 *
 * <p><b>为什么分层判断放在 Java 而不写成 INSERT ... SELECT：</b>
 * 「哪一列是患者、哪一列是住院」这件事两院实测结论相反（见 {@link SrcStay}）。
 * 写成 SQL 就等于把这条规则复制到两套方言脚本里，而它的失效方式是
 * 「行数看着正常、统计口径全错」——最难发现的那一类。
 * 放在 Java 里由 {@link CoreDimPlanner} 统一判断，两种方言共用一份逻辑，
 * 而且能脱离数据库单测。
 *
 * <p><b>幂等靠「已存在则跳过」，不用 MERGE / ON DUPLICATE KEY：</b>
 * 这两种写法方言不同，要各写一份，而只要有一份漏了某个唯一键就会写出重复行。
 * 维表规模是六千级，把已存在的键一次性读进内存再过滤，代价可忽略，
 * 而且两侧行为完全一致。
 *
 * <p><b>写入顺序 patient → encounter → stay：</b>后一层要用前一层的代理键。
 * 每层插完立刻回读 key→id 映射，因为 DM 的 IDENTITY 不支持显式赋值
 * （实测 {@code -2723}），无法在插入时就拿到 id。
 */
public class CoreDimLoader {

    private static final Logger log = LoggerFactory.getLogger(CoreDimLoader.class);

    /**
     * {@code dim_stay} 实际写入的列，<b>唯一来源</b>。
     *
     * <p><b>为什么把它抽成常量而不是留在 INSERT 字符串里：</b>这张表还有
     * {@code is_planned} / {@code is_readmit_48h} / {@code admission_source} 三列，
     * 建表脚本给了 {@code DEFAULT '0'} 或允许 NULL，而装载器<b>从来没写过它们</b>。
     * 于是「全部非计划入科」「48 小时零再入」这类结论其实是 DDL 默认值的回声，
     * 报表上却长得像队列特征。
     *
     * <p>把列清单变成常量之后，{@code DimStayColumnAlignmentTest} 能机械比对
     * 「Table 1 里每个 {@code s.xxx} 是否真在这张清单里」——这类错误只有在
     * 建表默认值与查询列名不一致时才出现，靠人工审查很难守住。
     *
     * <p>{@code del_flag} 在 VALUES 里写死 {@code '0'}，故占位符不是简单的「全是 ?」，
     * 见 {@link #stayInsertPlaceholders()}。
     */
    static final java.util.List<String> STAY_INSERT_COLUMNS = java.util.List.of(
            "patient_id", "encounter_id", "ward_code", "ward_name",
            "in_depart_time", "out_depart_time", "los_hours",
            "outcome", "is_finalized", "src_stay_id",
            "del_flag", "create_time", "update_time");

    /** 与 {@link #STAY_INSERT_COLUMNS} 一一对应的占位符；{@code del_flag} 是常量 '0' */
    static String stayInsertPlaceholders() {
        StringBuilder sb = new StringBuilder();
        for (String col : STAY_INSERT_COLUMNS) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("del_flag".equals(col) ? "'0'" : "?");
        }
        return sb.toString();
    }

    private final Supplier<DataSource> researchProvider;
    private final String db;
    private final HmacHasher hasher;

    public CoreDimLoader(Supplier<DataSource> researchProvider, String db, HmacHasher hasher) {
        this.researchProvider = researchProvider;
        this.db = db;
        this.hasher = hasher;
    }

    /**
     * 执行一次加载。
     *
     * @param loadBatch 批次标识，写入 map_* 与审计列
     * @return 对账结果（源有效数 = 入仓停留数 + 明确隔离数）
     */
    public Reconciliation load(String loadBatch) throws SQLException {
        List<CoreDimPlanner.StgRow> rows;
        try (Connection c = researchProvider.get().getConnection()) {
            rows = readStg(c, loadBatch);
        }
        if (rows.isEmpty()) {
            // 空批次不报错，但也不能算「对账通过」——没有源数据就没法证明任何事
            log.warn("stg_patient_info 在批次 {} 无数据，跳过维表加载", loadBatch);
            return new Reconciliation("etl_core_dims", loadBatch, 0, 0, 0, 0,
                    List.of("源批次为空"));
        }

        CoreDimPlanner.Plan plan = CoreDimPlanner.plan(rows);

        try (Connection c = researchProvider.get().getConnection()) {
            c.setAutoCommit(false);
            try {
                Map<String, Long> patientIds = writePatients(c, plan);
                Map<String, Long> encounterIds = writeEncounters(c, plan, patientIds);
                int staysWritten = writeStays(c, plan, patientIds, encounterIds);
                writeMapPatient(c, plan, loadBatch);
                writeMapEncounter(c, plan, patientIds, loadBatch);
                writeMapStay(c, plan, patientIds, encounterIds, loadBatch);
                c.commit();

                Reconciliation rec = new Reconciliation("etl_core_dims", loadBatch,
                        plan.sourceRows(), staysWritten, 0, plan.excluded().size(),
                        summarize(plan));
                if (rec.balanced()) {
                    log.info("CORE 维表加载完成：{}", rec.describeImbalance());
                } else {
                    log.error(rec.describeImbalance());
                }
                return rec;
            } catch (SQLException e) {
                // 回滚不能覆盖主因（连接断掉时回滚也会失败），详见 SafeRollback
                SafeRollback.attempt(c, e);
                throw e;
            }
        }
    }

    /** 读取 STG 本批数据。字符串 → 时间/整数的转换在这里做，规划器只处理强类型 */
    private List<CoreDimPlanner.StgRow> readStg(Connection c, String loadBatch) throws SQLException {
        String sql = "SELECT src_record_id, in_hospital_no, in_hospital_serial_no,"
                + " in_hospital_his_no, gender, age, age_unit, birth_time,"
                + " ward_code, ward_name, in_hospital_time, out_hospital_time,"
                + " in_depart_time, out_depart_time, out_vest_type"
                + " FROM " + db + ".stg_patient_info WHERE load_batch = ?"
                + " ORDER BY src_record_id";
        List<CoreDimPlanner.StgRow> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, loadBatch);
            ps.setFetchSize(2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new CoreDimPlanner.StgRow(
                            rs.getString("src_record_id"),
                            rs.getString("in_hospital_no"),
                            rs.getString("in_hospital_serial_no"),
                            rs.getString("in_hospital_his_no"),
                            rs.getString("gender"),
                            rs.getString("age"),
                            rs.getString("age_unit"),
                            instant(rs, "birth_time"),
                            rs.getString("ward_code"),
                            rs.getString("ward_name"),
                            instant(rs, "in_hospital_time"),
                            instant(rs, "out_hospital_time"),
                            instant(rs, "in_depart_time"),
                            instant(rs, "out_depart_time"),
                            rs.getString("out_vest_type")));
                }
            }
        }
        return out;
    }

    // 三层写入：患者 → 住院 → 停留，上层未落库前下层拿不到代理键
    private Map<String, Long> writePatients(Connection c, CoreDimPlanner.Plan plan)
            throws SQLException {
        Map<String, Long> existing = readExisting(c,
                "SELECT patient_hash, id FROM " + db + ".dim_patient", "dim_patient");

        String insert = "INSERT INTO " + db + ".dim_patient"
                + " (patient_hash, gender, birth_year, is_deceased,"
                + "  del_flag, create_time, update_time) VALUES (?, ?, ?, ?, '0', ?, ?)";
        Timestamp now = Timestamp.from(Instant.now());
        List<String> newHashes = new ArrayList<>();

        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (CoreDimPlanner.PatientRow p : plan.patients()) {
                String hash = hasher.hash("patient", p.patientKey());
                if (existing.containsKey(hash)) {
                    continue;
                }
                ps.setString(1, hash);
                ps.setString(2, p.gender());
                if (p.birthYear() == null) {
                    ps.setNull(3, java.sql.Types.SMALLINT);
                } else {
                    ps.setInt(3, p.birthYear());
                }
                ps.setString(4, p.deceased() ? "1" : "0");
                ps.setTimestamp(5, now);
                ps.setTimestamp(6, now);
                ps.addBatch();
                newHashes.add(hash);
            }
            if (!newHashes.isEmpty()) {
                ps.executeBatch();
            }
        }
        if (newHashes.isEmpty()) {
            log.info("dim_patient 无新增（本批 {} 个患者均已存在）", plan.patients().size());
            return existing;
        }
        // 回读代理键：DM 的 IDENTITY 不允许显式赋值，只能插完再查
        Map<String, Long> all = readExisting(c,
                "SELECT patient_hash, id FROM " + db + ".dim_patient", "dim_patient");
        log.info("dim_patient 新增 {} 行，库内共 {} 行", newHashes.size(), all.size());
        return all;
    }

    private Map<String, Long> writeEncounters(Connection c, CoreDimPlanner.Plan plan,
                                              Map<String, Long> patientIds)
            throws SQLException {
        Map<String, Long> existing = readExisting(c,
                "SELECT patient_id, in_hospital_serial_no, id FROM " + db + ".dim_encounter",
                "dim_encounter");

        String insert = "INSERT INTO " + db + ".dim_encounter"
                + " (patient_id, in_hospital_no, in_hospital_serial_no,"
                + "  admit_time, discharge_time, del_flag, create_time, update_time)"
                + " VALUES (?, ?, ?, ?, ?, '0', ?, ?)";
        Timestamp now = Timestamp.from(Instant.now());
        int added = 0;

        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (CoreDimPlanner.EncounterRow e : plan.encounters()) {
                Long pid = patientIds.get(hasher.hash("patient", e.patientKey()));
                if (pid == null) {
                    // 患者层跳过时不可能缺；缺了就说明三层之间的键对不上，必须显式暴露
                    throw new SQLException("住院行找不到对应患者: " + e.patientKey()
                            + "，dim_patient 与 dim_encounter 的键不一致");
                }
                String key = pid + "\u0000" + e.serialNo();
                if (existing.containsKey(key)) {
                    continue;
                }
                ps.setLong(1, pid);
                ps.setString(2, e.hospitalNo());
                ps.setString(3, e.serialNo());
                ps.setTimestamp(4, ts(e.admitTime()));
                ps.setTimestamp(5, ts(e.dischargeTime()));
                ps.setTimestamp(6, now);
                ps.setTimestamp(7, now);
                ps.addBatch();
                added++;
            }
            if (added > 0) {
                ps.executeBatch();
            }
        }
        if (added == 0) {
            return existing;
        }
        Map<String, Long> all = readExisting(c,
                "SELECT patient_id, in_hospital_serial_no, id FROM " + db + ".dim_encounter",
                "dim_encounter");
        log.info("dim_encounter 新增 {} 行，库内共 {} 行", added, all.size());
        return all;
    }

    private int writeStays(Connection c, CoreDimPlanner.Plan plan,
                           Map<String, Long> patientIds, Map<String, Long> encounterIds)
            throws SQLException {
        Set<String> existing = readExistingKeys(c,
                "SELECT src_stay_id FROM " + db + ".dim_stay");

        String insert = "INSERT INTO " + db + ".dim_stay"
                + " (" + String.join(", ", STAY_INSERT_COLUMNS) + ")"
                + " VALUES (" + stayInsertPlaceholders() + ")";
        Timestamp now = Timestamp.from(Instant.now());
        int added = 0;

        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (CoreDimPlanner.StayRow s : plan.stays()) {
                if (existing.contains(s.srcStayId())) {
                    continue;
                }
                Long pid = patientIds.get(hasher.hash("patient", s.patientKey()));
                Long eid = encounterIds.get(pid + "\u0000" + s.serialNo());
                if (pid == null || eid == null) {
                    throw new SQLException("停留 " + s.srcStayId()
                            + " 找不到对应的患者或住院行，三层键不一致");
                }
                DimStayRow d = s.stay();
                ps.setLong(1, pid);
                ps.setLong(2, eid);
                ps.setString(3, s.wardCode());
                ps.setString(4, s.wardName());
                ps.setTimestamp(5, ts(d.inDepartTime()));
                ps.setTimestamp(6, ts(d.outDepartTime()));
                ps.setBigDecimal(7, d.losHours());
                ps.setString(8, d.outcome().code());
                ps.setString(9, d.finalized() ? "1" : "0");
                ps.setString(10, s.srcStayId());
                ps.setTimestamp(11, now);
                ps.setTimestamp(12, now);
                ps.addBatch();
                added++;
            }
            if (added > 0) {
                ps.executeBatch();
            }
        }
        log.info("dim_stay 新增 {} 行（本批计划 {} 行，其余为已存在）", added, plan.stays().size());
        // 返回「本批应入仓的行数」而不是 added：对账检查的是「源行去向」，
        // 不是「本次新增」。重跑时 added=0 但 N 行都已在库，
        // 若返回 0 会让对账显示「N 行去向不明」——那是假告警，
        // 会把人引向排查一个根本不存在的丢数据问题。
        // 真正的失败（插入报错）会走异常路径回滚，不会到达这里。
        return plan.stays().size();
    }

    /**
     * 写患者标识映射。
     * <p>
     * <b>为什么必须写这张表：</b>{@code dim_patient} 只存 {@code patient_hash}，
     * 那是不可逆的 HMAC。不写 {@code map_patient}，原始注册号就彻底丢了——
     * 临床上要回查「这个哈希对应哪位患者」时无路可走，
     * 而这恰是科研库被质疑数据真实性时最需要的证据链。
     * <p>
     * 本层不对研究者开放（单库方案下靠授权排除 {@code map_*}），
     * 所以存原始键不违反脱敏红线：脱敏发生在「给研究者看的视图」，
     * 不是「把溯源能力删掉」。
     */
    private void writeMapPatient(Connection c, CoreDimPlanner.Plan plan, String loadBatch)
            throws SQLException {
        Set<String> existing = readExistingKeys(c,
                "SELECT src_patient_key FROM " + db + ".map_patient");

        String insert = "INSERT INTO " + db + ".map_patient"
                + " (src_patient_key, src_hash, match_status, load_batch,"
                + "  del_flag, create_time, update_time)"
                + " VALUES (?, ?, 'matched', ?, '0', ?, ?)";
        Timestamp now = Timestamp.from(Instant.now());
        int added = 0;

        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (CoreDimPlanner.PatientRow p : plan.patients()) {
                if (existing.contains(p.patientKey())) {
                    continue;
                }
                ps.setString(1, p.patientKey());
                ps.setString(2, hasher.hash("patient", p.patientKey()));
                ps.setString(3, loadBatch);
                ps.setTimestamp(4, now);
                ps.setTimestamp(5, now);
                ps.addBatch();
                added++;
            }
            if (added > 0) {
                ps.executeBatch();
            }
        }
        log.info("map_patient 新增 {} 行（原始注册号与哈希的对应关系）", added);
    }

    /**
     * 写住院标识映射。
     * <p>
     * 唯一键是 {@code (patient_id, in_hospital_serial_no)}，与 {@code dim_encounter} 一致。
     * 若两层用不同的键，{@code dim_stay.encounter_id} 会指向错的住院——
     * 而且是「行数对得上、归属错」这种最难看出来的错。
     */
    private void writeMapEncounter(Connection c, CoreDimPlanner.Plan plan,
                                   Map<String, Long> patientIds, String loadBatch)
            throws SQLException {
        Map<String, Long> existing = readExisting(c,
                "SELECT patient_id, in_hospital_serial_no, id FROM " + db + ".map_encounter",
                "map_encounter");

        String insert = "INSERT INTO " + db + ".map_encounter"
                + " (patient_id, in_hospital_no, in_hospital_serial_no, serial_format,"
                + "  match_status, load_batch, del_flag, create_time, update_time)"
                + " VALUES (?, ?, ?, ?, 'matched', ?, '0', ?, ?)";
        Timestamp now = Timestamp.from(Instant.now());
        int added = 0;

        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (CoreDimPlanner.EncounterRow e : plan.encounters()) {
                Long pid = patientIds.get(hasher.hash("patient", e.patientKey()));
                if (pid == null) {
                    continue;
                }
                String key = pid + "\u0000" + e.serialNo();
                if (existing.containsKey(key)) {
                    continue;
                }
                ps.setLong(1, pid);
                ps.setString(2, e.hospitalNo());
                ps.setString(3, e.serialNo());
                ps.setString(4, serialFormat(e.serialNo()));
                ps.setString(5, loadBatch);
                ps.setTimestamp(6, now);
                ps.setTimestamp(7, now);
                ps.addBatch();
                added++;
            }
            if (added > 0) {
                ps.executeBatch();
            }
        }
        log.info("map_encounter 新增 {} 行", added);
    }

    /**
     * 住院流水号的格式（方案 §1.4 结论四：A 院一半 UUID 一半纯数字）。
     * <p>
     * 记格式不是为了好看：同一患者的两次住院若分别是两种格式，
     * 说明它们来自不同年代的编码体系。对账时要能一眼列出这类患者，
     * 而不是等跨库关联失败才发现。
     */
    static String serialFormat(String serial) {
        if (serial == null || serial.isBlank()) {
            return "empty";
        }
        String s = serial.trim();
        if (s.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}"
                + "-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            return "uuid";
        }
        if (s.matches("\\d+")) {
            return "numeric";
        }
        return "other";
    }

    /**
     * 写停留映射：含被排除的停留。
     * <p>
     * <b>被排除的也必须写：</b>方案 §4.7 要求未匹配/一对多「留痕但不进事实」。
     * 只写进入的，被排除的那部分就从库里彻底消失，
     * 下次有人问「为什么这条停留不在」时无据可查。
     */
    private void writeMapStay(Connection c, CoreDimPlanner.Plan plan,
                              Map<String, Long> patientIds, Map<String, Long> encounterIds,
                              String loadBatch) throws SQLException {
        Set<String> existing = readExistingKeys(c,
                "SELECT src_stay_id FROM " + db + ".map_stay");

        String insert = "INSERT INTO " + db + ".map_stay"
                + " (encounter_id, patient_id, src_stay_id, match_status, match_detail,"
                + "  load_batch, del_flag, create_time, update_time)"
                + " VALUES (?, ?, ?, ?, ?, ?, '0', ?, ?)";
        Timestamp now = Timestamp.from(Instant.now());
        int added = 0;

        try (PreparedStatement ps = c.prepareStatement(insert)) {
            for (CoreDimPlanner.StayRow s : plan.stays()) {
                if (existing.contains(s.srcStayId())) {
                    continue;
                }
                Long pid = patientIds.get(hasher.hash("patient", s.patientKey()));
                Long eid = encounterIds.get(pid + "\u0000" + s.serialNo());
                ps.setObject(1, eid, java.sql.Types.BIGINT);
                ps.setObject(2, pid, java.sql.Types.BIGINT);
                ps.setString(3, s.srcStayId());
                ps.setString(4, MatchStatus.MATCHED.code());
                ps.setString(5, "患者与住院唯一确定");
                ps.setString(6, loadBatch);
                ps.setTimestamp(7, now);
                ps.setTimestamp(8, now);
                ps.addBatch();
                added++;
            }
            for (CoreDimPlanner.Excluded ex : plan.excluded()) {
                if (existing.contains(ex.srcStayId())) {
                    continue;
                }
                ps.setNull(1, java.sql.Types.BIGINT);
                ps.setNull(2, java.sql.Types.BIGINT);
                ps.setString(3, ex.srcStayId());
                ps.setString(4, ex.status().code());
                ps.setString(5, truncate(ex.reason(), 255));
                ps.setString(6, loadBatch);
                ps.setTimestamp(7, now);
                ps.setTimestamp(8, now);
                ps.addBatch();
                added++;
            }
            if (added > 0) {
                ps.executeBatch();
            }
        }
        log.info("map_stay 新增 {} 行（其中排除 {} 行，已留痕待人工核查）",
                added, plan.excluded().size());
    }

    /**
     * 读「已存在」的键 → 代理键映射。
     * <p>
     * 两张维表的唯一键结构不同，靠 {@code table} 参数区分：
     * <ul>
     *   <li>{@code dim_patient} —— 单列 {@code patient_hash}</li>
     *   <li>{@code dim_encounter} —— {@code (patient_id, in_hospital_serial_no)}</li>
     * </ul>
     * 用表名而不是布尔标志，是为了让调用处读起来就是「我在读哪张表」。
     */
    private Map<String, Long> readExisting(Connection c, String sql, String table)
            throws SQLException {
        Map<String, Long> map = new HashMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            boolean composite = !"dim_patient".equals(table);
            while (rs.next()) {
                long id = rs.getLong("id");
                String key;
                if (composite) {
                    key = rs.getLong("patient_id") + "\u0000" + rs.getString("in_hospital_serial_no");
                } else {
                    key = rs.getString("patient_hash");
                }
                map.put(key, id);
            }
        }
        return map;
    }

    /** 读单列键集合（dim_stay / map_stay 的 src_stay_id） */
    private Set<String> readExistingKeys(Connection c, String sql) throws SQLException {
        Set<String> set = new LinkedHashSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                set.add(rs.getString(1));
            }
        }
        return set;
    }

    private static List<String> summarize(CoreDimPlanner.Plan plan) {
        List<String> reasons = new ArrayList<>();
        reasons.add("患者 " + plan.patients().size()
                + "，住院 " + plan.encounters().size()
                + "，停留 " + plan.stays().size());
        long ambiguous = plan.excluded().stream()
                .filter(e -> e.status() == MatchStatus.AMBIGUOUS).count();
        if (ambiguous > 0) {
            reasons.add("含 " + ambiguous + " 条源数据冲突（同住院号挂多患者），已隔离");
        }
        long noDepart = plan.excluded().stream()
                .filter(e -> e.reason() != null && e.reason().contains("in_depart_time")).count();
        if (noDepart > 0) {
            reasons.add("含 " + noDepart + " 条缺入科时间，已隔离");
        }
        return reasons;
    }

    /** 读时间列：两种驱动都可能给出 null，统一转 Instant */
    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}

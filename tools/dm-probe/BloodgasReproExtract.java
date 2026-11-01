import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;

/**
 * 血气「抽取 + 装载」回归：在探针批次上重建 6 万行 STG，再跑改造后的装载器。
 *
 * <p><b>为什么需要重建：</b>原 {@code prod-20261101} 的 6 万行 STG 已被并行清理任务删除
 * （复核时整表 0 行），事实表 9,474 行仍在。想验证「面板改为按角色解析」是否改变
 * 取数口径，只能在探针批次上重放同一段抽取。
 *
 * <p>源库只读；目标只写探针批次 {@code probe-bg-repro}，结束即清理，
 * 不触碰生产批次 {@code prod-20261101}。
 *
 * <p>基线（改造前实测，见 {@code bloodgas-e2e.txt}）：
 * 60,000 行 → 入仓 9,474 / 过滤 47,295 / 隔离 3,231。
 */
public class BloodgasReproExtract {

    private static final int EXTRACT_LIMIT = 60_000;
    private static final String SRC_DB = "zing_icu_db_prod";
    private static final String TGT_DB = "zing_ccr_db_prod";
    private static final String PROBE_BATCH = "probe-bg-repro";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("bloodgas-repro.txt"), StandardCharsets.UTF_8)) {

            long extracted = extract(out);
            out.println("########## 探针批次重建 STG = " + extracted + " 行");

            com.ccr.core.FactBloodgasLoader loader = new com.ccr.core.FactBloodgasLoader(
                    () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                            DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                    TGT_DB, true);
            com.ccr.etl.Reconciliation rec = loader.load(PROBE_BATCH);

            out.println();
            out.println("########## 装载对账（改造后）");
            out.println("  源有效行 = " + rec.sourceValidCount());
            out.println("  入仓 = " + rec.loadedCount());
            out.println("  过滤 = " + rec.filteredCount());
            out.println("  隔离 = " + rec.quarantinedCount());
            out.println("  平衡 = " + rec.balanced());
            out.println("  说明 = " + rec.describeImbalance());
            out.println();
            out.println("########## 原因明细");
            rec.reasons().forEach(r -> out.println("  " + r));

            out.println();
            out.println("########## 面板解析结果（改造后新增能力）");
            dumpResolution(out);

            boolean same = rec.sourceValidCount() == 60_000 && rec.loadedCount() == 9_474
                    && rec.filteredCount() == 47_295 && rec.quarantinedCount() == 3_231;
            out.println();
            out.println("与改造前基线一致 = " + same
                    + "（期望 60000 / 9474 / 47295 / 3231）");

            com.ccr.etl.Reconciliation again = loader.load(PROBE_BATCH);
            out.println("幂等重跑：入仓 = " + again.loadedCount() + "，过滤 = "
                    + again.filteredCount() + "，隔离 = " + again.quarantinedCount()
                    + "，平衡 = " + again.balanced());

            long cleaned = clean(out);
            out.println("清理探针批次：共删除 " + cleaned + " 行");
            out.println("清理后探针事实行数 = " + count(TGT_DB + ".fact_bloodgas"));
            out.println("清理后探针 STG 行数 = " + count(TGT_DB + ".stg_abs_record_item"));
            out.println("生产批次事实行数（应保持 9474） = "
                    + countWhere(TGT_DB + ".fact_bloodgas", "prod-20261101"));
        }
        System.out.println("已写入 bloodgas-repro.txt");
    }

    private static long extract(PrintWriter out) throws Exception {
        String insert = "INSERT INTO " + TGT_DB + ".stg_abs_record_item"
                + " (src_record_id, src_abs_record_id, src_patient_id, abs_patient_count,"
                + "  sample_time, record_no, depart_code, item_code, item_name, item_value,"
                + "  item_unit, src_del_flag, src_del_time, load_batch, del_flag)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'0')";
        // 与 StgMappings.abs() 同一份 JOIN：聚合子查询带出患者与跨患者计数
        String select = "SELECT s.id, s.record_id, p.patient_id, p.patient_count,"
                + " p.simple_time, p.record_no, s.depart_code, s.item_code, s.item_name,"
                + " s.item_value, s.item_unit, s.del_flag, s.del_time"
                + " FROM " + SRC_DB + ".patient_abs_record_item s"
                + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                + "             MAX(patient_id) AS patient_id,"
                + "             COUNT(DISTINCT patient_id) AS patient_count"
                + "       FROM " + SRC_DB + ".patient_abs_record"
                + "       WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE s.del_flag = 0"
                + " LIMIT " + EXTRACT_LIMIT;

        long n = 0;
        try (Connection src = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            try (Connection tgt = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                try (Statement st = tgt.createStatement()) {
                    st.executeUpdate("DELETE FROM " + TGT_DB + ".stg_abs_record_item"
                            + " WHERE load_batch = '" + PROBE_BATCH + "'");
                }
                try (PreparedStatement ps = tgt.prepareStatement(insert);
                     Statement st = src.createStatement()) {
                    st.setQueryTimeout(180);
                    try (ResultSet rs = st.executeQuery(select)) {
                        int pending = 0;
                        while (rs.next()) {
                            n++;
                            ps.setString(1, rs.getString(1));
                            ps.setString(2, rs.getString(2));
                            ps.setString(3, rs.getString(3));
                            ps.setInt(4, rs.getInt(4));
                            setTs(ps, 5, rs, 5);
                            ps.setString(6, rs.getString(6));
                            ps.setString(7, rs.getString(7));
                            ps.setString(8, rs.getString(8));
                            ps.setString(9, rs.getString(9));
                            ps.setString(10, rs.getString(10));
                            ps.setString(11, rs.getString(11));
                            ps.setString(12, rs.getString(12));
                            setTs(ps, 13, rs, 13);
                            ps.setString(14, PROBE_BATCH);
                            ps.addBatch();
                            pending++;
                            if (pending >= 5_000) {
                                ps.executeBatch();
                                pending = 0;
                            }
                        }
                        if (pending > 0) {
                            ps.executeBatch();
                        }
                    }
                }
            }
        }
        return n;
    }

    /** 打印改造后的面板解析结果，证明两院编码差异已被正确处理。 */
    private static void dumpResolution(PrintWriter out) throws Exception {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT item_code, item_name, id FROM " + TGT_DB
                     + ".dim_item WHERE source_module = 'abs' AND del_flag = '0'")) {
            java.util.List<com.ccr.core.BloodgasItemResolver.ItemRef> refs =
                    new java.util.ArrayList<>();
            while (rs.next()) {
                String code = rs.getString(1);
                if (code == null || code.isBlank()) {
                    continue;
                }
                refs.add(new com.ccr.core.BloodgasItemResolver.ItemRef(code.trim(),
                        rs.getString(2), rs.getLong(3)));
            }
            com.ccr.core.BloodgasItemResolver.Resolution r =
                    com.ccr.core.BloodgasItemResolver.resolve(refs);
            out.println("  角色→编码 = " + r.codeByRole());
            out.println("  是否齐备 = " + r.complete() + "，FiO2 可用 = " + r.fio2Available());
            r.notes().forEach(note -> out.println("  说明：" + note));
        }
    }

    private static void setTs(PreparedStatement ps, int idx, ResultSet rs, int rsIdx)
            throws Exception {
        Timestamp t = rs.getTimestamp(rsIdx);
        if (t == null) {
            ps.setNull(idx, java.sql.Types.TIMESTAMP);
        } else {
            ps.setTimestamp(idx, t);
        }
    }

    private static long clean(PrintWriter out) throws Exception {
        long removed = 0;
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            for (String table : new String[] {"fact_bloodgas", "stg_abs_record_item"}) {
                while (true) {
                    int n;
                    try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + TGT_DB + "."
                            + table + " WHERE load_batch = ? LIMIT 20000")) {
                        ps.setString(1, PROBE_BATCH);
                        n = ps.executeUpdate();
                    }
                    removed += n;
                    if (n < 20000) {
                        break;
                    }
                }
            }
        }
        return removed;
    }

    private static long count(String table) throws Exception {
        return countWhere(table, PROBE_BATCH);
    }

    private static long countWhere(String table, String batch) throws Exception {
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TGT_DB + "." + table
                     + " WHERE load_batch = '" + batch + "'")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}

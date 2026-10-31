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
 * 血气链路真机端到端：源库 → stg_abs_record_item → fact_bloodgas。
 *
 * <p>走完整链路而非只测装载，原因有三件只有真机能验证：
 * <ol>
 *   <li>JOIN 子查询里 {@code COUNT(DISTINCT patient_id)} 能否被引擎正确下推；</li>
 *   <li>{@code abs_patient_count>1} 的 480 条明细是否真的被隔离；</li>
 *   <li>对账等式在「面板 14 项只收 3 项」这种部分取数下是否仍闭合。</li>
 * </ol>
 */
public class BloodgasLoadE2E {

    private static final int EXTRACT_LIMIT = 60_000;
    private static final String BATCH = "e2e-bg-20261101";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(new File("bloodgas-e2e.txt"), StandardCharsets.UTF_8)) {
            try (Connection src = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

                // 1) 同步血气字典（只补三项，不全量：全量会让本批统计口径变复杂）
                syncItems(src, out);

                // 2) 抽取：复用与 StgMappings.abs() 相同的 JOIN 形态
                long extracted = extract(src, out);

                // 3) 装载
                try (Connection tgt = DriverManager.getConnection(
                        DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                    com.ccr.core.FactBloodgasLoader loader = new com.ccr.core.FactBloodgasLoader(
                            () -> new org.springframework.jdbc.datasource.DriverManagerDataSource(
                                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd()),
                            "zing_ccr_db_prod", true);
                    com.ccr.etl.Reconciliation rec = loader.load(BATCH);

                    out.println();
                    out.println("########## 装载对账");
                    out.println("  源有效行 = " + rec.sourceValidCount());
                    out.println("  入仓 = " + rec.loadedCount());
                    out.println("  过滤 = " + rec.filteredCount());
                    out.println("  隔离 = " + rec.quarantinedCount());
                    out.println("  平衡 = " + rec.balanced() + "  （" + rec.describeImbalance() + "）");
                    out.println();
                    out.println("########## 过滤/隔离原因");
                    rec.reasons().forEach(r -> out.println("  " + r));

                    out.println();
                    out.println("########## fact_bloodgas 回读");
                    readBack(tgt, out);

                    out.printf("%n抽取 %d 行 → 入仓 %d / 过滤 %d / 隔离 %d%n",
                            extracted, rec.loadedCount(), rec.filteredCount(),
                            rec.quarantinedCount());
                }
            }
        }
        System.out.println("done");
    }

    /** 只补血气三项到 dim_item，模拟 etl_dim_abs_items 的效果但不全量。 */
    private static void syncItems(Connection c, PrintWriter out) throws Exception {
        String[] codes = {"502842", "11010272", "505845"};
        try (Statement st = c.createStatement()) {
            for (String code : codes) {
                st.executeUpdate("INSERT INTO zing_ccr_db_prod.dim_item"
                        + " (source_module, item_code, item_name, item_unit, is_number,"
                        + "  del_flag, create_time)"
                        + " SELECT 'abs', item_code, item_name, item_unit, '1', '0', NOW()"
                        + " FROM zing_icu_db_prod.config_abs_item"
                        + " WHERE item_code = '" + code + "'"
                        + "   AND NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.dim_item d"
                        + "                   WHERE d.source_module='abs' AND d.item_code='" + code + "')");
            }
        }
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT item_code, id FROM zing_ccr_db_prod.dim_item"
                     + " WHERE source_module='abs'")) {
            out.println("########## dim_item(abs)");
            while (rs.next()) {
                out.println("  " + rs.getString(1) + " -> id=" + rs.getLong(2));
            }
        }
    }

    private static long extract(Connection src, PrintWriter out) throws Exception {
        String insert = "INSERT INTO zing_ccr_db_prod.stg_abs_record_item"
                + " (src_record_id, src_abs_record_id, src_patient_id, abs_patient_count,"
                + "  sample_time, record_no, depart_code, item_code, item_name, item_value,"
                + "  item_unit, src_del_flag, src_del_time, load_batch, del_flag)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'0')";

        // 与 StgMappings.abs() 完全同一份 JOIN：聚合子查询带出患者与跨患者计数
        String select = "SELECT s.id, s.record_id, p.patient_id, p.patient_count,"
                + " p.simple_time, p.record_no, s.depart_code, s.item_code, s.item_name,"
                + " s.item_value, s.item_unit, s.del_flag, s.del_time"
                + " FROM zing_icu_db_prod.patient_abs_record_item s"
                + " JOIN (SELECT record_no, MAX(simple_time) AS simple_time,"
                + "             MAX(patient_id) AS patient_id,"
                + "             COUNT(DISTINCT patient_id) AS patient_count"
                + "       FROM zing_icu_db_prod.patient_abs_record"
                + "       WHERE del_flag = 0 GROUP BY record_no) p"
                + "   ON p.record_no = s.record_id"
                + " WHERE s.del_flag = 0"
                + " LIMIT " + EXTRACT_LIMIT;

        long n = 0;
        try (Connection tgt = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
            try (Statement st = tgt.createStatement()) {
                st.executeUpdate("DELETE FROM zing_ccr_db_prod.stg_abs_record_item"
                        + " WHERE load_batch = '" + BATCH + "'");
            }
            try (PreparedStatement ps = tgt.prepareStatement(insert);
                 Statement st = src.createStatement();
                 ResultSet rs = st.executeQuery(select)) {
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
                    ps.setString(14, BATCH);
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
        out.println();
        out.println("########## 抽取写入 stg_abs_record_item = " + n + " 行（限 " + EXTRACT_LIMIT + "）");
        return n;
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

    private static void readBack(Connection c, PrintWriter out) throws Exception {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT i.item_code, COUNT(*) AS n,"
                     + " MIN(f.item_value) AS minv, MAX(f.item_value) AS maxv,"
                     + " SUM(CASE WHEN f.item_value IS NULL THEN 1 ELSE 0 END) AS nullv,"
                     + " COUNT(DISTINCT f.stay_id) AS stays"
                     + " FROM zing_ccr_db_prod.fact_bloodgas f"
                     + " JOIN zing_ccr_db_prod.dim_item i ON i.id = f.item_id"
                     + " GROUP BY i.item_code ORDER BY i.item_code")) {
            while (rs.next()) {
                out.println(String.format("  %-10s %6d 行  范围[%s, %s]  值空=%d  停留数=%d",
                        rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), rs.getLong(6)));
            }
        }
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(DISTINCT stay_id) AS stays,"
                     + " COUNT(DISTINCT patient_id) AS patients,"
                     + " COUNT(DISTINCT encounter_id) AS encounters"
                     + " FROM zing_ccr_db_prod.fact_bloodgas")) {
            if (rs.next()) {
                out.println("  归属：停留=" + rs.getLong("stays")
                        + "，患者=" + rs.getLong("patients")
                        + "，住院=" + rs.getLong("encounters"));
            }
        }
    }
}

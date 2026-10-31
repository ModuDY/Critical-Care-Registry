import com.ccr.core.FactLabLoader;
import com.ccr.etl.Reconciliation;

import javax.sql.DataSource;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/**
 * 真实 ICU 白名单检验的小批验证：最多 200 行，调用生产 FactLabLoader 两次。
 * 仅使用独立 probe 批次，finally 清理该批 STG 与事实，不影响其他批次和 dim_item。
 */
public class FactLabLoadE2E {

    private static final String SOURCE = "zing_icu_db_prod";
    private static final String TARGET = "zing_ccr_db_prod";
    private static final String BATCH = "probe_fact_lab_" + System.currentTimeMillis() / 1000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String site = args.length == 0 ? "all" : args[0];
        if (!site.equals("all") && !site.equals("mariadb") && !site.equals("dm")) {
            throw new IllegalArgumentException("site 仅支持 all / mariadb / dm");
        }
        try (PrintWriter out = new PrintWriter(
                new File("fact-lab-load-e2e-" + site + ".txt"), StandardCharsets.UTF_8)) {
            out.println("batch=" + BATCH + ", maxRows=200, cleanup=batch-only");
            if (site.equals("all") || site.equals("mariadb")) {
                run(out, "MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
            }
            if (site.equals("all") || site.equals("dm")) {
                run(out, "DM8", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
            }
        }
        System.out.println("已写入 fact-lab-load-e2e-" + site + ".txt");
    }

    private static void run(PrintWriter out, String name, String url, String user, String pwd,
                            boolean mysql) throws Exception {
        DataSource ds = new SingleConnDataSource(url, user, pwd);
        out.println("[" + name + "]");
        Exception failure = null;
        try {
            int inserted = insertSample(ds, mysql);
            if (inserted <= 0) {
                throw new IllegalStateException(name + " 没有取得 ICU 白名单检验样本");
            }
            FactLabLoader loader = new FactLabLoader(() -> ds, TARGET, mysql);
            Reconciliation first = loader.load(BATCH);
            long firstRows = factCount(ds);
            Reconciliation second = loader.load(BATCH);
            long secondRows = factCount(ds);

            print(out, "first", first, firstRows);
            print(out, "second", second, secondRows);
            printParseStatus(out, ds);
            boolean valid = first.balanced() && second.balanced()
                    && first.sourceValidCount() == inserted
                    && second.sourceValidCount() == inserted
                    && first.loadedCount() > 0
                    && first.loadedCount() == firstRows
                    && second.loadedCount() == secondRows
                    && firstRows == secondRows;
            out.println("  verified=" + valid);
            if (!valid) {
                throw new IllegalStateException(name + " fact_lab 小批验证失败");
            }
        } catch (Exception e) {
            failure = e;
            throw e;
        } finally {
            try {
                cleanup(out, ds);
            } catch (Exception cleanupFailure) {
                out.println("  cleanup failed: " + cleanupFailure.getMessage());
                if (failure != null) {
                    failure.addSuppressed(cleanupFailure);
                } else {
                    throw cleanupFailure;
                }
            }
            out.flush();
        }
    }

    private static int insertSample(DataSource ds, boolean mysql) throws Exception {
        List<SampleRow> rows = selectSample(ds, mysql);
        String sql = "INSERT INTO " + TARGET + ".stg_patient_info_lis_item ("
                + "src_record_id, in_hospital_serial_no, lis_item_code, lis_item_name,"
                + " lis_item_result, lis_item_unit, save_time, check_time, src_del_flag,"
                + " src_del_time, load_batch) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            c.setAutoCommit(false);
            for (SampleRow row : rows) {
                ps.setString(1, row.srcRecordId());
                ps.setString(2, row.serialNo());
                ps.setString(3, row.itemCode());
                ps.setString(4, row.itemName());
                ps.setString(5, row.result());
                ps.setString(6, row.unit());
                ps.setTimestamp(7, row.saveTime());
                ps.setTimestamp(8, row.checkTime());
                ps.setString(9, row.delFlag());
                ps.setTimestamp(10, row.delTime());
                ps.setString(11, BATCH);
                ps.addBatch();
            }
            int[] counts = ps.executeBatch();
            c.commit();
            for (int count : counts) {
                if (count == Statement.EXECUTE_FAILED) {
                    throw new IllegalStateException("检验样本批量写入存在失败行");
                }
            }
            return counts.length;
        }
    }

    private static List<SampleRow> selectSample(DataSource ds, boolean mysql) throws Exception {
        String sql = "SELECT l.id, l.in_hospital_no, l.lis_item_code, l.lis_item_name,"
                + " l.lis_item_result, l.lis_item_unit, l.save_time, l.check_time,"
                + " l.del_flag, l.del_time FROM " + SOURCE + ".patient_info_lis_item l"
                + " WHERE l.lis_item_code = ? AND l.del_flag = 0"
                + " AND EXISTS (SELECT 1 FROM " + SOURCE + ".patient_info p"
                + " WHERE p.in_hospital_serial_no = l.in_hospital_no AND p.del_flag = 0)"
                + (mysql ? " LIMIT 200" : " AND ROWNUM <= 200");
        List<SampleRow> rows = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, mysql ? "502227" : "200050");
            ps.setQueryTimeout(30);
            ps.setFetchSize(200);
            ps.setMaxRows(200);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new SampleRow(rs.getString("id"), rs.getString("in_hospital_no"),
                            rs.getString("lis_item_code"), rs.getString("lis_item_name"),
                            rs.getString("lis_item_result"), rs.getString("lis_item_unit"),
                            rs.getTimestamp("save_time"), rs.getTimestamp("check_time"),
                            rs.getString("del_flag"), rs.getTimestamp("del_time")));
                }
            }
        }
        return rows;
    }

    private record SampleRow(String srcRecordId, String serialNo, String itemCode, String itemName,
                             String result, String unit, Timestamp saveTime, Timestamp checkTime,
                             String delFlag, Timestamp delTime) {
    }

    private static void print(PrintWriter out, String label, Reconciliation rec, long actualRows) {
        out.println("  " + label + ": source=" + rec.sourceValidCount() + ", loaded="
                + rec.loadedCount() + ", filtered=" + rec.filteredCount() + ", quarantined="
                + rec.quarantinedCount() + ", factRows=" + actualRows + ", balanced=" + rec.balanced());
        for (String reason : rec.reasons()) {
            out.println("    " + reason);
        }
    }

    private static void printParseStatus(PrintWriter out, DataSource ds) throws Exception {
        String sql = "SELECT parse_status, COUNT(*) AS n FROM " + TARGET + ".fact_lab"
                + " WHERE load_batch='" + BATCH + "' GROUP BY parse_status ORDER BY parse_status";
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.println("  parse_status " + rs.getString(1) + "=" + rs.getLong(2));
            }
        }
    }

    private static long factCount(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TARGET + ".fact_lab"
                     + " WHERE load_batch='" + BATCH + "'")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    private static void cleanup(PrintWriter out, DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            int facts = st.executeUpdate("DELETE FROM " + TARGET + ".fact_lab WHERE load_batch='"
                    + BATCH + "'");
            int stg = st.executeUpdate("DELETE FROM " + TARGET + ".stg_patient_info_lis_item"
                    + " WHERE load_batch='" + BATCH + "'");
            out.println("  cleanup: fact=" + facts + ", stg=" + stg);
        }
    }
}

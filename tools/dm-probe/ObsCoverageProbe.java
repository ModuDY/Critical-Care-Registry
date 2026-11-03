import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.Properties;

/**
 * 只读：验证「_history 是否覆盖 _record 的全部业务键」。
 *
 * <p><b>为什么必须实测这一条，而不是靠行数大小推断：</b>
 * A 院 history 总行数（15,146,638）比 record（13,851,139）更大，
 * 光看总数会得出「history 是超集」的结论。但总数大不等于覆盖全：
 * history 可能只在「被改过的时点」写了多行，而<b>从未被改过的记录一条都没有</b>。
 * 这两种情况在全量行数上无法区分。
 *
 * <p>判据只有一个：record 里的业务键 (patient_id, item_code, item_time)，
 * 在 history 里是否都能找到。取少量患者做差集，走 patient_id 索引，
 * 不扫千万级表。
 *
 * <p>顺带核对 item_unit 的覆盖率——history 根本没有这一列。
 */
public class ObsCoverageProbe {

    private static final String O = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Path out = Paths.get(args.length > 0 ? args[0] : "obs-coverage.txt");
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(
                Paths.get("D:/work/ResearchDataBase/tools/dm-probe/dm-probe.local.properties"))) {
            p.load(in);
        }
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter w = new PrintWriter(out.toFile(), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     p.getProperty("my.url"), p.getProperty("my.user"), p.getProperty("my.pwd"))) {

            w.println("########## 单表规模（估算值，不扫表）##########");
            tableRows(w, c, "patient_observe_module_item_record");
            tableRows(w, c, "patient_observe_module_item_history");

            w.println();
            w.println("########## 逐患者：record / history 行数与业务键覆盖 ##########");
            String[] patients = pickPatients(c);
            for (String pid : patients) {
                long rec = count(w, c, "record", pid);
                long hist = count(w, c, "history", pid);
                long missing = countMissing(w, c, pid);
                w.printf("  患者 %s%n", pid);
                w.printf("    record            = %,d%n", rec);
                w.printf("    history           = %,d%n", hist);
                w.printf("    record 键在 history 缺失 = %,d%s%n", missing,
                        rec > 0 ? String.format("（%.1f%%）", 100.0 * missing / rec) : "");
            }

            w.println();
            w.println("########## record 的 item_unit 非空率（history 无此列）##########");
            scalar(w, c, "SELECT COUNT(*) FROM " + O + ".patient_observe_module_item_record"
                    + " WHERE patient_id = ? AND item_unit IS NOT NULL AND item_unit <> ''",
                    patients[0], "  该患者 record.item_unit 非空行数");
        }
        System.out.println("已写入 " + out.toAbsolutePath());
    }

    /**
     * 直接从 record 取前几行（LIMIT 不扫全表）。
     *
     * <p>先前从字典表取患者，结果 5 个患者在 record 里全是 0 行——
     * 这本身就要查清：要么两表 patient_id 不是同一 id 空间，要么字典里的患者都没进 record。
     * 改成从 record 侧取样，至少保证样本一定存在。
     */
    private static String[] pickPatients(Connection c) throws SQLException {
        String sql = "SELECT DISTINCT patient_id FROM " + O
                + ".patient_observe_module_item_record LIMIT 5";
        java.util.List<String> ids = new java.util.ArrayList<>();
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(60);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
        }
        return ids.toArray(new String[0]);
    }

    private static long count(PrintWriter w, Connection c, String kind, String pid) {
        String t = "patient_observe_module_item_" + kind;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM " + O + "." + t + " WHERE patient_id = ?")) {
            ps.setQueryTimeout(60);
            ps.setString(1, pid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (SQLException e) {
            w.println("    " + kind + " 计数失败: " + one(e.getMessage()));
            return -1;
        }
    }

    /**
     * record 中该患者的业务键，有多少条在 history 里找不到。
     *
     * <p>用 NOT EXISTS 而不是 NOT IN：后者在 NULL 上会静默返回空集，
     * 而 item_code / item_time 在源表都可能为 NULL。
     */
    private static long countMissing(PrintWriter w, Connection c, String pid) {
        String sql = "SELECT COUNT(*) FROM " + O + ".patient_observe_module_item_record r"
                + " WHERE r.patient_id = ?"
                + "   AND NOT EXISTS (SELECT 1 FROM " + O + ".patient_observe_module_item_history h"
                + "                   WHERE h.patient_id = r.patient_id"
                + "                     AND h.item_code = r.item_code"
                + "                     AND h.item_time = r.item_time)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(120);
            ps.setString(1, pid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (SQLException e) {
            w.println("    差集失败: " + one(e.getMessage()));
            return -1;
        }
    }

    private static void scalar(PrintWriter w, Connection c, String sql, String pid, String label) {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(120);
            ps.setString(1, pid);
            try (ResultSet rs = ps.executeQuery()) {
                w.println("  " + label + " = " + (rs.next() ? rs.getLong(1) : -1));
            }
        } catch (SQLException e) {
            w.println("  " + label + " 失败: " + one(e.getMessage()));
        }
    }

    /** 用 information_schema 的估算行数，避免对千万行表做 COUNT(*) */
    private static void tableRows(PrintWriter w, Connection c, String t) {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT TABLE_ROWS FROM information_schema.TABLES"
                        + " WHERE TABLE_SCHEMA=? AND TABLE_NAME=?")) {
            ps.setString(1, O);
            ps.setString(2, t);
            try (ResultSet rs = ps.executeQuery()) {
                w.printf("  %-40s ≈ %,d%n", t, rs.next() ? rs.getLong(1) : -1);
            }
        } catch (SQLException e) {
            w.println("  " + t + " 失败: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}

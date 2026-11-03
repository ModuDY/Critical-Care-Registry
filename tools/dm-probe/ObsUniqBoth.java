import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.Properties;

/**
 * 只读：两院 6 张模块表（observe/measure/io/crrt/ecmo）的 record 与 history 唯一键。
 *
 * <p>为什么只查索引就够：判断「某张表能不能直接当当前值用」，
 * 唯一判据是它有没有把业务键约束成唯一。有唯一键 → 同键不可能多行，
 * 取它不会重复；没有 → 可能存在改值残留，需要显式去重。
 * 这只看法，不看内容，代价与一次页面查询同级。
 */
public class ObsUniqBoth {

    private static final String[] MODULES = {
            "patient_observe_module_item",
            "patient_measure_module_item",
            "patient_io_module_item",
            "patient_crrt_module_item",
            "patient_ecmo_module_item",
    };

    public static void main(String[] args) throws Exception {
        Path out = Paths.get(args.length > 0 ? args[0] : "obs-uniq-both.txt");
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(
                Paths.get("D:/work/ResearchDataBase/tools/dm-probe/dm-probe.local.properties"))) {
            p.load(in);
        }
        try (PrintWriter w = new PrintWriter(out.toFile(), StandardCharsets.UTF_8)) {
            Class.forName("org.mariadb.jdbc.Driver");
            try (Connection c = DriverManager.getConnection(
                    p.getProperty("my.url"), p.getProperty("my.user"), p.getProperty("my.pwd"))) {
                w.println("########## A 院 MariaDB 唯一键 ##########");
                mysqlIdx(w, c);
            }
            Class.forName("dm.jdbc.driver.DmDriver");
            try (Connection c = DriverManager.getConnection(
                    p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {
                w.println();
                w.println("########## B 院 DM8 唯一键/索引 ##########");
                dmIdx(w, c);
            }
        }
        System.out.println("已写入 " + out.toAbsolutePath());
    }

    private static void mysqlIdx(PrintWriter w, Connection c) throws SQLException {
        String sql = "SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE,"
                + " GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) cols"
                + " FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='zing_icu_db_prod'"
                + " AND TABLE_NAME IN (?,?,?,?,?,?,?,?,?,?)"
                + " GROUP BY TABLE_NAME, INDEX_NAME, NON_UNIQUE"
                + " ORDER BY TABLE_NAME, INDEX_NAME";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            for (String m : MODULES) {
                ps.setString(i++, m + "_record");
                ps.setString(i++, m + "_history");
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    w.printf("  %-38s %-28s %s  %s%n",
                            rs.getString(1), rs.getString(2),
                            rs.getInt(3) == 0 ? "UNIQUE  " : "普通    ",
                            rs.getString(4));
                }
            }
        }
    }

    private static void dmIdx(PrintWriter w, Connection c) throws SQLException {
        // DM 走 USER_INDEXES / USER_IND_COLUMNS 需要 owner 前缀
        String sql = "SELECT i.TABLE_NAME, i.INDEX_NAME, i.UNIQUENESS,"
                + " LISTAGG(c.COLUMN_NAME, ',') WITHIN GROUP (ORDER BY c.COLUMN_POSITION) cols"
                + " FROM ALL_INDEXES i JOIN ALL_IND_COLUMNS c"
                + "   ON c.INDEX_OWNER = i.OWNER AND c.INDEX_NAME = i.INDEX_NAME"
                + " WHERE i.OWNER='ZING_ICU_DB_PROD'"
                + "   AND i.TABLE_NAME IN (?,?,?,?,?,?,?,?,?,?)"
                + " GROUP BY i.TABLE_NAME, i.INDEX_NAME, i.UNIQUENESS"
                + " ORDER BY i.TABLE_NAME, i.INDEX_NAME";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            for (String m : MODULES) {
                ps.setString(i++, m + "_record");
                ps.setString(i++, m + "_history");
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    w.printf("  %-38s %-30s %-10s %s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
                }
            }
        } catch (SQLException e) {
            w.println("  索引查询失败: " + e.getMessage());
        }
    }
}

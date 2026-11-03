import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.util.*;

/**
 * 只读元数据核实：6 张 _history 表的列与索引，两院各查一遍。
 *
 * <p>目的只有一个：确认 ObserveSql 里写定的去重键
 * (computer_record_id, item_code, item_time) 与排序判据
 * (update_time, create_time, id) 在每张 history 表上是否真的存在。
 * 不存在的话，接进 StgExtractor 的第一批就会报「列不存在」。
 *
 * <p>只查 information_schema / ALL_TAB_COLUMNS，不碰业务数据。
 */
public class HistColsBoth {

    private static final String[] HIST = {
            "patient_observe_module_item_history",
            "patient_measure_module_item_history",
            "patient_io_module_item_history",
            "patient_crrt_module_item_history",
            "patient_ecmo_module_item_history",
    };

    public static void main(String[] args) throws Exception {
        Path out = Paths.get(args.length > 0 ? args[0] : "hist-cols-both.txt");
        try (PrintWriter w = new PrintWriter(out.toFile(), StandardCharsets.UTF_8)) {
            mysql(w);
            dm(w);
        }
        System.out.println("已写入 " + out.toAbsolutePath());
    }

    private static void mysql(PrintWriter w) throws Exception {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(
                Paths.get("D:/work/ResearchDataBase/tools/dm-probe/dm-probe.local.properties"))) {
            p.load(in);
        }
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                p.getProperty("my.url"), p.getProperty("my.user"), p.getProperty("my.pwd"))) {
            w.println("########## A 院 MariaDB ##########");
            for (String t : HIST) {
                w.println("--- " + t);
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                                + " WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME=?"
                                + " ORDER BY ORDINAL_POSITION")) {
                    ps.setString(1, t);
                    try (ResultSet rs = ps.executeQuery()) {
                        int n = 0;
                        while (rs.next()) {
                            w.printf("  %-26s %s%n", rs.getString(1), rs.getString(2));
                            n++;
                        }
                        if (n == 0) {
                            w.println("  (表不存在)");
                        } else {
                            w.println("  列数=" + n);
                        }
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)"
                                + " FROM information_schema.STATISTICS"
                                + " WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME=?"
                                + " GROUP BY INDEX_NAME")) {
                    ps.setString(1, t);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            w.printf("  IDX %-34s %s%n", rs.getString(1), rs.getString(2));
                        }
                    }
                }
                w.println();
            }
        }
    }

    private static void dm(PrintWriter w) throws Exception {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(
                Paths.get("D:/work/ResearchDataBase/tools/dm-probe/dm-probe.local.properties"))) {
            p.load(in);
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(
                p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {
            w.println("########## B 院 DM8 ##########");
            for (String t : HIST) {
                w.println("--- " + t);
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                                + " WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME=?"
                                + " ORDER BY COLUMN_ID")) {
                    ps.setString(1, t);
                    try (ResultSet rs = ps.executeQuery()) {
                        int n = 0;
                        while (rs.next()) {
                            w.printf("  %-26s %s%n", rs.getString(1), rs.getString(2));
                            n++;
                        }
                        if (n == 0) {
                            w.println("  (表不存在或列不可见)");
                        } else {
                            w.println("  列数=" + n);
                        }
                    }
                }
                w.println();
            }
            // record 侧同查，用于对照两侧差异
            w.println("########## B 院 _record 对照 ##########");
            for (String base : new String[]{"observe", "measure", "io"}) {
                String t = "patient_" + base + "_module_item_record";
                w.println("--- " + t);
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                                + " WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME=?"
                                + " ORDER BY COLUMN_ID")) {
                    ps.setString(1, t);
                    try (ResultSet rs = ps.executeQuery()) {
                        int n = 0;
                        while (rs.next()) {
                            w.printf("  %-26s %s%n", rs.getString(1), rs.getString(2));
                            n++;
                        }
                        w.println("  列数=" + n);
                    }
                }
                w.println();
            }
        }
    }
}

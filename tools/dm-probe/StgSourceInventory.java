import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：勘察 STG 抽取所需的源表事实（数据量、增量游标、可空性）。
 *
 * <p>抽取实现必须先知道这几件事，否则只能靠猜：
 * <ol>
 *   <li>每张源表多少行、多少患者 —— 决定单批是否要分批拉；</li>
 *   <li>有没有可用的增量游标（update_time / item_time / id）—— 决定能不能做增量；</li>
 *   <li>两院行数是否同量级 —— 决定内存里能不能放下全量。</li>
 * </ol>
 *
 * <p>只发 SELECT，不改任何数据。
 */
public class StgSourceInventory {

    /** stg 表 -> 源表（不含库名，库名由 DmEnv 的连接决定） */
    private static final String[][] TABLES = {
            {"stg_observe_module_item_record", "patient_observe_module_item_record"},
            {"stg_io_module_item_record", "patient_io_module_item_record"},
            {"stg_measure_module_item_record", "patient_measure_module_item_record"},
            {"stg_abs_record_item", "patient_abs_record_item"},
            {"stg_crrt_module_item_record", "patient_crrt_module_item_record"},
            {"stg_ecmo_module_item_record", "patient_ecmo_module_item_record"},
            {"stg_patient_info_lis_item", "patient_info_lis_item"},
            {"stg_advice_execute", "patient_advice_execute"},
            {"stg_tube_record", "patient_tube_record"},
            {"stg_patient_info", "patient_info"},
    };

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("stg-source-inventory.txt"), StandardCharsets.UTF_8)) {

            out.println("########## MariaDB（A 院）##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                side(out, c, true);
            }
            out.println();

            out.println("########## 达梦（B 院）##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                side(out, c, false);
            }
        }
        System.out.println("已写入 stg-source-inventory.txt");
    }

    private static void side(PrintWriter out, Connection c, boolean isMysql) throws SQLException {
        for (String[] t : TABLES) {
            String src = t[1];
            out.println("=== " + t[0] + "  <-  " + src + " ===");

            if (!exists(c, isMysql, src)) {
                out.println("  源表不存在");
                out.println();
                continue;
            }

            // 行数 + 患者数 + del_flag 分布：抽取要按 del_flag=0 过滤，
            // 因此必须知道被过滤掉多少行，否则对账差额无法解释。
            String sql = isMysql
                    ? "SELECT COUNT(*) AS total, COUNT(DISTINCT patient_id) AS patients FROM " + SRC + "." + src
                    : "SELECT COUNT(*) AS total, COUNT(DISTINCT patient_id) AS patients FROM " + SRC + "." + src;
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(30);
                try (ResultSet rs = st.executeQuery(sql)) {
                    if (rs.next()) {
                        out.println("  总行数 = " + rs.getLong(1) + "，患者数 = " + rs.getLong(2));
                    }
                }
            } catch (SQLException e) {
                out.println("  行数统计失败（可能无 patient_id 列）-> " + one(e.getMessage()));
                try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM " + SRC + "." + src)) {
                    if (rs.next()) {
                        out.println("  总行数 = " + rs.getLong(1));
                    }
                } catch (SQLException e2) {
                    out.println("  连总数也失败 -> " + one(e2.getMessage()));
                }
            }

            // 可用的时间游标列：抽取增量要靠它
            out.println("  时间列: " + columns(c, isMysql, src,
                    new String[]{"item_time", "update_time", "create_time", "check_time",
                            "in_hospital_time", "record_time", "start_time"}));
            out.println("  删除标记: " + columns(c, isMysql, src,
                    new String[]{"del_flag", "is_delete", "deleted"}));
            out.println();
        }
    }

    private static boolean exists(Connection c, boolean isMysql, String table) throws SQLException {
        String sql = isMysql
                ? "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + SRC
                  + "' AND TABLE_NAME='" + table + "'"
                : "SELECT COUNT(*) FROM ALL_TABLES WHERE OWNER='" + SRC.toUpperCase()
                  + "' AND TABLE_NAME='" + table + "'";
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    /** 返回其中实际存在的列名 */
    private static String columns(Connection c, boolean isMysql, String table, String[] candidates)
            throws SQLException {
        StringBuilder sb = new StringBuilder();
        for (String col : candidates) {
            String sql = isMysql
                    ? "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + SRC
                      + "' AND TABLE_NAME='" + table + "' AND COLUMN_NAME='" + col + "'"
                    : "SELECT COUNT(*) FROM ALL_TAB_COLUMNS WHERE OWNER='" + SRC.toUpperCase()
                      + "' AND TABLE_NAME='" + table + "' AND COLUMN_NAME='" + col + "'";
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                if (rs.next() && rs.getInt(1) > 0) {
                    sb.append(col).append(' ');
                }
            }
        }
        return sb.length() == 0 ? "（无）" : sb.toString().trim();
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

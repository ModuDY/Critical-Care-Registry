import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 清理 STG 表里的探针残留数据（load_batch 以 probe_ 开头）。
 *
 * <p>前置的 {@link StgInsertSelectProbe} 在 MariaDB 上因比对查询超时，
 * 连接被服务端断开，导致最后的 DELETE 没执行，留下 100 行 probe 数据。
 * 本类只删 load_batch LIKE 'probe_%' 的行——按批次前缀精确限定，
 * 不碰任何真实批次的数据。
 */
public class CleanStgProbes {

    private static final String DB = "zing_ccr_db_prod";
    private static final String[] TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_abs_record_item",
            "stg_crrt_module_item_record", "stg_ecmo_module_item_record",
            "stg_patient_info_lis_item", "stg_advice_execute",
            "stg_tube_record", "stg_patient_info"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("clean-stg-probes.txt"), StandardCharsets.UTF_8)) {

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                clean(out, c);
            }
            out.println();

            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                clean(out, c);
            }
        }
        System.out.println("已写入 clean-stg-probes.txt");
    }

    private static void clean(PrintWriter out, Connection c) {
        for (String t : TABLES) {
            long before = count(c, t);
            if (before <= 0) {
                continue;
            }
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(30);
                int n = st.executeUpdate("DELETE FROM " + DB + "." + t
                        + " WHERE load_batch LIKE 'probe_%'");
                long after = count(c, t);
                out.println("  " + String.format("%-34s", t)
                        + "删除 " + n + " 行，余 " + after);
            } catch (SQLException e) {
                out.println("  " + t + " 清理失败 -> " + e.getErrorCode() + " " + one(e.getMessage()));
            }
        }
        out.println("  --- 最终各表行数 ---");
        for (String t : TABLES) {
            long n = count(c, t);
            if (n > 0) {
                out.println("  " + String.format("%-34s", t) + n + "  << 仍有数据");
            }
        }
        out.println("  （未列出的表为空）");
    }

    private static long count(Connection c, String table) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (SQLException e) {
            return -1;
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 150 ? s.substring(0, 150) + "..." : s;
    }
}

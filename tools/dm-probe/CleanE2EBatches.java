import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 清理探针残留：删除 load_batch LIKE 'e2e_%' 的数据。
 *
 * <p><b>为什么需要：</b>上一轮 E2E 有两张表因连接超时（Socket timeout）
 * 没执行到清理步骤：{@code stg_crrt_module_item_record}（81 万行）与
 * {@code stg_tube_record}（85 万行）各留了一整批。
 * 这些行会占据空间，且下次同前缀查询会变慢。
 *
 * <p>按前缀精确限定，只删 {@code e2e_} 开头——正式批次是 8 位日期，不会误删。
 */
public class CleanE2EBatches {

    private static final String DB = "zing_ccr_db_prod";
    private static final String[] TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record", "stg_abs_record_item",
            "stg_patient_info_lis_item", "stg_patient_info",
            "stg_advice_execute", "stg_tube_record"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("clean-e2e-batches.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 clean-e2e-batches.txt");
    }

    private static void clean(PrintWriter out, Connection c) {
        boolean mysql = isMysql(c);
        for (String t : TABLES) {
            long before = count(c, t);
            if (before < 0) {
                out.println("  " + String.format("%-34s", t) + "(表不存在)");
                continue;
            }
            deleteInChunks(out, c, t, mysql);
        }
        out.println("  --- 复核 ---");
        for (String t : TABLES) {
            long n = count(c, t);
            if (n > 0) {
                out.println("  " + String.format("%-34s", t) + n + "  << 仍有数据");
            }
        }
        out.println("  （未列出的表为空）");
    }

    private static boolean isMysql(Connection c) {
        try {
            return c.getMetaData().getDatabaseProductName().toLowerCase().contains("mysql")
                    || c.getMetaData().getDatabaseProductName().toLowerCase().contains("mariadb");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 分块删除。
     * <p>
     * <b>为什么不能一条 DELETE 删完：</b>实测 {@code stg_tube_record} 残留 853,441 行，
     * 单条 DELETE 直接 {@code Socket timeout}——用户连接的 {@code wait_timeout}
     * 远小于删 85 万行所需时间，而且大事务会长时间持有锁。
     * <p>
     * <b>为什么分方言：</b>MySQL 支持 {@code DELETE ... LIMIT n}；
     * DM 不支持该语法，改用 {@code ROWNUM <= n} 限定（实测可用）。
     */
    private static void deleteInChunks(PrintWriter out, Connection c, String table, boolean mysql) {
        long total = 0;
        while (true) {
            int n;
            String where = " WHERE load_batch LIKE 'e2e!_%' ESCAPE '!'";
            String sql = mysql
                    ? "DELETE FROM " + DB + "." + table + where + " LIMIT 50000"
                    : "DELETE FROM " + DB + "." + table + where + " AND ROWNUM <= 50000";
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(300);
                n = st.executeUpdate(sql);
            } catch (Exception e) {
                out.println("  " + String.format("%-34s", table) + "失败: " + one(e.getMessage()));
                return;
            }
            total += n;
            if (n < 50000) {
                break;
            }
        }
        if (total > 0) {
            out.println("  " + String.format("%-34s", table) + "删除 " + total + " 行");
        }
    }

    private static long count(Connection c, String table) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + table)) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (Exception e) {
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

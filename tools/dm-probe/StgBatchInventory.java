import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：列出 STG 十张表里现存数据的 load_batch 分布。
 *
 * <p><b>为什么要有这个：</b>{@link CleanStgProbes} 只删 {@code load_batch LIKE 'probe_%'}
 * 的行，前提是"残留一定带 probe_ 前缀"。实测 {@code stg_abs_record_item} 有 800 行，
 * 若这些行的批次号不是 probe_ 开头，清理脚本就会静默跳过它们——
 * 于是「清理后复核全空」这一步看起来通过，实际有数据留着。
 *
 * <p>本类只发 SELECT。看清楚来源之后，再决定是扩充前缀规则还是手工指定批次，
 * 不在看不到目标的情况下直接 DELETE。
 */
public class StgBatchInventory {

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
                new File("stg-batch-inventory.txt"), StandardCharsets.UTF_8)) {

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                dump(out, c);
            }
            out.println();
            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                dump(out, c);
            }
        }
        System.out.println("已写入 stg-batch-inventory.txt");
    }

    private static void dump(PrintWriter out, Connection c) {
        for (String t : TABLES) {
            String sql = "SELECT load_batch, COUNT(*) AS n FROM " + DB + "." + t
                    + " GROUP BY load_batch ORDER BY load_batch";
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(60);
                try (ResultSet rs = st.executeQuery(sql)) {
                    boolean any = false;
                    while (rs.next()) {
                        out.println("  " + String.format("%-34s", t)
                                + " batch=" + rs.getString(1) + "  rows=" + rs.getLong(2));
                        any = true;
                    }
                    if (!any) {
                        out.println("  " + String.format("%-34s", t) + "(空)");
                    }
                }
            } catch (Exception e) {
                out.println("  " + t + " -> " + one(e.getMessage()));
            }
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

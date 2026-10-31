import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 删除达梦侧 STG 十张表，以便按修正后的 DDL 重建。
 *
 * <p><b>只删白名单里的表。</b>不按 {@code LIKE 'stg_%'} 批量删：
 * 一旦库里出现别的人工建的同前缀表，模糊匹配会连它们一起删掉，而删表不可逆。
 * 若发现白名单外的 stg_ 表，直接中止并打印，让人工判断。
 *
 * <p>默认 DRY-RUN，加 {@code --execute} 才真删。
 */
public class DmDropStg {

    static final String[] WHITELIST = {
            "stg_observe_module_item_record",
            "stg_io_module_item_record",
            "stg_measure_module_item_record",
            "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record",
            "stg_abs_record_item",
            "stg_patient_info_lis_item",
            "stg_patient_info",
            "stg_advice_execute",
            "stg_tube_record"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        boolean execute = false;
        for (String a : args) {
            if ("--execute".equals(a)) {
                execute = true;
            }
        }

        try (PrintWriter out = new PrintWriter(new File("dm-drop-stg.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {

            out.println("mode = " + (execute ? "EXECUTE" : "DRY-RUN"));

            List<String> existing = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_CCR_DB_PROD' "
                                 + "AND TABLE_NAME LIKE 'stg_%' ORDER BY TABLE_NAME")) {
                while (rs.next()) {
                    existing.add(rs.getString(1));
                }
            }
            out.println("现存 stg_ 表 " + existing.size() + " 张");
            for (String t : existing) {
                out.println("  " + t);
            }

            // 安全阀：出现白名单外的表就不动手
            for (String t : existing) {
                if (!inWhitelist(t)) {
                    out.println("!! 白名单外的表: " + t + "，中止删除");
                    return;
                }
            }

            if (!execute) {
                out.println("未加 --execute，未删除任何表");
                return;
            }

            for (String t : WHITELIST) {
                try (Statement st = c.createStatement()) {
                    st.execute("DROP TABLE ZING_CCR_DB_PROD." + t);
                    out.println("dropped " + t);
                } catch (Exception e) {
                    out.println("skip " + t + " :: " + one(e.getMessage()));
                }
            }
        }
        System.out.println("done");
    }

    private static boolean inWhitelist(String t) {
        for (String w : WHITELIST) {
            if (w.equalsIgnoreCase(t)) {
                return true;
            }
        }
        return false;
    }

    private static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) + "..." : s;
    }
}

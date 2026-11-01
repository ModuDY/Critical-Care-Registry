import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 观测链路两院只读现状：STG / 事实 / 字典 / 停留维表。
 *
 * <p>用来判断 fact_observation 是否有条件做端到端装载，
 * 不做任何写入。
 */
public class ObservationStateProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("observation-state.txt"), StandardCharsets.UTF_8)) {
            report(out, "A 院 MariaDB", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
            report(out, "B 院 DM8", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
        }
        System.out.println("已写入 observation-state.txt");
    }

    private static void report(PrintWriter out, String label, String url, String user,
                               String pwd) {
        out.println("########## " + label);
        try (Connection c = DriverManager.getConnection(url, user, pwd)) {
            one(out, c, "stg_observe 行数", "SELECT COUNT(*) FROM " + DB
                    + ".stg_observe_module_item_record");
            one(out, c, "stg_observe 批次数", "SELECT COUNT(DISTINCT load_batch) FROM " + DB
                    + ".stg_observe_module_item_record");
            one(out, c, "stg_observe 最大批次", "SELECT MAX(load_batch) FROM " + DB
                    + ".stg_observe_module_item_record");
            one(out, c, "fact_observation 行数", "SELECT COUNT(*) FROM " + DB
                    + ".fact_observation");
            one(out, c, "dim_item observe", "SELECT COUNT(*) FROM " + DB
                    + ".dim_item WHERE source_module='observe'");
            one(out, c, "dim_stay 有效", "SELECT COUNT(*) FROM " + DB
                    + ".dim_stay WHERE del_flag='0' AND in_depart_time IS NOT NULL");
            // STG 里能命中字典的编码数：决定白名单过滤面
            one(out, c, "STG 编码数", "SELECT COUNT(DISTINCT item_code) FROM " + DB
                    + ".stg_observe_module_item_record");
            one(out, c, "STG 命中字典的编码数", "SELECT COUNT(DISTINCT s.item_code) FROM " + DB
                    + ".stg_observe_module_item_record s JOIN " + DB
                    + ".dim_item i ON i.item_code = s.item_code AND i.source_module='observe'"
                    + " AND i.del_flag='0'");
        } catch (Exception e) {
            out.println("  ERR :: " + one(e.getMessage()));
        }
        out.println();
    }

    private static void one(PrintWriter out, Connection c, String label, String sql) {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            out.println("  " + label + " = " + (rs.next() ? rs.getString(1) : "(null)"));
        } catch (Exception e) {
            out.println("  " + label + " = ERR :: " + one(e.getMessage()));
        }
    }

    private static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }
}

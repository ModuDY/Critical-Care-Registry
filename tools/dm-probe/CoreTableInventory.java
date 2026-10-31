import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对两侧 dim_* / fact_* / derived_* 的当前行数。
 *
 * <p>用途：在改 {@code dim_encounter} 的唯一键之前，确认这些表都是空的。
 * 非空就必须先做数据迁移方案，不能直接 DROP 重建。
 */
public class CoreTableInventory {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            "map_patient", "map_encounter", "map_stay",
            "dim_patient", "dim_encounter", "dim_stay", "dim_item",
            "fact_observation", "fact_lab",
            "derived_sofa", "derived_apache2", "derived_kdigo",
            "job_etl_task"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("core-table-inventory.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 core-table-inventory.txt");
    }

    private static void dump(PrintWriter out, Connection c) {
        for (String t : TABLES) {
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(60);
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    out.println("  " + String.format("%-20s", t) + " = "
                            + (rs.next() ? rs.getLong(1) : -1));
                }
            } catch (Exception e) {
                out.println("  " + String.format("%-20s", t) + " -> " + one(e.getMessage()));
            }
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }
}

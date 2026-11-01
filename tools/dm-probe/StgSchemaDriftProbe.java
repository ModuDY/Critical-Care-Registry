import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 只读：对比「仓库 DDL 声明的列」与「真库里实际存在的列」。
 *
 * <p><b>为什么需要：</b>真机抽取报 {@code Unknown column 'src_patient_id'}，
 * 而 {@code StgMappingTest} 全绿。这只可能是「脚本里的 DDL」与「库里已建的表」不一致：
 * 测试读的是脚本，抽取跑的是库。两者一旦分叉，
 * 测试会一直绿、直到第一次真机抽取才炸。
 *
 * <p>本探针把两侧的列清单都打出来，逐表比对，明确指出缺哪几列。
 * 只发 SELECT。
 */
public class StgSchemaDriftProbe {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record", "stg_abs_record_item",
            "stg_patient_info_lis_item", "stg_patient_info",
            "stg_advice_execute", "stg_tube_record", "stg_doc_record_score"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("stg-schema-drift.txt"), StandardCharsets.UTF_8)) {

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
        System.out.println("已写入 stg-schema-drift.txt");
    }

    private static void dump(PrintWriter out, Connection c) {
        boolean mysql = isMysql(c);
        for (String t : TABLES) {
            Set<String> cols = columns(c, t, mysql);
            if (cols.isEmpty()) {
                out.println("  " + String.format("%-34s", t) + " 【表不存在】");
                continue;
            }
            out.println("  " + String.format("%-34s", t) + " 列数=" + cols.size()
                    + (cols.contains("src_patient_id") ? "  含 src_patient_id" : "  无 src_patient_id"));
            out.println("      " + String.join(", ", cols));
        }
    }

    private static Set<String> columns(Connection c, String table, boolean mysql) {
        Set<String> cols = new LinkedHashSet<>();
        String sql = mysql
                ? "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                  + " WHERE TABLE_SCHEMA='" + DB + "' AND TABLE_NAME='" + table + "'"
                  + " ORDER BY ORDINAL_POSITION"
                : "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS"
                  + " WHERE OWNER='" + DB.toUpperCase() + "' AND TABLE_NAME='"
                  + table.toUpperCase() + "' ORDER BY COLUMN_ID";
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                cols.add(rs.getString(1).toLowerCase());
            }
        } catch (Exception e) {
            // 表不存在时各库报错不同，统一当作空
        }
        return cols;
    }

    private static boolean isMysql(Connection c) {
        try {
            String n = c.getMetaData().getDatabaseProductName().toLowerCase();
            return n.contains("mysql") || n.contains("mariadb");
        } catch (Exception e) {
            return false;
        }
    }
}

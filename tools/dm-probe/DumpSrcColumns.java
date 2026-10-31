import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/**
 * 只读：导出 STG 映射所需源表的真实列清单。
 *
 * <p><b>为什么必须查真实列：</b>写映射时若按「想象的列名」填，
 * 生成的 SQL 会在执行时报「列不存在」，而更糟的情况是列名恰好存在但语义不同
 * （例如把 {@code record_id} 当成 {@code patient_id}），抽取能跑通但数据是错的，
 * 且对账的行数依然平衡——因为行数确实对，只是内容错了。
 *
 * <p>输出同时给出列名、类型、可空性，便于核对 CAST 宽度是否够。
 */
public class DumpSrcColumns {

    /** STG 映射涉及的源表 */
    private static final String[] TABLES = {
            "patient_observe_module_item_record",
            "patient_io_module_item_record",
            "patient_measure_module_item_record",
            "patient_abs_record_item",
            "patient_crrt_module_item_record",
            "patient_ecmo_module_item_record",
            "patient_info_lis_item",
            "patient_advice_execute",
            "patient_tube_record",
            "patient_info",
    };

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (PrintWriter out = new PrintWriter(
                new File("src-columns.txt"), StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {

            for (String t : TABLES) {
                out.println("=== " + t + " ===");
                String sql = "SELECT COLUMN_NAME, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH,"
                        + " IS_NULLABLE FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='" + t + "'"
                        + " ORDER BY ORDINAL_POSITION";
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(30);
                    try (ResultSet rs = st.executeQuery(sql)) {
                        while (rs.next()) {
                            out.println("  " + String.format("%-28s", rs.getString(1))
                                    + String.format("%-12s", rs.getString(2))
                                    + String.format("%-8s", rs.getString(3))
                                    + ("YES".equals(rs.getString(4)) ? "NULL" : "NOT NULL"));
                        }
                    }
                } catch (SQLException e) {
                    out.println("  ERR " + one(e.getMessage()));
                }
                out.println();
            }
        }
        System.out.println("已写入 src-columns.txt");
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }
}

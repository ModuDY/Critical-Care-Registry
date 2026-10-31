import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对源表主键类型与索引，解释 abs 插入为什么慢。
 *
 * <p><b>背景：</b>实测 abs 插入 1 万行要 13 秒。而所有统计查询都在 5 秒内。
 * 物化上级表只省 2 秒，说明瓶颈不是聚合，而是 {@code ORDER BY s.id LIMIT n}——
 * 每批都要对 153 万行排序后取前 1 万。
 *
 * <p>排序慢的原因通常有两种：{@code id} 是字符串类型（字符串排序比整数慢一个量级），
 * 或者 {@code id} 上没有索引 / 有索引但用不上。这决定了该建议 DBA 做什么。
 */
public class IdIndexProbe {

    private static final String SRC = "zing_icu_db_prod";
    private static final String[] TABLES = {
            "patient_abs_record_item", "patient_abs_record", "patient_advice_execute",
            "patient_tube_record", "patient_crrt_module_item_record",
            "patient_observe_module_item_record"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");

        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            for (String t : TABLES) {
                System.out.println("=== " + t + " ===");
                try (ResultSet rs = st.executeQuery(
                        "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                                + " WHERE TABLE_SCHEMA='" + SRC + "' AND TABLE_NAME='" + t + "'"
                                + "   AND COLUMN_NAME IN ('id','record_no')")) {
                    while (rs.next()) {
                        System.out.println("  列 " + rs.getString(1) + " : " + rs.getString(2));
                    }
                }
                try (ResultSet rs = st.executeQuery("SHOW INDEX FROM " + SRC + "." + t)) {
                    while (rs.next()) {
                        System.out.println("  索引 " + rs.getString("Key_name")
                                + " seq=" + rs.getString("Seq_in_index")
                                + " col=" + rs.getString("Column_name")
                                + " unique=" + ("0".equals(rs.getString("Non_unique")) ? "Y" : "N"));
                    }
                }
            }
        }
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 给已存在的 {@code stg_advice_execute} 补两列（{@code group_id} / {@code drug_speed_unit}）。
 *
 * <p><b>为什么需要单独一步：</b>表是用旧脚本建的，{@code CREATE TABLE} 会因「已存在」跳过，
 * 新列永远加不上。而这两列是 {@code fact_medication} 的必需品：
 * <ul>
 *   <li>{@code group_id}：把同一次泵注的溶媒行与主药行归为一组；</li>
 *   <li>{@code drug_speed_unit}：泵速单位（实测 ml/h），缺了就无法判断
 *       {@code speed} 是体积速率还是剂量速率。</li>
 * </ul>
 *
 * <p><b>必须「先查后加」而不是直接 ALTER：</b>重复执行 ALTER 会报「列已存在」，
 * 在批处理里被当成失败，掩盖真正的错误。先读 information_schema 再决定是否执行。
 *
 * <p>用法：{@code java AddAdviceColumns <A|B>}
 */
public class AddAdviceColumns {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();

        // 列名 -> 类型（DM 侧字符长度按字节放宽到 3 倍）
        List<String[]> want = new ArrayList<>();
        want.add(new String[]{"group_id", mysql ? "VARCHAR(96)" : "VARCHAR(288)"});
        want.add(new String[]{"drug_speed_unit", mysql ? "VARCHAR(96)" : "VARCHAR(288)"});

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            for (String[] w : want) {
                if (exists(st, mysql, w[0])) {
                    System.out.println("  [已有] stg_advice_execute." + w[0]);
                    continue;
                }
                String sql = "ALTER TABLE " + DB + ".stg_advice_execute ADD "
                        + (mysql ? "" : "COLUMN ") + w[0] + " " + w[1];
                st.execute(sql);
                System.out.println("  [新增] stg_advice_execute." + w[0] + " " + w[1]);
            }
            // 顺带确认新表的列也齐
            System.out.println("  stg_advice_execute_drug 列数=" + countColumns(st, mysql,
                    "stg_advice_execute_drug"));
        }
    }

    private static boolean exists(Statement st, boolean mysql, String column) throws Exception {
        String sql = mysql
                ? "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + DB
                + "' AND TABLE_NAME='stg_advice_execute' AND COLUMN_NAME='" + column + "'"
                : "SELECT COUNT(*) FROM ALL_TAB_COLUMNS WHERE OWNER='" + DB
                + "' AND TABLE_NAME='STG_ADVICE_EXECUTE' AND COLUMN_NAME='"
                + column.toUpperCase() + "'";
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getLong(1) > 0;
        }
    }

    private static long countColumns(Statement st, boolean mysql, String table) throws Exception {
        String sql = mysql
                ? "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + DB
                + "' AND TABLE_NAME='" + table + "'"
                : "SELECT COUNT(*) FROM ALL_TAB_COLUMNS WHERE OWNER='" + DB
                + "' AND TABLE_NAME='" + table.toUpperCase() + "'";
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}

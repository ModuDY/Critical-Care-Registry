import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 只读探针：各层行数盘点 —— 「表里数据很多、队列只有 8 个人」到底差在哪一层。
 *
 * <p><b>为什么必须按层分别数：</b>四层（stg / core / dim / fact）由不同任务装载，
 * 任何一层被跳过，下游只会少数、不会报错。只看某一层的行数很容易得出
 * 「数据都在」的错觉。
 */
public class LayerRowProbe {

    public static void main(String[] args) throws Exception {
        String url = DmEnv.dmUrl();
        url = url.contains("schema=")
                ? url.replaceAll("schema=[^&]*", "schema=zing_ccr_db_prod")
                : url + (url.contains("?") ? "&" : "?") + "schema=zing_ccr_db_prod";
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(url, DmEnv.dmUser(), DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(180);

            System.out.println("========== 全部表的行数（按表名前缀分组）==========");
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='ZING_CCR_DB_PROD'"
                            + " ORDER BY TABLE_NAME")) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
            System.out.println("共 " + tables.size() + " 张表\n");
            System.out.printf("%-42s %12s%n", "表名", "行数");
            for (String t : tables) {
                long n = count(st, "SELECT COUNT(*) FROM zing_ccr_db_prod.\"" + t + "\"");
                if (n < 0) {
                    continue;
                }
                // 只打印非空的，以及所有 dim_ 表（空表也要看见）
                if (n > 0 || t.toLowerCase().startsWith("dim_")) {
                    System.out.printf("%-42s %12d%n", t, n);
                }
            }

            System.out.println("\n========== dim_stay 的实际列 ==========");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                            + " WHERE OWNER='ZING_CCR_DB_PROD' AND TABLE_NAME='dim_stay'"
                            + " ORDER BY COLUMN_ID")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + "  " + rs.getString(2));
                }
            }

            System.out.println("\n========== dim_stay 全部 8 行明细 ==========");
            try (ResultSet rs = st.executeQuery(
                    "SELECT * FROM zing_ccr_db_prod.dim_stay")) {
                int n = rs.getMetaData().getColumnCount();
                for (int i = 1; i <= n; i++) {
                    System.out.print(rs.getMetaData().getColumnLabel(i) + " | ");
                }
                System.out.println();
                while (rs.next()) {
                    for (int i = 1; i <= n; i++) {
                        System.out.print(rs.getString(i) + " | ");
                    }
                    System.out.println();
                }
            }
        }
    }

    private static long count(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1;
        } catch (Exception e) {
            return -1;
        }
    }
}

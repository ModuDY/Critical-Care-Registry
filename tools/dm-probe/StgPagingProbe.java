import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：STG 大表的批次分布 + 分页查询执行计划。
 *
 * <p>装载器分页是 {@code WHERE load_batch = ? AND id > ? ORDER BY id LIMIT 20000}。
 * 若 {@code load_batch} 上没有索引，优化器只能走 PRIMARY(id) 顺序扫再逐行判批次；
 * 一旦表里混有其它批次，每批都要多扫大量无效行，越往后越慢。
 */
public class StgPagingProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        run("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        run("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void run(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String t : new String[]{"stg_observe_module_item_record",
                    "stg_io_module_item_record"}) {
                System.out.println("  -- " + t + " --");
                st.setQueryTimeout(300);
                try (ResultSet rs = st.executeQuery(
                        "SELECT load_batch, COUNT(*) FROM " + DB + "." + t
                                + " GROUP BY load_batch")) {
                    while (rs.next()) {
                        System.out.println("     批次 " + rs.getString(1) + " = " + rs.getLong(2));
                    }
                } catch (Exception e) {
                    System.out.println("     ERR " + cut(e.getMessage()));
                }
                // 分页查询计划：只取计划不取数据
                st.setQueryTimeout(120);
                try (ResultSet rs = st.executeQuery(
                        (mysql ? "EXPLAIN " : "EXPLAIN ")
                                + "SELECT id FROM " + DB + "." + t
                                + " WHERE load_batch = 'full-20261101' AND id > 1000000"
                                + " ORDER BY id LIMIT 20000")) {
                    while (rs.next()) {
                        System.out.println("     计划: type=" + get(rs, "type")
                                + " key=" + get(rs, "key")
                                + " rows=" + get(rs, "rows")
                                + " extra=" + get(rs, "Extra"));
                    }
                } catch (Exception e) {
                    System.out.println("     计划 ERR " + cut(e.getMessage()));
                }
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + cut(e.getMessage()));
        }
    }

    private static String get(ResultSet rs, String col) {
        try {
            return String.valueOf(rs.getObject(col));
        } catch (Exception e) {
            return "-";
        }
    }

    private static String cut(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 140 ? m.substring(0, 140) : m;
    }
}

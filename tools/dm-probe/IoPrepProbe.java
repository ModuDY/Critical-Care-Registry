import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：检查出入量事实装载的前置条件在某一侧是否齐备。
 *
 * <p>装载器会在三项前置缺失时抛异常（不是静默写空）：
 * {@code dim_stay} 有停留窗口、{@code dim_item} 有 {@code source_module='io'}
 * 且 {@code io_type} 分 i/o 两向、STG 出入量表有本批数据。
 * 这里一次全查出来，避免「跑了半小时才在前置处失败」。
 *
 * <p>用法：{@code java IoPrepProbe <A|B> [batch]}
 */
public class IoPrepProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        String url = "A".equals(side) ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = "A".equals(side) ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = "A".equals(side) ? DmEnv.myPwd() : DmEnv.dmPwd();
        url = url.replace("socketTimeout=15000", "socketTimeout=600000");

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            System.out.println("========== " + side + " 院  出入量前置 ==========");
            System.out.println("  dim_stay 有效停留（in_depart_time 非空）: "
                    + one(st, "SELECT COUNT(*) FROM " + DB + ".dim_stay WHERE del_flag='0'"
                    + " AND in_depart_time IS NOT NULL"));
            System.out.println("  dim_item io 模块 io_type 分布: "
                    + rows(st, "SELECT COALESCE(io_type,'(null)') AS t, COUNT(*) AS n FROM "
                    + DB + ".dim_item WHERE source_module='io' AND del_flag='0'"
                    + " GROUP BY io_type ORDER BY t"));
            System.out.println("  STG 出入量本批行数(" + batch + "): "
                    + one(st, "SELECT COUNT(*) FROM " + DB + ".stg_io_module_item_record"
                    + " WHERE load_batch='" + batch + "'"));
            System.out.println("  STG 出入量全部批次: "
                    + rows(st, "SELECT load_batch, COUNT(*) AS n FROM " + DB
                    + ".stg_io_module_item_record GROUP BY load_batch ORDER BY n DESC"));
            System.out.println("  fact_input / fact_output 现有行数: "
                    + one(st, "SELECT COUNT(*) FROM " + DB + ".fact_input") + " / "
                    + one(st, "SELECT COUNT(*) FROM " + DB + ".fact_output"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append("=");
                    }
                    sb.append(rs.getString(i));
                }
            }
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 90 ? m.substring(0, 90) : m;
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：测「药品明细引用到的 execute」预取耗时。
 *
 * <p><b>为什么必须测：</b>上一版 {@code readExecutes} 无条件读整批
 * {@code stg_advice_execute}（106 万行、行宽含 1500 字符的 name），
 * 实测 400+ 秒仍未结束，让整个装载卡在第一步。
 * 改成半连接后，代价取决于 {@code src_execute_id} 上有没有索引
 * （建表时有 {@code idx_stg_advice_drug_exec}），若优化器走索引则应在百秒内。
 *
 * <p>同时验证两种写法，选快的那个：
 * <ol>
 *   <li>EXISTS 半连接（预期走 drug 索引）；</li>
 *   <li>无条件读（作为对照，确认慢到什么程度）。</li>
 * </ol>
 *
 * <p>用法：{@code java ExecutePrefetchTimingProbe <A|B>}
 */
public class ExecutePrefetchTimingProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(800);

            long t0 = System.currentTimeMillis();
            long half = count(st, "SELECT COUNT(*) FROM " + DB + ".stg_advice_execute e"
                    + " WHERE e.load_batch = '" + batch + "' AND EXISTS (SELECT 1 FROM "
                    + DB + ".stg_advice_execute_drug d WHERE d.load_batch = '" + batch
                    + "' AND d.src_execute_id = e.src_record_id)");
            System.out.println("  [1] EXISTS 半连接 命中 execute=" + half
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            long all = count(st, "SELECT COUNT(*) FROM " + DB + ".stg_advice_execute"
                    + " WHERE load_batch = '" + batch + "'");
            System.out.println("  [2] 无条件 COUNT 全批=" + all
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            long drugCount = count(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute_drug WHERE load_batch = '" + batch + "'");
            System.out.println("  [3] 明细行数=" + drugCount
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");
        }
    }

    private static long count(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}

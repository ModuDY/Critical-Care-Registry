import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查清 B 院 {@code stg_advice_execute} 只有 476,597 而源库 638,651 的差额去向。
 *
 * <p><b>为什么必须查清这 16.2 万行：</b>用药事实的 19% 隔离（179,927 行）全部
 * 归因于「{@code execute_id} 在 {@code stg_advice_execute} 中不存在」，
 * 而回源库核对这些 id 时<b>一条都找不到</b>。这说明那 16.2 万行不是「抽取时差」，
 * 而是<b>抽取时就被排除掉了</b>。抽取器的过滤器有三个候选：
 * <ul>
 *   <li>{@code NOT_DELETED} —— del_flag = '0'</li>
 *   <li>时间越界（> 2038-01-19）的 unmatched 规则</li>
 *   <li>scope 过滤（本表无 scope）</li>
 * </ul>
 * 本探针逐项数出各条件的命中量，看哪一项吃掉了 16.2 万行。
 * 若三项合计仍对不上，说明还有第四个没被发现的原因——那才是要修的。
 */
public class ExecGapProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC_DB = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "B";
        boolean mysql = "A".equals(side);
        String url = mysql ? DmEnv.myUrl() : DmEnv.dmUrl();
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");

        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            String t = SRC_DB + ".patient_advice_execute";

            long all = scalar(st, "SELECT COUNT(*) FROM " + t);
            long notDeleted = scalar(st, "SELECT COUNT(*) FROM " + t + " WHERE del_flag = '0'");
            long deleted = all - notDeleted;
            long outOfRange = scalar(st, "SELECT COUNT(*) FROM " + t
                    + " WHERE del_flag = '0' AND (COALESCE(start_time, '1970-01-02') > "
                    + "'2038-01-19 03:14:07' OR COALESCE(end_time, '1970-01-02') > "
                    + "'2038-01-19 03:14:07')");
            long shouldLoad = notDeleted - outOfRange;

            long stg = scalar(st, "SELECT COUNT(*) FROM " + DB + ".stg_advice_execute");
            long stgPending = scalar(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute WHERE src_del_flag = '0'");

            System.out.printf("  源库全量                 = %,d%n", all);
            System.out.printf("  del_flag<>'0'（已删除）  = %,d%n", deleted);
            System.out.printf("  del_flag='0'             = %,d%n", notDeleted);
            System.out.printf("  其中时间越界             = %,d%n", outOfRange);
            System.out.printf("  按规则应入仓             = %,d%n", shouldLoad);
            System.out.printf("  STG 实际行数             = %,d%n", stg);
            System.out.printf("  差额（应入仓 − 实际）    = %,d%n", shouldLoad - stg);
            System.out.printf("  STG 里 src_del_flag='0'  = %,d%n", stgPending);

            System.out.println("  -- 源库 del_flag 取值分布 --");
            dist(st, "SELECT del_flag, COUNT(*) AS n FROM " + t
                    + " GROUP BY del_flag ORDER BY COUNT(*) DESC");

            System.out.println("  -- STG 批号分布 --");
            dist(st, "SELECT load_batch, COUNT(*) AS n FROM " + DB
                    + ".stg_advice_execute GROUP BY load_batch ORDER BY n DESC");

            System.out.println("  -- 抽 20 个 STG 里缺失的源 id 看它们长什么样 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT e.id, e.del_flag, e.start_time, e.end_time, e.check_time"
                            + " FROM " + t + " e"
                            + " LEFT JOIN " + DB + ".stg_advice_execute s"
                            + " ON s.src_record_id = CAST(e.id AS CHAR)"
                            + " WHERE s.src_record_id IS NULL LIMIT 20")) {
                while (rs.next()) {
                    System.out.printf("     id=%-22s del=%s start=%s end=%s check=%s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }

    private static long scalar(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private static void dist(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                System.out.printf("     %-12s %,12d%n",
                        String.valueOf(rs.getString(1)), rs.getLong(2));
            }
        } catch (Exception e) {
            System.out.println("     ERR " + e.getMessage());
        }
    }
}

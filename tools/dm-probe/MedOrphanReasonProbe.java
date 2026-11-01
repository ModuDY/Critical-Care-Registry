import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：确认 {@code fact_medication} 的 179,927 个孤儿是否都是「上级已作废」。
 *
 * <p><b>为什么这个区分重要：</b>隔离原因现在写的是
 * 「{@code execute_id} 在 stg_advice_execute 中不存在（源数据缺陷或上级已作废）」——
 * 一句含糊的并列，读者无法判断该去找院方修数据，还是接受现状。
 *
 * <p>回源库把每个孤儿 id 查出来看它的 {@code del_flag}：
 * <ul>
 *   <li>{@code del_flag=1} → 上级医嘱确实被作废了。药品明细没有级联标记，
 *       但按语义它也应该算作废。<b>隔离是正确的</b>——硬把它们塞进事实层会给
 *       已作废的给药编造时点，污染液体平衡与泵注时长统计。</li>
 *   <li>源库不存在 → 真孤儿，需院方排查。</li>
 * </ul>
 * 同时看药品明细自己的 {@code del_flag}，确认是否属于「上级删了下级没删」。
 */
public class MedOrphanReasonProbe {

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

            String orphan = "SELECT d.src_execute_id, d.src_del_flag FROM " + DB
                    + ".stg_advice_execute_drug d"
                    + " LEFT JOIN " + DB + ".stg_advice_execute e"
                    + " ON e.src_record_id = d.src_execute_id"
                    + " WHERE e.src_record_id IS NULL AND d.src_execute_id IS NOT NULL";

            System.out.println("  -- 孤儿药品明细自己的 del_flag 分布 --");
            dist(st, "SELECT src_del_flag, COUNT(*) AS n FROM (" + orphan
                    + ") t GROUP BY src_del_flag ORDER BY n DESC");

            System.out.println("  -- 这些上级 id 在源库 execute 里的 del_flag 分布 --");
            try {
                dist(st, "SELECT CAST(e.del_flag AS CHAR) AS df, COUNT(*) AS n"
                        + " FROM " + SRC_DB + ".patient_advice_execute e"
                        + " JOIN (" + orphan + ") t ON t.src_execute_id = CAST(e.id AS CHAR)"
                        + " GROUP BY e.del_flag ORDER BY n DESC");
            } catch (Exception e) {
                System.out.println("     失败: " + e.getMessage());
            }

            System.out.println("  -- 源库里完全找不到的孤儿数 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM (" + orphan + ") t"
                            + " WHERE NOT EXISTS (SELECT 1 FROM " + SRC_DB
                            + ".patient_advice_execute e"
                            + " WHERE CAST(e.id AS CHAR) = t.src_execute_id)")) {
                System.out.printf("     %,d%n", rs.next() ? rs.getLong(1) : -1);
            } catch (Exception e) {
                System.out.println("     失败: " + e.getMessage());
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + e.getMessage());
        }
    }

    private static void dist(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                System.out.printf("     %-10s %,12d%n",
                        String.valueOf(rs.getString(1)), rs.getLong(2));
            }
        } catch (Exception e) {
            System.out.println("     ERR " + e.getMessage());
        }
    }
}

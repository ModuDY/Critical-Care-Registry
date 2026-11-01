import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查「27.8 万行 19 位 execute_id 在 STG 里找不到上级」的真正原因。
 *
 * <p><b>为什么必须查到源侧：</b>这批 id 全是 19 位数字（雪花形态），
 * 与 {@code stg_advice_execute.src_record_id} 同域，所以不是格式错配。
 * 那只剩两种可能，且处理方式完全不同：
 * <ol>
 *   <li><b>源侧确实没有这条执行记录</b>——医嘱明细是孤儿，
 *       属源数据缺陷，隔离是对的，需院方核查；</li>
 *   <li><b>源侧有、但被抽取的 WHERE 条件排除了</b>——例如
 *       {@code patient_advice_execute} 的抽取范围带时间窗或 del_flag 过滤，
 *       而明细表没有。这种情况是我们<b>抽漏了</b>，
 *       27.8 万条真实泵注记录会永久缺失，SOFA 循环项与血管活性药用量全线偏低。</li>
 * </ol>
 *
 * <p>判据：直接拿几个孤儿 id 去源库 {@code patient_advice_execute} 查。
 * 查得到就是②（我们抽漏），查不到就是①（源缺陷）。
 *
 * <p>用法：{@code java MedOrphanRootProbe <A|B>}
 */
public class MedOrphanRootProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String DB = "zing_ccr_db_prod";
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            // 取 5 个孤儿 id（19 位那批）
            StringBuilder ids = new StringBuilder();
            try (ResultSet rs = st.executeQuery(
                    "SELECT DISTINCT d.src_execute_id FROM " + DB
                            + ".stg_advice_execute_drug d WHERE d.load_batch='" + batch + "'"
                            + " AND LENGTH(d.src_execute_id)=19"
                            + " AND NOT EXISTS (SELECT 1 FROM " + DB
                            + ".stg_advice_execute e WHERE e.load_batch='" + batch + "'"
                            + " AND e.src_record_id = d.src_execute_id)"
                            + " LIMIT 5")) {
                while (rs.next()) {
                    if (ids.length() > 0) {
                        ids.append(',');
                    }
                    ids.append('\'').append(rs.getString(1)).append('\'');
                }
            }
            System.out.println("抽样孤儿 execute_id: " + ids);
            if (ids.length() == 0) {
                System.out.println("没有孤儿，无需归因");
                return;
            }

            System.out.println("  [源侧存在该 id] =" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE id IN (" + ids + ")"));

            System.out.println("  [源侧存在且 del_flag=0] =" + one(st, "SELECT COUNT(*) FROM "
                    + src + ".patient_advice_execute WHERE id IN (" + ids + ")"
                    + " AND del_flag=0"));

            System.out.println("  [在 stg 里存在（任何批次）] =" + one(st, "SELECT COUNT(*) FROM "
                    + DB + ".stg_advice_execute WHERE src_record_id IN (" + ids + ")"));

            System.out.println("  -- 源侧这些行的关键列 --");
            dump(st, "SELECT id, patient_id, start_time, del_flag,"
                    + " CAST(drug_now_speed AS CHAR(20)) AS speed"
                    + " FROM " + src + ".patient_advice_execute WHERE id IN (" + ids + ")");
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            m = m.replaceAll("\\s+", " ");
            return "ERR " + (m.length() > 80 ? m.substring(0, 80) : m);
        }
    }

    private static void dump(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append(" | ");
                    }
                    String v = rs.getString(i);
                    sb.append(v == null ? "null" : v.replaceAll("[\\r\\n]+", " "));
                }
                System.out.println(sb);
            }
        } catch (Exception e) {
            System.out.println("    ERR " + e.getMessage());
        }
    }
}

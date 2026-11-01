import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读、限行：核查中止装载后的残留状态。
 *
 * <p><b>本探针刻意避开 COUNT(*) 全表扫描。</b>院方实例 buffer pool 只有 128MB，
 * 而 fact_observation 已达数百 MB、STG 观测表 4.6GB——一次全表 COUNT(*)
 * 就要读几分钟盘，会直接拖慢科室业务系统。这里改用
 * {@code SELECT ... LIMIT 1} 与索引上界判断「有没有数」，不数总量。
 *
 * <p>检查项：
 * <ol>
 *   <li>fact_observation 是否还有残留的正式批次行（中止位置）</li>
 *   <li>job_etl_checkpoint 是否有残留检查点（会误导下次续跑）</li>
 * </ol>
 */
public class AbortStateProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String u = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=120000");
        System.out.println("A 院中止后的残留状态（限行查询，不扫全表）");
        try (Connection c = DriverManager.getConnection(u, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(30);

            // 用 LIMIT 1 判断「有没有」，不做 COUNT(*)
            System.out.print("  fact_observation 是否还有 full-20261101 的行: ");
            try (ResultSet rs = st.executeQuery("SELECT 1 FROM " + DB + ".fact_observation"
                    + " WHERE load_batch = 'full-20261101' LIMIT 1")) {
                System.out.println(rs.next() ? "有（有残留）" : "无（已清空）");
            } catch (Exception e) {
                System.out.println("查询失败: " + first(e.getMessage()));
            }

            System.out.println("  -- 检查点（会误导下次续跑，必须清）--");
            try (ResultSet rs = st.executeQuery("SELECT task_code, load_batch, watermark,"
                    + " loaded_count, update_time FROM " + DB + ".job_etl_checkpoint"
                    + " LIMIT 20")) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.printf("     %-24s %-18s cursor=%-10s loaded=%,d  %s%n",
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getLong(4), rs.getString(5));
                }
                if (!any) {
                    System.out.println("     （无残留检查点）");
                }
            } catch (Exception e) {
                System.out.println("     查询失败: " + first(e.getMessage()));
            }
        }
    }

    private static String first(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}

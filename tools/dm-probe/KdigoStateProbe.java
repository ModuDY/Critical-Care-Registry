import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：看 KDIGO 分期的实际分布，确认算法真的在算，而不是全部输出 null。
 *
 * <p><b>为什么必须看分布而不是只看行数：</b>装载器对每个停留都写一行，
 * 即使所有输入都缺也会写出一行 {@code stage=NULL}。所以「3,675 行」只证明
 * 循环跑完了，不证明算出了任何分期。必须看 stage 的非空数与各期占比。
 */
public class KdigoStateProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " derived_kdigo ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*),"
                    + " SUM(CASE WHEN stage IS NULL THEN 1 ELSE 0 END) AS stage_null,"
                    + " SUM(CASE WHEN creatinine_stage IS NOT NULL THEN 1 ELSE 0 END) AS cr_ok,"
                    + " SUM(CASE WHEN urine_stage IS NOT NULL THEN 1 ELSE 0 END) AS urine_ok"
                    + " FROM " + DB + ".derived_kdigo")) {
                if (rs.next()) {
                    System.out.println("  总行数=" + rs.getLong(1)
                            + "  stage 为空=" + rs.getLong(2)
                            + "  肌酐分期可算=" + rs.getLong(3)
                            + "  尿量分期可算=" + rs.getLong(4));
                }
            }
            System.out.println("  -- stage 分布 --");
            try (ResultSet rs = st.executeQuery("SELECT stage, COUNT(*) FROM "
                    + DB + ".derived_kdigo GROUP BY stage ORDER BY stage")) {
                while (rs.next()) {
                    System.out.printf("     stage=%s → %,6d 例%n",
                            String.valueOf(rs.getObject(1)), rs.getLong(2));
                }
            }
            System.out.println("  -- 缺项原因 TOP --");
            try (ResultSet rs = st.executeQuery("SELECT missing_item_codes, COUNT(*) FROM "
                    + DB + ".derived_kdigo GROUP BY missing_item_codes"
                    + " ORDER BY COUNT(*) DESC LIMIT 6")) {
                while (rs.next()) {
                    System.out.printf("     %-42s → %,6d 例%n",
                            String.valueOf(rs.getString(1)), rs.getLong(2));
                }
            }
            System.out.println("  -- 肌酐数值范围（确认单位是 µmol/L）--");
            try (ResultSet rs = st.executeQuery("SELECT MIN(creatinine_current),"
                    + " MAX(creatinine_current), MIN(creatinine_baseline),"
                    + " MAX(creatinine_baseline) FROM " + DB + ".derived_kdigo")) {
                if (rs.next()) {
                    System.out.printf("     当前 %.1f ~ %.1f，基线 %.1f ~ %.1f%n",
                            rs.getDouble(1), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}

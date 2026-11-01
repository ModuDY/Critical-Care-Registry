import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证「{@code is_master=0} 的 advine 行在每个 group_id 上是否唯一」。
 *
 * <p><b>这是能否用普通 JOIN 而不是 GROUP BY 的决定性问题。</b>
 * 医嘱组的结构实测为「1 条溶媒（is_master=1）+ 1 条附加药（is_master=0）」。
 * 若 is_master=0 在每个 group 上确实唯一，就能直接
 * {@code JOIN advice ... ON group_id} 铺平药品信息，不必对 740 万行做 GROUP BY
 * （后者在本实例繁忙时要跑十几分钟，撑不住 ETL 的 socketTimeout）。
 * 若不唯一，JOIN 会让事实行数放大，必须显式带出「附加药条数」供事实层裁决。
 *
 * <p>用法：{@code java AdviceMasterProbe <A|B>}
 */
public class AdviceMasterProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(800);
            System.out.println("========== " + side + " 院 is_master 唯一性 ==========");

            System.out.println("  is_master=0 行数=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice WHERE del_flag=0 AND is_master=0"));
            System.out.println("  is_master=0 的 distinct group_id=" + one(st,
                    "SELECT COUNT(DISTINCT group_id) FROM " + src
                            + ".patient_advice WHERE del_flag=0 AND is_master=0"
                            + " AND group_id IS NOT NULL"));

            System.out.println("  group_id 为空的行数=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice WHERE del_flag=0 AND group_id IS NULL"));

            System.out.println("  is_master 取值分布=" + rows(st,
                    "SELECT is_master, COUNT(*) AS n FROM " + src
                            + ".patient_advice WHERE del_flag=0 GROUP BY is_master"));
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
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}

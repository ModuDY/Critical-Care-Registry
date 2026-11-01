import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：测「{@code patient_advice_execute JOIN patient_advice(is_master=0)}」的耗时。
 *
 * <p><b>为什么这条路而不是 GROUP BY：</b>实测全表 {@code GROUP BY group_id}
 * 在 800 秒被 max_statement_time 打断；而 {@code patient_advice} 上有
 * {@code idx_pa_gi (group_id)} 索引，等值 JOIN 可以让优化器走索引查找。
 * <p>验证分三段，避免一上来就全量跑：
 * <ol>
 *   <li>血管活性药子集（实测算术上最被下游用到的部分）；</li>
 *   <li>带 {@code is_master=0} 条件后的行数是否与各 group 的附加药数一致；</li>
 *   <li>全量 JOIN 的行数是否等于 execute 的 del_flag=0 行数（不放大）。</li>
 * </ol>
 *
 * <p>用法：{@code java AdviceJoinTimingProbe <A|B>}
 */
public class AdviceJoinTimingProbe {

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

        String vaso = " (e.name LIKE '%去甲%' OR e.name LIKE '%肾上腺素%'"
                + " OR e.name LIKE '%多巴胺%' OR e.name LIKE '%多巴酚丁胺%')";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("========== " + side + " 院 JOIN 可行性 ==========");

            long t0 = System.currentTimeMillis();
            System.out.println("  [1] vaso 子集 JOIN 行数=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " JOIN " + src + ".patient_advice a ON a.group_id = e.group_id"
                            + " AND a.is_master = 0 AND a.del_flag = 0"
                            + " WHERE e.del_flag = 0 AND" + vaso)
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            System.out.println("  [2] vaso 子集无 JOIN 行数=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " WHERE e.del_flag = 0 AND" + vaso)
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");
            System.out.println("      → 两者应相等（附加药在每个 group 唯一，不放大）");

            t0 = System.currentTimeMillis();
            System.out.println("  [3] 全量 JOIN 行数=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " JOIN " + src + ".patient_advice a ON a.group_id = e.group_id"
                            + " AND a.is_master = 0 AND a.del_flag = 0"
                            + " WHERE e.del_flag = 0")
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            System.out.println("  [4] 全量 execute 行数=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute WHERE del_flag=0"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查「有 execute 但 JOIN 不到 advice 附加药」的那 739 行是什么。
 *
 * <p><b>为什么必须逐条归因：</b>INNER JOIN 丢掉 739 行血管活性药执行记录，
 * 这不是可以静默过滤的数量——这些正是 SOFA 循环项要用的数据。
 * 必须先弄清是「溶媒组无附加药」（结构如此，可接受）还是
 * 「group_id 失效 / advice 已作废」（源数据问题，需隔离并报出）。
 *
 * <p>用法：{@code java AdviceMissingProbe <A|B>}
 */
public class AdviceMissingProbe {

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
            System.out.println("========== " + side + " 院 JOIN 未命中的 739 行归因 ==========");

            System.out.println("  [a] group_id 为空=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " WHERE e.del_flag=0 AND" + vaso + " AND (e.group_id IS NULL"
                            + " OR e.group_id = '')"));

            System.out.println("  [b] group_id 在 advice 中不存在（任何行）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " WHERE e.del_flag=0 AND" + vaso
                            + " AND e.group_id IS NOT NULL AND e.group_id <> ''"
                            + " AND NOT EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                            + " WHERE a.group_id = e.group_id)"));

            System.out.println("  [c] advice 有行但全部 is_master=1（无附加药）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " WHERE e.del_flag=0 AND" + vaso
                            + " AND e.group_id IS NOT NULL AND e.group_id <> ''"
                            + " AND EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                            + " WHERE a.group_id = e.group_id AND a.del_flag = 0)"
                            + " AND NOT EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                            + " WHERE a.group_id = e.group_id AND a.del_flag = 0"
                            + " AND a.is_master = 0)"));

            System.out.println("  [d] advice 有行但全部被作废（del_flag<>0）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                            + " WHERE e.del_flag=0 AND" + vaso
                            + " AND e.group_id IS NOT NULL AND e.group_id <> ''"
                            + " AND EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                            + " WHERE a.group_id = e.group_id AND a.del_flag <> 0)"
                            + " AND NOT EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                            + " WHERE a.group_id = e.group_id AND a.del_flag = 0)"));

            System.out.println("  -- 样本：未命中的 3 行 --");
            dump(st, "SELECT e.id, e.group_id, e.name,"
                    + " CAST(e.drug_now_speed AS CHAR(20)) AS speed, e.drug_speed_unit"
                    + " FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND" + vaso
                    + " AND (e.group_id IS NULL OR e.group_id = '' OR NOT EXISTS"
                    + " (SELECT 1 FROM " + src + ".patient_advice a"
                    + " WHERE a.group_id = e.group_id AND a.del_flag=0 AND a.is_master=0))"
                    + (mysql ? " LIMIT 3" : " AND ROWNUM<=3"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            return "ERR " + trim(e);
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
            System.out.println("    ERR " + trim(e));
        }
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}

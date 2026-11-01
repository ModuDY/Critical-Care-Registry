import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证「execute.group_id → advice 行」是否一对多，以及 {@code is_master} 能否唯一定位。
 *
 * <p><b>为什么要专门查这一步：</b>若一个 group_id 对应多条 advice，那么把
 * {@code drug_code / drug_dose} 铺进 execute 时，直接用 JOIN 会让事实行数放大
 * 数倍；而放大不会报错——它只是让「每小时泵速」凭空多出几份，
 * SOFA 循环项按最差值取用时结果仍「看起来合理」。
 *
 * <p>范围只限血管活性药，避免在 740 万行 advice 上全量 GROUP BY（会超时）。
 *
 * <p>用法：{@code java AdviceGroupProbe <A|B>}
 */
public class AdviceGroupProbe {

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

        String vaso = " (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%')";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(900);
            System.out.println("========== " + side + " 院 group_id 一对一验证 ==========");

            // 血管活性药执行行的 group_id 集合，先落成小结果集
            System.out.println("  vaso exec 的 distinct group_id="
                    + one(st, "SELECT COUNT(DISTINCT group_id) FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0 AND" + vaso
                    + " AND group_id IS NOT NULL"));

            System.out.println("  advice 每个 group_id 的行数分布（限 vaso group）="
                    + rows(st, "SELECT cnt, COUNT(*) AS groups FROM ("
                    + " SELECT a.group_id, COUNT(*) AS cnt FROM " + src + ".patient_advice a"
                    + " JOIN (SELECT DISTINCT group_id FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0 AND" + vaso
                    + " AND group_id IS NOT NULL) e ON e.group_id = a.group_id"
                    + " WHERE a.del_flag=0 GROUP BY a.group_id) t ORDER BY cnt"));

            System.out.println("  advice 每个 group_id 的 is_master=1 行数分布（限 vaso group）="
                    + rows(st, "SELECT cnt, COUNT(*) AS groups FROM ("
                    + " SELECT a.group_id, SUM(CASE WHEN a.is_master=1 THEN 1 ELSE 0 END) AS cnt"
                    + " FROM " + src + ".patient_advice a"
                    + " JOIN (SELECT DISTINCT group_id FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0 AND" + vaso
                        + " AND group_id IS NOT NULL) e ON e.group_id = a.group_id"
                    + " WHERE a.del_flag=0 GROUP BY a.group_id) t ORDER BY cnt"));

            System.out.println("  -- 样本：一个 group 的 advice 行（看哪行带 drug_dose）--");
            dump(st, "SELECT a.group_id, a.id AS advice_id, a.is_master, a.name,"
                    + " a.drug_code, CAST(a.drug_dose AS CHAR(20)) AS dose, a.drug_dose_unit,"
                    + " CAST(a.liquid_amount AS CHAR(20)) AS liquid"
                    + " FROM " + src + ".patient_advice a"
                    + " WHERE a.del_flag=0 AND a.group_id = (SELECT MAX(group_id) FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0 AND" + vaso + ")"
                    + " ORDER BY a.is_master DESC");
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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证 {@code patient_advice_execute_drug} 与 {@code patient_advice_execute}
 * 的关联键与粒度。
 *
 * <p><b>为什么先测粒度再写代码：</b>一次 {@code execute}（一条泵注医嘱的某次执行）
 * 往往对应多条 drug 明细（溶媒 + 附加药），若把它当「一次给药」装载，
 * 事实行数会被放大数倍，而 SOFA 循环项按最差取用时结果仍「看起来合理」。
 * 必须先知道每条 execute 到底有几条 drug，再决定事实表的粒度是
 * 「execute 级（聚合后）」还是「drug 级（明细）」。
 *
 * <p>用法：{@code java ExecDrugKeyProbe <A|B>}
 */
public class ExecDrugKeyProbe {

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
            st.setQueryTimeout(600);
            System.out.println("========== " + side + " 院 execute_drug 关联与粒度 ==========");

            System.out.println("  drug 总行（del_flag=0）="
                    + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"));

            System.out.println("  drug 的 distinct execute_id="
                    + one(st, "SELECT COUNT(DISTINCT execute_id) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"));

            System.out.println("  drug.execute_id 能在 execute 找到="
                    + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug d WHERE d.del_flag=0 AND EXISTS "
                    + "(SELECT 1 FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.id = d.execute_id)"));

            System.out.println("  每条 execute 的 drug 行数分布（前 12 档）="
                    + rows(st, "SELECT cnt, COUNT(*) AS execs FROM ("
                    + " SELECT execute_id, COUNT(*) AS cnt FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " GROUP BY execute_id) t ORDER BY cnt LIMIT 12"));

            System.out.println("  is_master 分布（drug 表）="
                    + rows(st, "SELECT is_master, COUNT(*) AS n FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0 GROUP BY is_master"));

            System.out.println("  is_extra_add 分布="
                    + rows(st, "SELECT is_extra_add, COUNT(*) AS n FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0 GROUP BY is_extra_add"));

            System.out.println("  -- 血管活性药的 drug 行样本（按药名匹配）--");
            dump(st, "SELECT d.execute_id, d.drug_code, d.drug_name,"
                    + " d.drug_dose, d.drug_dose_unit, d.liquid_amount, d.liquid_unit,"
                    + " d.is_master, d.is_extra_add"
                    + " FROM " + src + ".patient_advice_execute_drug d"
                    + " WHERE d.del_flag=0 AND (d.drug_name LIKE '%去甲%'"
                    + " OR d.drug_name LIKE '%多巴胺%' OR d.drug_name LIKE '%肾上腺素%')"
                    + (mysql ? " LIMIT 5" : " AND ROWNUM<=5"));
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

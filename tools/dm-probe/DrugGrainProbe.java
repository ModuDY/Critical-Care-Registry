import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读：{@code patient_advice_execute_drug} 的列清单与真实粒度。
 *
 * <p><b>为什么必须查清：</b>先前探针给出两个互斥的数字——总行 184.7 万、
 * distinct {@code execute_id} 124 万，而「每条 execute 的明细数」分布却只有
 * 一档 {@code 4}。若每条执行真有 4 条明细，总数应是 496 万。
 * 三个数字不可能同时成立，必有一个口径错了。
 *
 * <p>这个数字直接决定 {@code fact_medication} 的粒度：
 * <ul>
 *   <li>若真是「一 execute 一药」，事实表按 execute 装载即可，主键用 execute_id；</li>
 *   <li>若「一 execute 多药」，必须以 drug 行 id 为主键，否则同一次泵注的
 *       多个药物组分互相覆盖，只剩最后一个（不会报错）。</li>
 * </ul>
 *
 * <p>用法：{@code java DrugGrainProbe <A|B>}
 */
public class DrugGrainProbe {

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

            System.out.println("========== " + side + " 院 execute_drug 列清单 ==========");
            String metaSql = mysql
                    ? "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA='" + src + "'"
                    + " AND TABLE_NAME='patient_advice_execute_drug' ORDER BY ORDINAL_POSITION"
                    : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='" + src
                    + "' AND TABLE_NAME='PATIENT_ADVICE_EXECUTE_DRUG' ORDER BY COLUMN_ID";
            try (ResultSet rs = st.executeQuery(metaSql)) {
                while (rs.next()) {
                    System.out.println("    " + rs.getString(1) + "  " + rs.getString(2));
                }
            }

            System.out.println("========== 粒度 ==========");
            System.out.println("  del_flag=0 总行=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"));

            System.out.println("  distinct execute_id（全表）=" + one(st,
                    "SELECT COUNT(DISTINCT execute_id) FROM " + src
                            + ".patient_advice_execute_drug"));

            System.out.println("  execute_id 为空=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE execute_id IS NULL"));

            System.out.println("  明细数分布=" + rows(st, "SELECT cnt, COUNT(*) AS n FROM ("
                    + "SELECT execute_id, COUNT(*) AS cnt FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " GROUP BY execute_id) t GROUP BY cnt ORDER BY cnt"));

            System.out.println("  -- 单个 execute 的全部明细（看是否多药）--");
            dump(st, "SELECT id, execute_id, drug_code, drug_name, drug_dose, drug_dose_unit,"
                    + " liquid_amount, liquid_unit, is_master, del_flag"
                    + " FROM " + src + ".patient_advice_execute_drug"
                    + " WHERE execute_id = (SELECT MAX(execute_id) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0)");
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
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= md.getColumnCount(); i++) {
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
